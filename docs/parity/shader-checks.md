# Iris compatibility and water controls

**The near pool darkens because the tested shader pack fades colored shadows over the vanilla draw distance when Voxy is active.** The short-distance run with just that calculation disabled in a disposable copy recovered 45 of the missing 46 luma levels. The distributed shader pack and the mod retain the author's lighting choices. A separate difference in distant water remains open.

The [audit](../../../closure/shaders/audit.log) covers 24 pool captures, six Photon captures and a two-image material probe. Original runs use the [0d0ace88 package](../../../ordered/voxy-26.4-0d0ace88.jar.sha256), Iris 1.12.4 and Sodium 0.9.4 on Mesa llvmpipe. The data below includes controls that omit Voxy, instrument the renderer or change a temporary pack. All of these tests use disposable world copies. These are software results across two 26.4 rendering paths. Matching upstream 26.3 captures and native drivers remain unverified.

## Short-distance pool, ir25, ir29, ir30 and ir31

The [pool route](../../../ordered/pool-only.steps) places concrete, a pool and a shadow wall in the same world. The 854 × 480 camera is fixed at (0.5, 195, 0.5), yaw 0°, pitch 22°. The near sample covers x 277–307 and y 341–365 inclusive. Values are means of 0.2126 red + 0.7152 green + 0.0722 blue using 8-bit channels. See [all 72 measurements](../../../closure/shaders/readback.csv).

| Near pool under Unbound r5.10.1 | 8 chunks | 2 chunks | 3 chunks | Back to 8 |
| --- | ---: | ---: | ---: | ---: |
| [GL 4.1 terrain](../../../closure/shaders/pool-voxy/client.log) | 144.09 | 98.43 | 113.61 | 144.13 |
| [Desktop compute GL](../../../closure/shaders/pool-compute/client.log) | 144.09 | 102.13 | 113.81 | 144.67 |
| [Iris with Voxy absent](../../../closure/shaders/pool-vanilla/client.log) | 147.78 | 176.40 | 148.15 | 148.01 |
| [GL 4.1 with pack shadow fade disabled](../../../closure/shaders/pool-nofade/client.log) | 144.09 | 143.49 | 143.77 | 144.13 |
| [GL 4.1 with pack water reflections disabled](../../../closure/shaders/pool-noreflection/client.log) | 141.20 | 94.72 | 110.09 | 141.26 |
| GL 4.1 adjacent concrete, original pack | 172.39 | 172.62 | 172.75 | 172.96 |

The [two-chunk no-mod image](../../../closure/shaders/pool-vanilla/screenshots/check-pool2.png) shows thick border fog on the pool, so its high value includes fog. Three chunks give a clearer no-mod view. On GL 4.1, compare [the original](../../../closure/shaders/pool-voxy/screenshots/check-pool2.png) with [the shadow fade control](../../../closure/shaders/pool-nofade/screenshots/check-pool2.png). The [diagnostic script](../../../closure/shaders/diagnostic.py) changes only the fade in the pack's own shadow sampling function for that run. The fade ramps from 40% to 90% of the game's far-distance uniform in a shader branch enabled by Voxy or Distant Horizons. A separate control removed the final reflection mix in the pack's two water shaders. The [checker](../../../closure/shaders/audit.py) validates every ZIP member against the original, the game input hashes, requested cameras, active pack and completion logs.

A [readback probe](../../../closure/shaders/probe.py) sampled the scene immediately after both Voxy terrain passes. The loaded surface at (292, 353) stayed about 42.6 blocks away. At the captures, both Voxy depths were clear there. The incoming opaque color was already darker before Minecraft drew translucent water. At two chunks, disabling the pack's shadow fade raised near-pool luma from 98.43 to 143.49. Disabling reflections alone left it at 94.72. These controls explain the near-region change in this scene. No application-wide far-plane override, tint multiplier or shader-name check was introduced.

### Distant surface

