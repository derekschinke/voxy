"""Exercise the candidate against two disposable loopback Redis servers. No existing instance is used."""
import argparse
import os
from pathlib import Path
import secrets
import socket
import subprocess as sp
import tempfile
import time


def run(binary, work, cp, auth):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    env = os.environ.copy()
    env.pop("TEST_REDIS_PASSWORD", None)
    config = work / "redis.conf"
    config.write_text(f'bind 127.0.0.1\nport {port}\nprotected-mode yes\ndaemonize no\nsave ""\nappendonly no\n')
    if auth:
        env["TEST_REDIS_PASSWORD"] = secrets.token_hex(20)
        with config.open("a") as fp:
            fp.write("requirepass " + env["TEST_REDIS_PASSWORD"] + "\n")
    log = work / "redis.log"
    with log.open("wb") as fp:
        child = sp.Popen([binary, config], stdout=fp, stderr=sp.STDOUT, cwd=work)
    try:
        limit = time.monotonic() + 15
        while "Ready to accept connections" not in log.read_text():
            if child.poll() is not None or time.monotonic() > limit:
                raise RuntimeError("Disposable server did not start")
            time.sleep(0.05)
        if child.poll() is not None:
            raise RuntimeError("Server exited")
        sp.run(["java", "--enable-native-access=ALL-UNNAMED", "-Dvoxy.standaloneTest=true",
                "-cp", str(work) + os.pathsep + cp, "RedisCompatibility", str(port)],
               timeout=60, cwd=work, env=env, check=True)
    finally:
        child.terminate()
        try:
            child.wait(timeout=10)
        except sp.TimeoutExpired:
            child.kill()
            child.wait()
        print("Stopped disposable Redis process", child.pid, "exit", child.returncode, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("server", type=Path, help="Local redis-server executable")
    args = parser.parse_args()
    binary = args.server.resolve(strict=True)
    cp = os.environ["VOXY_CP_264"]
    src = Path(__file__).resolve().with_name("RedisCompatibility.java")
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        sp.run([binary, "--version"], cwd=work, check=True)
        sp.run(["javac", "--release", "25", "-proc:none", "-cp", cp, "-d", work, src], cwd=work, check=True)
        for auth in (False, True):
            run(binary, work, cp, auth)
