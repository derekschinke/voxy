"""Run the 26.4 Fabric client session fixture without launching a game or dedicated server."""
import argparse
from hashlib import sha256
import os
from pathlib import Path
import shutil
import subprocess
from zipfile import ZipFile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("runtime", type=Path, help="runtime containing libraries.txt or Windows route cp.args")
parser.add_argument("jar", type=Path)
parser.add_argument("dependencies", type=Path, help="folder containing the 26.4 Fabric API and Sodium JARs")
parser.add_argument("output", type=Path, help="new disposable folder")
parser.add_argument("--timeout", type=int, default=240, help="seconds to allow for Fabric startup and fixture execution")
args = parser.parse_args()
runtime, candidate, dependencies, output = (p.resolve() for p in (args.runtime, args.jar, args.dependencies, args.output))
output.mkdir()
cache = Path(os.getenv("GRADLE_USER_HOME", Path.home()/".gradle"))/"caches"
if (runtime/"cp.args").is_file():
    value = (runtime/"cp.args").read_text().strip()
    if not value.startswith('-cp "') or not value.endswith('"'):
        raise ValueError("Expected a route classpath argument file")
    libs = [Path(p) for p in value[5:-1].split(os.pathsep)]
else:
    libs = [cache/line for line in (runtime/"libraries.txt").read_text().splitlines() if line]
for lib in libs:
    if not lib.is_file():
        raise SystemExit(f"Missing client library {lib}")
for name in ["tmp", "home", "game/mods", "driver", "launcher"]:
    (output/name).mkdir(parents=True)
game = output/"game"
env = dict(os.environ, HOME=str(output/"home"), TMPDIR=str(output/"tmp"))
sodium, = dependencies.glob("sodium-*.jar")
fabric_api, = dependencies.glob("fabric-api-*.jar")
hashes = []
for source, target in [(candidate, "voxy.jar"), (sodium, "sodium.jar"), (fabric_api, "fabric-api.jar")]:
    shutil.copyfile(source, game/"mods"/target)
    hashes.append(sha256((game/"mods"/target).read_bytes()).hexdigest()+"  "+target)
(output/"mods.sha256").write_text("\n".join(hashes)+"\n")
print(*hashes, sep="\n", flush=True)
# Initialize the real CLIENT mixin environment. Deliberately never call the Minecraft game entrypoint.
(output/"Launch.java").write_text("""
import net.fabricmc.loader.impl.launch.knot.Knot;
import net.fabricmc.api.EnvType;
public class Launch {
    public static void main(String[] args) {
        try {
            var loader = new Knot(EnvType.CLIENT).init(args);
            loader.loadClass("vktest.MultiplayerCompatibility").getMethod("run").invoke(null);
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
""")
(output/"driver/fabric.mod.json").write_text('{"schemaVersion":1,"id":"voxy_session_test","version":"1.0","environment":"client"}')
cp = os.pathsep.join(map(str, libs))
# Compile both entry points once. Keep Launch off the game's mod classpath.
compile_java = ["javac", "-J-XX:ActiveProcessorCount=2", "--release", "25", "-proc:none", "-encoding", "UTF-8"]
subprocess.run(compile_java+["-cp", cp+os.pathsep+str(candidate), "-d", output/"driver",
                             output/"Launch.java", Path(__file__).with_name("MultiplayerCompatibility.java")], check=True, env=env)
(output/"driver/Launch.class").rename(output/"launcher/Launch.class")
with ZipFile(game/"mods/session-test.jar", "x") as driver:
    for path in sorted((output/"driver").rglob("*")):
        if path.is_file():
            driver.write(path, path.relative_to(output/"driver"))
cmd = ["java", "-XX:ActiveProcessorCount=2", "-Xmx1536m", "--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true",
       "-Duser.home="+env["HOME"], "-Djava.io.tmpdir="+env["TMPDIR"], "-Dfabric.development=false",
       "-Dfabric.defaultModDistributionNamespace=official", "-Dfabric.defaultMixinRemapType=static",
       "-cp", str(output/"launcher")+os.pathsep+cp, "Launch", "--gameDir", str(game)]
log = output/"sessions.log"
with log.open("w") as out:
    child = subprocess.run(cmd, cwd=game, env=env, stdin=subprocess.DEVNULL, stdout=out,
                           stderr=subprocess.STDOUT, timeout=args.timeout)
lines = log.read_text().splitlines()
if child.returncode or not any("PASS including world resets" in line for line in lines):
    raise SystemExit("Session test failed. See "+str(log)+"\n"+"\n".join(lines[-30:]))
errors = [line for line in lines if "/ERROR]" in line or "/FATAL]" in line]
expected = "Voxy stopped before opening the terrain cache."
if (len(errors) != 7 or not all(expected in line for line in errors)
        or sum("Missing worldIdsByServerName mapping" in line for line in lines) != 2
        or sum("Missing or invalid worldIdReportKey" in line for line in lines) != 5
        or any("unsafe-report" in line for line in lines)
        or sum("Instance shutdown" in line for line in lines) != 33
        or len(list((game/".voxy/saves").rglob("storage/CURRENT"))) != 17):
    raise SystemExit("Unexpected errors or cache count in "+str(log))
for line in lines:
    if "PASS " in line:
        print(line)
