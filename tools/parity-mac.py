"""Run the archived Mac clients in separate disposable profiles. All measurements stay local."""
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
BACKENDS = ('opengl', 'vulkan')
MODES = ('bare', 'off', 'unbound')
SCENES = {'check-ridge.png', 'check-short.png', 'check-restored.png'}
PASSED = 'native launch, draw and capture checks passed'

# Canonical JSON digests of the six original Mac inputs.sha256 files after excluding
# the mod and expanded route. These two entries are checked independently below.
INPUTS = {
    'opengl-bare': 'a7aae92ff2f141219bb5ef020b2f980545b9f453a398e0edfa95e586e1a87bd9',
    'opengl-off': '95746e03381ab1eacecf61a8403bc3b2ef982603e22a2de52a8c089f908b22ab',
    'opengl-unbound': 'd6e7e1cbe78f0672a35a44fafc809e55a4c1acfd8f55054c60650bf4c4cf983c',
    'vulkan-bare': '66517412d47f87d9c633136889530d73ad341089ba089e9fe7d4e8ea39c0d0cd',
    'vulkan-off': '78a807376e554d4fb011d6ddef10fdee4dada970ccdf9383944139b208c572b6',
    'vulkan-unbound': 'f60fee35f0c79cfed25f1b50a54d800ef066adfb1b6e2f2387f41b27b915d45f',
}
RUNTIME = '27a7b71e123ad3588eb80dc363a4cc60bf1a1efb53b8a44762aee9dc15116d67'


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def signature(entries):
    return digest(json.dumps(entries, sort_keys=True, separators=(',', ':')).encode())


def pinned(files, name):
    path = root / name
    require(path.is_file() and files.get(name) == digest(path.read_bytes()), 'Missing or changed test input ' + name)
    return path


def check_runtime(runtime):
    sources = [runtime / 'libraries.txt', runtime / 'log4j.xml', *(runtime / 'driver').rglob('*')]
    entries = {str(p.relative_to(runtime)): digest(p.read_bytes()) for p in sources if p.is_file()}
    for name in (runtime / 'libraries.txt').read_text().splitlines():
        entries['cache/' + name] = digest((Path.home() / '.gradle/caches' / name).read_bytes())
    require(signature(entries) == RUNTIME, 'Changed launcher, logging configuration, driver or dependency')
    print('Verified', len(entries), 'driver and runtime files.', flush=True)


def route(template):
    steps = template.strip().replace('frames:24+expect:PACK+shot:ridge',
                                     'frames:620+expect:PACK+shot:ridge')
    steps = steps.replace('frames:24+shot:restored', 'frames:24+expect:PACK+shot:restored')
    require(steps.count('expect:PACK') == 3 and 'frames:620' in steps, 'Unexpected native route')
    return steps + '\n'


def available(probe):
    # SDL can return success after one or both hidden window creations failed.
    lines = probe.stdout.splitlines()
    if (probe.returncode != 0 or 'SDL driver cocoa' not in lines
            or not re.search(r'^CoreGraphics GetOnlineDisplayList status=0 displays=[1-9]\d*$', probe.stdout, re.M)
            or not re.search(r'^Metal devices [1-9]\d*$', probe.stdout, re.M)):
        return ()
    return tuple(name for name, label in (('opengl', 'GL'), ('vulkan', 'Vulkan'))
                 if label + ' hidden window ok' in lines)


def check_inputs(run, backend, mode, template, sha):
    entries = {}
    for line in (run / 'inputs.sha256').read_text().splitlines():
        value, name = line.split('  ', 1)
        require(name not in entries, 'Duplicate input ' + name)
        entries[name] = value
    expected = template.replace('PACK', mode).replace('expect:bare+', '')
    require((run / 'test.steps').read_bytes() == expected.encode()
            and entries.pop('test.steps') == digest(expected.encode()), 'Wrong expanded route')
    require(entries.pop('game/mods/voxy.jar') == sha and digest((run / 'game/mods/voxy.jar').read_bytes()) == sha,
            'Wrong tested JAR')
    key = backend + '-' + ('unbound' if mode == 'packs' else mode)
    require(signature(entries) == INPUTS[key], 'Unexpected world, driver, pack or profile inputs for ' + key)
    for name, expected_hash in entries.items():
        if name.startswith(('game/mods/', 'game/shaderpacks/')):
            require(digest((run / name).read_bytes()) == expected_hash, 'Changed during game ' + name)


def check_route(run, backend, mode, template, sha):
    check_inputs(run, backend, mode, template, sha)
    log = (run / 'client.log').read_text(errors='replace')
    require(re.search(r'Using graphics device: Apple [AM]\d+', log), 'Expected an Apple GPU')
    steps = [s.strip() for s in (run / 'test.steps').read_text().split('+') if s.strip()]
    observed = re.findall(r'\[VkTestDriver\] Step (\d+) of (\d+): ([^\n]+)', log)
    require(observed == [(str(i), str(len(steps)), s) for i, s in enumerate(steps, 1)], 'Incomplete driver steps')
    shots = {'check-' + s[5:] + '.png' for s in steps if s.startswith('shot:')}
    require({p.name for p in (run / 'screenshots').glob('*.png')} == shots, 'Incorrect screenshot set')
    if mode == 'packs':
        # The pack-specific verifier checks all seven transitions, labels, targets and lighting.
        return
    require(shots == SCENES, 'Unexpected ridge route')
    views = re.findall(r'Saving screenshots/check-(\w+).png:[^\n]+render distance (\d+) chunks, (\d+) chunks loaded', log)
    require(views == [('ridge', '8', '329'), ('short', '2', '49'), ('restored', '8', '329')],
            'Cameras did not settle on matching chunk counts')
    states = re.findall(r'\[ShaderCheck\] Verified (\w+) in .*?minecraft:overworld\] at (\d+) chunks, active=(\w+)', log)
    expected = [] if mode == 'bare' else [(mode, rd, str(mode == 'unbound').lower()) for rd in ('8', '2', '8')]
    require(states == expected, 'Incorrect shader state or dimension at capture')
    if backend == 'opengl' and mode == 'unbound':
        require(re.search(r'OpenGL 4\.1 uses Iris pack lighting[^\n]+water=true', log), 'No Iris water lighting')


