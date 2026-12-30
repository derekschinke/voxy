"""Measure the cross-version graphics baseline using the same profiles without Voxy."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import time
import psutil
from performance import summarize
from compare import sha

here=Path(__file__).resolve().parent
runs=here.parents[2]/'runs'
dest=Path(sys.argv[1])
base=json.loads((runs/'bench.json').read_text())
data={}
for key,opts in [('ref',['--reference']),('gl',[]),('vk',['--backend','vulkan'])]:
    name='sodium-'+key
    path=runs/name
    quiet=time.monotonic()
    while time.monotonic()-quiet<8:
        for proc in psutil.process_iter(['name','cmdline']):
            if proc.info['name'] in ('java.exe','javaw.exe') and 'net.fabricmc.loader.impl.launch.knot.KnotClient' in (proc.info['cmdline'] or []):
                quiet=time.monotonic()
        time.sleep(1)
    subprocess.run([sys.executable,here/'run.py',name,'--vanilla','--world',runs/'seed2/saves/Parity',
                    '--nmt','--geometry','1024',*opts],check=True)
    trial=base['bench-'+key]
    files=json.loads((path/'inputs.json').read_text())['files']
    world=json.dumps(sorted((k,v) for k,v in files.items() if k.startswith('saves'))).encode()
    assert hashlib.sha256(world).hexdigest()==trial['world']
    assert sha(path/'driver/parity/Route.class')==trial['driver']
    assert {f.name:sha(f) for f in (path/'mods').glob('*.jar') if f.name!='route.jar'}=={
        k:v for k,v in trial['mods'].items() if not k.startswith('voxy-') and k!='route.jar'}
    data[name]=dict(metrics=summarize(path,sodium_only=True),world=trial['world'],driver=trial['driver'],
                    files={f:sha(path/f) for f in ['console.log','samples.csv','inputs.json']})
    dest.write_text(json.dumps(data,indent=2)+'\n')
