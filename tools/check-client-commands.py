"""Exercise live client commands in the local packaged-run.sh harness on macOS."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

cli = argparse.ArgumentParser(description=__doc__)
cli.add_argument('runtime', type=Path)
cli.add_argument('jar', type=Path)
cli.add_argument('database', type=Path, help='Single-row v3 Distant Horizons test database')
cli.add_argument('run_id', help='New directory name in the runtime folder')
cli.add_argument('--pack', default='bare', choices=['bare', 'off', 'unbound', 'bsl', 'reimagined'])
args = cli.parse_args()
tools = Path(__file__).resolve().parent
runtime = args.runtime.resolve(strict=True)
jar = args.jar.resolve(strict=True)
database = args.database.resolve(strict=True)
if not args.run_id.isascii() or not args.run_id.replace('-', '').replace('_', '').isalnum():
    cli.error('Invalid run ID')
result = runtime / args.run_id
if result.exists():
    cli.error('Provide an unused run ID')


def replace(text, marker, replacement):
    if text.count(marker) != 1:
        raise SystemExit('Unexpected driver at ' + marker)
    return text.replace(marker, replacement)


with tempfile.TemporaryDirectory(dir=runtime) as tmp:
    tmp = Path(tmp)
    src = tmp / 'vktest'
    shutil.copytree(runtime / 'driver/java/vktest', src)
    shutil.copy2(tools / 'ClientProbe.java', src)
    driver = src / 'TestDriver.java'
    body = replace(driver.read_text(), '"expect", "backend")', '"expect", "backend", "live")')
    anchor = 'case "backend" ->'
    body = replace(body, anchor, 'case "live" -> ClientProbe.run(minecraft, step.argument());\n            ' + anchor)
    done = 'info("Test finished. Quitting the game.");'
    driver.write_text(replace(body, done, 'ClientProbe.verifyDisconnect(minecraft);\n        ' + done))

    # Copy the two-chunk fixture under spaced names and make a ZIP with an inner path.
    media = tmp / 'media'
    region = runtime.parents[1] / 'fog/run/gl2/saves/check/dimensions/minecraft/overworld/region/r.-2.-2.mca'
    for folder in ('.bobby/Fixture A', 'saves/Fixture B/region', 'region'):
        dest = media / folder
        dest.mkdir(parents=True)
        shutil.copy2(region, dest)
    with zipfile.ZipFile(media / 'sample.zip', 'w') as archive:
        archive.write(region, 'sample/region/' + region.name)
    shutil.copy2(database, media / 'sample.sqlite')

    # Fabric Loader reads nested JARs at launch. javac needs the command API on its own.
    mods = runtime.parents[2] / 'vulkanium/testdriver/run/iris-124/mods'
    api, = mods.glob('fabric-api-*.jar')
    with zipfile.ZipFile(api) as bundle:
        name, = (n for n in bundle.namelist() if n.startswith('META-INF/jars/fabric-command-api-v2-'))
        (tmp / 'commands.jar').write_bytes(bundle.read(name))

    runner = (runtime / 'packaged-run.sh').read_text()
    runner = replace(runner, 'cd "$(dirname "$0")"', 'cd "$PROBE_RUNTIME"')
    runner = replace(runner, 'driver/java/vktest/*.java driver/java/vktest/mixin/*.java',
                     '"$PROBE_SRC"/vktest/*.java "$PROBE_SRC"/vktest/mixin/*.java')
    runner = runner.replace('-cp "${libs#:}:$base/mods/*"', '-cp "${libs#:}:$base/mods/*:$jar:$PROBE_SRC/commands.jar"')
    anchor = 'cp -cR "$fixture" "$game/saves/check"'
    runner = replace(runner, anchor, anchor + '\ncp -R "$PROBE_SRC/media/." "$game/"')
    (tmp / 'test.sh').write_text(runner)
    subprocess.run(['bash', tmp / 'test.sh', args.run_id, 'opengl', args.pack, jar, tools / 'client-commands.steps'],
                   env=dict(os.environ, PROBE_RUNTIME=str(runtime), PROBE_SRC=str(tmp)), check=True)

log = (result / 'client.log').read_text()
for marker, count in [('ClientImportTask]: Voxy world import finished, 2 chunks ', 4),
                      ('ClientImportTask]: Voxy world import cancelled', 1),
                      ('DH import wrote 1 chunks, 0 sections failed', 1),
                      ('[Live] queue empty', 6), ('[Live] disconnected and instance released', 1),
                      ('Verifying top level node masks, start', 1), ('Instance shutdown', 2),
                      ('force closing worlds', 0)]:
    if log.count(marker) != count:
        raise SystemExit(f'Expected {count} occurrences of {marker}, got {log.count(marker)}')
if 'Verification aborted due to shutdown' not in log and 'Verification complete' not in log:
    raise SystemExit('Missing mask verification outcome')
print('PASS four Anvil imports, DH, overlap, cancellation, suggestions, verification, reload, resize and leave')
