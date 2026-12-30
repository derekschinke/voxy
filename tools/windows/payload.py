"""Rebuild controlled CPU meshes from a copy of one captured hashed-layout RocksDB cache."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from storage import digest, java, root

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("run", type=Path)
p.add_argument("out", type=Path)
p.add_argument("--jar", type=Path, help="Override the original mesher with a packaged candidate")
p.add_argument("--ao", action="store_true", help="Isolate upstream ambient occlusion on the same saved voxels")
a = p.parse_args()
a.out.mkdir(parents=True)
original, = (a.run / "mods").glob("voxy-*.jar")
jar = a.jar or original
cache, = (a.run / "saves/Parity/voxy").glob("*/storage")
cp = (root / "voxy-cp.txt").read_text().strip().split(os.pathsep)
libs = [Path(f) for f in cp if f.endswith(".jar") and Path(f).is_file()]
inputs = {f.name: digest(f) for f in cache.iterdir() if f.is_file()}
log = a.out / "payload.log"
with tempfile.TemporaryDirectory() as tmp, log.open("w") as fp:
    work = Path(tmp)
    shutil.copytree(cache, work / "cache")
    (work / "cp.args").write_text('-cp "' + os.pathsep.join(f.as_posix() for f in [work, jar.resolve(), *libs]) + '"')
    subprocess.run([java / "javac", "-proc:none", "@cp.args", "-d", work, Path(__file__).resolve().with_name("Payload.java")],
                   cwd=work, check=True)
    subprocess.run([java / "java", "-XX:ActiveProcessorCount=2", "-Xmx2g", "--enable-native-access=ALL-UNNAMED",
                    "-Dvoxy.standaloneTest=true", "-Dvoxy.upstreamAO=" + str(a.ao).lower(),
                    "@cp.args", "Payload", "cache"], cwd=work, stdout=fp,
                   stderr=subprocess.STDOUT, check=True, timeout=180)
if inputs != {f.name: digest(f) for f in cache.iterdir() if f.is_file()}:
    raise ValueError("Source cache changed")
rows = []
for values in re.findall(r"PAYLOAD (\d+(?: \d+){7})", log.read_text(errors="replace")):
    mode, api, level, count, quads, sky, water, total = map(int, values.split())
    rows.append(dict(materials=["solid", "solid_leaves", "solid_leaves_water"][mode],
                     selector=["opengl", "vulkan"][api], level="coarse" if level else "zero",
                     sections=count, quad_bytes=quads, sky_bytes=sky, water_bytes=water, total_bytes=total))
if len(rows) != 12:
    raise ValueError("Incomplete payload data")
result = dict(name=a.run.name, writer=digest(original), jar=digest(jar), upstreamAO=a.ao,
              cache=inputs, log=digest(log), rows=rows)
(a.out / "payload.json").write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(rows))
