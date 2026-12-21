# Vulkan terrain and upload checks

These checks extend the [Vulkan fixtures](vulkan-checks.md) for re22, re30–32 and mo13–14. They ran with Java 25, SwiftShader and Khronos synchronization validation.

## Findings

| Scenario | Correction | Evidence per configuration |
| --- | --- | --- |
| Two eyes share one geometry heap. One eye can replace quads at an offset still referenced by another eye's previous draw list. | Store the heap revision with each viewport's commands. On a mismatch, rebuild and render the current opaque list. The temporal pass alone omits previously visible sections. | Two production viewports alternated 32 replacements at the same offset, with unchanged section count. The test read back the actual GPU copies and checked invalidation through eviction. |
| Model uploads recorded after the upload stream's tick could remain allocated for another frame. | Tag model and geometry uploads together after the last producer. | A one-allocation upload stream remained unavailable while its host buffer was open and became reusable immediately after its fence retired. |
| An initial fluid bake and its first animated frame can write one atlas tile in the same batch. | Order overlapping image writes with a transfer barrier. Distinct tiles share a batch. | The [pre-fix run](../../../closure/terrain/vulkan/pre-atlas-order.log) reported 10 write-after-write errors despite correct pixels. With the barrier, all 261,120 readback bytes matched across 16 batches, two adjacent tiles and four mip levels. |
| A model batch could overrun staging midway through a model or biome table. | Preflight the aligned sizes before dequeueing. Keep a quarter of the arena available for traversal when the item fits within the remaining budget. Delay new geometry during deferral. | The atlas fixture reached a constrained staging limit, filled the reserved space with a subsequent allocation and confirmed recovery. A separate [Java queue check](../../../closure/terrain/vulkan/parity.log) processed 8,192 synthetic items in 1,171 ordered batches with pressure and a capture cutoff. Each item was released once. |

Both [default](../../../closure/terrain/vulkan/gpu-false.log) and [opt-in](../../../closure/terrain/vulkan/gpu-true.log) runs finished with zero validation errors and zero tracked live buffers. The viewport fixture checks geometry ownership and offsets. It does not exercise the Vivecraft runtime, compare eye images, or measure physical device performance. The 8,192-item test uses a small synthetic staging budget. The atlas fixture uses a 96 × 32 image, actual Vulkan copies and the production model store.

## Rerun

From the source worktree on the verification Mac, run `bash ../closure/terrain/vulkan/verify.sh`. This [local runner](../../../closure/terrain/vulkan/verify.sh) uses the cached classpath, the Chrome SwiftShader ICD and the Homebrew Vulkan loader. The [portable script rerun](../../../closure/terrain/vulkan/rerun.log) also passed with the default flags. On a different host, configure the classpath, ICD and validation layer per [Vulkan verification](vulkan.md), then run `bash tools/check-vulkan-compute.sh`.