At (348, 245), the [depth trace](../../../closure/shaders/pool-probe/client.log) changes from a loaded opaque surface at 70.24 blocks to Voxy opaque and water surfaces at 70.30 and 62.71 blocks. The [material probe](../../../closure/shaders/pool-channels/client.log) exports separate values in adjacent pixels on that patch. The pack received material 32000, upward face 1, full skylight, nonzero biome tint, opacity 0.625, reconstructed opaque distance near 70 and nonzero reflection with a Fresnel mix near 0.35. The adjacent values are quantized by the host color texture.

Under the original pack, the area x 337–359 and y 232–257 measured 113.02 on GL 4.1 and 141.53 on compute GL at two chunks. The two paths also differ in terrain detail, fog and shadow coverage beyond the loaded area. The near-surface fade control leaves the distant GL 4.1 sample at 113.19. The following tests isolate the distant passes using the updated renderer.

### Paired controls on f5b5abcd

The two renderer selections use the same OpenGL 4.5 software context on Mesa 23.3.1. “GL 4.1” identifies the CPU terrain path selected by `voxy.gl41=true`. The isolated GL 4.1 readback suite below separately limits the context version.

The [second route](../../../closure/shaders/far.steps) repeats the pool on the [combined build](../../../closure/combined/voxy-26.4-f5b5abcd.jar), SHA-256 `7ba4b764f5decda93c3fa46ef76fc21f833bd7f0b3ace7a83599bbd53d251575`. It then switches shaders off and returns to eight chunks. The [audit](../../../closure/shaders/far-audit.log) checked all eight captures, including the camera, loaded chunk count, renderer, active pack and input hashes. The table gives [mean luma](../../../closure/shaders/far-readback.csv) in the same distant pool area and on the wall at x 536–550, y 203–217.

| Scene | GL 4.1 water | Compute water | GL 4.1 wall | Compute wall |
| --- | ---: | ---: | ---: | ---: |
| Pack active at 8 chunks | 139.00 | 139.20 | 98.25 | 99.27 |
| Pack active at 2 chunks | 113.05 | 141.43 | 95.69 | 145.94 |
| Pack off at 2 chunks | 84.85 | 91.54 | 90.32 | 80.65 |
| Pack off at 8 chunks | 82.98 | 90.43 | 75.38 | 81.52 |

The distant pool changes by less than two levels within each renderer with shaders off. The [compute image with the pack active](../../../closure/shaders/far-false/screenshots/check-pool2.png) has a bright band across both water and wall. Compare [the GL 4.1 view](../../../closure/shaders/far-true/screenshots/check-pool2.png). A separate dark gap at the base of the wall is visible in the [compute image with shaders off](../../../closure/shaders/far-false/screenshots/check-off2.png). The [GL 4.1 image](../../../closure/shaders/far-true/screenshots/check-off2.png) lacks that gap.

The [instrumented pair](../../../closure/shaders/far-trace.log) reruns the shorter pool route. The [instrumentation](../../../closure/shaders/far-probe.py) reads the renderer's actual framebuffers. It also writes diagnostic values into six neighboring columns of the deferred output, leaving (348, 245) unchanged. Those values affect later bloom, so final images from this probe are unsuitable for comparisons.

| At (348, 245) just before the two-chunk capture | GL 4.1 | Compute GL |
| --- | --- | --- |
| Distance to floor in blocks | 70.264 | 70.264 |
| Distance to water in blocks | 62.676 | 62.675 |
| RGB after opaque terrain | 0.3125, 0.3320, 0.3672 | 0.3125, 0.3320, 0.3672 |
| RGB after water | 0.4102, 0.4648, 0.5625 | 0.4102, 0.4648, 0.5625 |
| RGB after deferred shading | 0.4102, 0.4648, 0.5625 | 0.4102, 0.4648, 0.5625 |

Both paths exposed a 512-chunk Voxy distance, 7,936-block pack fog range and 32-block vanilla range. Both deferred shaders reconstructed a water surface near 62 blocks at x 345. At the sampled instant, the two renderers agree on the distant water inputs and output through the deferred pass. Other pixels differ as early as the opaque pass, including the seam at the wall.

## Photon, ir31 and ir35

