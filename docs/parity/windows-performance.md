# Native RTX 5090 timings

See [the hardware and builds](windows-native.md) and [trial data](windows-performance.json).
These are uncapped 854 × 480 measurements of the game loop. They include screenshots,
initial settling and distance changes. They do not predict gameplay at 4K.

One client ran at a time. Each group started and ended with upstream 26.3 OpenGL
(ref), with desktop OpenGL (gl) and Vulkan (vk) on 26.4 in between. All used
Sodium, Iris absent, default lighting, a 1,024 MiB Voxy geometry limit, NMT and
the same 8 → 2 → 8 camera route. The bench group started without LOD data.
The warm group used identical copies of the first reference's saved world and
populated RocksDB cache. Both 26.4 backends opened the same storage directory.

Within each group the script checked input world and driver hashes, resolution,
camera, loaded counts, GPU and exit. The inverse mean duration of the slowest
1% of frames gives the 1% low. Login times are whole seconds from Fabric startup
and from integrated server startup respectively. Resource columns show mean /
peak over process lifetime. CPU sums logical cores. VRAM and GPU cover the
device. RSS covers the game process. System RAM covers the host. NMT shows
HotSpot committed memory at exit including the Java heap, with no peak measurement.

| Trial | FPS | 1% low | ms p50 / p95 / p99 / max | >50 ms | Login / server s |
| --- | ---: | ---: | ---: | ---: | ---: |
| bench-ref | 1270.16 | 221.19 | 0.714 / 1.034 / 1.535 / 179.698 | 3 | 12 / 1 |
| bench-gl | 1185.37 | 188.71 | 0.766 / 1.101 / 1.704 / 197.029 | 5 | 12 / 1 |
| bench-vk | 2226.86 | 296.39 | 0.373 / 0.904 / 1.473 / 283.037 | 3 | 11 / 1 |
| bench-ref2 | 1261.06 | 227.54 | 0.722 / 1.042 / 1.606 / 167.597 | 2 | 11 / 1 |
| warm-ref | 1182.14 | 209.19 | 0.763 / 1.14 / 1.61 / 171.665 | 4 | 12 / 1 |
| warm-gl | 1072.77 | 187.01 | 0.846 / 1.24 / 1.81 / 199.115 | 2 | 11 / 1 |
| warm-vk | 2168.87 | 290.62 | 0.384 / 0.866 / 1.422 / 274.167 | 3 | 11 / 1 |
| warm-ref2-retry | 1249.16 | 220.06 | 0.725 / 1.058 / 1.617 / 204.74 | 3 | 11 / 1 |

| Trial | CPU % | GPU % | VRAM GiB | RSS GiB | System GiB | NMT GiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| bench-ref | 299.91 / 2035.50 | 43.91 / 73.00 | 7.31 / 7.62 | 2.19 / 2.89 | 33.41 / 34.22 | 2.12 |
| bench-gl | 314.02 / 2055.10 | 42.26 / 69.00 | 7.37 / 7.67 | 2.25 / 2.99 | 33.47 / 34.27 | 2.31 |
| bench-vk | 320.16 / 2198.40 | 45.42 / 71.00 | 8.25 / 8.98 | 2.54 / 3.40 | 33.84 / 34.92 | 3.25 |
| bench-ref2 | 304.03 / 1870.40 | 43.77 / 73.00 | 7.52 / 7.89 | 2.18 / 2.83 | 33.71 / 34.39 | 2.13 |
| warm-ref | 305.47 / 2192.50 | 40.14 / 70.00 | 7.41 / 7.72 | 2.10 / 2.76 | 33.53 / 34.10 | 2.06 |
| warm-gl | 301.02 / 2109.00 | 37.91 / 72.00 | 7.43 / 7.75 | 2.23 / 2.95 | 33.62 / 34.33 | 2.27 |
| warm-vk | 327.64 / 1862.50 | 43.64 / 75.00 | 8.25 / 8.98 | 2.49 / 3.45 | 33.93 / 34.91 | 2.86 |
| warm-ref2-retry | 294.68 / 2085.00 | 41.95 / 69.00 | 7.44 / 7.75 | 2.21 / 2.94 | 33.42 / 34.16 | 2.35 |

## Interpreting the timings

With a fresh cache, 26.4 GL averaged 6.3% below the two reference runs' mean.
With a populated cache it was 11.8% below. Vulkan had the highest average and
1% low in both groups. It also used more memory and produced the longest stalls.
In every fresh run, the worst interval followed the first capture and the switch
to two chunks. Vulkan took 283 ms there and 203 ms during restoration.
Those intervals include multiple operations. The frame logs cannot separate
GPU synchronization from output, logging, world loading or renderer recreation.
There was one candidate trial per configuration. Backend, game version, render
output and default policy differ. These measurements cannot prove a speedup.

The original second populated 26.3 reference exited with 0xc0000005 after
login at 13.69 seconds. No capture was produced. The same settings on another
copy completed. Only the completed retry appears above. The failed console
SHA-256 is b719c3e789bacdba226696f0dd38ba224ac1792e9b18b3b932219fb733999ea5.
The cause is unknown. This event occurred in the upstream control.

Reproduce with the [Windows runner](../../tools/windows/README.md). Use
performance_tables.py with the resulting JSON to print both tables.

## Sodium control without Voxy

The [additional serial controls](windows-sodium.json) used identical starting
save hashes, camera bytecode, Sodium and Fabric API within each version.
Only the route and those two mods were present. Run
`python -B tools/windows/controls.py ../runs/controls.json` after the bench group.

| Version and backend | FPS | 1% low | Worst ms |
| --- | ---: | ---: | ---: |
| 26.3 OpenGL | 1,789.72 | 346.56 | 156.15 |
| 26.4 OpenGL | 1,694.93 | 359.08 | 98.11 |
| 26.4 Vulkan | 2,743.78 | 391.19 | 97.63 |

The OpenGL gap was already 5.3% without Voxy. Relative to each matching
Sodium baseline, adding Voxy reduced cold mean FPS by 29.3% on 26.3,
30.1% on 26.4 GL and 18.8% on 26.4 Vulkan. The 26.4 GL 1% low fell
from 359 to 189. The 26.4 Vulkan maximum rose from 98 to 283 ms.
Profile renderer recreation and capture boundaries before attributing the
tails to steady rendering. The controls ran later and have no repeats.
These timings describe the e759e72 package only.
