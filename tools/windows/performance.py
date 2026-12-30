"""Summarize the serial native benchmark and preserve hashes of the raw inputs."""
import csv, datetime, json, re, sys
from pathlib import Path
from statistics import mean
import numpy as np
from compare import sha

def summarize(d, *, sodium_only=False):
    log=(d/'console.log').read_text(errors='replace')
    if 'Saving and pausing game...' in log or 'ROUTE finished' not in log:
        raise ValueError('Paused or incomplete profile '+d.name)
    samples=list(csv.DictReader((d/'samples.csv').open()))
    elapsed=json.loads((d/'exit.json').read_text())
    assert elapsed['exitCode']==0
    nmt=re.search(r'Total: reserved=(\d+), committed=(\d+)',log)
    assert nmt,d
    segments={label:np.fromstring(raw.rstrip(','),sep=',')/1e6
              for label,raw in re.findall(r'FRAMES (\w+) ([0-9,]+)',log)}
    assert list(segments)==['ridge','short','restored']
    all_times=np.concatenate(list(segments.values()))
    assert len(all_times)>0
    def timestamp(pattern):
        line=next(line for line in log.splitlines() if pattern in line)
        return datetime.datetime.strptime(line[1:9],'%H:%M:%S')
    origin=timestamp('Loading Minecraft')
    ready=timestamp('logged in with entity id')
    start=timestamp('Starting integrated minecraft server')
    config=json.loads((d/'inputs.json').read_text())
    artifacts=[v for k,v in config['files'].items() if Path(k).name.startswith('voxy-') and k.endswith('.jar')]
    if sodium_only:
        assert not artifacts and 'Voxy render system' not in log and 'Voxy pure-Vulkan' not in log
        artifact=None
    else:
        artifact,=artifacts
    geometry=re.search(r'created with (\d+) geometry capacity',log)
    row=dict(seconds=elapsed['seconds'],loader_to_player_s=(ready-origin).seconds,
        server_to_player_s=(ready-start).seconds,nmt_committed_exit=int(nmt[2]),sha256=artifact,
        geometry_bytes=0 if sodium_only else int(geometry[1]),frames=len(all_times),fps=round(1000/all_times.mean(),2),
        low1=round(1000/np.sort(all_times)[-int(np.ceil(len(all_times)*.01)):].mean(),2),
        frame_ms_p50_p95_p99_max=np.percentile(all_times,[50,95,99,100]).round(3).tolist(),
        over50ms=int((all_times>50).sum()),exit_hash=sha(d/'exit.json'))
    row['worst_intervals']={}
    for label,ms in segments.items():
        index=int(ms.argmax())
        row['worst_intervals'][label]=dict(frame_index=index,start_ms=round(float(ms[:index].sum()),3),
                                           duration_ms=round(float(ms[index]),3))
    for key in ['process_cpu_percent','gpu_percent','rss_bytes','system_used_bytes','device_used_mib']:
        vals=[float(sample[key]) for sample in samples]
        row[key]=dict(mean=round(mean(vals),2),peak=max(vals))
    return row

def main(out,*prefixes):
    runs=Path(__file__).resolve().parents[3]/'runs'
    results={}
    for prefix in prefixes:
        pairs=json.loads((runs/(prefix+'.json')).read_text())
        for name,data in pairs.items():
            metrics=summarize(runs/name)
            for key,filename in [('log','console.log'),('samples','samples.csv'),('inputs','inputs.json')]:
                assert data[key]==sha(runs/name/filename),name
            assert metrics['geometry_bytes']==1024**3 and metrics['sha256'] in data['mods'].values()
            results[name]=dict(metrics=metrics,route=data)
            print(name,metrics['fps'],metrics['low1'],metrics['frame_ms_p50_p95_p99_max'],
                  metrics['geometry_bytes'],metrics['over50ms'])
    Path(out).write_text(json.dumps(results,indent=2)+'\n')

if __name__=='__main__': main(*sys.argv[1:])
