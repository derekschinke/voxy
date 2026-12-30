"""Run the pinned dhTest suite against a packaged JAR, excluding Gradle project output."""
import argparse
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile

from matrix import artifact, git, repo, require, sha

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("jar", type=Path)
parser.add_argument("directory", type=Path, help="New disposable log and class directory")
args = parser.parse_args()
jdk = Path(os.environ["JAVA_HOME"]) / "bin"
out = args.directory.resolve()
out.mkdir(parents=True)
candidate = out / "candidate.jar"
shutil.copyfile(args.jar, candidate)
rev, digest = artifact(candidate)
version = subprocess.check_output([jdk / "java", "-version"], stderr=subprocess.STDOUT, text=True)
require('version "25' in version, "Use JDK 25")
manifest = {"revision": rev, "sha256": digest, "java": version.strip(), "tests": {}}
classes = out / "tests"
classes.mkdir()
files = []
with zipfile.ZipFile(io.BytesIO(git("archive", "--format=zip", rev, "build.gradle", "src/dhTest/java"))) as source:
    suites = dict(re.findall(r"^regressionTest\('([\w]+)', '([.\w]+)'\)", source.read("build.gradle").decode(), re.M))
    require(len(suites) >= 31, "Incomplete regression list")
    for name in source.namelist():
        if name.endswith(".java"):
            source.extract(name, out)
            files.append(name)
for phase in ("compile", "runtime"):
    path = repo.parent / f"audit-{phase}Classpath.txt"
    cp = [Path(name) for name in path.read_text().strip().split(os.pathsep)]
    require(all(p.is_file() and p.suffix == ".jar" and not p.name.startswith("voxy-") for p in cp), path)
    entries = os.pathsep.join(p.as_posix() for p in [classes, candidate, *cp])
    (out / (phase + ".args")).write_text('-cp "' + entries + '"', encoding="utf8")
    manifest[phase] = sha("\n".join(p.name + " " + sha(p.read_bytes()) for p in cp).encode())
(out / "sources.args").write_text("\n".join(files), encoding="utf8")
with (out / "javac.log").open("wb") as log:
    result = subprocess.run([jdk / "javac", "--release", "25", "-proc:none", "-encoding", "UTF-8",
                             "@compile.args", "-d", classes, "@sources.args"], cwd=out, stdout=log, stderr=subprocess.STDOUT)
require(result.returncode == 0, (out / "javac.log").read_text(errors="replace")[:2400])
for name, entry in suites.items():
    path = out / (name + ".log")
    with path.open("wb") as log:
        result = subprocess.run([jdk / "java", "--enable-native-access=ALL-UNNAMED", "-Dvoxy.standaloneTest=true",
                                 "@runtime.args", "me.cortex.voxy." + entry], cwd=out,
                                stdout=log, stderr=subprocess.STDOUT, timeout=300)
    text = path.read_text(encoding="utf8", errors="replace")
    summary = [line[line.index("PASS "):] if "PASS " in line else line for line in text.splitlines()
               if "PASS " in line or line.startswith("Checked ")]
    manifest["tests"][name] = {"class": entry, "exit": result.returncode, "output": summary,
                                "sha256": sha(path.read_bytes())}
    print(name, result.returncode, "" if result.returncode == 0 else text[-900:], flush=True)
require(sha(candidate.read_bytes()) == digest, "Package changed during regression run")
(out / "results.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf8")
require(all(item["exit"] == 0 for item in manifest["tests"].values()), "One or more packaged regressions failed")
print("PASS", len(suites), rev, digest)
