"""Run a packaged mod under Fabric in a new disposable directory."""
from pathlib import Path
import argparse, hashlib, json, os, shutil, subprocess, zipfile, time, re
import psutil

here = Path(__file__).resolve().parent
root = here.parents[2]
java = Path(os.environ['JAVA_HOME'])/'bin'
p = argparse.ArgumentParser()
p.add_argument('name')
p.add_argument('--reference',action='store_true')
p.add_argument('--vanilla',action='store_true')
p.add_argument('--policy',action='store_true')
p.add_argument('--jar',type=Path)
p.add_argument('--geometry',type=int)
p.add_argument('--nmt',action='store_true',help='record HotSpot native allocations on exit')
p.add_argument('--tour',type=Path)
p.add_argument('--backend',choices=['opengl','vulkan','gl41'],default='opengl')
p.add_argument('--world',type=Path)
p.add_argument('--iris',default='absent',help='absent, off, or pack zip')
p.add_argument('--pack',type=Path,action='append',default=[],help='additional zip for in-game switching')
p.add_argument('--mod',type=Path,action='append',default=[])
p.add_argument('--water-levels',action='store_true',help='diagnostic fluid tint by LOD level')
p.add_argument('--verify-runtime',action='store_true',help='exercise common Voxy mesh and object guards')
a = p.parse_args()
repo,version,index = ('reference','26.3','26.3-34') if a.reference else ('voxy','26.4','26.4-36')
out = root/'runs'/a.name
out.mkdir(parents=True)
mods = out/'mods'
mods.mkdir()
cp = []
for entry in (root/(repo+'-cp.txt')).read_text().split(os.pathsep):
    f = Path(entry)
    if not f.is_file(): continue
    if f.name.startswith('minecraft-merged-'):
        cp.append(str(Path.home()/'.gradle/caches/fabric-loom'/version/'minecraft-client.jar'))
    elif f.name.startswith(('fabric-api-0.','sodium-')) or (f.name.startswith('iris-') and a.iris!='absent'):
        shutil.copy(f, mods)
    elif (f.name.startswith(('fabric-loader-', 'minecraft-merged-', 'sponge-mixin-', 'asm-', 'mixinextras-'))
          or not f.name.startswith(('fabric-', 'iris-', 'lithium-', 'modmenu-', 'lwjgl-lmdb-', 'lwjgl-zstd-',
              'rocksdbjni-', 'jedis-', 'commons-pool2-', 'lz4-java-1.8','sqlite-jdbc-', 'xz-', 'dev-launch-', 'json-'))):
        if 'natives-' not in f.name or 'natives-windows.' in f.name: cp.append(str(f))
if not a.vanilla:
    jar = a.jar
    if not jar:
        jar, = (root/repo/'build/libs').glob('voxy-*.jar')
    with zipfile.ZipFile(jar) as package:
        metadata = json.loads(package.read('fabric.mod.json'))
        for dependency in metadata['jars']:
            package.getinfo(dependency['file'])
        if a.backend=='gl41':
            renderer = package.read('me/cortex/voxy/client/core/Gl41TerrainRenderer.class')
            if b'glBlendFuncSeparatei' in renderer and b'glBlendFuncSeparateiARB' not in renderer:
                raise RuntimeError('Unsafe core-only indexed blend on the NVIDIA 3.3 context. See a2ae4130.')
    shutil.copy(jar,mods)
for f in a.mod: shutil.copy(f,mods)
if a.iris!='absent':
    if not list(mods.glob('iris-*.jar')):
        candidates = [Path(item) for item in (root/(repo+'-compile.txt')).read_text().split(os.pathsep)
                      if Path(item).name.startswith('iris-')]
        iris, = candidates
        shutil.copy(iris,mods)
    (out/'config').mkdir()
    (out/'shaderpacks').mkdir()
    for extra in a.pack: shutil.copy(extra,out/'shaderpacks')
    pack = Path(a.iris)
    if a.iris!='off':
        shutil.copy(pack,out/'shaderpacks')
    (out/'config/iris.properties').write_text('enableShaders='+str(a.iris!='off').lower()+'\nshaderPack='+pack.name+'\n')
if a.world: shutil.copytree(a.world,out/'saves/Parity')
classes = out/'driver'
classes.mkdir()
classpath = os.pathsep.join(cp).replace('\\','/')
(out/'cp.args').write_text('-cp "'+classpath+'"')
driver = 'Tour' if a.tour else 'Route'
if a.tour:
    if not a.world: p.error('A tour requires a template world')
    shutil.copy(a.tour,out/'tour.steps')
subprocess.run([java/'javac','-proc:none','@cp.args','-d',classes,here/(driver+'.java')],cwd=out,check=True)
with zipfile.ZipFile(mods/'route.jar','w') as z:
    entry = 'parity/'+driver+'.class'
    z.write(classes/entry,entry)
    z.writestr('fabric.mod.json',json.dumps(dict(schemaVersion=1,id='parityroute',version='1.0.0',mixins=['route.json'])))
    z.writestr('route.json',json.dumps(dict(required=True,package='parity',client=[driver],injectors=dict(defaultRequire=1))))
