"""Run the extended settings route in a fresh profile with the existing offscreen test kit."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument("runtime", type=Path, help="parity-implementation/runtime directory")
parser.add_argument("jar", type=Path)
parser.add_argument("destination", type=Path, help="a new directory for the run")
parser.add_argument("--flashback", type=Path, help="Flashback x7BfcoDE dependency to copy into the disposable profile")
parser.add_argument("--bobby", type=Path, help="Bobby 5.2.18 dependency to copy into the disposable profile")
parser.add_argument("--pack", choices=["bare", "off", "unbound"], default="bare")
parser.add_argument("--factory", action="store_true", help="Exercise the opt-out factory reset mode")
args = parser.parse_args()
runtime, jar, output = (p.resolve() for p in (args.runtime, args.jar, args.destination))
output.mkdir()
driver = output / "driver-src"
shutil.copytree(runtime / "extras-driver", driver)
source = driver / "java/vktest/TestDriver.java"
shutil.copy2(Path(__file__).with_name("CheckConfigInGame.java"), source.parent)
marker = '        if (command.equals("factory")) {'
if source.read_text().count(marker) != 1:
    raise SystemExit("Unexpected test driver")
source.write_text(source.read_text().replace(marker,
    '        if (command.startsWith("config-")) return CheckConfigInGame.check(command, ticksInStep);\n' + marker))
run = (runtime / "extras-run.sh").read_text()
for old, new in [
    ('cd "$(dirname "$0")"', 'cd "$CONFIG_RUNTIME"'),
    ('out=$here/$id', 'out=$CONFIG_OUTPUT/game-test'),
    ('-Dfabric.development=true', '-Dfabric.development=false'),
    ('-cp "$out/driver$libs"', '-cp "${libs#:}"'),
    ('cp -cR "$fixture"', 'jar --create --file "$game/mods/test-driver.jar" --date=2026-12-21T00:00:00Z -C "$out/driver" .\ncp -cR "$fixture"'),
    ('$base/mods/*:$jar:', '$jar:$base/mods/*:'),
    ('extras-driver/', '"$CONFIG_OUTPUT/driver-src"/'),
    ('cp "$base"/config/voxy-config.json "$game/config/"', 'cp "$CONFIG_OUTPUT/voxy-config.json" "$game/config/"')]:
    if old not in run:
        raise SystemExit("Unexpected extras runner at " + old)
    run = run.replace(old, new)
if args.bobby:
    if hashlib.sha256(args.bobby.read_bytes()).hexdigest() != "e36c2821e5cce6b32bb48788cecec60eded1b726b198581a13f9039a2410141e":
        raise SystemExit("Unexpected Bobby dependency")
    shutil.copy2(args.bobby, output / "bobby.jar")
    shutil.copy2(Path(__file__).with_name("ObserveBobbyIngest.java"), source.parent / "mixin")
    spec = driver / "resources/vk_test_driver.mixins.json"
    spec.write_text(spec.read_text().replace('"MinecraftMixin"', '"ObserveBobbyIngest", "MinecraftMixin"'))
    copy_jar = 'cp "$jar" "$game/mods/voxy.jar"'
    run = run.replace(copy_jar, copy_jar + '\ncp "$CONFIG_OUTPUT/bobby.jar" "$game/mods/bobby.jar"')
if args.flashback:
    if hashlib.sha512(args.flashback.read_bytes()).hexdigest() != (
        "d7fb63e52d631b323e70cb9374e52948f6967c1a50d1032fa63ca70f498ad1d1"
        "8669e2b4224277d9f130adeb66e84d08200c286589bac26bea8f5c8931f81701"):
        raise SystemExit("Unexpected Flashback dependency")
    shutil.copy2(args.flashback, output / "flashback.jar")
    shutil.copy2(Path(__file__).with_name("CheckReplayInGame.java"), source.parent)
    wait = "if (minecraft.level == null || minecraft.player == null) {"
    source.write_text(source.read_text().replace(marker,
        '        if (command.startsWith("replay-")) return CheckReplayInGame.check(minecraft, command, ticksInStep);\n' + marker)
        .replace(wait, 'if ((minecraft.level == null || minecraft.player == null) && !steps.get(stepIndex).argument().startsWith("replay-")) {', 1))
    copy_jar = 'cp "$jar" "$game/mods/voxy.jar"'
    run = run.replace(copy_jar, copy_jar + '\ncp "$CONFIG_OUTPUT/flashback.jar" "$game/mods/flashback.jar"\ntouch "$game/.voxy-test-profile"')
    run = run.replace('$jar:$base/mods/*:', '$jar:$CONFIG_OUTPUT/flashback.jar:$base/mods/*:')
(output / "run.sh").write_text(run)
initial = dict(enabled=True, enable_rendering=True, ingest_enabled=False, service_threads=1,
               section_render_distance=11, sub_division_size=128, end_fog_distance=3, nether_fog_distance=14,
               dont_use_sodium_builder_threads=True, ssao_mode="basic", fog_mode="fade")
(output / "voxy-config.json").write_text(json.dumps(initial))
commands = ["config-cancel", "config-workers", "config-reset", "config-stop", "config-start"]
steps = (runtime / "extras.steps").read_text().replace("cmd:factory+", "cmd:factory+" + "".join("cmd:" + c + "+" for c in commands))
if args.bobby:
    steps = steps.replace("shot:enabled+", "shot:enabled+cmd:tp @a 128.5 170 6.5 0 20+wait:5+cmd:tp @a 16.5 170 6.5 0 20+wait:5+")
if args.flashback:
    steps = steps.strip() + "+rd:2+cmd:replay-frex-on+frames:2+shot:frex+cmd:replay-frex-off+rd:8+cmd:replay-prime+cmd:voxy reload+frames:12+cmd:replay-start+frames:18+cmd:replay-export+cmd:replay-open+frames:3+cmd:replay-missing"
(output / "route.steps").write_text(steps)
env = dict(os.environ, CONFIG_RUNTIME=str(runtime), CONFIG_OUTPUT=str(output), VOXY_TEST_MODS="modmenu lithium",
           OSMESA_LIB=os.environ.get("OSMESA_LIB", "/Applications/Wolfram.app/Contents/Frameworks/libOSMesa.8.dylib"),
           SDL_VIDEO_DRIVER="dummy", MESA_SHADER_CACHE_DISABLE="true", LP_NUM_THREADS="4",
           JDK_JAVA_OPTIONS="-Dvoxy.gl41=" + os.environ.get("VOXY_GL41", "true")
           + (" -Dvoxy.upstreamConfig=false" if args.factory else ""))
subprocess.run(["bash", output / "run.sh", "config", "opengl", args.pack, jar, output / "route.steps"], env=env, check=True)
game = output / "game-test"
log = (game / "client.log").read_text()
if args.bobby:
    loaded = [line for line in log.splitlines() if "[BobbyIngest]" in line]
    dropped = sum("voxy$captureChunkBeforeUnload true" in line for line in loaded)
    arrived = sum("voxy$ingestOnAdd true" in line for line in loaded)
    if "bobby 5.2.18" not in log or not dropped or not arrived or any("voxy$injectIngest" in line for line in loaded):
        raise SystemExit("Missing or duplicate Bobby ingestion")
    print(f"PASS Bobby loaded, {arrived} arrivals and {dropped} unloads, no Sodium removal captures")
if args.flashback:
    for cmd in ("frex-on", "frex-off", "prime", "start", "export", "open", "missing"):
        if "[VoxyReplayCheck] PASS replay-" + cmd not in log:
            raise SystemExit("Missing replay stage " + cmd)
    print("PASS Flashback capture signal, recording, metadata, replay cache identity, ingestion gate and missing cache")
for cmd in commands:
    if "[VoxyConfigCheck] PASS " + cmd not in log:
        raise SystemExit("Missing test result " + cmd)
saved = json.loads((game / "game/config/voxy-config.json").read_text())
expected = dict(enabled=True, enable_rendering=True, ingest_enabled=True, section_render_distance=16,
                       sub_division_size=64, end_fog_distance=0, nether_fog_distance=0,
                       dont_use_sodium_builder_threads=False, ssao_mode="auto", fog_mode="fog_and_fade") if args.factory else initial
for key, value in expected.items():
    if saved[key] != value:
        raise SystemExit("Unexpected saved " + key)
print("PASS saved settings and all live commands")
