"""Measure overlap between residuals and the two Vulkan diagnostic modes."""
from pathlib import Path
import json
import sys
import numpy as np
from check_upstream_ao import inspect, image, mods
from compare import sha

dest, ref, candidate, tint, levels = map(Path, sys.argv[1:])
identity = inspect(ref, False)
result = dict(profiles={}, views={})
for path in (ref, candidate, tint, levels):
    if path != ref:
        assert inspect(path, True) == identity
        assert {k:v for k,v in mods(path).items() if k!='route.jar'} == {
            k:v for k,v in mods(candidate).items() if k!='route.jar'}
    result['profiles'][path.name] = {f.name:sha(f) for f in
        [path/'console.log', path/'inputs.json', *(path/'screenshots').glob('check-*.png')]}
assert 'coloured by LOD level' in (levels/'console.log').read_text(errors='replace')
for phase in ('ridge','short','restored'):
    a,b,c,d = (image(path,phase) for path in (ref,candidate,tint,levels))
    def changed(u,v):
        return np.abs(u-v).max(axis=2)>32
    residual = changed(a,b)
    hit = residual & changed(b,c)
    different = changed(c,d)
    y,x = np.nonzero(hit)
    result['views'][phase] = dict(residual=int(residual.sum()), tint_hits=len(y),
        tint_hits_changed_by_level=int((hit & different).sum()),
        level_changes_in_frame=int(different.sum()),
        most_frequent_hit_rows=sorted([(int(i),int((y==i).sum())) for i in np.unique(y)],
                                      key=lambda item:-item[1])[:8])
    print(phase, result['views'][phase])
dest.write_text(json.dumps(result,indent=2)+'\n')
