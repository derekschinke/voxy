"""Emit the timing and utilization tables for the serial performance report."""
import json
import sys
from pathlib import Path

rows = json.loads(Path(sys.argv[1]).read_text())
print('| Trial | FPS | 1% low | ms p50 / p95 / p99 / max | >50 ms | Login / server s |')
print('| --- | ---: | ---: | ---: | ---: | ---: |')
for name, row in rows.items():
    m = row['metrics']
    times = ' / '.join(str(t) for t in m['frame_ms_p50_p95_p99_max'])
    print(f"| {name} | {m['fps']} | {m['low1']} | {times} | {m['over50ms']} | "
          f"{m['loader_to_player_s']} / {m['server_to_player_s']} |")
print()
print('| Trial | CPU % | GPU % | VRAM GiB | RSS GiB | System GiB | NMT GiB |')
print('| --- | ---: | ---: | ---: | ---: | ---: | ---: |')
for name, row in rows.items():
    m = row['metrics']
    fields = [name]
    for key, scale in [('process_cpu_percent',1),('gpu_percent',1),('device_used_mib',1024),
                       ('rss_bytes',2**30),('system_used_bytes',2**30)]:
        fields.append(' / '.join(f'{m[key][v]/scale:.2f}' for v in ['mean','peak']))
    fields.append(f"{m['nmt_committed_exit']/2**30:.2f}")
    print('| '+' | '.join(fields)+' |')
