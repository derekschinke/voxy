# Vulkan verification for the local 26.4 candidate

These checks supplement the earlier [Vulkan report](vulkan.md) and [implementation results](ordered-results.md). They cover local Java 25 sources and Vulkan commands recorded on SwiftShader. Native devices, live Minecraft integration and paired upstream images still need separate evidence.

## Findings and checks

| Cases | Changes and evidence |
| --- | --- |
| co11, co12, co13, ir05, ir06, re47 | The menu now uses the last completed Vulkan output path for the current Iris pipeline. A selected pack that falls back to late composition keeps fog and SSAO controls available. The debug display names the path. Java checks replaced an equal-looking pipeline, retried an early draw and disabled shaders. |
| ir21, ir22, re09, re10 | The pipeline cache includes the ordered formats of both Iris output sets. A failed preparation can retry after resolution or format changes. Minimum render extents match the one-pixel blank depth. Java checks cover reordered, removed and replaced attachments. The Vulkan fixture allocated the production viewport, injected failures at four stages of 16 resizes, checked original images and dimensions, and retried each resize. The failures avoided exhausting device memory. |
| re02, ir21, ir22 | A GPU draw wrote into an 8 × 8 region on an 8 × 8 target and an 11 × 9 target. The first replaced red with green. The second added blue to red and retained the destination alpha. All 128 color and alpha values matched. SwiftShader supports independent blending and lacks dual-source attachments. Only the rejection path for unsupported dual-source operations ran here. |
| re30, re31, re32 | The previous fixed-count fallback initially issued zero draws. Later it estimated counts from an earlier view and could silently truncate a rapid increase. Each viewport now owns a generation and accepts only its current readback. Before that readback, the draw limit covers six directions, double-sided geometry, optional opaque water and one translucent command per section within buffer capacity. The Java test exercised 100,000 generations plus stale and cross-eye callbacks. A real indexed draw placed the visible triangle after four zero slots and split the list at limits one and two. Issuing additional empty commands can cost frame time on MoltenVK. |
| re03, re22, re36, in43 | Device idle cannot complete a buffer that the host is still recording. The renderer now refuses a premature hard readback and defers destruction through the host's destruction queue. The software test kept a real command buffer open, requested teardown, submitted it and ran queued releases after GPU completion. The discarded callback never ran and the delayed release happened exactly once. This simulates the host queue. Minecraft shutdown and live Flawless Frames still require verification. |

## Iris depth bindings

For ir17, ir22, ir23 and ir26 the Iris 1.12.4 pipeline constructs its initial Vulkan sampler heap before the first level frame. Waiting until that frame to allocate the blank depth texture left both initial image views at zero. The constructor now prepares a scaled clear texture after Iris assigns its render targets. An unchanged extent reuses that texture. A minimized view keeps a one-pixel fallback.

- The [initial descriptor probe](../../../closure/vk-depth/descriptor-false.log) reproduced two pending writes with zero views. The [prewarmed probe](../../../closure/vk-depth/descriptor-true.log) recorded populated views for both slots. This Java fixture used Iris's descriptor resolution and pending-write code with synthetic view, sampler and descriptor-set handles. It stopped before native submission.
- [The Java regression](../../../closure/vk-depth/parity.log) checks the Iris constructor order, resolution of both slots, a single clear across initialization and the first frame, resizing, minimization and teardown. Injected texture creation, clear, view creation and zero-handle failures preserved the prior fallback and released provisional resources.
- [Default SwiftShader](../../../closure/vk-depth/gpu-false.log) and [opt-in SwiftShader](../../../closure/vk-depth/gpu-true.log) each ran the shipped `iris_depth.comp` shader and read 128 pairs from two R32F images using the registered Iris sampler suppliers. The first image pair returned 0.25 and 0.75. Swapping the published views and applying the two masking modes to 1.0 returned 1.0 and 0.0. Synchronization validation reported zero errors.

The GPU test reads with a dedicated compute shader. It leaves the live Iris descriptor submission, transformed pack composite shader and in-game composition unverified. The [focused check](../../../closure/vk-depth/check.sh) and [descriptor probe](../../../closure/vk-depth/descriptors.sh) use the archived local Java classpath. The standard `checkVulkanParity` task and Vulkan compute script include the two regression fixtures.

## Staging pressure

