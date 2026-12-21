# Geometry recovery under pressure

The desktop OpenGL, Vulkan and MoltenVK renderers share the worker tested here. OpenGL 4.1 has a [separate terrain cache](terrain-checks.md). These checks cover re15, re16, re18 through re22 and the eviction portion of x12.

## Reproduced stalls

The [before run](../../../closure/pressure/before.log) and [fixed run](../../../closure/pressure/pressure.log) used the same Java 25 worker fixture. It starts the real node thread, sends synthetic meshes through its queue, checks CPU staging ranges and consumes each published batch on a second thread. Test doubles supply the mesh source and the graphics device.

| Scenario | Before | After |
| --- | --- | --- |
| Request 336 roots of 256 KiB each in a 128 MiB store | All 336 meshes arrived. The worker published 322 roots and still reported work after five seconds. | The worker published all 336 roots, accounting for 84 MiB. Removing them returned usage to zero. |
| Fill four section IDs, request a fifth root, wait for two failures and unload another root | The worker went idle with three roots and six generated meshes. The missing root never received the free ID. | A seventh generation restored the fourth root without a world edit. The cleaner saw the blocked request while the worker waited, then cleared the signal. |

## Recovery rules

When a batch starts with 50,000,000 bytes or less free, the worker processes up to 16 results. This lets stale jobs, empty updates and missing parents pass through the queue. The normal limit is 300 results. Both paths stop taking more results after the batch reaches 1,000 KiB of mesh data.

A rejected mesh releases its native buffer. The worker keeps one position key per blocked watch and dispatches at most 64 retries concurrently. A release or a 250 ms deadline triggers the first retry. After another failure the key waits for a release. An in-place shrink or a freed section ID counts as a release. Unwatching the position or successfully publishing a newer mesh cancels its pending retry. An upload larger than the whole store waits for a new world update.

When the store is full and a missing parent must replace leaf children, the worker checks the ranges for up to eight children before releasing any. It can combine adjacent children and free gaps. An unrelated allocation ends the contiguous range. If the parent cannot fit, existing children and their pending uploads remain intact. The worker owns the allocator throughout this check and replacement.

## Additional checks

The [regression log](../../../closure/pressure/pressure.log) covers the cases below. [Five additional runs](../../../closure/pressure/repeat.log) of the worker and node fixtures also passed.

- A 128 MiB store with 84 MiB occupied drained 16 stale jobs, restored a missing parent, retired its child and accepted an empty update.
- At full capacity, a three-slot parent replaced adjacent one-slot and two-slot children. With a live allocation between those children the three-slot attempt preserved all uploads. A smaller parent then succeeded.
- Of 131 rejected first loads, three were cancelled at different stages. All 128 remaining roots recovered after an in-place shrink. A twice-rejected child also recovered on an unrelated unload.
- All 512 replacement cycles passed, including 256 that needed a release after a second rejection. Tracked native buffer count and byte deltas were zero.
- A separate occupancy bitmap agreed with 5,330 sibling admission checks, including 2,665 expected denials. The original 12,000 randomized geometry operations still produced 7,712 expected capacity rejections and zero final resident bytes.

## Reproduction and limits

From the isolated source directory run `bash ../closure/pressure/verify.sh`. The [local script](../../../closure/pressure/verify.sh) uses the recorded Minecraft 26.4 classpath and Java 25. The [negative control](../../../closure/pressure/before.sh) uses saved source copies from immediately before these pressure fixes. The worker and allocator fixtures also run through the Gradle tasks `checkEmptyNodes` and `checkSparseGeometry`.

The test deliberately submits an impossible mesh, which produces a capacity warning. It exercises CPU-side allocation, staging, watch lifetime and publication. Native device memory exhaustion, GPU transfer timing and visible terrain coverage under sustained pressure still require renderer runs on the target hardware.
