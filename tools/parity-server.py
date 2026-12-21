"""Compare Fabric server startup through initSettings, without accepting terms or loading a world."""
from pathlib import Path
from zipfile import ZipFile
from hashlib import sha256
import argparse
import os
import shutil
import subprocess
import tempfile

def require(ok, text):
    if not ok:
        raise RuntimeError(text)

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("evidence", type=Path)
    p.add_argument("candidate", type=Path)
    p.add_argument("output", type=Path)
    a = p.parse_args()
    a.output.mkdir(parents=True, exist_ok=False)
    cache = Path(os.getenv("GRADLE_USER_HOME", Path.home()/".gradle"))/"caches"
    upstream, = a.evidence.glob("preflight-*/reference-26.3/build/libs/*-1db539c.jar")
    for version,jar,inventory,api in (
        ("26.3",upstream,"native-review/reference/classpath.txt","0.169.0+26.3"),
        ("26.4",a.candidate,"runtime/libraries.txt","0.169.3+26.4")):
        with tempfile.TemporaryDirectory() as sandbox:
            game = Path(sandbox)
            mods = game/"mods"
            mods.mkdir()
            (game/"server.properties").touch()
            (game/"eula.txt").write_text("eula=false\n")
            shutil.copyfile(jar,mods/"voxy.jar")
            fabric, = (cache/"modules-2/files-2.1/net.fabricmc.fabric-api/fabric-api"/api).glob("*/*.jar")
            shutil.copyfile(fabric,mods/"fabric-api.jar")
            cp = [cache/s for s in (a.evidence/inventory).read_text().splitlines()
                  if any(token in s for token in ("/fabric-loader/","/sponge-mixin/","/org.ow2.asm/","/mixinextras-fabric/"))]
            # Only use the dedicated server's own bundled libraries. Do not put any client mods on its classpath.
            with ZipFile(cache/"fabric-loom"/version/"minecraft-server.jar") as server:
                for group in ("libraries","versions"):
                    for line in server.read("META-INF/"+group+".list").decode().splitlines():
                        digest, _, member = line.split("\t")
                        data = server.read("META-INF/"+group+"/"+member)
                        require(sha256(data).hexdigest() == digest, member)
                        path = game/Path(member).name
                        require(not path.exists(), "duplicate library "+member)
                        path.write_bytes(data)
                        cp.append(path)
            cmd = ["java","--enable-native-access=ALL-UNNAMED","-Xmx2G","-Djava.awt.headless=true",
                   "-Duser.home="+sandbox,"-Djava.io.tmpdir="+sandbox,"-Dfabric.development=false",
                   "-Dfabric.defaultModDistributionNamespace=official","-cp",os.pathsep.join(map(str,cp)),
                   "net.fabricmc.loader.impl.launch.knot.KnotServer","--initSettings","--nogui"]
            log = a.output/(version+".log")
            with log.open("w") as out:
                proc = subprocess.run(cmd, cwd=game, stdout=out, stderr=subprocess.STDOUT,
                                      stdin=subprocess.DEVNULL, timeout=100)
            text = log.read_text()
            require(not (game/"world").exists(), "Unexpected world")
            require(proc.returncode==0 and "Env=SERVER" in text and "voxy " in text
                    and "sodiumprovider" in text and "Loading Minecraft "+version in text
                    and (game/"server.properties").is_file() and "eula=false" in (game/"eula.txt").read_text()
                    and "/ERROR" not in text, str(log))
            print("PASS",version,sha256(jar.read_bytes()).hexdigest(),"server initialization and provider, no world")
if __name__ == "__main__":
    main()