For re22, a [pre-fix run](../../../closure/vulkan/pre-fix.log) produced a Vulkan write-after-write hazard when one pending upload overwrote four bytes of an earlier upload. A batch of 4,096 separate copies then exhausted LWJGL's native stack. The uploader now orders intersecting destination spans and reuses one copy descriptor per batch. The spans may conservatively include gaps between writes.

Both configurations checked the final overwrite value, all 4,096 uploaded integers, refusal to reuse occupied upload and readback space before submission, and successful reuse after retirement. The expected stream-full warnings come from deliberate exhaustion in the test.

## Reproduction

Run `bash ../closure/vulkan/verify.sh` from the isolated worktree with the recorded dependency cache. This [local script](../../../closure/vulkan/verify.sh) compiles the current source and Vulkan regression fixtures, then runs the Java tests and both SwiftShader configurations with Khronos synchronization validation. Its classpath and loader paths point to the local Mac. For another Vulkan host, follow the environment setup in the [Vulkan report](vulkan.md) and run `bash tools/check-vulkan-compute.sh` with the matching classpath.

- [Java results](../../../closure/vulkan/parity.log)
- [Default Vulkan checks](../../../closure/vulkan/gpu-false.log)
- [Opt-in Vulkan checks](../../../closure/vulkan/gpu-true.log)

Both configurations exercised four main contexts, a separate teardown scenario, 512 traversal dispatches, four draw batches and eight depth pyramids. Each ended with zero tracked live buffers and zero synchronization validation errors. The opt-in path used subgroup reduction on six eligible depth pyramids. A four-lane software implementation cannot establish physical GPU timing.

## Paired ambient occlusion and depth sampling

For co12 and re40, the [paired fixture](../../../closure/continuation/vulkan/PairedSsao.java) compiled the original 26.3 `ssao.comp` and its original depth utilities in Mesa OpenGL 4.5. It ran the packaged 26.4 `VkSSAO.compute` on SwiftShader. Both received the same synthetic color, face metadata, matrices, near and far masks, terrain depth and vanilla depth. The Vulkan test uses D32F/S8 attachments and supplies a borrowed D32F image through test wrappers for the Minecraft depth handle. It tests shading after rasterization. It does not load Minecraft, run automatic quality selection or compare full terrain renders.

| Input | Result |
| --- | --- |
| [Packaged 2385215f](../../../closure/continuation/vulkan/paired-0.log) compared with upstream 1db539c0 | All 40,158 RGBA pixels matched byte for byte in 36 cases. There were 8,528 masked pixels and 23,000 with a darkened red channel. The test used BASIC, BETTER and BEST, forward and reversed depth, and six sizes from 1 × 1 to 64 × 64, including 17 × 11 and 31 × 23. |
| [Negative control](../../../closure/continuation/vulkan/paired-1.log) | Replacing only the Vulkan vanilla depth with empty sky changed 10,272 pixels on the two higher settings. BASIC stayed unchanged. The test detects a broken depth input at the boundary between vanilla geometry and distant terrain. |
| [Earlier combined view diagnostic](../../../closure/continuation/vulkan/depth-original.log) | The old option chose a depth and stencil attachment view for sampling. An assertion stopped the test before the invalid descriptor could be submitted. |
| Revised [default](../../../closure/continuation/vulkan/depth-false.log) and [diagnostic](../../../closure/continuation/vulkan/depth-true.log) | Each run matched the 40,158 reference pixels, with zero synchronization errors. These two checks compiled the revised `VkViewport` over 2385215f. With `-Dvoxy.depthSampleCombinedView=true`, each new target reported its extent, format, and separate sampling view. The default issued no such messages. |

The old diagnostic now reports the difference between the attachment and the single-aspect sampling view. Both paths use a depth-only sampler view of the original D32F/S8 image. Any driver differences in native depth filtering and physical device timing remain unmeasured.

From the isolated source checkout, set `JAR` to the candidate being tested. The [runner](../../../closure/continuation/vulkan/run.sh) verifies the 26.3 reference hash, extracts the GLSL and uses the Java 25, OSMesa, SwiftShader and dependency paths in this workspace. It creates a fresh output directory on each run. The diagnostic command requires the revised view code. The last command deliberately changes the vanilla depth input.

