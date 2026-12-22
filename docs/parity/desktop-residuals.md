# Desktop OpenGL differences after the upstream rendering preset

The 26.4 desktop comparison still has visible differences in individual pixels. A repeatable water geometry error explained seven of the original thirteen large differences at two chunks. The [rendering change](../../src/main/resources/assets/voxy/shaders/lod/quad_util.glsl) in `1d0c0766` corrects those seven. Two others come from extra faces the port intentionally draws behind leaves at loaded chunk boundaries.

## What the test covers

The [paired route](../../../closure/combined/reference/paired.steps) uses a disposable copy of one world, Sodium, no Iris and one stationary camera. The camera visits render distances of 8, 2 and 8 chunks, with 329, 49 and 329 chunks loaded. Each screenshot has 409,920 pixels. A large difference means at least one RGB channel changed by **more than 32** on a scale of 0 to 255. Smaller changes are included in the mean absolute error in each CSV.

The [control setup](reference-comparison.md#controls) explains the limitations of the two 26.3 references. One uses the original JAR with a 512 MiB geometry buffer, larger than the reported shader storage block limit. The other uses a 128 MiB buffer with only the cleanup threshold changed. Both required diagnostic Mesa version overrides. Each control ran twice. The 26.4 desktop renderer used Mesa 23.3.1 llvmpipe, GL 4.5, a 128 MiB buffer and `-Dvoxy.upstreamRendering=true` without a version override. These tests cover the MDIC renderer. Native hardware, movement, shader packs, GL 4.1 and Vulkan need separate evidence.

## Isolated trials

Each cell gives the large difference count against the first 512 MiB control, followed by the count against the first 128 MiB control.

| 26.4 build or diagnostic | Initial 8 | 2 | Restored 8 |
| --- | ---: | ---: | ---: |
| [Packaged 307d50e0](../../../closure/comparison/fork-307d50e0-policy.csv) | 20 / 17 | 13 / 13 | 9 / 7 |
| [Full-resolution fluid geometry experiment](../../../closure/continuation/reference/residuals/near.csv) | 14 / 12 | 6 / 6 | 3 / 6 |
| [Fluid geometry and sorting together](../../../closure/continuation/reference/residuals/aligned.csv) | 9 / 7 | 6 / 6 | 6 / 0 |
| [Diagnostic omitting the faces behind leaves](../../../closure/continuation/reference/residuals/diagnostic.csv) | 16 / 11 | 4 / 4 | 5 / 3 |

The last three runs used isolated overlays on `307d50e0`. Their JARs retain the original revision marker. The [runner](../../../closure/continuation/reference/residuals/probe.py) checks the actual hash, paired input manifest, camera, distances, buffer allocation, chunk counts and clean exit. [The patch](../../../closure/continuation/reference/residuals/fluid.patch) aligns the drawn and sorted planes of full-resolution translucent fluids on desktop GL under the comparison preset. It retains fluid sampling attributes, opaque fluid handling, coarser levels and the default rendering policy.

### Repeatability and water

Across [all twelve pairings](../../../closure/continuation/reference/residuals/counts.csv) of four controls with the earlier AO experiment and the two packaged policy runs, the same thirteen pixels exceeded 32 at two chunks. No two runs in either group differed by that much at two chunks. The [pixel list](../../../closure/continuation/reference/residuals/pixels.csv) places seven at the riverbank. The earlier port dropped the surface by a fixed amount and drew the sides to the cell boundary. The upstream renderer used the face depth and bounds stored in the model. Applying those bounds removed all seven differences against every control.

At eight chunks the four previously consistent riverbank differences also disappeared. The four controls differed among themselves by 2 to 15 pixels initially and 0 to 7 after restoration. Initial and restored counts therefore need to be interpreted alongside [per-pixel repeat data](../../../closure/continuation/reference/residuals/trial-pixels.csv). Some individual comparisons still exceed those ranges. A zero count in one comparison does not imply equal screenshots.

### Leaves and plants

[Estimated first occupied cells](../../../closure/continuation/reference/residuals/rays.log) use the archived cell dumps, a 77° vertical field of view and a 1.62-block eye offset. These estimates cannot identify the final visible fragment through a cutout. The [individual pixel readings](../../../closure/continuation/reference/residuals/probes.csv) test two different explanations.

- Omitting only the extra opaque faces in [RenderDataFactory](../../src/main/java/me/cortex/voxy/client/core/rendering/building/RenderDataFactory.java) restored both birch pixels at (311, 377) and (52, 442) to their exact 26.3 values. The rays pass close to block edges on the x = 48 and z = 64 chunk planes. The added faces keep the far terrain visible through holes in the last loaded leaves. Retaining this protection takes priority over reproducing those two upstream pixel values.
- The other four pixels remained unchanged when the extra faces were removed. Three rays first enter short grass and one enters the upper half of a rose bush. Earlier changes to filtered mip colors also left these values unchanged. [Thirty selected Minecraft resources](../../../closure/continuation/reference/residuals/assets.csv) matched byte for byte. The [26.3](../../../closure/continuation/gl41/bake-probe/baked-26.3.txt) and [26.4](../../../closure/continuation/reference/residuals/baked-26.4.txt) face reports count 122 and 121 written texels per vertical short-grass face respectively. The rose bush counts, bounds and depths agree. A matching count alone cannot prove identical coverage.

### Texture coordinates

[An isolated rasterizer test](../../../closure/continuation/reference/residuals/Texels.java) uses the same sprite at 128 horizontal offsets in a 2,048-texel-wide atlas. With a 14.4-texel-wide projected quad, two output columns sample exactly on source texel boundaries in ideal arithmetic. With the original absolute floating-point interpolation, the [measured count](../../../closure/continuation/reference/residuals/texels.log) for short grass ranges from 120 to 125 as the sprite moves, even though its texture and geometry stay fixed. This test isolates a source of variation. It does not reconstruct the exact atlas placement in either game.

A [first experiment](../../../closure/continuation/reference/residuals/atlas.csv) evaluated the texture coordinate relative to one triangle vertex before choosing the texel. Applying that to all opaque cutouts recovered the three grass pixels, but introduced another difference near a vine. [Five medium amethyst projections](../../../closure/continuation/reference/residuals/faces-atlas.csv) also stopped matching the original face reports. That experiment was rejected.

The [narrower patch](../../../closure/continuation/reference/residuals/projected-cutouts.patch), integrated in `5510a873`, uses relative interpolation only for tilted, tinted, alpha-tested opaque faces under desktop upstream cutout mode. The default sampling, axis-aligned faces, untinted surfaces, blended layers, UV-only passes and other renderers retain the original calculation. No block names or pack identifiers enter the decision.

| Trial | Initial 8 | 2 | Restored 8 |
| --- | ---: | ---: | ---: |
| [Packaged ef85c1b2 with the fluid change](../../../closure/comparison/fork-ef85c1b2-policy.csv) | 13 / 12 | 6 / 6 | 17 / 17 |
| [All opaque cutouts, rejected](../../../closure/continuation/reference/residuals/atlas.csv) | 15 / 13 | 4 / 4 | 14 / 13 |
| [Projected tint experiment on 1d5b0841](../../../closure/continuation/reference/residuals/tilted.csv) | 13 / 10 | 3 / 3 | 6 / 1 |

The additional experiments recorded model face summaries before deduplication. The [narrow comparison](../../../closure/continuation/reference/residuals/faces-tilted.csv) covers 251 block states common to all three face reports. The short-grass count recovered to 122 without changing its bounds or depth. The only other changes between 26.4 runs were three untinted seagrass states. Each of those animated states produced multiple face summaries within a single run. They do not use the new interpolation. The [standalone regression](../../../closure/continuation/reference/residuals/units.log) verified identical sampling at 128 atlas placements for the tilted tint fixture, unchanged results for flat, untinted, blended and UV-only fixtures, and the existing model sampling tests.

The [three remaining differences](../../../closure/continuation/reference/residuals/tilted-pixels.csv) in the two-chunk experiment were present against all four 26.3 controls. Two are the retained leaf protection described above. One is at (456, 454), where the ray first enters a rose bush and the largest channel change is 33. In a [separate rose sprite test](../../../closure/continuation/reference/residuals/rose.log), 91 horizontal atlas placements gave the same 80 covered texels by count but produced three different coverage masks for one triangle winding. The exact in-game masks were not captured, so the cause of that last difference remains unconfirmed. The [short-view pixel history](../../../closure/continuation/reference/residuals/probes-final.csv) shows the exact RGB values. In the comparison with the original 512 MiB JAR, 1,928 pixels differed by at least one level and the mean absolute channel error was 0.014282. Those figures describe the instrumented run only.

## Reproducing the measurements

The local [evidence directory](../../../closure/continuation/reference/residuals/) contains the archived captures, manifests, experimental JARs and measurement programs. From that directory, Java 25 can recalculate the earlier baseline, the fluid trials and the projected tint experiment using `java Residuals.java`, `java Trial.java` and `java Tilted.java`. Each saves SHA-256 hashes for the images and block dumps it consumed. Run `python3 faces.py` to compare the recorded bake summaries. These checks require no new game launches. The existing [comparison procedure](reference-comparison.md) describes the game inputs and separate 26.3 controls.
