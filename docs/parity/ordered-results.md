# Voxy 26.4 implementation and test results

**Test build only, December 21, 2026.** Candidate `0d0ace8837b82f4db5468e6bccb9b7780fa8c589` is on the local branch `parity/coverage-and-capture`. The Mac-tested distribution at `18222d6c` remains available. The [previous register](cases.csv) records that earlier checkpoint. The [case supplement](ordered-cases.csv) covers all 46 implementation cases without promoting unmeasured combinations to verified parity.

[Candidate JAR](../../../ordered/voxy-26.4-0d0ace88.jar) · [SHA-256](../../../ordered/voxy-26.4-0d0ace88.jar.sha256) · [First build](../../../ordered/0d0ace88-build.log) · [Rebuild](../../../ordered/repeat-0d0ace88.log)

The two Java 25 offline builds produced identical bytes. Each passed 24 standalone regression programs and 20 shader variants. The package contains 565 classes, 85 resources and 15 nested dependencies. The native Gradle build and release sign-off remain open.

## Implementation in priority order

| Priority and original cases | What changed | Remaining release check |
| --- | --- | --- |
| 1. co10 (3), re11 (3) | Retain opaque edges at mixed resolutions, limit adjacent level changes, bound the completed mesh queue to 32 MiB with a single oversized result allowed for progress, and track payload peaks. | The 512-chunk GL 4.1 cap stays in place. Before raising it, measure resident memory, driver retirement and frame times in a dense world on physical hardware. |
| 2. re29 (6), ir19 (2) | A single per-view shift drives Vulkan terrain, bounds, frustum, traversal and occlusion. The buffer resets on fallback. SwiftShader matched 2,048 edge cases across both signs, zero, reload and reset. | Compare moving silhouettes with and without culling in native Vulkan and MoltenVK, including an opaque-only patch. |
| 3. ir25 (2), ir31 (3) | Specialize sampler arguments by use, convert depth reads including gather, offsets and gradients, clamp reflection edges and align coarse water on custom sea levels. A [failed control](../../../ordered/water-check/before.log) reproduced a one-block error at sea level 64 and mesh scale 2. | The pool brightness change below remains open. Check native Vulkan depth exports, the Photon ocean edge and matched upstream reflections. |
| 4. re09 (3), re24 (3) | Isolate eye textures and history, restore the host scissor and fall back on a partially clipped view or ambiguous shared atlas. The optional GL depth pyramid passed [9,138 depth samples and 96 image pairs](../../../ordered/final-views/mesa-true.log) with odd sizes, cleared edges, jitter and both depth directions. | Test actual VR eye and pipeline switches. Measure GPU cost before enabling `voxy.gl41HiZ` by default. |
| 5. re36 (6) | Share one three-second or 512-batch limit across capture preparation, worker waits, fence polling and callbacks. Retain delayed GPU resources until retirement. Count completed frames separately from skipped recording attempts. [Worker regression](../../../ordered/capture-check/worker.log) completed 400 handoffs. | Run Flawless Frames in a live game with an open host submission on both Vulkan routes. Individual host calls cannot be preempted by the deadline. |
| 6. co38 (9) | [Five configurations](../../../ordered/verified-debug.log) tested object labels, hierarchy counters and shader printf independently, together and off. Vulkan emitted mesh ID 7. CPU GL reports the shader-storage limitation and provides per-level CPU diagnostics. | Verify driver support, overlays and default-off performance on physical devices. |
| 7. re34 (6) | Gate subgroup sorting, depth reduction and traversal width independently. Each of three scans matched 20 × 1,024 CPU offsets and sentinels. Both thread widths ran, and all eight depth pyramids matched their CPU reference. | `voxy.vkSubgroupScan`, `voxy.hizSubgroup` and `voxy.vkTraversal64` remain opt-in. Measure actual subgroup widths and frame times on native Vulkan and MoltenVK. |

The [default](../../../ordered/verified-default.log) and [opt-in](../../../ordered/verified-accelerated.log) SwiftShader runs each covered four contexts, 512 dispatches, delayed submissions and four draw batches. Each finished with zero live tracked buffers and zero synchronization validation errors. Six accelerated depth builds ran in the opt-in trial. A four-lane software device cannot establish physical GPU speed or game compatibility.

## Terrain continuity

