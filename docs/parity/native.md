# M1 Max verification and Apple OpenGL repair

**Keep the build in testing.** The native run on December 21, 2026 established that c88e9a2a works for the three MoltenVK camera checks and crashes on Apple OpenGL in all three Iris states. The replacement is 93c5ba1e. Its OpenGL upload and rendering tests passed on software GL. A native test of the replacement is required to close x21.

## Results from the Mac

The [build summary](../../../verification-26.4/parity-implementation/preflight-20261221-123209-ZtZiB7/summary.txt) records clean Gradle builds of [26.3 upstream](../../../verification-26.4/parity-implementation/preflight-20261221-123209-ZtZiB7/reference-26.3.log) and [26.4 fork](../../../verification-26.4/parity-implementation/preflight-20261221-123209-ZtZiB7/candidate-26.4.log). The standalone SDL test failed to load a portability library. The game itself loaded MoltenVK 1.4.2, identified the Apple M1 Max and reported positive terrain draws. The [runner](../../../verification-26.4/parity-implementation/mac-20261221-123209-46pgyt3a/results.json) marked preflight incomplete. [Independent log verification](../../../verification-26.4/parity-implementation/native-review/native-trials.csv) separates the probe from the six actual launches.

| Iris | Apple GL 4.1 result | MoltenVK result | Wall seconds | Peak RSS bytes |
| --- | --- | --- | ---: | ---: |
| Absent | [Coverage upload crash](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-opengl-bare/client.log) | [3 captures, clean exit](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-bare/client.log) | 42.31 | 2,994,241,536 |
| Installed, shaders off | [Coverage upload crash](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-opengl-off/client.log) | [3 captures, clean exit](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-off/client.log) | 36.16 | 2,879,832,064 |
| Unbound r5.10.1 | [Model upload crash](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-opengl-unbound/client.log) | [3 captures, clean exit](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-unbound/client.log) | 56.81 | 3,692,199,936 |

Times and process peak memory refer to the MoltenVK runs and include startup. Each test used a separate clone of the same verification save. No Apple OpenGL screenshot survived. The three JVM reports were hs_err_pid55931.log, hs_err_pid56086.log and hs_err_pid56268.log in the respective test game directories.

The [JAR comparison](../../../verification-26.4/parity-implementation/native-review/build-compare.txt) verified all 549 Java classes, 79 shaders, 15 nested libraries, mixin descriptors and other runtime resources at c88e9a2a. The Gradle JAR and tested offline JAR differ in ZIP details, license filename, manifest toolchain fields and JSON escaping. The parsed Fabric descriptors are identical. The native run used the offline package with SHA-256 beginning 1b042026. These results do not certify a later JAR.

## x21. Driver crash on both integer buffer uploads

All three native reports show SIGSEGV in Apple GLEngine at gleUpdateCtxDirtyStateForBufStampChange, through gleDirtyBufferObjectCurrentBindPoints and GL15C.glBufferData. Bare and shaders-off failed in Gl41Coverage.bind. Unbound failed in Gl41ModelTable.bind. The evidence identifies the common failing operation. It does not establish a defect inside Apple's implementation.

Commit 119e85ff added a regression test that fails the old integer-format check. Commit 93c5ba1e moves both lookups to 1024-wide integer 2D textures. The section bitset uses R32UI and each model entry uses RGBA32UI. Shader lookups recompute coordinates for each texel so a multi-texel model may cross a row. The table grows geometrically within its 16 MiB GPU budget, resends the prefix after growth, and uploads only the dirty rows otherwise. The GL path reserves two units and restores active textures, samplers, pixel unpack buffers, offsets, alignment and byte order.

The [GL 4.1 regression](../../../verification-26.4/parity-implementation/native-review/lookup.log) ran three times on Mesa. It checked signed and unsigned data, a model crossing row boundaries, remapping, slab blending, actual shader draws, section masking, unload and restoration of host bindings. The [build](../../../verification-26.4/parity-implementation/native-review/repair-build.log) and [rebuild](../../../verification-26.4/parity-implementation/native-review/repair-rebuild.log) passed 24 standalone programs and 12 compute shader variants and produced identical bytes.

The repaired JAR ran with [Iris absent](../../../verification-26.4/parity-implementation/runtime/repair-bare/client.log), [shaders off](../../../verification-26.4/parity-implementation/runtime/repair-off/client.log) and [Unbound](../../../verification-26.4/parity-implementation/runtime/repair-unbound/client.log) on an offscreen Mesa device. All three main runs submitted terrain and returned positive depth samples. The [bare](../../../verification-26.4/parity-implementation/native-review/repair-bare-delta.csv) and [Unbound](../../../verification-26.4/parity-implementation/native-review/repair-unbound-delta.csv) comparisons stayed within the image review thresholds. With shaders off, the [eight-chunk frame](../../../verification-26.4/parity-implementation/native-review/repair-off-delta.csv) and its [repeat](../../../verification-26.4/parity-implementation/native-review/repair-off-repeat-delta.csv) crossed the 1% pixel criterion at 1.0504% and 1.0585%. Over 97% of the changed pixels appeared in the lower-right coastal region. The two new frames differed from each other by only 0.0110% over 32. The original frame shows a gap in that area. The change cannot be attributed to the upload fix alone because mesh arrival varies. The [extended coast check](../../../verification-26.4/parity-implementation/native-review/repair-coast-region.csv) counted 1,454 bright blue pixels on the older frame, six in the repaired 16-frame view and zero after 32 and 64 frames. The 94 by 130 pixel region and color thresholds were chosen after inspection and are diagnostics only.

## x22. MoltenVK canopy transition

The stationary [Unbound eight-chunk](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-unbound/screenshots/check-ridge.png), [two-chunk](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-unbound/screenshots/check-short.png) and [restored](../../../verification-26.4/parity-implementation/runtime/mac-20261221-123209-46pgyt3a-vulkan-unbound/screenshots/check-restored.png) views show a distinct change in foliage shading and texture. The near-canopy mean absolute RGB change from eight to two was 16.34 on the 0 to 255 scale. Full-frame change was 6.20, dropping to 0.56 on return. The [measurements](../../../verification-26.4/parity-implementation/native-review/vulkan.csv) use retrospective regions. The [review](../../../verification-26.4/parity-implementation/native-review/vulkan.md) records the primitive-restart warnings, motion limits and unresolved cause. The runs did not use Vulkan validation layers.

## What remains

The [26.3 reference probe](../../../verification-26.4/parity-implementation/native-review/reference.md) shows why a successful build does not establish a runtime control. The upstream renderer emits GLSL 4.60. The available software device supports GLSL 4.50 and rejected two mandatory upstream shaders. Apple GL 4.1 also falls short. The upstream implementation explicitly rejects Vulkan. A genuine desktop GL 4.6 comparison with matching assets, native libraries and a disposable 26.3 fixture remains necessary.

On the test Mac, run the focused check from the project root. It verifies the repaired JAR hash and uses isolated test worlds. A crash stops the sequence. The full --run option rebuilds both revisions and tests all six Mac combinations.

```bash
cd verification-26.4/parity-implementation
python3 mac-release.py --retest
```
