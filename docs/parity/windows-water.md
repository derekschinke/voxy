# Integrated Windows build · 4c553891

**Experimental.** See the [current classifications](windows-water/summary.md),
[feature inventory](windows-water/features.csv), [case details](windows-water/cases.csv)
and [shared evidence](windows-water/evidence.json). The [earlier run](windows-native.md)
documents the computer, reference builds, lighting policy, high-distance streaming,
resize, shader and storage tests. Each matrix counts only its own exact artifact.

| Input | Identifier |
| --- | --- |
| Commit | `4c553891d4efeeac4c40cf08c532af470e0ca3e5` |
| Package | `voxy-0.2.21-beta-4c55389.jar` |
| SHA-256 | `936d5de8b98ae3130e7d512c3b7616341ff2c825d4e4dfe0888ecfca58f6b911` |
| Reference | Unmodified upstream 26.3 at `1db539c05e86e9d655f4ba4af1a349ef239c938f` |
| Hardware | NVIDIA RTX 5090, Windows, 621.47, Intel Core i9-13900KS, Temurin 25+36 |

## Vulkan fluid geometry

The earlier candidate expanded full-resolution translucent faces by two cells in
the dedicated fluid pass. GL used baked face bounds for the upstream preset.
The [level diagnostic](windows-fluid-levels.json) showed no pixels changing by
more than 32 between a uniform tint and a per-level tint. That pointed to the
nearest LOD. Two [shader-only trials](windows-fluid-probes.json) isolated the
effect. Removing overlap at level zero left 7, 82 and 7 pixels over 32.
Using baked faces left 3, 75 and 3. The [overlap trial](windows-growth-ocean.json)
left 2,069 on the two-chunk ocean view and the [baked-face trial](windows-baked-ocean.json)
left 1,193. Neither trial JAR is a deliverable.

The integrated preset selects the baked faces in Vulkan translucent vertex
shaders and sorts on the corresponding face depth. Default rendering and
coarser LOD overlap stay unchanged. The [matched route](windows-integrated-views.json)
counts pixels with a maximum absolute RGB channel difference above 32 among
409,920. The flags used for diagnostics were absent. Timing in this manifest
includes concurrent clients and must be excluded from performance comparisons.

| Preset | Eight | Two | Eight restored |
| --- | ---: | ---: | ---: |
| Desktop GL | 0 | 1 | 0 |
| Earlier Vulkan e759e726 | 83 | 161 | 83 |
| Integrated Vulkan | 3 | 75 | 3 |

Of the 75 remaining pixels, 30 are on row 398 and 13 on row 458 (zero-based).
At (406,458) the reference and desktop GL pixels are (15,18,22) and Vulkan
is (131,136,141). Compare edge rasterization, depth and ambient occlusion
before assigning a cause. Default Vulkan still intentionally uses a different
light and fog policy. Selecting `-Dvoxy.upstreamRendering=true` is necessary to
reproduce these preset numbers. Use fresh cache copies.

### Frozen ocean

[Integrated captures](windows-integrated-ocean.json) match all eight camera and
chunk-count records. Earlier Vulkan counts marked * used different loaded chunk
counts. The [repeat control](windows-ref-b-ocean.json) is one sample of animation
and simulation variance. A lower count alone cannot establish equivalence.

| Scene | Reference repeat | Earlier Vulkan | Integrated Vulkan |
| --- | ---: | ---: | ---: |
| Birch | 59 | 41* | 23 |
| Shore | 113 | 3,283* | 206 |
| Ocean | 3,834 | 6,811* | 1,271 |
| Surface | 4,003 | 6,764* | 1,974 |
| Submerged | 7,878 | 3,140* | 5,872 |
| Raised | 160 | 5,172* | 1,108 |
| Two chunks | 252 | 9,540 | 1,346 |
| Restored | 359 | 5,903 | 1,148 |

## Settings and storage

The first integrated build encountered an access denial during the repeated
atomic replacement test. The failed build was excluded. Atomic settings
replacement now retries only access denial, sleeping 5, 10, 20 and 40 ms.
An interrupted thread retains its interrupt status. Persistent denial leaves
the old file in place. Tests inject transient, persistent and unrelated errors
as well as exercising real save/reopen combinations. The cause of the original
file lock is unknown. Reset targets, malformed-file recovery, lighting and
world identity policies are described in the [native report](windows-native.md).

The JDK 25 wrapper build completed 39 tasks and all 31 packaged programs passed.
Live Sodium reset tests passed both profiles. Both backends dispatched 18 commands
each, completed seven imports, cancelled two and reopened occupied storage.
The session fixture used 40 logins, seven respawns, 17 writes and 94,208 reopened
voxels. Manual identity rotation and opt-in report resets passed. An unannounced
server replacement with identical identity metadata remains indistinguishable.

## Final artifact checks and performance

