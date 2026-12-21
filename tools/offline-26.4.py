"""Offline replay for the audited Minecraft 26.4 dependency set. Run from the repository root."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess as sp
import sys
import tempfile
import zipfile


def git(*args):
    return sp.check_output(['git', *args], text=True).strip()


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def contents(directory):
    return {f.relative_to(directory).as_posix(): f.read_bytes()
            for f in sorted(directory.rglob('*')) if f.is_file()}


def run(*args, cwd):
    sp.run(args, cwd=cwd, check=True, stdin=sp.DEVNULL)


def compile_set(src, dest, cp):
    dest.mkdir()
    run('javac', '-J-Xmx2g', '--release', '25', '-encoding', 'UTF-8', '-proc:none', '-g',
        '-cp', cp, '-d', dest, *sorted(src.rglob('*.java')), cwd=src)


def compile_and_test(root, cp):
    classes, tests = root / 'classes', root / 'tests'
    compile_set(root / 'src/main/java', classes, cp)
    cp = os.pathsep.join([str(classes), str(root / 'src/main/resources'), cp])
    compile_set(root / 'src/dhTest/java', tests, cp)
    entries = re.findall(r"^regressionTest\('[^']+', '([^']+)'\)", (root / 'build.gradle').read_text(), re.M)
    require(len(entries) >= 7 and len(entries) == len(set(entries)), 'Unexpected regression task list')
    for entry in entries:
        run('java', '--enable-native-access=ALL-UNNAMED', '-Dvoxy.standaloneTest=true', '-cp',
            str(tests) + os.pathsep + cp, 'me.cortex.voxy.' + entry, cwd=root)
        print('PASS', entry, flush=True)
    print('Passed', len(entries), 'standalone regression programs', flush=True)
    for script in ['check-sodium-coverage.sh', 'check-iris-vulkan.sh']:
        run('bash', 'tools/' + script, cwd=root)
    run(sys.executable, 'tools/check-lod-compute.py', cwd=root)
    return contents(classes)


def package(root, classes, rev, reference, output):
    # Reuse only Loom's nested libraries and their generated manifest entries. The
    # audit checks the old JAR against a clean javac build, separately from this tool.
    require(digest(reference.read_bytes()) == '003bbdae452cd931d26b5a72348f7ec10e4739a6155bdac4f97f3a0cb0763153',
            'The locked dependency archive differs from the reviewed build')
    assets = contents(root / 'src/main/resources')
    with zipfile.ZipFile(reference) as src:
        baseline = json.loads(src.read('fabric.mod.json'))
        deps = {item['file']: src.read(item['file']) for item in baseline['jars']}
    require(len(deps) == 15, 'Expected 15 pinned libraries')
    for name, data in deps.items():
        with zipfile.ZipFile(io.BytesIO(data)) as lib:
            require(lib.testzip() is None, 'Invalid library ' + name)
    template = json.loads(assets.pop('fabric.mod.json'))
    props = dict(re.findall(r'^(\w+)\s*=\s*(\S+)', (root / 'gradle.properties').read_text(), re.M))
    require(props['minecraft_version'] == '26.4' and props['sodium_version_modrinth'] == 'mc26.4-0.9.4-fabric',
            'Use a new Loom build when the audited dependency set changes')
    template['version'] = props['mod_version']
    template['custom'] = {'commit': rev, 'buildtime': int(git('log', '-1', '--format=%ct', rev))}
    for key in ['minecraft', 'sodium']:
        template['depends'][key] = baseline['depends'][key]
    template['jars'] = baseline['jars']
    meta = {'fabric.mod.json': json.dumps(template, separators=(',', ':')).encode(),
            'LICENSE_voxy.md': (root / 'LICENSE.md').read_bytes(),
            'META-INF/MANIFEST.MF': (b'Manifest-Version: 1.0\r\nFabric-Mapping-Namespace: official\r\n'
                                     b'Fabric-Minecraft-Version: 26.4\r\n\r\n')}
    payload = {**classes, **assets, **meta, **deps}
    for group in template['entrypoints'].values():
        for cls in group:
            require(cls.replace('.', '/') + '.class' in classes, 'Missing entry point ' + cls)
    for key in template['mixins']:
        mixin = json.loads(assets[key if isinstance(key, str) else key['config']])
        for cls in mixin.get('client', []) + mixin.get('mixins', []):
            require((mixin['package'] + '.' + cls).replace('.', '/') + '.class' in classes, 'Missing mixin ' + cls)
    require(template['accessWidener'] in assets and all(b[:8] == b'\xca\xfe\xba\xbe\x00\x00\x00E'
            for b in classes.values()), 'Check access widener and Java 25 classes')
    # The config scanner walks package directories, including in a packed mod.
    dirs = {p.as_posix() + '/' for name in payload for p in Path(name).parents if p != Path('.')}
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, 'w') as archive:
        for name in sorted(dirs):
            archive.writestr(zipfile.ZipInfo(name), b'')
        for name, data in sorted(payload.items()):
            archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(output) as archive:
        require(archive.testzip() is None and {n:archive.read(n) for n in archive.namelist() if not n.endswith('/')} == payload,
                'Archive content verification failed')
    print('Verified', len(classes), 'classes,', len(assets), 'resources,', len(deps), 'nested libraries for', rev)
    print(digest(output.read_bytes()), output.name)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('kit', type=Path, help='Extracted Voxy-evidence directory')
    p.add_argument('output', type=Path, help='New destination JAR')
    p.add_argument('--revision', default='HEAD')
    p.add_argument('--reference', type=Path, default=Path('../dist/iris-parity/voxy.jar'))
    args = p.parse_args()
    rev = git('rev-parse', '--verify', args.revision + '^{commit}')
    require(not args.output.exists(), 'Choose a new output filename')
    cp = sp.check_output([sys.executable, args.kit / 'classpath.py'], text=True).strip()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        with sp.Popen(['git', 'archive', rev], stdout=sp.PIPE) as src:
            sp.run(['tar', '-xf', '-', '-C', root], stdin=src.stdout, check=True)
            require(src.wait() == 0, 'Cannot read tracked source')
        package(root, compile_and_test(root, cp), rev, args.reference, args.output)


if __name__ == '__main__':
    main()
