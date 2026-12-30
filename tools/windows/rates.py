"""Measure work that reaches the real Voxy session, CPU mesh builder and geometry upload stage."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from zipfile import ZipFile

here = Path(__file__).resolve().parent
root = here.parents[2]
p = argparse.ArgumentParser(description=__doc__)
p.add_argument("name", help="new directory under runs")
p.add_argument("jar", type=Path)
p.add_argument("world", type=Path, help="disposable 26.3 save without a Voxy cache")
p.add_argument("--reference", action="store_true")
p.add_argument("--backend", choices=("opengl", "vulkan"), default="opengl")
p.add_argument("--policy", action="store_true")
a = p.parse_args()
if (a.world / "voxy").exists() or not (a.world / "level.dat").is_file():
    p.error("Expected a fresh world fixture")
if a.reference and (a.backend != "opengl" or a.policy):
    p.error("Reference requires stock OpenGL")
repo = "reference" if a.reference else "voxy"
build = root / "runs" / (a.name + "-instrument")
build.mkdir()
cp = (root / (repo + "-cp.txt")).read_text().strip().split(os.pathsep)
libs = [Path(f) for f in cp if f.endswith(".jar") and Path(f).is_file()]
(build / "compile.args").write_text('-cp "' + os.pathsep.join(f.as_posix() for f in libs) + '"')
probe = (here / "Rates.java").read_text()
if not a.reference:
    # 26.4 also declares a legacy GL overload which only forwards to this method.
    target = "tick(Lme/cortex/voxy/client/core/rendering/util/IDeviceBuffer;Lme/cortex/voxy/client/core/rendering/hierachical/INodeCleaner;)V"
    probe = probe.replace('method = "tick"', f'method = "{target}"')
(build / "Rates.java").write_text(probe)
subprocess.run([Path(os.environ["JAVA_HOME"]) / "bin/javac", "-proc:none", "@compile.args",
                "-d", build, build / "Rates.java", here / "Counters.java"], cwd=build, check=True)
mod = build / "counts.jar"
with ZipFile(mod, "w") as z:
    for f in build.rglob("*.class"):
        z.write(f, f.relative_to(build))
    z.writestr("fabric.mod.json", json.dumps(dict(schemaVersion=1, id="voxybench", version="1.0", mixins=["counts.json"])))
    z.writestr("counts.json", json.dumps(dict(required=True, package="voxybench",
        client=["Session", "Ingest", "Mip", "Mesh", "Upload"], injectors=dict(defaultRequire=1))))
cmd = [sys.executable, "-B", here / "run.py", a.name, "--jar", a.jar, "--mod", mod,
       "--world", a.world, "--backend", a.backend]
if a.reference:
    cmd.append("--reference")
if a.policy:
    cmd.append("--policy")
subprocess.run(cmd, check=True)
out = root / "runs" / a.name
log = (out / "console.log").read_text(errors="replace")
route = re.findall(r"ROUTE (?:ridge|short|restored) \(16\.5, 170\.0, 6\.5\) 0\.0 20\.0 distance=(\d+) chunks=(\d+)", log)
if route != [("8", "329"), ("2", "49"), ("8", "329")]:
    raise ValueError("Inconsistent camera or loaded chunks")
duration, = re.findall(r"VOXY_DURATION (\d+)", log)
seconds = int(duration) / 1e9
rows = [json.loads(row) for row in re.findall(r"VOXY_BUCKET \d+ (\[.*?\])", log)]
if len(rows) != int(seconds) + 1:
    raise ValueError("Incomplete bucket data")
keys = ["updates", "mipmaps", "meshes", "batches", "scratch_bytes", "copies"]
totals = dict(zip(keys, map(sum, zip(*rows)), strict=True))
if min(totals.values()) <= 0 or totals["copies"] < totals["batches"]:
    raise ValueError("Missing counter " + str(totals))
inputs = json.loads((out / "inputs.json").read_bytes())["files"]
save = {k: v for k, v in inputs.items() if k.startswith("saves")}
result = dict(name=a.name, backend=a.backend, policy=a.policy, seconds=seconds,
              jar=hashlib.sha256((out / "mods" / a.jar.name).read_bytes()).hexdigest(),
              world=hashlib.sha256(json.dumps(save, sort_keys=True).encode()).hexdigest(),
              probe=hashlib.sha256(mod.read_bytes()).hexdigest(), log=hashlib.sha256((out / "console.log").read_bytes()).hexdigest(),
              totals=totals, per_second={k: round(v / seconds, 3) for k, v in totals.items()},
              peak_complete_second=dict(zip(keys, map(max, zip(*rows[:-1])), strict=True)))
print(json.dumps(result, indent=2))
result["inputs_sha256"] = hashlib.sha256((out / "inputs.json").read_bytes()).hexdigest()
result["buckets"] = rows
(out / "rates.json").write_text(json.dumps(result, indent=2) + "\n")
