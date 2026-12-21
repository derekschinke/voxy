"""Check the archived Mac prerequisites or run both backends in disposable game directories."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import time

source = Path(__file__).resolve().parents[1]
root = source.parents[1]
docs = source / 'docs/parity'


def pinned(files, name):
    path = root / name
    if not path.is_file() or files.get(name) != hashlib.sha256(path.read_bytes()).hexdigest():
        raise SystemExit('Missing or changed test input ' + name)
    return path


def route(template):
    steps = template.strip().replace('frames:24+expect:PACK+shot:ridge',
                                     'frames:620+expect:PACK+shot:ridge')
    steps = steps.replace('frames:24+shot:restored', 'frames:24+expect:PACK+shot:restored')
    if steps.count('expect:PACK') != 3 or 'frames:620' not in steps:
        raise SystemExit('Unexpected native route')
    return steps + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', action='store_true', help='Run six Mac clients, then the pack switch route')
    args = parser.parse_args()
    files = json.loads((docs / 'current-evidence.json').read_text())
    package = json.loads((docs / 'current-package.json').read_text())
    key = package['revision'][:8]
    checker = pinned(files, f'follow-up/candidate-{key}/mac-ordered.py')
    display = pinned(files, 'follow-up/closure/combined/display/display')
    pinned(files, 'follow-up/closure/combined/display/libSDL3.dylib')
    steps = route(pinned(files, 'runtime/settled.steps').read_text())
    for name in ('packaged-run.sh', 'check-runtime.py', 'measured.py', 'RidgeCheck.java', 'CompareScenes.java'):
        pinned(files, 'runtime/' + name)
    # The archived runner checks the JAR and embedded source, cached libraries, pack route and six program pairs.
    subprocess.run([sys.executable, str(checker)], check=True)
    runner = runpy.run_path(str(checker))
    if runner['REVISION'] != package['revision'] or runner['SHA'] != package['sha256']:
        raise SystemExit('Mac runner targets a different package')
    probe = subprocess.run([str(display)], cwd=display.parent, env=dict(os.environ, SDL_VIDEO_DRIVER='cocoa'),
                           capture_output=True, text=True, timeout=30)
    print(probe.stdout, end='', flush=True)
    if not re.search(r'status=0 displays=[1-9]', probe.stdout) or not re.search(r'Metal devices [1-9]', probe.stdout):
        print('Native Mac runs require both a display and a Metal device. No game launched.')
        return 1
    if not args.run:
        print('Display and GPU available. No game launched.')
        return 0

    folder = Path(tempfile.mkdtemp(prefix=time.strftime('mac-%Y%m%d-%H%M%S-'), dir=root))
    route_file = folder / 'native.steps'
    route_file.write_text(steps)
    state = {'revision': package['revision'], 'candidate': package['sha256'], 'preflight': probe.stdout,
             'games': {}, 'comparisons': {}}

    def save():
        (folder / 'results.json').write_text(json.dumps(state, indent=2) + '\n')

    print('Results', folder, flush=True)
    save()
    modes = argparse.Namespace(retest=False, unbound=False, packs=False)
    result = runner['trials'](modes, folder, state, save, route_file, 0)
    if result:
        print('Check the failed trial before running pack transitions.')
        return result
    # This route verifies the six accelerated links again before switching packs in a new profile.
    return subprocess.run([sys.executable, str(checker), '--packs']).returncode


if __name__ == '__main__':
    sys.exit(main())