```bash
JAR="../closure/combined/$(python3 -c 'import json; print(json.load(open("docs/parity/current-package.json"))["filename"])')"
bash ../closure/continuation/vulkan/run.sh "$JAR"
VOXY_DEPTH_DIAGNOSTIC=true bash ../closure/continuation/vulkan/run.sh "$JAR"
VOXY_SSAO_NEGATIVE=1 bash ../closure/continuation/vulkan/run.sh "$JAR"
```

## Vulkan face masking and counter reuse

For co46 and re38, the [face test](../../src/dhTest/java/me/cortex/voxy/client/core/vk/render/VkFaceMaskRegression.java) draws the setup pass with known background, equal, nearer and farther depth values. It verifies the depth and stencil images independently of the reported count. It covers no mask, two externally supplied earlier faces, and Voxy's own depth history before and after resizing. It uses real Vulkan buffers and images with synthetic Minecraft texture wrappers. The live Cubism rendering loop and multi-view hardware still need device tests.

- The [guarded original](../../../closure/continuation/vulkan/face-original.log) counted 38 visible pixels in a view with 26 hidden pixels out of 64. It also detected that allocating face history had retired the immediate command buffer. The guard stopped before recording another draw into that buffer. Setup now creates the history before taking the command buffer and counts only stencil writes that block terrain.
- The [consecutive setup test](../../../closure/continuation/vulkan/face-reuse.log) found six write-after-read hazards. The next face reset the counter before its previous value had finished copying. A barrier on the four counter bytes now orders the reset after earlier writes and reads.
- The [corrected run](../../../closure/continuation/vulkan/face-final.log) passed 36 depth and stencil readbacks in both depth directions. Khronos synchronization validation recorded zero errors. This focused run used the changed compositor and setup shader over 2385215f. The [standard Vulkan test](../../tools/check-vulkan-compute.sh) includes the fixture and compiles the current source.

### Cropped depth targets

The [cropped view test](../../../closure/continuation/vulkan/scaled-1.log) reproduced a hidden pixel becoming visible after Voxy copied the first face from a 16 × 16 game target to an 8 × 8 depth history. Setup applied the crop a second time. It now looks up the same pixel in each depth texture using that texture’s dimensions. The [host resize control](../../../closure/continuation/vulkan/crop-before-0.log) also found that a fixed 17 × 11 viewport could retain a previous face when the game target alone changed to 31 × 11. Depth history now tracks both target sizes.

The isolated changes passed 72 depth and stencil readbacks per run at the [default offset](../../../closure/continuation/vulkan/crop-after-0.log) and with [one-pixel](../../../closure/continuation/vulkan/crop-after-1.log) and [48-pixel](../../../closure/continuation/vulkan/crop-after-48.log) debug shifts. Each run covered width-only, height-only and two-axis crops with forward and reversed depth. The three runs reported no validation errors. The tests use the source compositor and setup shader with supporting classes from 2385215f. The standard Vulkan runner includes the expanded test. To select a shifted check, set `JAVA_TOOL_OPTIONS="-Dvoxy.debugFaceMask=true -Dvoxy.debugFaceMaskOffset=1"` before running it.

### Packaged tests on 72e1391d

The [packaged face test](../../../closure/continuation/vulkan/face-package.sh) compiled the regression only, with the mod under test supplied by the JAR. Each of the [unshifted](../../../closure/continuation/vulkan/face-72e1391d-0.log), [one-pixel](../../../closure/continuation/vulkan/face-72e1391d-1.log) and [48-pixel](../../../closure/continuation/vulkan/face-72e1391d-48.log) runs passed 72 depth and stencil readbacks. All three runs used forward and reversed depth. The host width and height changed independently, including while the viewport stayed 17 × 11.

The [paired depth test](../../../closure/continuation/vulkan/draw-compare-72e1391d.log) exercises the write to Minecraft’s depth buffer for a pack that requests it. The [fixture](../../../closure/continuation/vulkan/DepthPaired.java) ran the packaged `VkCompositor.writePackDepth` and drew the original 26.3 `fullscreen2.vert` and `blit_texture_depth_cutout.frag` on OpenGL with color writes disabled. Both outputs matched independent expected values exactly. There were 24 combinations of extent, projection and depth direction, each drawn twice in succession. Across the 7,960 destination pixels, the draws updated 1,638 depths, skipped 720 near or far values, preserved 894 closer or equal depths, and left 4,708 pixels outside the viewport unchanged. All destination colors stayed intact. A [Vulkan-only control](../../../closure/continuation/vulkan/draw-72e1391d.log) also passed. No run reported a synchronization error.