def check_matrix(state, backend_set, template, sha):
    for backend in backend_set:
        for mode in MODES:
            key = backend + '-' + mode
            row = state['games'].get(key, {})
            require(row.get('status') == PASSED, 'Missing or failed trial ' + key)
            check_route(Path(row['directory']), backend, mode, template, sha)
    if len(backend_set) == 2:
        for mode in MODES:
            require(state['comparisons'].get(mode) == {scene: 'below_threshold' for scene in SCENES},
                    'Incomplete or out-of-tolerance cross-backend comparison for ' + mode)
    if 'opengl' in backend_set:
        require(state.get('linker', {}).get('status') == 'all linked', 'Incomplete accelerated shader links')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', action='store_true', help='Launch available native clients and check the outputs')
    args = parser.parse_args()
    files = json.loads((docs / 'current-evidence.json').read_text())
    package = json.loads((docs / 'current-package.json').read_text())
    key = package['revision'][:8]
    checker = pinned(files, f'follow-up/candidate-{key}/mac-ordered.py')
    display = pinned(files, 'follow-up/closure/combined/display/display')
    pinned(files, 'follow-up/closure/combined/display/libSDL3.dylib')
    steps = route(pinned(files, 'runtime/settled.steps').read_text())
    packs = pinned(files, 'runtime/packs.steps').read_text()
    for name in ('packaged-run.sh', 'check-runtime.py', 'measured.py', 'RidgeCheck.java', 'CompareScenes.java'):
        pinned(files, 'runtime/' + name)
    # Prevent inherited launch options from changing the pinned renderer settings.
    for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'VOXY_TEST_MODS', 'VOXY_GL41',
                'OSMESA_LIB', 'SDL_VIDEO_DRIVER', 'SDL_VULKAN_LIBRARY', 'VK_DRIVER_FILES', 'VK_ICD_FILENAMES'):
        os.environ.pop(key, None)
    subprocess.run([sys.executable, str(checker)], check=True)
    runner = runpy.run_path(str(checker))
    sha = package['sha256']
    require(runner['REVISION'] == package['revision'] and runner['SHA'] == sha, 'Mac runner targets a different package')
    check_runtime(root / 'runtime')
    probe = subprocess.run([str(display)], cwd=display.parent, env=dict(os.environ, SDL_VIDEO_DRIVER='cocoa'),
                           capture_output=True, text=True, timeout=30)
    print(probe.stdout, end='', flush=True)
    backends = available(probe)
    missing = sorted(set(BACKENDS) - set(backends))
    if not backends:
        print('Native Mac runs require a display, a Metal device and a working Cocoa window. No game launched.')
        return 1
    if missing:
        print('Unavailable backend:', ', '.join(missing), flush=True)
    if not args.run:
        print('Available backends:', ', '.join(backends), 'No game launched.')
        return int(bool(missing))

    folder = Path(tempfile.mkdtemp(prefix=time.strftime('mac-%Y%m%d-%H%M%S-'), dir=root))
    route_file = folder / 'native.steps'
    route_file.write_text(steps)
    state = {'revision': package['revision'], 'candidate': sha, 'preflight': probe.stdout,
             'missingBackends': missing, 'games': {}, 'comparisons': {}, 'status': 'in progress'}

    def save():
        (folder / 'results.json').write_text(json.dumps(state, indent=2) + '\n')

    print('Results', folder, flush=True)
    save()
    # Work on the loader's private function namespace. Never edit the archived checker.
    trials = runner['trials']
    trials.__globals__['BACKENDS'] = backends
    modes = argparse.Namespace(retest=False, unbound=False, packs=False)
    try:
        rc = trials(modes, folder, state, save, route_file, 0)
        check_matrix(state, backends, steps, sha)
        require(rc == 0, 'Check the failed trial before running pack transitions.')
        if 'opengl' in backends:
            # Keep all seven games and their six accelerated links in one results file.
            pack_route = folder / 'packs.steps'
            pack_route.write_text(packs)
            modes.packs = True
            require(trials(modes, folder, state, save, pack_route, 0) == 0, 'Pack transitions failed')
            row = state['games'].get('opengl-packs', {})
            require(row.get('status') == PASSED and len(row.get('transitions', [])) == 7, 'Incomplete pack transitions')
            check_route(Path(row['directory']), 'opengl', 'packs', packs, sha)
        state['status'] = 'partial' if missing else 'native checks passed'
        return int(bool(missing))
    except (OSError, KeyError, ValueError, subprocess.SubprocessError) as exc:
        state.update(status='requires review', reason=str(exc))
        print('Review required:', exc)
        return 1
    finally:
        save()


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, KeyError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
