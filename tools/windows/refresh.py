"""Recheck the a2ae4130 Windows audit from the sibling test directories. Use --write to update it."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import sys

repo = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--write", action="store_true")
args = parser.parse_args()
candidate = Path("../native/build/libs/voxy-0.2.21-beta-a2ae413.jar")
digest = "4075a6d25dff17e86188563f029218032febd061af247cd81a3573e2d762fbfb"
if hashlib.sha256((repo / candidate).read_bytes()).hexdigest() != digest:
    parser.error("Expected the archived a2ae4130 build")

cmd = [sys.executable, "-B", "tools/windows/matrix.py", "--jar", candidate,
       "--reference", "../reference/build/libs/voxy-0.2.21-beta-1db539c.jar",
       "--regressions", "../audit-4075a6d", "--render", "../render-4075a6d",
       "--storage", "../storage-check/run4", "--menu", "../storage-check/menu3",
       "--sessions", "../storage-check/multi3", "--redis", "../storage-check/rd2",
       "--commands", "../runs/storage-3/commands", "--commands", "../runs/storage-4/commands"]
for run in sorted((repo.parent / "runs").iterdir()):
    if not run.is_dir() or not run.name.startswith(("n-", "bench-", "warm-")):
        continue
    if run.name.endswith(("-template", "-ref", "-ref2")):
        continue
    log = run / "console.log"
    data = log.read_bytes() if log.exists() else b""
    if b"Instance shutdown" not in data or not (b"TOUR finished" in data or b"ROUTE finished" in data):
        print(f"Excluded {run.name}, missing completion or shutdown", flush=True)
        continue
    cmd.extend(["--route", Path("../runs") / run.name])
if "--route" not in cmd:
    parser.error("No completed routes")
if args.write:
    cmd.append("--write")
sys.exit(subprocess.call(cmd, cwd=repo))