These tests use local software drivers, synthetic camera matrices and borrowed texture handles. They verify the setup and depth passes. Actual Iris pass selection and live game rendering remain open. Run the [paired comparison](../../../closure/continuation/vulkan/draw-compare.sh) and the packaged face checks from this checkout.

```bash
JAR="../closure/combined/voxy-26.4-72e1391d.jar"
bash ../closure/continuation/vulkan/draw-compare.sh "$JAR"
bash ../closure/continuation/vulkan/face-package.sh "$JAR"
VOXY_DEBUG_FACE=true VOXY_DEBUG_OFFSET=1 bash ../closure/continuation/vulkan/face-package.sh "$JAR"
VOXY_DEBUG_FACE=true VOXY_DEBUG_OFFSET=48 bash ../closure/continuation/vulkan/face-package.sh "$JAR"
```

## Recovery from a failed color format change

The compositor keeps one color and depth format key for its composite, canopy and rain pipelines. In the [original 72e1391d test](../../../closure/continuation/vulkan/fail-pipeline.log), the fixture switched from RGBA8 to BGRA8 and injected an exception before creating each of the three replacement stages in turn. Returning to RGBA8 then selected a broken cache entry. Across three runs, six slots held retired or missing pipelines and three held pipelines for the wrong format. The test checked each slot before any bind.

The compositor now constructs the entire replacement before releasing the old set. If a later stage fails, it releases the unfinished set and propagates the failure. The two single-stage depth pipelines and the tile buffer also allocate their replacements first. The [same three injected failures](../../../closure/continuation/vulkan/fail-pipeline-fixed.log) preserved all nine original slot checks. All three retries succeeded. A [separate regression](../../../closure/continuation/vulkan/rollback-fixed.log) changed formats repeatedly within one compositor, confirmed cleanup after partial creation and released all nine real pipelines. Both revised SwiftShader runs had zero synchronization validation errors. The tests simulated pipeline creation failures without exhausting device memory. They did not induce allocation failures in the depth or tile paths.

The [failure probe](../../../closure/continuation/vulkan/fail-pipeline.sh) compiles the original or revised compositor over the 72e1391d JAR. The first command below reproduces the expected assertion failure. The last command runs the regression compiled over the revised compositor. The standard Vulkan suite exercises the regression with the current source.

```bash
JAR="../closure/combined/voxy-26.4-72e1391d.jar"
bash ../closure/continuation/vulkan/fail-pipeline.sh "$JAR" original
bash ../closure/continuation/vulkan/fail-pipeline.sh "$JAR" fixed
OVERLAY=true bash ../closure/continuation/vulkan/check-compositor.sh "$JAR"
```

## Hi-Z diagnostic recovery

The optional `-Dvoxy.hizCompare=true` check also released a reference pyramid before it could replace it. A [failure injected](../../../closure/continuation/vulkan/hiz-original.log) during a resize from 128 × 128 to 256 × 256 left the old dimensions tied to a retired image. The [revised check](../../../closure/continuation/vulkan/hiz-fixed.log) retained the old image when the allocation failed and replaced it on retry. The test inspected the reference before dispatch and reported zero validation errors. The regular depth pyramid already allocated its replacement first.

The [local probe](../../../closure/continuation/vulkan/hiz-test.sh) uses real images on SwiftShader. From the isolated checkout, run `bash ../closure/continuation/vulkan/hiz-test.sh ../closure/combined/voxy-26.4-72e1391d.jar original` to trigger the original assertion and replace `original` with `fixed` to run the revised check. The probe compiles the selected version of the reference check over the earlier JAR.

## Native checks still required

Use the same version of this candidate on desktop Vulkan and MoltenVK. Exercise Iris absent, shaders off, active packs, late fallback and recovery. Check live menu and debug output, resized targets, independent eyes, the first populated frame, fast turns, reload, world shutdown and recording with a busy host submission. Compare visible terrain and depth with upstream desktop GL captures. Measure the cost of extra empty commands, geometry pressure, subgroup selection and frame times on native devices. A dual-source-capable device and a matching shader are needed for the remaining positive blend check.
