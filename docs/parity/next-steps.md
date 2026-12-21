# How to finish the 26.4 parity work

**Start with the shoreline and the skyline.** The defect appears with shaders off, so a pack change alone cannot resolve it. Trace which terrain sections supply the affected pixels as the vanilla distance changes. In parallel, make Vulkan visibility use the same camera offset as terrain drawing. Keep the existing Mac test build available until the replacement passes the same checks.

## What the new branch establishes

The [register](register.json) and [case list](cases.csv) describe the previous checkpoint at `fff42981`, with Mac-tested JAR `18222d6c`. The isolated branch `parity/coverage-and-capture` has three code changes and a separate shoreline check. The [test JAR](../../../voxy-26.4-test-e68836f0.jar) contains code through `e68836f0`. Its [checksum](../../../voxy-26.4-test-e68836f0.jar.sha256) matched both client inputs. This branch leaves the published statuses and Mac runner unchanged.

| Change | Evidence | Still open |
| --- | --- | --- |
| `91efb6b0` considers every camera position in the 64-block cell when selecting GL 4.1 terrain. It also respects the shadow distance limit. | At 22 and 24 chunks two in-range locations went from [zero](../../../range/before-counts.log) to [one](../../../range/after-counts.log) covering section each. The regression sampled 126,464 boundary points at all 247 settings. | Selection alone cannot prove that every section is resident, drawn and visible. The 512-chunk cap stays in place. |
| `ee44529b` restores the target viewport for depth writes and tracks the blank texture size after resizing. | [Mesa readback](../../../full/lookup.log) exercised offset and scaled views, repeated resizes and both depth directions. | Test independent eye histories, multiple Iris color targets and hardware resizing. |
| `e68836f0` counts workers between mesh dequeue and publication and publishes node results before marking work complete. | [100 handoff cycles](../../../capture/repeat.log) passed. Separate negative controls caught a [missing worker](../../../capture/negative-mesh/run.log) and [premature completion](../../../capture/negative-node/run.log). | Check live capture with Flawless Frames on native Vulkan and MoltenVK. |
| `c1f725bc` checks a small region in each shaders-off screenshot. | The [regional check](../../../coast-check.csv) flagged the 32-frame and restored views in both builds. The [whole-image comparison](../../../off-delta.csv) flagged neither. | This identifies a symptom in one fixture. It does not diagnose the cause or check the skyline. |

The [first build](../../../build.log) and [rebuild](../../../rebuild.log) produced identical bytes. All 24 Java regression programs and 12 shader variants passed. [Software Vulkan validation](../../../validation.log) completed 512 dispatches and four draw batches across four contexts with zero reported synchronization errors and zero tracked buffers left. This fixture runs separately from the game.

Both packaged Minecraft sessions used the GL 4.1 CPU terrain path on Mesa llvmpipe. The [seven captures](../../../captures.csv) cover [shaders off](../../../off-game.log) and [Unbound](../../../unbound-game.log). The shaders-off comparison used `9e3b3bcc`. The [Unbound comparison](../../../unbound-delta.csv) used `18222d6c`. Both comparison builds are 26.4 forks. Upstream 26.3 remains unmeasured.

## First reproducible visual failure

Use the [fixed camera route](../../../../runtime/follow-off/test.steps) on a disposable fixture at 854×480. With two vanilla chunks the coastal box contained zero exact sky and zero near-black pixels after 16 requested frames, [25 and 11 after 32](../../../../runtime/follow-off/screenshots/check-after32.png), and [zero and zero after 64](../../../../runtime/follow-off/screenshots/check-after64.png). The last image also shows detached green rectangles above the ridge. [Restoring eight chunks](../../../../runtime/follow-off/screenshots/check-restored.png) produced 35 and four in the box. These are cumulative frame requests with captures in between.

1. Log the loaded-chunk mask, selected section, mesh availability, parent and child replacements, and depth at the affected pixels on each transition. Compare the same sequence with transitions disabled to isolate the handoff.
2. Turn the first incorrect ownership change into a deterministic test. Require continuous terrain coverage and no detached faces in repeated 8 → 2 → 8 runs, then repeat with packs active. Track the canopy change separately under x22 and the coast under x24.
3. Run the [local check](../../tools/CheckGl41Coast.java) against existing captures without relaunching Minecraft. From this worktree root with Java 25, use the command below.

