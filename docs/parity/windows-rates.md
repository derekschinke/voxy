# Terrain work during the Windows 8 → 2 → 8 route

The [instrumented runner](../../tools/windows/rates.py) adds a separate Fabric test mod to an isolated profile. Each trial copies the same generated 26.3 world without a Voxy cache. It starts in spectator mode at (16.5, 170, 6.5), yaw 0°, pitch 20°, in clear daylight. [The route](../../tools/windows/Route.java) requires 329, 49 and 329 loaded chunks at its three stops. All settings are the ordinary Voxy defaults, including the renderer’s own geometry budget. Iris is absent.

## Results

Each row is a single cold-cache trial on the RTX 5090 using driver 621.47. The [recorded counts, one-second buckets, package hashes and log hashes](windows-rates.json) use the same source-world digest across all three trials. The reference is `1db539c0` and the candidate is `a2ae4130`. Voxy reported geometry capacities of 4,294,966,272, 2,147,483,640 and 2,147,483,648 bytes respectively. No capacity override was applied.

| Renderer | Session seconds | Section updates/s | Mip reductions/s | Mesh returns/s | Geometry copies/s | Staging kB/s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 26.3 OpenGL | 33.038 | 586.32 | 294.78 | 22.46 | 19.95 | 217.88 |
| 26.4 OpenGL | 32.885 | 572.11 | 287.49 | 21.29 | 21.13 | 244.47 |
| 26.4 Vulkan | 33.200 | 579.00 | 291.02 | 20.57 | 20.54 | 619.78 |

Vulkan requested 20,577,040 scratch bytes in 682 copies, compared with 8,039,536 bytes in 695 copies for 26.4 OpenGL. That is about 2.56 times the staging volume with slightly fewer destination records. [RenderDataFactory](../../src/main/java/me/cortex/voxy/client/core/rendering/building/RenderDataFactory.java) enables corner lighting on full-resolution Vulkan terrain when Iris is absent. Uneven skylight can add eight-byte prefix records and prevent greedy merges. The counters do not distinguish these records from additional quads or arena gaps. Attribution needs a payload breakdown across repeated trials. The higher byte volume alone cannot establish a rendering slowdown.

The reference logged a section save race warning once. Both OpenGL runs warned about possible culling at a two-chunk vanilla distance. All three completed the same camera route. One trial per configuration cannot establish run-to-run variance, and the differing 26.3 and 26.4 work counts preclude interpreting the means as a capacity regression.

## Measurement

The [probe](../../tools/windows/Rates.java) increments synchronized [one-second counters](../../tools/windows/Counters.java). Each trial measures from entry into the Voxy client session until entry into its teardown. This includes loading, movement, idle frames, distance changes and renderer restarts. The highest complete one-second count omits the final fractional bucket. All events in that bucket still count toward the overall mean.

| Counter | Meaning |
| --- | --- |
| Updates | Successful returns from the two-argument `WorldUpdater.insertUpdate` for 16³ input sections. Includes clearing empty sections and repeated submissions. No import command runs during the trial. |
| Mip reductions | Calls to `mipSection` that returned after building the smaller levels. A completely empty unlit update can skip this step. |
| Meshes | Successful returns from the public single-section `generateMesh`. Empty mesh results and rebuilds count. Failed attempts that throw do not. |
| Batches | Render-thread geometry uploads reaching the staging-size calculation in `AsyncNodeManager.tick`. The 26.4 overload taking a device buffer does the work. Its legacy forwarding overload does not. |
| Scratch bytes | Arena span in eight-byte elements multiplied by eight at the same upload point. Includes holes and excludes headers, alignment padding, textures, metadata and scatter writes. |
| Copies | Geometry destination records in those upload batches. |

The probe counts staging requests before driver submission. It does not measure completed GPU transfers or PCIe bandwidth. The counters overlap in scope, so their durations and counts cannot be added to obtain total independent work. Short sessions and repeated work make these delivered rates unsuitable as maximum throughput estimates. Counter synchronization also costs CPU time. Use independent, uninstrumented trials for frame performance.

## Reproduction

From the port directory, use JDK 25 and the classpath files described in [Windows storage checks](windows-storage.md). Supply absolute JAR paths, a disposable cache-free world, and fresh names for each run.

```powershell
$world = "../runs/seed2/saves/Parity"
python -B tools/windows/rates.py storage-rate-ref1 $reference $world --reference
python -B tools/windows/rates.py storage-rate-gl2 $candidate $world
python -B tools/windows/rates.py storage-rate-vk1 $candidate $world --backend vulkan
```

Raw counters are recorded under `../runs/<name>/console.log`. The tool writes `rates.json` after a normal exit, renderer, camera-route and count checks. The initial `storage-rate-gl1` instrumentation failed because the hook lacked the port’s method descriptor. No samples from that run are included.
