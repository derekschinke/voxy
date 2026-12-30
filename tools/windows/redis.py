"""Run RedisCompatibility on Windows with disposable Redis processes in Ubuntu WSL."""
import argparse
import hashlib
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("server_root", type=Path, help="extracted Ubuntu Redis package root, containing usr/bin/redis-server")
parser.add_argument("jar", type=Path)
parser.add_argument("output", type=Path)
a = parser.parse_args()
work = a.output.resolve()
work.mkdir(parents=True)
tools = Path(__file__).resolve().parents[1]
java = Path(os.environ["JAVA_HOME"]) / "bin"
cp = (tools.parents[1] / "voxy-cp.txt").read_text().strip().split(os.pathsep)
libs = [Path(p) for p in cp if p.endswith(".jar") and Path(p).is_file()]
(work / "cp.args").write_text('-cp "' + os.pathsep.join(p.as_posix() for p in [work, a.jar.resolve(), *libs]) + '"')
(work / "jar.sha256").write_text(hashlib.sha256(a.jar.read_bytes()).hexdigest() + "\n")
subprocess.run([java / "javac", "--release", "25", "-proc:none", "@cp.args", "-d", work,
                tools / "RedisCompatibility.java"], cwd=work, check=True)
# Keep the parent pipe open during the test. On EOF stop precisely the process we started.
wrapper = """
import os, sys, subprocess
env = dict(os.environ, LD_LIBRARY_PATH="usr/lib/x86_64-linux-gnu")
process = subprocess.Popen(["usr/bin/redis-server", "-"], stdin=subprocess.PIPE, env=env)
try:
    process.stdin.write(sys.stdin.buffer.readline().replace(b"|", b"\\n"))
    process.stdin.close()
    sys.stdin.buffer.read()
finally:
    process.terminate()
    process.wait(timeout=15)
"""
for auth in (False, True):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    config = f'bind 127.0.0.1|port {port}|protected-mode yes|daemonize no|save ""|appendonly no|'
    env = os.environ.copy()
    env.pop("TEST_REDIS_PASSWORD", None)
    if auth:
        env["TEST_REDIS_PASSWORD"] = secrets.token_hex(24)
        config += "requirepass " + env["TEST_REDIS_PASSWORD"] + "|"
    log = work / f"redis-{auth}.log"
    with log.open("wb") as fp, subprocess.Popen(
            ["wsl.exe", "-d", "Ubuntu", "--exec", "python3", "-c", wrapper], cwd=a.server_root,
            stdin=subprocess.PIPE, stdout=fp, stderr=subprocess.STDOUT) as server:
        try:
            server.stdin.write((config + "\n").encode())
            server.stdin.flush()
            deadline = time.monotonic() + 30
            while "Ready to accept connections" not in log.read_text(errors="replace"):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Redis startup failed, see " + str(log))
                time.sleep(0.1)
            with (work / f"test-{auth}.log").open("w") as out:
                subprocess.run([java / "java", "--enable-native-access=ALL-UNNAMED", "-Dvoxy.standaloneTest=true",
                                "@cp.args", "RedisCompatibility", str(port)], env=env, cwd=work, timeout=100,
                               stdout=out, stderr=subprocess.STDOUT, check=True)
        finally:
            server.stdin.close()
            server.wait(timeout=25)
    if server.returncode or "ready to exit" not in log.read_text(errors="replace"):
        raise RuntimeError("Redis shutdown failed, see " + str(log))
    print("PASS authentication", auth)