Both desktop GL and Vulkan completed [live pack switching](windows-integrated-switch.json)
from disabled to Unbound r5.10.1, Reimagined r5.10.1 and BSL v10.1.10,
then reloaded BSL and disabled shaders. Iris pack output has no compatible
unmodified upstream reference. The forced CPU terrain path on NVIDIA measured
95, 3,351 and 95 above threshold. Native Apple GL and MoltenVK remain untested
for this build. A separate Vulkan run using the same preset loaded the Khronos
validation device layer and logged zero VUID, synchronization hazard or validation
errors. Its 3/75/3 counts repeated the earlier preset result.
Standalone default and subgroup tests exercised 512 queue dispatches and four
draw batches each, with zero live buffers reported after shutdown.

The [final timing data](windows-integrated-performance.json) pairs two later
serial cold-cache runs with the original two 26.3 controls. These are the same
reference trials as the [earlier timing report](windows-performance.md).
They did not bracket the final retest. Use the earlier report for the populated
cache trials, Sodium controls and sampling methodology. The 854 × 480 route
includes captures and distance changes. The 1,024 MiB geometry budget is fixed.
No trial here represents 4K performance. The full JSON includes utilization,
memory, launch, frame distributions and manifest hashes.

| Backend | Mean FPS | 1% low | p99 ms | Worst ms |
| --- | ---: | ---: | ---: | ---: |
| Upstream 26.3 GL, first | 1,270 | 221 | 1.535 | 179.7 |
| Upstream 26.3 GL, repeat | 1,261 | 228 | 1.606 | 167.6 |
| 26.4 desktop GL | 1,106 | 186 | 1.717 | 205.8 |
| 26.4 Vulkan | 2,205 | 283 | 1.461 | 291.9 |

Desktop GL was 12.6% below the mean of the controls. Its earlier cold result
was 1,185 FPS. More randomized repeats are needed to distinguish between
run variance and a version regression. Vulkan had better throughput but a
longer stall. The timing runs used default rendering, which still differs
visually from the upstream reference.

## Extended checks on the integrated package

The [desktop GL](windows-integrated-gl-tour.json) and [Vulkan](windows-integrated-vk-tour.json)
tours resized from 854 × 480 to 1280 × 720 and entered 3840 × 2160 fullscreen.
The fullscreen differences were 734 pixels on GL and 763 on Vulkan above 32.
Both returned to 854 × 480 with three and six differing pixels respectively.
Both visited the Nether and End, returned to the overworld and reloaded resources.
The [flight](windows-integrated-flight.json) covered two movement legs on each
backend. Different endpoint positions preclude a pixel parity verdict.
These functional tests ran concurrently, so resource contention affects timing.

The [CPU terrain shader tour](windows-integrated-cpu-switch.json) used the
NVIDIA driver. All three Windows paths also completed fresh starts with Iris
disabled. Official Nvidium was tested on GL. A separate local experimental
Vulkan solid-terrain path recorded 19 mesh samples when enabled. Controls
using the same local mod with the switch disabled differed by 20, 2 and 20
pixels above 32. Neither cutout nor translucent terrain moved off Sodium.
Redis passed authenticated and unauthenticated runs, each with 768 sections
and 1,536 reads. See [the fixture hashes](windows-water/evidence.json).

With mesh checks, allocation tracking and section guards enabled, the
[paired profiles](windows-guarded.json) repeated 0/1/0 and 3/75/3.
Vulkan recorded 274 draw readbacks. The first 26.3 control exited during
world loading with 0xc0000374. The control in the manifest is a fresh
retry with the same switches. The failed log SHA-256 is
`923ab5eb6c8cbd87689fe947c26e575bdb9e9d82fbcb881b78cb9655ee231a8f`.
The log does not isolate the cause. The guarded sessions exercised the
success paths and did not deliberately inject invalid mesh data.

The [streaming run](windows-integrated-stream.json) lasted 316 seconds including
startup and shutdown. The [memory record](windows-integrated-memory.json) shows
4,308 loaded chunks at the peak, 49 after shortening the distance, 3,725 on
regrowth and 329 at the last stop. Peak RSS was 6.43 GiB. Near the final
capture RSS remained at 6.33 GiB. HotSpot committed 5.50 GiB at exit.
One traversal cannot distinguish retained allocator capacity from a leak.

## Remaining work

- Treat [case-level observations and next checks](windows-water/cases.csv)
  as the detailed list. Every repeated evidence ID represents one experiment.
  Equivalence is scoped to individual checks. Zero failed rows does not mean
  every image matched or that every check ran.
- Quantify the two remaining horizontal edges and repeat raised and distant
  ocean views with matching input chunks. Establish longer-term memory and
  resource lifetime behavior under pressure. Compare the flight and streaming
  paths against controlled reference runs with matching generated terrain.
- Investigate default light, canopy, fog and surface differences separately
  from the comparison preset. Obtain compatible reference shaders before
  judging Iris visual equivalence. Verify Apple drivers, tracked Vivecraft,
  hosted workflows and authenticated Realms in suitable environments.
- Local tests remain possible. This is a checkpoint, with no release
  certification. No player profile or original world was used as a test target.
