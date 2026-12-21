# Desktop OpenGL comparison with Voxy 26.3

The [current comparison](current-results.md#direct-comparison-with-263) includes the packaged ambient occlusion option and a fresh control with the same JAR. The experiments below establish the earlier baseline.

**The large floating leaves came from repeated geometry eviction in the 128 MiB upstream run.** At that capacity the original cleanup predicate is true even with an empty buffer. Two independent controls removed the artifact. Both show the detailed ridge that Voxy 26.4 draws. The remaining difference is mostly how cutout faces pass the alpha test. The default 26.4 behavior retains filtered coverage. For a direct desktop comparison, use `-Dvoxy.upstreamCutout=true`.

These results cover one stationary viewpoint on Mesa llvmpipe with Sodium and no Iris. They address **co37, re15, re20, re21, re23** for geometry, **mo14, re42** for alpha and **da11** for coarse light. They do not establish exact image equality, native GPU behavior, shader pack compatibility, motion quality or stability under prolonged allocation pressure.

## Controls

We used the same disposable seed 2604 save from the 26.3 no-Voxy run. Each new game started from a fresh copy without a Voxy cache. The [paired steps](../../../closure/combined/reference/paired.steps) put the spectator at (16.5, 170, 6.5), yaw 0°, pitch 20°, with HUD and clouds hidden. The 854 × 480 captures used 8, 2 and 8 chunks after 60, 36 and 36 frames. Both 8-chunk views included a chunk-settling step. The three packaged `a0d0e20d` runs had identical input manifests, including the game save, options, driver, mod JARs and step file. The driver recorded 329, 49 and 329 loaded chunks. The existing `mc1` control used shorter waits. The `vanilla2` control repeated the paired steps with Sodium and without Voxy. Its short view was entirely sky. There is no visible near terrain at this pose to use as a distant-detail reference.

The [unmodified 26.3 launch](../../../closure/combined/reference/ref1/client.log) failed because the shader compiler rejected GLSL 4.60. Every successful Voxy 26.3 trial below used `MESA_GL_VERSION_OVERRIDE=4.6` and `MESA_GLSL_VERSION_OVERRIDE=460` as a diagnostic. Mesa 23.3.1 advertised GL 4.5 without those overrides. The [measured shader storage block limit](../../../closure/comparison/limit.log) was 134,217,728 bytes in both contexts. No version override was needed for 26.4. Offline discovery, authentication and logging warnings occurred in the harness. The paired games completed the requested captures and shut down.

| Run | JAR and conditions | Actual geometry allocation |
| --- | --- | ---: |
| [ref2](../../../closure/combined/reference/ref2/game/screenshots/check-short.png), [ref5](../../../closure/combined/reference/ref5/game/screenshots/check-short.png) | Original 26.3 `1db539c0`, 128 MiB request | 128 MiB |
| [upstream512](../../../closure/comparison/upstream512/game/screenshots/check-short.png), repeat `upstream512-b` | Same unmodified JAR. The request exceeds the advertised shader storage block limit. Diagnostic only. | 512 MiB |
| [threshold128](../../../closure/comparison/threshold128/game/screenshots/check-short.png), repeat `threshold128-b` | 26.3 test overlay at 128 MiB. Only [NodeCleaner.shouldCleanGeometry](../../../closure/comparison/cleaner-only.diff) changed. The launcher checked every JAR entry. | 128 MiB |
| [fork512](../../../closure/comparison/fork512/screenshots/check-short.png), `fork128`, `fork-winner` | 26.4 `f5b5abcd` with 512 MiB request, 128 MiB request and 128 MiB with upstream mip light | 128 MiB |
| [fork-combined](../../../closure/comparison/fork-combined/screenshots/check-short.png), [fork-combined-cutout](../../../closure/comparison/fork-combined-cutout/screenshots/check-short.png), `fork-combined-both` | 26.4 `a0d0e20d` with defaults, upstream cutout and both upstream cutout and mip light | 128 MiB |

## Geometry and camera

At `1db539c0`, `NodeCleaner.shouldCleanGeometry` compares remaining capacity with 256,000,000 bytes. Its GPU sort excludes level 4. The node manager can remove lower-level meshes and collapse leaves into their parent. The traversal can then draw the coarser mesh during refinement. [The fork's pressure check](../../src/main/java/me/cortex/voxy/client/core/rendering/hierachical/INodeCleaner.java) uses half the capacity when that is smaller. This leaves 64 MiB of headroom in this run. Allocation failures can independently trigger cleanup. [RenderResourceReuse](../../src/main/java/me/cortex/voxy/client/core/RenderResourceReuse.java) also bounds a requested allocation by the hardware block limit. Raising the request above that limit is unnecessary for the fork.

Two direct checks distinguish the cause from a camera mismatch.

- Both builds use an 8-block near plane at 2 chunks and 16 blocks at 8 chunks with Sodium rendering enabled. Both warn about possible edge culling at 2 chunks. Changing only the upstream cleanup threshold removed the oversized leaves without changing the projection or clipping planes.
- The [decoded cells](../../../closure/comparison/cellstats-cal.txt) came from disposable copies of the `ref2` and `fork512` caches. All 304 sampled section keys matched. Both caches gave identical block states in all 65,536 sampled cells at each of levels 3 and 4. At levels 0, 1 and 2 the numbers of differing states were 31, 12 and 2. The comparison decoded IDs through each world's own mapper. It did not compare lighting or biome fields.

A projection of the 16-block level-4 cells explains the exact shape. Using a 1.62-block eye offset and a 77° vertical field of view (70° with the 1.1 flying modifier), the row of birch leaves near x = 16 ends at image row 258.1. A one-layer snow tile starting at (16, 112, 64) has a predicted far edge at row 338.6 from x = 374.3 to 428.7. Its near edge falls at row 381.1 from x = 363.6 to 429.0. The [measured image](../../../closure/comparison/pixelprobe.log) first shows the leaves at row 258, and the snow at row 339 from x = 374 to 428 and row 380 from x = 364 to 428. Coordinates start at the top left. This is the coarse cached terrain in the expected place.

## Measured differences

Each entry reports mean absolute RGB error in 8-bit channel values, followed by the number of pixels with any channel differing by more than 32. Each image contains 409,920 pixels. The threshold is descriptive. The [full measurements](../../../closure/comparison/pairs.csv) include percentages and maximum differences.

| Pair | Ridge, 8 chunks | Short, 2 chunks | Restored, 8 chunks |
| --- | ---: | ---: | ---: |
| Original 26.3, 128 MiB vs. first 26.4 capture | 6.2944 / 20,425 | 22.6149 / 87,692 | 7.5470 / 23,342 |
| Original 26.3, 128 MiB repeat | 5.0399 / 16,112 | 1.0238 / 5,133 | 1.8661 / 5,738 |
| Original 26.3, 512 MiB repeat | 0.0080 / 2 | 0.0063 / 0 | 0.0050 / 6 |
| 26.3 threshold overlay, 128 MiB repeat | 0.0038 / 14 | 0.0000 / 0 | 0.0063 / 7 |
| Original 26.3, 512 MiB vs. threshold overlay | 0.0078 / 5 | 0.0058 / 0 | 0.0072 / 6 |
| 26.4 f5b5abcd, 512 vs. 128 MiB request | 0.0043 / 12 | 0.0032 / 0 | 0.0058 / 4 |
| Threshold overlay vs. 26.4 f5b5abcd default | 0.0231 / 106 | 0.2031 / 1,074 | 0.0197 / 99 |
| Threshold overlay vs. 26.4 f5b5abcd mip light option | 0.0225 / 110 | 0.2042 / 1,074 | 0.0235 / 99 |
| Threshold overlay vs. 26.4 a0d0e20d default | 0.0269 / 109 | 0.2031 / 1,074 | 0.0268 / 105 |
| Threshold overlay vs. 26.4 a0d0e20d cutout option | 0.0146 / 17 | 0.0544 / 53 | 0.0105 / 13 |
| Threshold overlay vs. 26.4 a0d0e20d both options | 0.0123 / 20 | 0.0546 / 53 | 0.0139 / 12 |
| Threshold overlay vs. 26.4 AO diagnostic with cutout option | 0.0059 / 11 | 0.0203 / 13 | 0.0054 / 11 |

The 128 MiB reference with the corrected threshold and the unmodified 512 MiB diagnostic agree within the scale of repeated measurements for this scene. The original, under-capacity 26.3 run is unsuitable as a target for appearance. The no-Voxy control and the 128 MiB corrected control differ by more than 32 on 124,808 short-view pixels. The same count was measured against the default `f5b5abcd` fork. Equal counts alone do not establish identical silhouettes.

## Cutout and light

The desktop [renderer](../../src/main/java/me/cortex/voxy/client/core/rendering/section/backend/mdic/MDICSectionRenderer.java) passes an optional define to the [fragment shader](../../src/main/resources/assets/voxy/shaders/lod/gl46/quads.frag). Upstream rejects opaque cutout fragments when the level-zero alpha is at most 0.1. The 26.4 default rejects those whose filtered alpha is below 0.5. The opt-in preserves filtered RGB, ordinary opaque faces and the translucent pass. It does not change the GL 4.1 or Vulkan paths.

The [shader-only diagnostic](../../../closure/comparison/alpha-only.diff) reduced the count above 32 from 1,074 to 53 pixels at two chunks. A second diagnostic also [disabled sprite mip colors and coverage correction](../../../closure/comparison/legacy-mip.diff). It left the count at 53, so the production option changes only fragment rejection. `-Dvoxy.upstreamMipLight=true` alone left the count at 1,074. For light comparisons use a fresh test cache because [preexisting levels retain their saved light](equivalence-checks.md). The remaining differences exceed the short-view repeat noise.

## What remains

A [first-hit raycast](../../../closure/comparison/surface.log) through the decoded level-0 cache found 474 leaf litter and 347 wildflower cells among the original 1,074 strong differences. With upstream cutout enabled, the first cells were 16 leaf litter, 22 wildflowers, four short grass, two birch leaves, one rose bush, one powder snow and seven water. The raycast treats every occupied cell as solid. The result identifies nearby material. A cutout may expose geometry behind the first cell.

In `fork-combined-ao`, a separate [test-only shader overlay](../../../closure/comparison/ao-only.diff) also restored the 26.3 ambient occlusion flag. Upstream uses directional shading to decide whether a face receives ambient occlusion. The fork requires smooth lighting as well, respecting models that disable ambient occlusion. Reverting that condition erased the strong leaf litter and wildflower differences. This isolated an intentional lighting difference without changing the shipped policy.

The [13 remaining pixels](../../../closure/comparison/hits.log) in that diagnostic included six vegetation hits and seven river-edge hits. One changed from blue to sky at (622, 364). Projecting the seven rays onto the [LOD water plane](../../../closure/comparison/waterhits.log) at y = 62.875 placed six on the adjacent bank and one on air. At the [loaded water height](../../../closure/comparison/vanilla-waterhits.log) from [fluid.glsl](../../src/main/resources/assets/voxy/shaders/lod/fluid.glsl), five crossed back onto water. This illustrates sensitivity to subpixel surface height at the bank. It does not identify the exact upstream face depth or explain every residual pixel.

A separate [bright red pixel count](../../../closure/comparison/red.log) found occasional isolated outliers in the initial ridge view on both game versions. None passed the same test (red at least 246 and both other channels at most 16) on the two-chunk or restored views. Both versions of the SSAO shader can emit red when a pixel has depth and no color. The screenshots alone cannot prove that specific cause.

The [desktop regression](../../src/dhTest/java/me/cortex/voxy/client/core/Gl45CutoutTest.java) compiles the actual opaque fragment shader under GLSL 450. It draws 64 combinations of base alpha, filtered alpha, cutout flag and policy. Opposing red and green mip levels catch any unintended change in RGB sampling. Values 25 and 26 bracket the upstream threshold, and 127 and 128 bracket the 26.4 threshold. The [packaged run](../../../closure/comparison/test-combined.log) passed.

## Reproduction

Use Java 25, the installed OSMesa library and the local evidence directory. For the source regression, put compiled main and dhTest classes, shader resources and dependencies on `VOXY_TEST_CP`.

```sh
java --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true \
  -cp "$VOXY_TEST_CP" me.cortex.voxy.client.core.Gl41OffscreenTest "$OSMESA_LIB" --desktop
```

The following reruns use distinct output names, the saved `mc1` fixture, the prepared test overlay and the local harness dependencies. They do not modify the original game fixture. The 512 MiB diagnostic is preserved for inspection in [large-heap.py](../../../closure/comparison/large-heap.py).

```sh
cd ../closure/comparison
STEPS=paired.steps PACK=bare python3 -B threshold-only.py threshold-recheck diagnostic mc1
bash combined-run.sh fork-default-recheck 128
bash combined-run.sh fork-cutout-recheck 128 -Dvoxy.upstreamCutout=true
bash combined-run.sh fork-both-recheck 128 '-Dvoxy.upstreamCutout=true -Dvoxy.upstreamMipLight=true'
```

[Run hashes and chunk counts](../../../closure/comparison/inputs.log) and the [comparison program](../../../closure/comparison/CompareViews.java) refer to the original run names. Recompute the stored image measurements with `java CompareViews.java` in that directory.
