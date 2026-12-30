"""Run one client at a time, once with empty caches and once with the same populated cache."""
from pathlib import Path
import argparse, json, shutil, subprocess, sys, time
import psutil

here=Path(__file__).resolve().parent
runs=here.parents[2]/'runs'
p=argparse.ArgumentParser()
p.add_argument('world',type=Path)
p.add_argument('jar',type=Path)
p.add_argument('prefix')
p.add_argument('--warm',action='store_true')
p.add_argument('--wait',type=int,default=0,help='Seconds of continuous quiet before each launch')
a=p.parse_args()

def busy():
    for proc in psutil.process_iter(['name','cmdline']):
        if proc.info['name'] not in ('java.exe','javaw.exe'): continue
        if 'net.fabricmc.loader.impl.launch.knot.KnotClient' in (proc.info['cmdline'] or []): return True
    return False

def quiet():
    last=time.monotonic()
    while time.monotonic()-last < a.wait:
        if busy(): last=time.monotonic()
        time.sleep(1)
    if busy(): raise RuntimeError('Another Fabric client is running')

template=a.world
if a.warm:
    template=runs/(a.prefix+'-template')
    shutil.copytree(a.world,template)
    if not (template/'voxy').is_dir(): raise RuntimeError('Specify a populated 26.3 save for --warm')
elif (template/'voxy').exists():
    raise RuntimeError('Expected an empty cache')
for label,options in [('ref',['--reference']),('gl',[]),('vk',['--backend','vulkan']),('ref2',['--reference'])]:
    quiet()
    name=a.prefix+'-'+label
    print(name,flush=True)
    cmd=[sys.executable,here/'run.py',name,'--geometry','1024','--nmt','--world',template,*options]
    if not label.startswith('ref'): cmd.extend(['--jar',a.jar])
    subprocess.run(cmd,check=True)
subprocess.run([sys.executable,here/'compare.py',runs/(a.prefix+'.json'),
                *(runs/(a.prefix+'-'+k) for k in ['ref','gl','vk','ref2'])],check=True)
