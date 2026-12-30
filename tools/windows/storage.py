"""Compare packaged 26.3 and 26.4 caches and optionally a generated 26.3 Anvil world."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

tools = Path(__file__).resolve().parents[1]
root = tools.parents[1]
java = Path(os.environ["JAVA_HOME"]) / "bin"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def region_hashes(path):
    return {p.name: digest(p) for p in sorted(path.glob("*.mca"))}


def run(out, reference, candidate, regions):
    manifest = {"jars": {}, "images": {}}
    with tempfile.TemporaryDirectory(prefix="voxy-storage-") as temp:
        work = Path(temp)
        (work / "seed").mkdir()
        for repo, jar in [("reference", reference), ("voxy", candidate)]:
            cp = (root / (repo + "-cp.txt")).read_text().strip().split(os.pathsep)
            # Keep compiled project classes and resource directories out of both JVMs.
            jars = [Path(f) for f in cp if f.endswith(".jar") and Path(f).is_file()]
            if any(f.name.startswith("voxy-") for f in jars):
                raise ValueError("Unexpected additional Voxy JAR")
            classes = work / repo
            classes.mkdir()
            snapshot = work / (repo + ".jar")
            shutil.copyfile(jar, snapshot)
            with ZipFile(snapshot) as mod:
                nested = json.loads(mod.read("fabric.mod.json")).get("jars", [])
                if not any("rocksdbjni" in item["file"] and item["file"] in mod.namelist() for item in nested):
                    raise ValueError("Incomplete Fabric dependency nesting in " + jar.name)
            manifest["jars"][jar.name] = digest(snapshot)
            classpath = os.pathsep.join(p.as_posix() for p in [classes, snapshot, *jars])
            (work / (repo + ".args")).write_text(f'-cp "{classpath}"', encoding="utf8")
            sources = [tools / "StorageCompatibility.java"]
            if repo == "voxy" and regions:
                sources.append(tools / "RegionCompatibility.java")
            subprocess.run([java / "javac", "--release", "25", "-proc:none", "@" + repo + ".args",
                            "-d", classes, *sources], cwd=work, check=True)
        with (out / "storage.log").open("w") as log:
            def execute(repo, *args):
                subprocess.run([java / "java", "-Xmx2304m", "--enable-native-access=ALL-UNNAMED",
                                "-Dvoxy.standaloneTest=true", "@" + repo + ".args", *args],
                               cwd=work, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=360)

            execute("reference", "StorageCompatibility", "26.3", "write", "seed", "original.bin")
            shutil.copytree(work / "seed", work / "migration")
            for name in ("original", "migration", "reopen"):
                image = work / (name + ".bin")
                if name != "original":
                    execute("voxy", "StorageCompatibility", "26.4", "read", "migration", image)
                manifest["images"][name] = {"sha256": digest(image), "bytes": image.stat().st_size}
                if manifest["images"][name] != manifest["images"]["original"]:
                    raise ValueError("Serialized storage mismatch on " + name)
            if regions:
                manifest["regions"] = region_hashes(regions)
                if not manifest["regions"]:
                    raise ValueError("Missing 26.3 Anvil fixtures")
                copy = work / "regions"
                copy.mkdir()
                for name in manifest["regions"]:
                    shutil.copyfile(regions / name, copy / name)
                execute("voxy", "me.cortex.voxy.commonImpl.importers.RegionCompatibility", copy)
                if region_hashes(copy) != manifest["regions"] or region_hashes(regions) != manifest["regions"]:
                    raise ValueError("Region source or copy changed")
    manifest["log_sha256"] = digest(out / "storage.log")
    (out / "results.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path, help="a new evidence directory")
    parser.add_argument("reference", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--regions", type=Path, help="disposable 26.3 region directory, inline vanilla chunks only")
    args = parser.parse_args()
    args.out.mkdir(parents=True)
    run(args.out, args.reference, args.candidate, args.regions)
