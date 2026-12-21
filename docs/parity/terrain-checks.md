# Terrain and geometry checks

The negative runs used candidate `0d0ace88`. The positive runs compiled the shared working tree with Java 25. The camera tests here exercise the CPU decision on generated boxes, while the Mesa tests execute actual GL commands. Neither supplies a matched Minecraft 26.3 reference frame.

## Results

| Features and paths | Defect or risk | Evidence after the change |
| --- | --- | --- |
| re07, re25, re29, mo05–12 on GL 4.1 | The CPU tested an unshifted cube against the pack near plane. The built-in vertex path has a closer near plane, and packed baked offsets can extend outside the cube. | [50,000 projection cases](../../../closure/terrain/Gl41TerrainTest.log) included 25,659 visible controls. The prior unpadded test rejected 636 of those. The new test rejected zero visible controls and 10,540 other boxes. |
| in27, re26–28 on CPU and streamed paths | [An unload followed by a same-frame reload](../../../closure/terrain/reload-before.log) could erase the new section. | Both paths now apply the queued unload before accepting replacement sections in the same column. [2,048 signed-column tests](../../../closure/terrain/Gl41TerrainTest.log) retained the newly loaded section and removed the stale heights. |
| co10, re11, re16 on GL 4.1 | Queue pressure, oversized mesh starvation and gaps across the loaded boundary | [10,000 weighted producer and consumer handoffs](../../../closure/terrain/Gl41TerrainTest.log) completed with zero queued and resident bytes. A 64 MiB result progressed alone through the 32 MiB queue. The terrain regression repeated 247 distance settings, 126,464 boundary probes, 6,144 edge steps and 32 tall-world selections. |
| re20–22, x12 on desktop GL, Vulkan and MoltenVK | [A rejected replacement](../../../closure/terrain/pressure-before.log) freed the earlier mesh and left an allocated ID without metadata. | Admission now checks free space, neighboring gaps and the unallocated tail before removing a resident mesh. [The 31-slot occupancy oracle](../../../closure/terrain/SparseGeometryTest.log) verified 12,000 randomized operations including 7,712 expected capacity rejections. Final storage and native buffer deltas were zero. |
| re16, re18–21 on desktop GL, Vulkan and MoltenVK | Fragmented storage could reject a contiguous mesh despite sufficient total free bytes. The exception could terminate the node worker. | [512 multi-frame cycles](../../../closure/terrain/EmptyNodeTest.log) covered 256 successful replacements after release and 256 timed retries with no available space. Tests checked metadata, unrelated jobs, an oversized update, an unload while waiting, node integrity and zero final native buffer delta. |
| re03, re10, re20, re22, x18 on desktop GL | [Invalid extents leaked metadata and a buffer fill changed host pixel unpack state](../../../closure/terrain/desktop-before.log). | [Mesa GL 4.5](../../../closure/terrain/combined-gl45.log) passed misaligned-buffer rollback, a nonzero fill readback with row and pixel skips and byte swapping, plus 16 owned and borrowed allocation cycles. Driver memory polling applies only to owned stores with at least 1 MiB committed. |
| re22, re24, re37 on GL 4.1 | A failed buffer allocation could displace a resident mesh. Depth culling and buffer lifetime also needed regression checks. | New uploads verify buffer size before replacement. [HiZ off](../../../closure/terrain/combined-gl41-false.log) and [HiZ on](../../../closure/terrain/combined-gl41-true.log) each covered 128 mesh uploads, byte-for-byte readbacks and retirements, 9,138 depth texels and 96 image comparisons. Neither test forced a real GPU allocation failure. |
| mo13, mo14, mo23 on GL 4.1 | An atlas animation must update the sprite without rebuilding the slab mesh or changing its UVs. | The synthetic atlas fixture cycled opaque, translucent and clear frames at 16, 64 and 256 pixels with nearest and mip filtering. [GL 4.1](../../../closure/terrain/animated-gl41-false.log), [GL 4.1 with HiZ](../../../closure/terrain/animated-gl41-true.log) and [GL 4.5](../../../closure/terrain/animated-gl45.log) each completed three batches of 48 updates. All 432 readbacks retained the expected silhouette and blend within one color level. |

The projection fixture uses a 0.1-block near threshold for ordinary terrain and 16 blocks for shifted terrain. It includes normalized displacements up to 0.003 and deliberately large stress values up to 0.35. The CPU leaves depth clipping to the GPU and pads block-scale boxes for baked vertices. When a pack provides an arbitrary GLSL shift with no known bound, the CPU retains the behind-camera and inner-radius tests and leaves side clipping to the GPU. This can increase submissions. Native frame-time measurements remain necessary.

