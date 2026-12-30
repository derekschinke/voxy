"""Create a disposable shader-only experiment. Never install or distribute this JAR."""
import argparse
from pathlib import Path
import zipfile
from compare import sha

p=argparse.ArgumentParser(description=__doc__)
p.add_argument('candidate',type=Path)
p.add_argument('out',type=Path)
p.add_argument('mode',choices=['baked','growth'])
a=p.parse_args()
if sha(a.candidate)!='3ad2709d46cb89a30fe59bd82d2af7d29a04945e3a4c434d1da7a0cb8f2ae974':
    p.error('Expected e759e72 Windows binary')
target='assets/voxy/shaders/lod/quad_util.glsl'
if a.mode=='baked':
    before=b'defined(VOXY_UPSTREAM_FLUID_FACES) && defined(TRANSLUCENT) && !defined(VOXY_VULKAN)'
    after=b'defined(TRANSLUCENT) && defined(VOXY_VULKAN)'
else:
    before=b'(isFluid && modelIsTranslucent(model)) ? FLUID_EDGE_EPSILON'
    after=b'(isFluid && lodLevel != 0u && modelIsTranslucent(model)) ? FLUID_EDGE_EPSILON'
with zipfile.ZipFile(a.candidate) as src:
    shader=src.read(target)
    assert shader.count(before)==1
    with zipfile.ZipFile(a.out,'x') as dst:
        for entry in src.infolist():
            data=src.read(entry)
            dst.writestr(entry,shader.replace(before,after) if entry.filename==target else data)
print(a.mode,sha(a.out))
