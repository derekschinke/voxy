"""Recheck the e759e72 Windows audit from the sibling test directories. Use --write to update it."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import sys
from matrix import ao_build

repo = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--write", action="store_true")
args = parser.parse_args()
candidate = Path("../paired/build/libs/voxy-0.2.21-beta-e759e72.jar")
if hashlib.sha256((repo / candidate).read_bytes()).hexdigest() != ao_build:
    parser.error("Expected the archived e759e72 build")

cmd = [sys.executable, "-B", "tools/windows/matrix.py", "--jar", candidate,
       "--reference", "../reference/build/libs/voxy-0.2.21-beta-1db539c.jar",
       "--regressions", "../audit-e759e72", "--render", "../render-3ad2709",
       "--storage", "../storage-check/run5", "--sessions", "../storage-check/multi4",
       "--redis", "../storage-check/audit-redis"]
for name in ("final-gl", "final-vk"):
    path = Path("../storage-check") / name / "commands"
    if (repo / path / "results.json").is_file():
        cmd.extend(["--commands", path])
for run in sorted((repo.parent / "runs").iterdir()):
    if not run.is_dir() or not run.name.startswith(("final-", "bench-", "warm-", "nvm-paired-")):
        continue
    if run.name.endswith(("-template", "-ref", "-ref2", "-ref2-retry")):
        continue
    log = run / "console.log"
    data = log.read_bytes() if log.exists() else b""
    if (not (run / "exit.json").is_file() or b"Instance shutdown" not in data or
            not (b"TOUR finished" in data or b"ROUTE finished" in data)):
        print(f"Excluded {run.name}, missing completion, shutdown or exit record", flush=True)
        continue
    cmd.extend(["--route", Path("../runs") / run.name])
if "--route" not in cmd:
    parser.error("No completed routes")
if args.write:
    cmd.append("--write")
sys.exit(subprocess.call(cmd, cwd=repo))
