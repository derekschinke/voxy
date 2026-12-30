"""Verify the integrated JAR and rebuild only its evidence, preserving the earlier RTX checkpoint."""
from pathlib import Path
import argparse
import json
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
for key in ('opengl-off','vulkan-off','nvm-on','nvm-control'):
    paths[key]=Path('../runs/water-'+key)
for key in ('timed-gl','timed-vk'):
    paths[key]=Path('../runs')/key
cmd=['--jar',jar,'--reference','../reference/build/libs/voxy-0.2.21-beta-1db539c.jar',
     '--regressions','../audit-4c55389','--render','../render-4c55389',
     '--storage','../storage-check/integrated-paired','--sessions','../storage-check/integrated-sessions',
     '--menu','../storage-check/integrated-menu']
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
    ('switch','tours',[paths['gl-switch'],paths['vk-switch']])]:
    target=repo/'docs/parity'/('windows-integrated-'+name+'.json')
    generated=repo.parent/'runs'/('integrated-'+name+'.json')
    execute(script,generated,*profiles)
    if a.write:
        target.write_bytes(generated.read_bytes())
    assert json.loads(target.read_bytes())==json.loads(generated.read_bytes())
