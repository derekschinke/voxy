# Vulkan and MoltenVK checks for 26.4

The shared Vulkan path passed isolated compute and reverse-Z drawing tests on SwiftShader. **In-game Vulkan and MoltenVK parity remains open** with Iris absent, installed with shaders off, and active. The upstream 26.3 reference uses OpenGL. The feature IDs below describe behavior to compare across backends.

See the [M1 Max run](native.md) for three completed MoltenVK game tests at c88e9a2a. The trials confirmed draw submission and inspected the ridge at three distances in the sequence. Desktop Vulkan, validation layers in game and quantitative parity remain open.

## Results and scope

Logs are under `../verification-26.4/parity-implementation` relative to the repository root. The tests cover changes from fork commit `dfcd3742`, including the follow-up for partial pipeline creation.

| Feature IDs | Changes and evidence |
| --- | --- |
| re02, ir21, ir22 | `d4572e7a` maps all 19 parsed blend factors. `VulkanParityTest` checks color and alpha slots, missing independent or dual-source blending, and target size limits. A larger attachment can cover a smaller viewport. Unsupported pack outputs fall back to late composition. SwiftShader exposed independent blending and zero dual-source attachments. Actual dual-source output still needs a capable device and pack. |
| co37, re20 | `a398fd24` applies the geometry override to Vulkan. Java checks include malformed values, oversized requests and a 512 MiB device limit. |
| re23, re30–32 | `b6e060e5` bounds queue reservations and draw slices. `2506e93f` exercises real preparation, command generation, prefix sums and translucent sorting on batches of 1, 4, 8 and 128 sections. Small adjacent slices of 8, 7 and 5 commands expose overflow. Readbacks check count bits above 16 with groups of 65,538 and 65,539 quads. Production-scale saturation and issuing the generated indirect draws remain untested. |
| co33–34, re47–48 | `40fb311e` adds asynchronous per-level counters and frame and translucency timing. Tests check generated counters, array decoding and pending or missing timing labels. The overlay and timestamp accuracy need a live session. |
| re03, re09–10, re22 | `d74d937b`, `b164115d` and `c879a00a` protect in-flight descriptors, stage transfers, roll back partial image groups, and keep borrowed Iris targets local to a draw. Java exercises 800,000 descriptor acquisitions with simulated handles and rejects reuse of 1,024 outstanding sets. The native run cycles real allocations and copies. It does not simulate a stalled Minecraft submission or force a driver allocation failure. |

A valid opaque-only patch can request a translucent blend the device rejects after the opaque pipeline already exists. The renderer used to release the absent default water pipelines during fallback. `VkTerrainPipelines` now disposes only created handles and invalidates the cache key before a rebuild. `VulkanParityTest` exercised the real blend rejection with simulated handles, a same-format late rebuild, a second partial failure, retry and repeated shutdown. All 17 handles were released once. See `vulkan-fallback.log`.

The runs in `vulkan-attachment-validation.log` and `vulkan-fallback-validation.log` used an isolated Vulkan 1.2 device and the Khronos synchronization validation layer. Four contexts completed 512 queue dispatches and image lifecycles, four draw-generation batches and 24 dynamic rendering scopes. Each context cleared an 8×8 target, drew a near triangle, ran a depth-only scope and attempted farther triangles in terrain and Iris-style layouts. RGBA8 stayed green and D32 stayed at 0.5. The run ended with zero tracked buffers and zero validation errors.

The same attachment fixture passed before the explicit region barriers. Treat the barriers as preventive. A temporary negative control inserted consecutive unsynchronized writes to one buffer. The callback caught the conflict and failed the run in `vulkan-attachment-negative-control.log`. The injected writes are absent from the committed test.

The initial game launch in `runtime/baseline-vk/client.log` stopped at SDL display discovery. With a software Vulkan driver, `runtime/swift-base/client.log` reached Minecraft's device selection and failed its vertex attribute divisor and shader draw parameter requirements. SwiftShader also reported no shaderInt64 or counted draws. The isolated fixture avoids those requirements.

## Reproduction

Use JDK 25 and the matching cached 26.4 dependencies. The registered Gradle task is `checkVulkanParity`. The local run compiled the Java checks directly. The following commands run from the repository root with Bash, glslangValidator and spirv-val on PATH.

```bash
kit=../verification-26.4/parity-implementation/Voxy-evidence
out=$(mktemp -d)
cp=$(python3 "$kit/classpath.py")
find src/main/java src/dhTest/java -name '*.java' > "$out/sources"
javac --release 25 -encoding UTF-8 -proc:none -cp "$cp" -d "$out" @"$out/sources"
java --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true \
  -cp "$out:$PWD/src/main/resources:$cp" me.cortex.voxy.client.core.vk.render.VulkanParityTest
python3 tools/check-lod-compute.py
```

See `vulkan-parity.log` and `vulkan-lod-variants.log` for the Java pass and 12 validated GL and Vulkan shader variants. The optional graphics test requires a graphics and compute queue, matching LWJGL natives and a Vulkan loader. The local macOS run used the following existing software driver and Homebrew paths. Other systems can select their own installed driver, loader and layer.

