# Terrain work during the Windows 8 → 2 → 8 route

## Packaged e759e72 follow-up

The [packaged counter logs](windows-measured.json) record the same fixture
on e759e72. Other functional trials ran concurrently. These are counts per
elapsed second under load. Use the [serial trials](windows-performance.md)
for timing comparisons. Each counter was instrumented separately from those trials.

| Renderer | Section updates/s | Mip reductions/s | Mesh returns/s | Geometry copies/s | Staging kB/s |
| --- | ---: | ---: | ---: | ---: | ---: |
| Desktop GL | 578.18 | 290.45 | 22.79 | 21.74 | 253.41 |
| Vulkan | 590.10 | 296.54 | 22.84 | 21.39 | 633.56 |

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

## Offline geometry replay

The [payload measurements](windows-payload.json) isolate the cost of per-corner skylight. In a controlled replay with solid blocks, leaves and water, the Vulkan selector generated 5,991,544 extra bytes. Of those, 3,816,952 bytes (64%) were sky records and 2,174,592 (36%) were additional ordinary quad data. The first increase is storage for the lighting itself. The second reflects differences in which faces can merge when quad metadata contains a corner index.

Each row sums 874 level-zero sections. All 190 coarser sections had equal byte counts between selectors and zero prefix bytes. The two default runs on `a2ae413` and `e759e72` produced identical counts. Explicitly enabling upstream ambient occlusion on `e759e72` eliminated both increases in all three cases.

| Cumulative material policy | OpenGL quad bytes | Vulkan quad bytes | Vulkan sky prefix bytes | Vulkan quad bytes with upstream AO |
| --- | ---: | ---: | ---: | ---: |
| Solid | 3,431,856 | 5,390,120 | 954,624 | 3,431,856 |
| Add leaves | 6,403,000 | 8,577,592 | 3,816,952 | 6,403,000 |
| Add water | 6,537,016 | 8,711,608 | 3,816,952 | 6,537,016 |

No water prefix appeared in these fixtures. The AO run also emitted zero sky prefixes. Including coarser sections with all three materials yields 8,178,784 total bytes on OpenGL and 14,170,328 on default Vulkan. Both selectors produced 8,178,784 with upstream AO enabled.

The harness copies the closed Vulkan route’s RocksDB cache, verifies the original file hashes afterward and calls each JAR’s CPU mesher once per stored section per selector and material policy. The first face offset counts 8-byte prefix entries. The size of the corner list gives the sky component. Any remaining prefix must be a multiple of the 24-byte water record. The rest of the geometry buffer holds quads.

The saved voxels include light and biome data. They omit transient meshes and baked model tables. The harness supplies fixed face flags for solid-rendering states, leaves and water, with vanilla biome water colors and a blend radius of two. It omits other models. The replay measures final CPU geometry in this approximation. The live route also includes asynchronous rebuilds, other models and staging overhead. The percentages here cannot be applied directly to the live byte gap. Equal counts do not establish identical geometry or images.

Run the following commands with the completed Vulkan rate fixture and the absolute path to the `e759e72` JAR in $paired. The switch isolates ambient occlusion while retaining the existing voxel reductions.

~~~powershell
$fixture = "../runs/storage-rate-vk1"
python -B tools/windows/payload.py $fixture ../storage-check/payload1
python -B tools/windows/payload.py $fixture ../storage-check/payload2 --jar $paired
python -B tools/windows/payload.py $fixture ../storage-check/payload3 --jar $paired --ao
~~~