api = 'vulkan' if a.backend=='vulkan' else 'opengl'
(out/'options.txt').write_text(f'version:{5023 if a.reference else 5136}\ngraphicsPreset:"custom"\npreferredGraphicsBackend:"{api}"\nrenderDistance:8\nsimulationDistance:5\nenableVsync:false\nmaxFps:260\nskipMultiplayerWarning:true\nonboardAccessibility:false\npauseOnLostFocus:false\n')
assets = Path.home()/'.gradle/caches/fabric-loom/assets'
cmd = [str(java/'java'),'-Xmx6G','--enable-native-access=ALL-UNNAMED','-Dvoxy.gl41='+str(a.backend=='gl41').lower(),
    '-Dvoxy.upstreamRendering='+str(a.policy).lower(),'@cp.args','net.fabricmc.loader.impl.launch.knot.KnotClient',
    '--version',version,'--accessToken','offline','--username','RouteTest','--gameDir',str(out),'--assetsDir',str(assets),
    '--assetIndex',index,'--width','854','--height','480']
if a.geometry: cmd.insert(1, '-Dvoxy.geometryBufferSizeOverrideMB='+str(a.geometry))
if a.verify_runtime:
    flags=['verifyBuiltSectionOffsets','verifyMeshing','verifyNodeManager','verifyWorldSectionExecution',
           'trackBuffers','ensureTrackedObjectsAreFreed','trackObjectAllocationStacks']
    if a.backend=='vulkan':
        flags.append('debugDrawCounts')
    else:
        flags.extend(['checkSSBOMaxSize','glDebug'])
    cmd[1:1]=['-Dvoxy.'+key+'=true' for key in flags]
if a.water_levels:
    if a.backend!='vulkan': p.error('Water level diagnostic requires Vulkan')
    cmd[1:1]=['-Dvoxy.debugWaterTint=true','-Dvoxy.debugWaterTintByLevel=true']
if a.nmt: cmd[1:1]=['-XX:NativeMemoryTracking=summary','-XX:+UnlockDiagnosticVMOptions','-XX:+PrintNMTStatistics']
(out/'inputs.json').write_text(json.dumps({'args':cmd,'files':{str(f.relative_to(out)):hashlib.sha256(f.read_bytes()).hexdigest()
    for f in out.rglob('*') if f.is_file()}},indent=2))
with open(out/'console.log','w') as log, open(out/'samples.csv','w') as samples:
    print('seconds,process_cpu_percent,rss_bytes,system_used_bytes,gpu_percent,device_used_mib',file=samples)
    start = time.monotonic()
    with subprocess.Popen(cmd,cwd=out,stdout=log,stderr=subprocess.STDOUT) as proc:
        try:
            child = psutil.Process(proc.pid)
            child.cpu_percent()
            while proc.poll() is None:
                elapsed = time.monotonic()-start
                if elapsed > (600 if a.tour else 240): raise TimeoutError(out)
                gpu = subprocess.check_output(['nvidia-smi','-i','0','--query-gpu=utilization.gpu,memory.used',
                    '--format=csv,noheader,nounits'],text=True,timeout=5).strip()
                if proc.poll() is not None: break
                try:
                    print(round(elapsed,3),child.cpu_percent(),child.memory_info().rss,psutil.virtual_memory().used,
                          gpu,sep=',',file=samples,flush=True)
                except psutil.NoSuchProcess: break
                time.sleep(1)
        finally:
            if proc.poll() is None: proc.kill()
    (out/'exit.json').write_text(json.dumps(dict(exitCode=proc.returncode,seconds=time.monotonic()-start)))
    if proc.returncode: raise RuntimeError(f'{out} exited with code {proc.returncode:#x}')
log = (out/'console.log').read_text(errors='replace')
if 'using graphics backend '+api not in log.lower() or 'Using graphics device: NVIDIA GeForce RTX 5090' not in log:
    raise RuntimeError(f'Unexpected device: {out}')
if a.tour:
    expected = [line.split()[0] for line in a.tour.read_text().splitlines() if not line.startswith('- ')]
    if 'TOUR finished' not in log or any(not (out/'screenshots'/('tour-'+k+'.png')).is_file() for k in expected):
        raise RuntimeError(f'Incomplete tour: {out}')
    raise SystemExit(0)
if ('ROUTE finished' not in log
        or (not a.vanilla and not any(marker in log for marker in
            ['Voxy render system created','Voxy pure-Vulkan render core created','OpenGL 4.1 with CPU terrain meshing']))
        or re.findall(r'ROUTE .*?distance=(\d+) chunks=(\d+)',log) != [('8','329'),('2','49'),('8','329')]
        or len(list((out/'screenshots').glob('check-*.png')))!=3):
    raise RuntimeError(f'Incomplete or mismatched route: {out}')
