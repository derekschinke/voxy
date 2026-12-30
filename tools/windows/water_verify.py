"""Run the integrated preset regression. Parallel sessions are for functional checks only."""
import argparse
import concurrent.futures
import os
from pathlib import Path
import subprocess
import sys
from compare import sha

here=Path(__file__).resolve().parent
root=here.parents[2]
runs=root/'runs'
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('jar',type=Path)
p.add_argument('--jobs',type=int,default=1)
p.add_argument('--prefix',default='water')
p.add_argument('--packs',type=Path,default=runs/'final-vk-switch/shaderpacks')
a=p.parse_args()
digest=sha(a.jar)
layers=dict(VK_LAYER_PATH=str(root/'vk-sdk/Bin'),VK_INSTANCE_LAYERS='VK_LAYER_KHRONOS_validation',
            VK_LAYER_ENABLES='VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT',VK_LOADER_DEBUG='layer')

def run(job):
    label,backend,policy=job
    name=a.prefix+'-'+label
    env=os.environ.copy()
    world=runs/'seed2/saves/Parity'
    opts=[]
    if label=='ocean':
        world=runs/'ocean-template'
        opts.extend(['--tour',here/'ocean.steps'])
    if label.endswith('switch'):
        opts.extend(['--iris','off','--tour',here/'switch.steps'])
        for line in (here/'switch.steps').read_text().splitlines():
            if ' pack ' in line:
                pack=line.split(' pack ')[1]
                if pack!='off' and a.packs/pack not in opts:
                    opts.extend(['--pack',a.packs/pack])
    if label=='validation':
        env.update(layers)
    if policy:
        opts.append('--policy')
    with (runs/(name+'.log')).open('x') as log:
        subprocess.run([sys.executable,'-B',here/'run.py',name,'--backend',backend,'--world',world,
                        '--jar',a.jar,*opts],check=True,env=env,stdout=log,stderr=subprocess.STDOUT)
    assert sha(runs/name/'mods'/a.jar.name)==digest
    print('PASS',name,flush=True)

jobs=[('ocean','vulkan',True),('vkpolicy','vulkan',True),('glpolicy','opengl',True),
      ('vk','vulkan',False),('validation','vulkan',True),('gl','opengl',False),
      ('vk-switch','vulkan',False),('gl-switch','opengl',False),('cpu','gl41',True)]
with concurrent.futures.ThreadPoolExecutor(max_workers=a.jobs) as pool:
    list(pool.map(run,jobs))