The [shared worker pressure checks](pressure-checks.md) supersede the initial retry test above. The worker frees rejected buffers and tracks blocked positions until their watches end or a fresh upload succeeds. It limits concurrent retries to 64. A second failure waits for capacity to become available, including when the original request was a first load. The tests use CPU storage and staging with a simulated graphics device.

## Shared desktop GL edge artifact

A dark strip appeared where distant terrain met the loaded deck in a [two-chunk capture](../../../closure/shaders/far-false/screenshots/check-off2.png) taken 20 frames after a renderer rebuild. In that image all 1,260 pixels in the rectangle x 430–513, y 248–262 had luminance below 40 on a 0–255 scale.

The [26.3 control](../../../closure/terrain/seam/reference/run.json) and [26.4 candidate](../../../closure/terrain/seam/baseline/client.log) used separate copies of the same 26.3 fixture, a 128 MiB geometry limit and no Iris. The control used the [test-only eviction threshold adjustment](../../../closure/comparison/cleaner-only.diff). Both versions had [zero dark pixels](../../../closure/terrain/seam/report.csv) in all five views at 8, 2, 2, 3 and 8 chunks. Mean luminance in the two-chunk region was 128.42 on both. A separate 26.4 run on the original cached world also cleared the strip after refinement.

The [early-frame trace](../../../closure/terrain/seam/columns.csv) used a diagnostic shader to show detail level, face and skylight. The [intermediate view](../../../closure/terrain/seam/trace/screenshots/check-e12.png) exposed an unlit downward face at x 470, y 258–262. The [next view](../../../closure/terrain/seam/trace/screenshots/check-e16.png) showed the fully detailed top in its place. Coarse cells raise the top surface, so its intersection with the viewing ray can fall inside the loaded chunk boundary while the underside still passes the depth test.

The [offscreen check](../../../closure/terrain/seam/mesa-edges.log) reproduced this behavior in both versions' original vertex and fragment shaders. All 48 paired outputs matched across three deck shapes, four detail levels, forward and reversed depth, and both clip ranges. On a continuous deck, the underside occupied 0, 6, 18 and 18 of 27 probe rows at levels 0 through 3. A test-only change to extend the depth test filled those rows, but also painted 18 unwanted rows at level 2 when the deck ended at the chunk edge. The production shader remains unchanged. This is a shared upstream limitation. The tests do not establish identical refinement timing on native hardware.

To repeat the focused comparison on the verification Mac, run `cd ../closure/terrain/seam && bash mesa.sh` from the source worktree. The [runner](../../../closure/terrain/seam/mesa.sh) uses the two recorded JARs, cached Java dependencies and OSMesa. The [fixture](../../../closure/terrain/seam/Seam.java) uses a synthetic scene and a vanilla stencil mask. Only the diagnostic variant named `fix` modifies shader text in memory.

## Reproduction

Use Java 25 with the verified Minecraft 26.4 dependency classpath in `VOXY_TEST_CP` and the absolute path to an OSMesa library supporting GL 4.5 in `OSMESA_LIB`. Start in this worktree. The two version overrides restrict Mesa to GL 4.1 and GLSL 410 for the compatibility runs. The desktop run uses the driver's default capabilities.

```bash
set -e
build=$(mktemp -d)
find src/main/java src/dhTest/java -name '*.java' > "$build/sources"
javac -J-Xmx1g -proc:none --release 25 -encoding UTF-8 -cp "$VOXY_TEST_CP" -d "$build" @"$build/sources"
args=(--enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true -cp "$build:$PWD/src/main/resources:$VOXY_TEST_CP")
core=me.cortex.voxy.client.core
for test in rendering.section.geometry.SparseGeometryTest rendering.hierachical.EmptyNodeTest \
            rendering.hierachical.ChildUpdateTest rendering.hierachical.DuplicateRequestTest \
            rendering.building.FlatWaterRegressionTest rendering.building.MeshCapacityTest Gl41TerrainTest
do
    java "${args[@]}" "$core.$test"
done
for mode in false true
do
    MESA_GL_VERSION_OVERRIDE=4.1 MESA_GLSL_VERSION_OVERRIDE=410 \
        java "${args[@]}" "-Dvoxy.gl41HiZ=$mode" "$core.Gl41OffscreenTest" "$OSMESA_LIB"
done
java "${args[@]}" "$core.Gl41OffscreenTest" "$OSMESA_LIB" --desktop
```

The GL 4.1 distance limit remains 512 chunks. Real sparse-page activation, the driver's retirement schedule, dense-world memory peaks, in-game resource-pack animation during camera motion, native Apple GL performance and matched upstream captures remain open. Weighted handoffs track sizes without allocating every synthetic payload.