The [compatibility](../../../closure/shaders/photon-compat/client.log) and [compute](../../../closure/shaders/photon-compute/client.log) sessions both used Photon 1.3b, its own SH_SKYLIGHT=false option and the same [24-frame route](../../../../runtime/settled.steps). Both passed all three [camera and texture checks](../../../closure/shaders/photon-views.csv). At two chunks, forest luma was 40.05 and 44.13 respectively. The [compatibility](../../../closure/shaders/photon-compat/screenshots/check-short.png) and [compute](../../../closure/shaders/photon-compute/screenshots/check-short.png) two-chunk horizon shapes are similar in this fixture. Tree cover and terrain detail still differ. One camera cannot establish seam-free movement. The [default Photon attempt](../../../../runtime/round2-photon/client.log) exceeded this software device's shared memory limit for its deferred shader.

## Generic sampling, ir13, ir17, ir23 and ir24

The new [shader regression](../../src/dhTest/java/me/cortex/voxy/client/iris/IrisShaderPatchRegression.java) covers commented declarations, grouped declarations, explicit JSON overrides, nested depth coordinates, precision qualifiers and indirect calls retaining both original samplers. GL 4.1 and Vulkan now use the same declaration scan. The [terrain regression](../../src/dhTest/java/me/cortex/voxy/client/core/Gl41TerrainTest.java) tests raw and comparison reads of one shadow image, four filter combinations, depth aliases and absent sampler settings. GL 4.1 chooses each sampler per program and per use. It only shares units with compatible types and avoids adding a third depth texture when both original images are still live.

A [before-and-after control](../../../closure/shaders/sampler-control.log) reproduces both GL 4.1 packing failures on 0d0ace88. It leaves the nested reads unpacked and adds a third texture in a mixed-use shader. The updated code packs the nested pair into one unit and keeps the mixed-use example at two.

The [Java tests](../../../closure/shaders/check.log) and [Mesa GL 4.1 readbacks](../../../closure/shaders/mesa.log) passed. The latter used a software context capped to 4.1 and the current terrain classpath. These checks exercise the updated sampling code. Earlier pool and Photon captures predate it.

The [isolated updated test JAR](../../../closure/shaders/mixed-alias.sha256) uses the five sampler source files from f5b5abcd over 0d0ace88. Its [game run](../../../closure/shaders/mixed-alias/client.log) and [seven view checks](../../../closure/shaders/mixed-views.csv) passed Unbound at eight and two chunks, Reimagined, BSL, shaders off, BSL reactivation and return to Unbound at two chunks. The audit checked the actual shader state, camera, requested distance, loaded chunks and ridge texture. Separate combined-build pool checks above cover the original Unbound pack and shaders off.

## Reproduction

Run the following commands from the [isolated shader directory](../../../closure/shaders/) with its cached test inputs. The last command creates a fresh test JAR containing the changed sampler classes over 0d0ace88 and runs the pack switch route. Use a distinct run ID on each invocation.

```bash
python3 -B audit.py
bash compare.sh
bash check.sh
bash check-mesa.sh
bash check-game.sh another-mixed-alias
```

For new paired pool runs, use the following commands in the same directory. Each invocation copies the shader packs into a new isolated profile. The two diagnostic variants affect only those temporary copies.

```bash
route="$PWD/../../ordered/pool-only.steps"
bash run.sh voxy repeat-compat unbound "$route"
VOXY_GL41=false bash run.sh voxy repeat-compute unbound "$route"
bash run.sh vanilla repeat-without-voxy unbound "$route"
bash run.sh nofade repeat-no-fade unbound "$route"
bash run.sh noreflection repeat-no-reflection unbound "$route"
```

To repeat the combined-build controls and both instrumentation runs, use a new prefix in the same directory. The game runner uses two llvmpipe workers and limits Java to three reported processors for new runs. The original captures used four workers with the host processor count. The capture scripts create independent game directories for each renderer.

```bash
export SHADER_ID_PREFIX="repeat-a-"
bash far-pair.sh
bash far-instrument.sh
bash stage-probe.sh
python3 -B far-audit.py --trace
python3 -B stage-audit.py
python3 -B paired-stages.py
```
