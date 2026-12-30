"""Hash raw native profiles and measure paired extended views without moving captures to Git."""
from pathlib import Path
from PIL import Image
from compare import sha
import json, re, sys
import numpy as np

def read_profile(path):
    log=(path/'console.log').read_text(errors='replace')
    assert 'TOUR finished' in log and 'Instance shutdown' in log and not (path/'crash-reports').exists(),path
    assert 'Using graphics device: NVIDIA GeForce RTX 5090' in log
    files=json.loads((path/'inputs.json').read_text())['files']
    mods={k:v for k,v in files.items() if k.startswith(('mods','shaderpacks'))}
    assert all(sha(path/k)==v for k,v in mods.items())
    rows=re.findall(r'TOUR (\S+) (ResourceKey.*)',log)
    packs=re.findall(r'PACK (\S+) active=(\w+)',log)
    views={}
    for label,pose in rows:
        image=path/'screenshots'/('tour-'+label+'.png')
        with Image.open(image) as im:
            views[label]=dict(sha256=sha(image),dimensions=im.size,pose=pose)
    assert list(views)==[x.split()[0] for x in (path/'tour.steps').read_text().splitlines() if not x.startswith('- ')]
    return dict(log=sha(path/'console.log'),samples=sha(path/'samples.csv'),inputs=sha(path/'inputs.json'),
                steps=sha(path/'tour.steps'),mods=mods,packs=packs,views=views,
                device=re.search('Using graphics backend (.*)',log)[1])

def main(dest,*profiles):
    paths=list(map(Path,profiles))
    info={d.name:read_profile(d) for d in paths}
    # Image differences are descriptive. Weather, chunk generation and animated subjects can diverge.
    if len(paths)==2:
        left,right=paths
        assert info[left.name]['steps']==info[right.name]['steps']
        for label,view in info[right.name]['views'].items():
            other=info[left.name]['views'][label]
            view['same_pose_and_counts']=other['pose']==view['pose']
            if view['dimensions']!=other['dimensions']:continue
            a,b=(np.array(Image.open(d/'screenshots'/('tour-'+label+'.png')).convert('RGB'),dtype=np.int16)
                 for d in paths)
            diff=np.abs(a-b).max(2)
            view['gt32_vs_first']=int((diff>32).sum())
            view['gt1_vs_first']=int((diff>1).sum())
            print(label,view['dimensions'],view['same_pose_and_counts'],view['gt32_vs_first'])
    Path(dest).write_text(json.dumps(info,indent=2)+'\n')

if __name__=='__main__': main(*sys.argv[1:])