```bash
export VK_DRIVER_FILES="/Applications/Google Chrome.app/Contents/Frameworks/Google Chrome Framework.framework/Versions/Current/Libraries/vk_swiftshader_icd.json"
export VOXY_VULKAN_LIBRARY=/opt/homebrew/lib/libvulkan.1.dylib
export VK_LAYER_PATH=/opt/homebrew/share/vulkan/explicit_layer.d
export VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation
bash tools/check-vulkan-compute.sh "$kit"
```

Check for four dynamic rendering passes in the output. Devices without dynamic rendering skip those checks.

## Resource assumptions

These are payload estimates using 1 MiB = 1,048,576 bytes. Driver padding, compression, extra views, deferred destruction and concurrent viewports affect residency. Resize can retain old and replacement images together. The figures omit Minecraft and Iris allocations, node storage, models and optional probes.

| Allocation | Size or calculation |
| --- | --- |
| Transfer streams | Production reserves 64 MiB upload and 32 MiB download. The fixture uses 64 KiB each. Atlas readback separately allocates four bytes per mip pixel in staging plus a Java int array of the same payload. |
| Geometry | Default 2,048 MiB. `voxy.geometryBufferSizeOverrideMB` accepts positive MiB, bounded to 256–4,095 and then capped by the storage buffer range. Allocation failures halve the request toward 256 MiB. A smaller device cap takes precedence. Metadata for 1,048,576 sections costs 32 MiB. |
| Per viewport | 400,000 opaque, 100,000 translucent and 100,000 temporal commands at 20 bytes each. With counts, position scratch, lookup and visibility, the five buffers total 20,195,332 bytes. |
| Render images | At 1920×1080, two RGBA8 images, D32 bounds and an assumed eight bytes per D32S8 pixel total 39.55 MiB. The R32 depth pyramid starts at 1024×1024 and adds about 5.33 MiB. Optional opaque depth adds 7.91 MiB. Two Iris depth exports add 15.82 MiB at that scale. |
| Capture | Column bounds cost eight bytes per ready column per included vertical section. The separate two-image face mask ring, when used, adds about 31.64 MiB at 1920×1080 under the same D32S8 assumption. |

## Remaining differences

- **Jitter, re29 and ir19.** Early Iris terrain applies the pack shift in `VkPackLighting`. Bounds, traversal and raster culling lack the matching uniform and shader hooks. Raster movement uses clip coordinates while traversal offsets normalized screen bounds. A common offset without conversion risks rejecting visible silhouettes. Compare moving edges with jitter on and off over a complete pack sequence, including scaled viewports.
- **Capture, in43 and re36.** Flawless Frames requests two quiet batches with a 512-batch limit and a three-second elapsed-time check. A host command buffer can still be open. Waiting on its unsubmitted fence could stall the render thread, so preparation may skip and warn. Compare the first frame after teleport against a settled frame with multiple capture consumers and an open submission.
- **Subgroups, re34.** The default remains 32-thread traversal, shared-memory prefix sums and per-level depth reduction. Use `-Dvoxy.vkSubgroupScan=true` to test only translucent sorting. The optional scan requires compute-stage basic and arithmetic operations, a subgroup width of 4, 8, 16, 32, 64 or 128, and support for 256 invocations on the X axis. Missing capabilities select shared memory. The compact shader covers the same 1,024 entries on a 128-thread workgroup. The compute fixture compares each supported variant against 20 CPU scans and checks the adjacent words used for command data. Set `JAVA_TOOL_OPTIONS=-Dvoxy.vkSubgroupScan=true` for the script to also exercise the selected variant between command generation and translucent sorting. SwiftShader passed at width four with synchronization validation. Check native Vulkan and MoltenVK output and timing before changing defaults.
- **Depth reduction experiment.** The opt-in shader uses compute-stage basic and shuffle operations with at least four lanes, 256 threads, 1,024 shared bytes and six storage images. Narrow targets use per-level reduction. The compute fixture compares all mip texels for both depth directions at four changing sizes. On four-lane SwiftShader, six eligible builds and two narrow fallback builds matched the CPU. Compare every mip using `-Dvoxy.hizCompare=true` with and without `-Dvoxy.hizSubgroup=true` on capable devices, including odd viewport sizes. That flag tests only depth reduction. Verify traversal coverage separately before changing defaults.
- **Traversal workgroups.** Use `-Dvoxy.vkTraversal64=true` to test a 64-thread group on 32-lane and 64-lane compute devices with sufficient limits. Other devices keep 32 threads. The queue fixture exercises both workgroup sizes regardless of device subgroup width. Confirm visible coverage and timing in game before selecting a larger group by default.
- **Indirect counts, re32.** The fallback zeros stale commands and splits draws at the enabled device limit. Until the first count readback its budget is zero. Subsequent budgets use 1.5 times the previous count plus 1,024 opaque or 256 temporal or translucent slots, capped by each pass. Sudden changes can exceed that budget. Measure first-frame and fast-turn coverage against counted draws.