```bash
java -Djava.awt.headless=true tools/CheckGl41Coast.java ../../runtime/follow-off
```

Exit 1 requests review, as expected for this run. Exit 2 rejects the wrong fixture. Exit 0 means only that the sampled region stayed within the control limits. Inspect the skyline separately. The check samples x 720–751 and y 336–365 inclusive, takes the sky color from (768, 135), and counts near-black when all channels are below eight. The starting eight-chunk view had four sky matches. Use a new control for any other camera, resolution or renderer.

## Work order for the 46 implementation cases

The counts represent renderer and Iris combinations across 11 features. Each row groups work that can share a test. The visual findings above sit outside these 46 cases.

| Order | IDs and cases | Work and completion test |
| --- | --- | --- |
| 1. GL terrain coverage | co10 (3), re11 (3) | Finish the transition trace. Measure bytes held by queued, building, resident, replacement and retired meshes. Stress rapid camera changes and negative and tall dimensions. Extend the 512-chunk limit only after demonstrating bounded memory and frame times with no missing terrain or silent clipping. |
| 2. Vulkan visibility | re29 (6), ir19 (2) | Derive one per-view temporal offset in VkPackLighting. Pass it through VkRenderCore to bounds, frustum tests, traversal and terrain rasterization. Test both signs, zero, opaque-only packs, reloads, disabled shaders and late fallback. Compare moving edge silhouettes against a no-culling control. |
| 3. Depth and water | ir25 (2), ir31 (3) | Test sampler aliases, textureOffset, textureGrad, texelFetchOffset and early returns under forward and reversed depth. Verify exported depths. Repeat the fixed pool and ocean routes at 8 → 2 → 3 → 8 chunks. Compare concrete and shadow-disabled controls, reflection brightness and the Photon seam. Use Unbound, Reimagined and BSL as fixtures for shared behavior. |
| 4. Multiple views and occlusion | re09 (3), re24 (3) | Isolate history, depth and Iris targets per view. Verify two eyes and odd-size resizes. Then build conservative GL 4.1 depth levels, with maximum forward depth and minimum reverse depth. Compare against unculled scenes including clear pixels and odd edges. Require zero false culls. |
| 5. Live capture | re36 (6) | Saturate mesh workers and temporarily hold a host submission open. Verify all visible meshes and callbacks before readback. Confirm the 512-batch or three-second limit reports incomplete work and avoids waiting on an unsubmitted fence. |
| Alongside renderer changes | co38 (9) | Exercise debug labels, hierarchy diagnostics and shader printf independently on GL 4.1 and both Vulkan routes. Verify real output where supported, explicit behavior where unavailable and the cost with debugging off. |
| Last, after correctness | re34 (6) | Gate subgroup acceleration by supported operations, width and workgroup limits. Compare all 1,024 entries against the simple scan and CPU reference. Validate barriers and measure performance on each device. Keep the simple path on unsupported devices. |

One [selection probe](../../../range/CoverageProbe.java) counted 3,408 section keys at 512 chunks and 27,968 at 2,048 with the same height range, camera cell and detail. This excludes level zero and measures keys only. Memory must be measured independently before raising the cap.

## Hardware and release decision

- Prepare the [26.3 reference](../../../../native-review/reference.md) independently on a Windows or Linux desktop with OpenGL 4.6 and GLSL 4.60. Use upstream `1db539c0`, asset index 34, matching natives and 26.3 versions of Loader, Sodium and Iris. The paired camera driver builds. No upstream game capture exists yet. Apple GL 4.1 and local Mesa 4.5 cannot compile the required upstream shaders, and upstream rejects Vulkan.
- Generate a disposable 26.3 world and open a separate duplicate in 26.4. Match camera, weather, time, distances, shader settings, frame waits and resolution. Preserve original saves. Compare upstream GL against the fork on desktop GL, Apple GL 4.1, native Vulkan and MoltenVK, with Iris absent, off and active.
- After local regressions pass, pin a single candidate and its checksum, regenerate its pack programs and run one coordinated hardware round. Include Apple linking, pack switching, busy captures, motion, resizing, allocation peaks and frame times. Repeat only affected cases after a change.
- Update each case with its actual revision, renderer, shader state and evidence. Closing the 46 implementation cases still leaves the other verification, investigation and dependency items in the 3,996-case register. Keep the distribution test-only until those decisions are documented.
