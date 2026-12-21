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

## Native checks still required

Use the same version of this candidate on desktop Vulkan and MoltenVK. Exercise Iris absent, shaders off, active packs, late fallback and recovery. Check live menu and debug output, resized targets, independent eyes, the first populated frame, fast turns, reload, world shutdown and recording with a busy host submission. Compare visible terrain and depth with upstream desktop GL captures. Measure the cost of extra empty commands, geometry pressure, subgroup selection and frame times on native devices. A dual-source-capable device and a matching shader are needed for the remaining positive blend check.
