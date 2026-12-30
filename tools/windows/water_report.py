"""Verify the integrated JAR and rebuild only its evidence, preserving the earlier RTX checkpoint."""
from pathlib import Path
import argparse
import csv
import datetime
import json
import re
import subprocess
import sys
from compare import sha

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--write',action='store_true')
a=parser.parse_args()
repo=Path(__file__).resolve().parents[2]
jar=Path('../artifacts/voxy-0.2.21-beta-4c55389.jar')
digest='936d5de8b98ae3130e7d512c3b7616341ff2c825d4e4dfe0888ecfca58f6b911'
assert sha(repo/jar)==digest
labels=['gl','glpolicy','vk','vkpolicy','cpu','validation','ocean','gl-switch','vk-switch']
paths={key:Path('../runs/water-'+key) for key in labels}
for key in ('opengl-off','vulkan-off','nvm-on','nvm-control','stream','opengl-tour','vulkan-tour',
            'opengl-flight','vulkan-flight','cpu-switch','nvidium','cpu-off'):
    paths[key]=Path('../runs/water-'+key)
for key in ('timed-gl','timed-vk'):
    paths[key]=Path('../runs')/key
for key in ('guard-opengl','guard-vulkan'):
    paths[key]=Path('../runs')/key
cmd=['--jar',jar,'--reference','../reference/build/libs/voxy-0.2.21-beta-1db539c.jar',
     '--regressions','../audit-4c55389','--render','../render-4c55389',
     '--storage','../storage-check/integrated-paired','--sessions','../storage-check/integrated-sessions',
     '--menu','../storage-check/integrated-menu','--redis','../storage-check/integrated-redis']
for key in ('gl','vk'):
    cmd.extend(['--commands','../storage-check/integrated-'+key+'/commands'])
for key,path in paths.items():
    assert sha(repo/path/'mods'/jar.name)==digest
    cmd.extend(['--route',path])
if a.write:
    cmd.append('--write')
def execute(script,*args):
    subprocess.run([sys.executable,'-B','tools/windows/'+script+'.py',*args],cwd=repo,check=True)
execute('matrix',*cmd)
for name,script,profiles in [
    ('views','compare',['../runs/ref2',*(paths[k] for k in labels[:6])]),
    ('ocean','tours',['../runs/ref-ocean',paths['ocean']]),
    ('switch','tours',[paths['gl-switch'],paths['vk-switch']]),
    ('cpu-switch','tours',[paths['gl-switch'],paths['cpu-switch']]),
    ('gl-tour','tours',['../runs/ref-tour',paths['opengl-tour']]),
    ('vk-tour','tours',['../runs/ref-tour',paths['vulkan-tour']]),
    ('flight','tours',[paths['opengl-flight'],paths['vulkan-flight']]),
    ('guarded','compare',['../runs/guard-retry',paths['guard-opengl'],paths['guard-vulkan']]),
    ('stream','tours',[paths['stream']]),
    ('performance','performance',['timed'])]:
    stem=name if name=='guarded' else 'integrated-'+name
    target=repo/'docs/parity'/('windows-'+stem+'.json')
    generated=repo.parent/'runs'/(stem+'.json')
    execute(script,generated,*profiles)
    if a.write:
        target.write_bytes(generated.read_bytes())
    assert json.loads(target.read_bytes())==json.loads(generated.read_bytes())

stream=repo/paths['stream']
log=(stream/'console.log').read_text(errors='replace')
samples=list(csv.DictReader((stream/'samples.csv').open()))
def clock(time):
    return datetime.datetime.strptime(time,'%H:%M:%S')
start=clock(re.search(r'^\[(\d\d:\d\d:\d\d)\].*Loading Minecraft',log,re.M)[1])
report={'samples_sha256':sha(stream/'samples.csv'),'log_sha256':sha(stream/'console.log'),
        'exit':json.loads((stream/'exit.json').read_bytes()),
        'peak_rss_bytes':max(int(x['rss_bytes']) for x in samples),
        'nmt_exit_bytes':int(re.search(r'Total: reserved=\d+, committed=(\d+)',log)[1]),'stages':{}}
for time,label,chunks in re.findall(r'^\[(\d\d:\d\d:\d\d)\].*?TOUR (\w+) .*?chunks=(\d+)',log,re.M):
    seconds=(clock(time)-start).seconds
    sample=min(samples,key=lambda x:abs(float(x['seconds'])-seconds))
    report['stages'][label]=dict(elapsed_s=seconds,chunks=int(chunks),rss_bytes=int(sample['rss_bytes']))
assert len(report['stages'])==15
target=repo/'docs/parity/windows-integrated-memory.json'
if a.write:
    target.write_text(json.dumps(report,indent=2)+'\n')
assert json.loads(target.read_bytes())==report
