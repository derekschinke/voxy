"""Check normal and custom Iris terrain on a disposable 26.4 offscreen client.

Use the packaged-run.sh test kit, a Java 25 JDK in JAVA_HOME and OSMESA_LIB.
The kit supplies Iris, Sodium, Fabric API, game libraries, assets and the ridge save.
All three small shader packs below are generated in a new destination directory.
"""
import argparse
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile


PACKS = ('plain', 'opaque', 'depth')

# A cyan corner verifies the pack's final pass even without any Voxy patch.
FINAL_VERTEX = """#version 330 compatibility
out vec2 p;
void main() {
    gl_Position = ftransform();
    p = gl_MultiTexCoord0.xy;
}
"""
FINAL_FRAGMENT = """#version 330 compatibility
in vec2 p;
uniform sampler2D colortex0;
layout(location = 0) out vec4 result;
void main() {
    result = vec4(texture(colortex0,p).rgb,1);
    if (p.x < 0.03 && p.y > 0.95) result = vec4(0,1,1,1);
}
"""
BASIC_VERTEX = """#version 330 compatibility
out vec4 tint;
void main() {
    gl_Position = ftransform();
    tint = gl_Color;
}
"""
BASIC_FRAGMENT = """#version 330 compatibility
in vec4 tint;
/* RENDERTARGETS: 0 */
layout(location = 0) out vec4 result;
void main() {
    result = tint;
}
"""
TERRAIN = """layout(location = 0) out vec4 surface;
void voxy_emitFragment(VoxyFragmentParameters sampleData) {
    surface = vxRenderDistance > 0 ? vec4(1.0, 0.0, 1.0, 1.0) : vec4(1,0,0,1);
    //DEPTH
}
"""


def emit(folder, name):
    files = {'gbuffers_basic.vsh': BASIC_VERTEX, 'gbuffers_basic.fsh': BASIC_FRAGMENT,
             'final.vsh': FINAL_VERTEX, 'final.fsh': FINAL_FRAGMENT}
    if name != 'plain':
        config = dict(version=1, uniforms=['vxRenderDistance'], opaqueDrawBuffers=[0],
                      translucentDrawBuffers=[0], skipShaderDepthHackFix=name == 'depth')
        files['voxy.json'] = json.dumps(config, indent=2) + '\n'
        depth = 'gl_FragDepth = gl_FragCoord.z;' if name == 'depth' else ''
        files['voxy_opaque.glsl'] = TERRAIN.replace('//DEPTH', depth)
    with zipfile.ZipFile(folder / f'check-{name}.zip', 'x') as archive:
        for path, src in files.items():
            archive.writestr(zipfile.ZipInfo('shaders/' + path, (2026, 12, 21, 0, 0, 0)), src)


def check(ok, reason):
    if not ok:
        raise SystemExit(reason)


def replace(text, marker, replacement):
    check(text.count(marker) == 1, 'Unexpected runner or driver at ' + marker)
    return text.replace(marker, replacement)


