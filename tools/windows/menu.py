"""Probe Sodium resets or integrated commands in isolated 26.4 Windows clients."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import re
import lzma
import sqlite3
import struct
from zipfile import ZipFile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("route", type=Path, help="completed bare 26.4 tools/windows/run.py route")
p.add_argument("jar", type=Path)
p.add_argument("out", type=Path)
p.add_argument("--commands", type=Path, help="run the integrated command fixture with a generated 26.3 region directory")
p.add_argument("--dimension-paths", action="store_true", help="select the new upstream layout for the command fixture")
p.add_argument("--backend", choices=("opengl", "vulkan"), default="opengl")
p.add_argument("--gpu", default="NVIDIA GeForce RTX 5090")
a = p.parse_args()
java = Path(os.environ["JAVA_HOME"]) / "bin"
out = a.out.resolve()
out.mkdir(parents=True)
for name in (("commands",) if a.commands else ("opening", "factory")):
    profile = out / name
    mods = profile / "mods"
    mods.mkdir(parents=True)
    for pattern in ("sodium-*.jar", "fabric-api-*.jar"):
        source, = (a.route / "mods").glob(pattern)
        shutil.copyfile(source, mods / source.name)
    shutil.copyfile(a.jar, mods / "voxy.jar")
    digest = hashlib.sha256((mods / "voxy.jar").read_bytes()).hexdigest()
    (profile / "voxy.sha256").write_text(digest + "\n")
    (profile / "config").mkdir()
    (profile / "config/voxy-config.json").write_text(json.dumps(dict(
        enabled=True, enable_rendering=True, ingest_enabled=False, service_threads=1,
        section_render_distance=11, sub_division_size=128, end_fog_distance=3, nether_fog_distance=14,
        dont_use_sodium_builder_threads=True, ssao_mode="basic", fog_mode="fade")))
    driver = "Commands" if a.commands else "Menu"
    if a.commands:
        world = profile / "saves/Parity"
        shutil.copytree(a.route / "saves/Parity", world, ignore=shutil.ignore_patterns("voxy", "session.lock"))
        if a.dimension_paths:
            settings = json.loads((a.route / "saves/Parity/voxy/config.json").read_bytes())
            settings["upstreamWorldPaths"] = True
            (world / "voxy").mkdir()
            (world / "voxy/config.json").write_text(json.dumps(settings))
        region = a.commands / "r.0.0.mca"
        for directory in [profile / "saves/Test World/region", profile / ".bobby/fixture"]:
            directory.mkdir(parents=True)
            shutil.copyfile(region, directory / region.name)
        with ZipFile(profile / "fixture.zip", "w") as archive:
            for prefix in ("region/", "sample/region/"):
                archive.write(region, prefix + region.name)
        # DH format 1 uses a big-endian run count per column and one packed 64-bit value per run.
        database = profile / "fixture.sqlite"
        state = b"minecraft:plains_DH-BSW_minecraft:dirt"
        mapping = struct.pack(">IH", 1, len(state)) + state
        columns = bytes(65 * 2) + struct.pack(">HQ", 1, 0xBF00000100000000) + bytes((4096 - 66) * 2)
        db = sqlite3.connect(database)
        try:
            db.execute("CREATE TABLE FullData (DetailLevel,PosX,PosZ,CompressionMode,DataFormatVersion,"
                       "Mapping,Data,NorthAdjData,SouthAdjData,EastAdjData,WestAdjData)")
            db.execute("INSERT INTO FullData VALUES (0,0,0,3,1,?,?,?,?,?,?)",
                       [lzma.compress(data) for data in [mapping, columns, *([bytes(64)] * 4)]])
            db.commit()
        finally:
            db.close()
        source_hash = hashlib.sha256(database.read_bytes()).hexdigest()
        (profile / "config/voxy-config.json").write_text(json.dumps(dict(
            enabled=True, enable_rendering=True, ingest_enabled=False, service_threads=4,
            section_render_distance=11, dont_use_sodium_builder_threads=True)))
    (profile / "options.txt").write_text(f'version:5136\npreferredGraphicsBackend:"{a.backend}"\nonboardAccessibility:false\nrenderDistance:8\nsimulationDistance:5\n')
    cp = (a.route / "cp.args").read_text().strip()
    if not cp.startswith('-cp "') or not cp.endswith('"'):
        raise ValueError("Unexpected classpath file")
    (profile / "cp.args").write_text(cp)
    deps = list(mods.glob("*.jar"))
    if a.commands:
        deps += [Path(f) for f in (Path(__file__).resolve().parents[3] / "voxy-cp.txt").read_text().split(os.pathsep)
                 if Path(f).name.startswith("fabric-command-api-v2-")]
    (profile / "compile.args").write_text(cp[:-1] + os.pathsep + os.pathsep.join(f.as_posix() for f in deps) + '"')
    subprocess.run([java / "javac", "-proc:none", "@compile.args", "-d", ".", Path(__file__).resolve().with_name(driver + ".java")],
                   cwd=profile, check=True)
    with ZipFile(mods / "menu.jar", "w") as mod:
        mod.write(profile / f"parity/{driver}.class", f"parity/{driver}.class")
        mod.writestr("fabric.mod.json", json.dumps(dict(schemaVersion=1, id="menucheck", version="1.0", mixins=["menu.json"])))
        mod.writestr("menu.json", json.dumps(dict(required=True, package="parity", client=[driver], injectors=dict(defaultRequire=1))))
    vm = ["-Dvoxy.upstreamConfig=false"] if name == "factory" else []
    log = profile / "menu.log"
    with log.open("w") as fp:
        subprocess.run([java / "java", "-Xmx4G", "--enable-native-access=ALL-UNNAMED", *vm,
                        "@cp.args", "net.fabricmc.loader.impl.launch.knot.KnotClient", "--version", "26.4",
                        "--accessToken", "offline", "--username", "MenuTest", "--gameDir", profile,
                        "--assetsDir", Path.home() / ".gradle/caches/fabric-loom/assets", "--assetIndex", "26.4-36",
                        "--width", "854", "--height", "480"], cwd=profile, stdout=fp, stderr=subprocess.STDOUT,
                       timeout=300, check=True)
    text = log.read_text(errors="replace")
    if "using graphics backend " + a.backend not in text.lower() or "Using graphics device: " + a.gpu not in text:
        raise ValueError("Renderer or device mismatch in " + str(log))
    if a.commands:
        finished = re.findall(r"ClientImportManager[^\n]*Voxy world import finished, (\d+) chunks", text)
        cancelled = re.findall(r"ClientImportManager[^\n]*Voxy world import cancelled, (\d+) chunks", text)
        occupied = re.findall(r"PERSISTED occupied level zero sections=(\d+)", text)
        dispatch = re.findall(r"DISPATCH (.* status=\d+)", text)
        if ("PASS live command sequence" not in text or "Verification complete" not in text
                or len(finished) != 7 or len(set(finished[:5])) != 1 or min(map(int, finished)) < 1
                or finished[-1] != "1" or hashlib.sha256(database.read_bytes()).hexdigest() != source_hash
                or "finished with errors" in text or "World importer/WARN" in text
                or len(cancelled) != 2 or len(occupied) != 1
                or text.count("Instance shutdown") != 3 or "Error verifying top level node" in text
                or re.search(r"/ERROR\].*me\.cx\.vy", text)):
            raise ValueError("Unexpected integrated command result in " + str(log))
        layout = list((world / "voxy").rglob("storage/CURRENT"))
        if len(layout) != 1 or a.dimension_paths != (layout[0].parent.parent.name == "overworld"):
            raise ValueError("Unexpected cache layout " + str(layout))
        summary = dict(backend=a.backend, jar_sha256=digest, log_sha256=hashlib.sha256(log.read_bytes()).hexdigest(),
                       region_sha256=hashlib.sha256(region.read_bytes()).hexdigest(), sqlite_sha256=source_hash,
                       completed_chunks=list(map(int, finished)), cancelled_chunks=list(map(int, cancelled)),
                       reopened_occupied=int(occupied[0]), cache=layout[0].relative_to(world).as_posix(),
                       dispatch=dispatch, shutdowns=3)
        (profile / "results.json").write_text(json.dumps(summary, indent=2) + "\n")
    elif "PASS 11 Sodium reset bindings" not in text:
        raise ValueError("Missing live menu result in " + str(log))
    print("PASS", name, digest)