The [trace](../../../../runtime/order-eyes/client.log) shows depth disappearing at the shore during a mixed one-block and two-block section handoff. The same pixels had valid depth before and after it. Disabling transitions cleared the shore but retained the separate skyline defect. Preserving a thin rim of solid faces fixed the coast. Bounding the jump between neighboring terrain levels also cleared the three rectangular canopy samples.

| Shaders-off test, 854 × 480 | Sky and dark pixels at two chunks after 32 frames | Green windows after 64 frames | Sky and dark pixels after restoring eight chunks |
| --- | --- | --- | --- |
| Earlier test JAR | 25 and 11 | 3 | 35 and 4 |
| Edge correction alone | 0 and 0 | 3 | 0 and 0 |
| Final JAR | 0 and 0 | 0 | 0 and 0 |

[Controlled comparisons](../../../ordered/combined.csv) · [Five final captures](../../../ordered/check-coast.csv) · [Earlier skyline](../../../../runtime/follow-off/screenshots/check-after64.png) · [Final skyline](../../../../runtime/ordered-check-coast/screenshots/check-after64.png)

These checks are specific to the camera and scene. The selection tests also covered 247 distance settings, 126,464 boundary points, 6,144 edge steps and 32 tall-world camera positions from Y −2,032 to 2,031. The [rapid-motion probe](../../../../runtime/order-rapid/client.log) used the terrain changes before the other six integrations. It recorded 121,292,580 bytes of resident geometry at peak. The [final fixed route](../../../../runtime/ordered-check-coast/client.log) reached 148,144,320 resident and 8,724,660 queued payload bytes. Deleted bytes track GL deletion requests per frame. The measurements exclude driver retention and unrelated resources.

## Water still needs a matched comparison

The near sample spans x 277–307 and y 341–365 on the 854 × 480 fixed deck. Values are mean weighted RGB on a 0–255 scale. The water and concrete controls used `3de4ec6b`. The distant-shadow-disabled check used `4ae87869`, before the final scissor and frame-counter fixes. The latter comparison spans two builds and cannot isolate every effect.

| Unbound sample | Eight chunks | Two | Three | Eight restored |
| --- | ---: | ---: | ---: | ---: |
| Pool | 144.09 | 98.42 | 113.63 | 144.13 |
| Blue concrete | 153.06 | 153.06 | 153.02 | 153.05 |
| Pool with distant shadows disabled | 144.07 | 98.69 | 113.66 | 144.15 |

[Measurements](../../../ordered/readback.csv) · [Pool and ocean route](../../../ordered/pool.steps) · [Eight chunks](../../../../runtime/order-pool/screenshots/check-pool8.png) · [Two chunks](../../../../runtime/order-pool/screenshots/check-pool2.png)

Disabling distant shadows did not clear the dimming. The next comparison should isolate water material inputs, the sampled opaque depth and reflection contribution on the same build. No pack-specific brightness multiplier was introduced.

## Reproduction and hardware

Use the [image inventory](../../../ordered/screens.csv) to distinguish intermediate and final runs by JAR hash. The [camera and texture audit](../../../ordered/audit.csv) verified five shaders-off views and seven switching captures on the final JAR. The switch route starts at eight chunks and stays at two after the first change. The [route checker](../../../ordered/audit-route.py) follows each distance directive. The earlier checker assumed most of the switching views were at eight chunks. The three packs exercise shared shader behavior. No claim of universal shader support follows from these examples.

The [six captured programs](../../../ordered/linker/pairs/manifest.json) passed GLSL linking and separate Apple Software Renderer GL 4.1 links. The [accelerated check](../../../ordered/native-availability.log) stopped before shader compilation because CGL returned zero eligible pixel formats in this session. No native game was launched on this candidate.

The [candidate checker](../../../ordered/mac-ordered.py) verifies the exact package, captured program hashes and dependencies with no arguments. The optional hardware mode uses separate accelerated CGL link processes before opening one disposable Apple GL session. From this worktree root on the Mac, use the following command.

```bash
python3 ../ordered/mac-ordered.py --packs
```

The prior Mac runner and JAR retain their own pins. A positive Apple GL result still leaves live MoltenVK, native Vulkan and the [upstream 26.3 control](../../../../native-review/reference.md). That control requires a desktop with OpenGL 4.6, GLSL 4.60, matching 26.3 assets and libraries, and a disposable world copied forward for the paired 26.4 run. Keep production profiles and saves separate.