def prepare(runtime, output):
    output.mkdir()
    for name in PACKS:
        emit(output, name)
    shutil.copytree(runtime / 'driver/java/vktest', output / 'vktest')
    source = output / 'vktest/ShaderCheck.java'
    marker = 'case "bsl", "photon"'
    source.write_text(replace(source.read_text(), marker,
                              'case "plain", "opaque", "depth" -> "check-" + pack + ".zip";\n            ' + marker))
    script = (runtime / 'packaged-run.sh').read_text()
    script = replace(script, 'cd "$(dirname "$0")"', 'cd "$TEST_RT"')
    script = replace(script, 'out=$here/$id', 'out=$TEST_ROOT/$id')
    script = replace(script, 'driver/java/vktest/*.java driver/java/vktest/mixin/*.java',
                     '"$TEST_ROOT"/vktest/*.java "$TEST_ROOT"/vktest/mixin/*.java')
    # Require the caller's JDK instead of selecting the kit author's installation.
    script, changes = re.subn(r'^export JAVA_HOME=.*$', 'export JAVA_HOME', script, flags=re.M)
    check(changes == 1, 'Unexpected runner JDK setup')
    start = script.index('    cp "$base"/shaderpacks/')
    stop = script.index('    sed -e "s|^shaderPack=', start)
    script = script[:start] + '''    pack=check-plain.zip
    shaders=true
    cp "$TEST_ROOT"/check-*.zip "$game/shaderpacks/"
''' + script[stop:]
    (output / 'run.sh').write_text(script)
    start = (runtime / 'settled.steps').read_text().split('frames:24')[0]
    check(start.endswith('settle:12,250+'), 'Unexpected camera setup')
    (output / 'route.steps').write_text(start + """frames:16+expect:plain+shot:near+
rd:2+frames:20+expect:plain+shot:plain+
shader:opaque+frames:22+expect:opaque+shot:opaque+
shader:depth+frames:22+expect:depth+shot:depth+
shader:plain+frames:24+expect:plain+shot:restored+
shader:toggle+frames:16+expect:off+shot:off
""")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify(output, renderer, jar, java):
    game = output / renderer
    check(digest(jar) == digest(game / 'game/mods/voxy.jar'), 'Unexpected Voxy JAR')
    for name in PACKS:
        pack = f'check-{name}.zip'
        check(digest(output / pack) == digest(game / 'game/shaderpacks' / pack), 'Changed ' + pack)
    log = (game / 'client.log').read_text()
    expected = ['plain', 'plain', 'opaque', 'depth', 'plain', 'off']
    check(re.findall(r'\[ShaderCheck\] Verified (\w+) in ', log) == expected, 'Wrong pack sequence')
    check('OpenGL 4.1 with CPU terrain meshing' in log if renderer == 'gl41'
          else "using pipeline 'IrisVoxyRenderPipeline' with renderer 'MDICSectionRenderer'" in log,
          'Unexpected renderer')
    if renderer == 'gl41':
        check(log.count('water=false, opaque targets=[0], translucent targets=[0]') >= 2,
              'Missing opaque-only GL programs')
    views = ['near', 'plain', 'opaque', 'depth', 'restored', 'off']
    files = []
    for name in views:
        distance, count = (8, 329) if name == 'near' else (2, 49)
        marker = (f'Saving screenshots/check-{name}.png: player at (16.5, 170.0, 6.5), yaw 0.0, pitch 20.0, '
                  f'render distance {distance} chunks, {count} chunks loaded')
        check(marker in log, 'Missing camera confirmation for ' + name)
        files.append(game / f'screenshots/check-{name}.png')
    data = subprocess.check_output([java, '-Djava.awt.headless=true', '-XX:ActiveProcessorCount=2',
                                    '-cp', output, 'CheckIrisFallback', *files], text=True)
    (game / 'pixels.csv').write_text(data)
    print(data, end='')
    for row in csv.DictReader(io.StringIO(data)):
        name = row['view']
        check((row['width'], row['height']) == ('854', '480'), 'Unexpected window dimensions')
        check(int(row['cyanCorner']) == (0 if name == 'off' else 624), 'Unexpected final pass for ' + name)
        if name in ('opaque', 'depth'):
            check(int(row['magenta']) > 100000 and int(row['red']) < 100, 'Missing terrain patch in ' + name)
        else:
            check(int(row['magenta']) < 100, 'Stale terrain patch after switching to ' + name)
            if name != 'near':
                check(min(float(row[x]) for x in ('leftTexture', 'rightTexture', 'hillTexture')) > 5,
                      'Missing distant terrain in ' + name)
    print('PASS', renderer, 'unpatched terrain, opaque-only, depth output, restoration and shaders off')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('runtime', type=Path)
    parser.add_argument('jar', type=Path)
    parser.add_argument('destination', type=Path, help='new directory')
    parser.add_argument('--renderer', choices=['both', 'desktop', 'gl41'], default='both')
    args = parser.parse_args()
    runtime = args.runtime.resolve(strict=True)
    jar = args.jar.resolve(strict=True)
    output = args.destination.resolve()
    check(os.getenv('JAVA_HOME') and os.getenv('OSMESA_LIB'), 'Set JAVA_HOME and OSMESA_LIB')
    java = Path(os.environ['JAVA_HOME']) / 'bin'
    prepare(runtime, output)
    subprocess.run([java / 'javac', '-J-XX:ActiveProcessorCount=2', '-proc:none', '-d', output,
                    Path(__file__).with_name('CheckIrisFallback.java'), runtime / 'RidgeCheck.java'], check=True)
    print('Testing', digest(jar), flush=True)
    for renderer in (['desktop', 'gl41'] if args.renderer == 'both' else [args.renderer]):
        env = dict(os.environ, TEST_RT=str(runtime), TEST_ROOT=str(output), VOXY_CAPTURE_GL='0',
                   SDL_VIDEO_DRIVER='dummy', MESA_SHADER_CACHE_DISABLE='true', LP_NUM_THREADS='2',
                   JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1',
                   JDK_JAVA_OPTIONS='-Dvoxy.geometryBufferSizeOverrideMB=128 -Dvoxy.gl41='
                                    + str(renderer == 'gl41').lower())
        with (output / f'{renderer}.log').open('x') as handle:
            subprocess.run(['bash', output / 'run.sh', renderer, 'opengl', 'plain', jar, output / 'route.steps'],
                           stdout=handle, stderr=subprocess.STDOUT, check=True, env=env)
        verify(output, renderer, jar, java / 'java')


if __name__ == '__main__':
    main()
