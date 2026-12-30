"""Compare matched native routes, retaining the complete frame distribution."""
import csv, hashlib, json, re, sys, zipfile
from pathlib import Path
import numpy as np
from PIL import Image

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def inspect(directory):
    log = (directory/'console.log').read_text(errors='replace')
    assert 'ROUTE finished' in log and not (directory/'crash-reports').exists(), directory
    poses = re.findall(r'ROUTE (\w+) \(16.5, 170.0, 6.5\) 0.0 20.0 distance=(\d+) chunks=(\d+)', log)
    assert poses == [('ridge','8','329'),('short','2','49'),('restored','8','329')], (directory,poses)
    files = json.loads((directory/'inputs.json').read_text())['files']
    world = sorted((k,v) for k,v in files.items() if k.startswith('saves'))
    mods = {Path(k).name:v for k,v in files.items() if k.startswith('mods')}
    for k,v in mods.items():
        assert sha(directory/'mods'/k) == v
    jar, = (directory/'mods').glob('voxy-*.jar')
    commit = json.loads(zipfile.ZipFile(jar).read('fabric.mod.json'))['custom']['commit']
    device = re.search('Using graphics device: (.*)',log)[1]
    assert 'RTX 5090' in device
    frames = dict(re.findall(r'FRAMES (\w+) ([0-9,]+)',log))
    assert len(frames)==3
    samples = list(csv.DictReader((directory/'samples.csv').open()))
    driver = hashlib.sha256(zipfile.ZipFile(directory/'mods/route.jar').read('parity/Route.class')).hexdigest()
    return dict(driver=driver,commit=commit, mods=mods, device=device, backend=re.search('Using graphics backend (.*)',log)[1],
        world=hashlib.sha256(json.dumps(world).encode()).hexdigest(), log=sha(directory/'console.log'),
        inputs=sha(directory/'inputs.json'),samples=sha(directory/'samples.csv'),
        peak={k:max(float(s[k]) for s in samples) for k in samples[0]},views={}), frames

def main(output, *runs):
    data = {}
    baseline = {}
    for path in map(Path,runs):
        info, frames = inspect(path)
        if data:
            ref = next(iter(data.values()))
            assert ref['world']==info['world'] and ref['driver']==info['driver'],path
        data[path.name] = info
        for label,raw in frames.items():
            ms = np.array(raw.rstrip(',').split(','),dtype=np.float64)/1e6
            file = path/'screenshots'/('check-'+label+'.png')
            rgb = np.array(Image.open(file).convert('RGB'),dtype=np.int16)
            assert rgb.shape==(480,854,3)
            diff = np.abs(rgb-baseline.setdefault(label,rgb))
            peak = diff.max(axis=2)
            row = dict(sha256=sha(file),pixels_gt32=int((peak>32).sum()),pixels_gt1=int((peak>1).sum()),
                       mean_abs_rgb=round(float(diff.mean()),5),frames=len(ms),fps=round(1000/ms.mean(),2),
                       low1=round(1000/np.sort(ms)[-int(np.ceil(len(ms)*.01)):].mean(),2),
                       ms_p50_p95_p99_max=np.percentile(ms,[50,95,99,100]).round(4).tolist(),
                       over50ms=int((ms>50).sum()))
            info['views'][label]=row
            print(path.name,label,row['pixels_gt32'],row['pixels_gt1'],row['fps'],row['low1'])
    Path(output).write_text(json.dumps(data,indent=2)+'\n')

if __name__=='__main__':
    main(*sys.argv[1:])

