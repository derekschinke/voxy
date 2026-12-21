# Voxy on Fabric 26.4 with the Vulkan backend

This branch (`port/26.4`) ports Voxy to Minecraft 26.4 (RenderPearl graphics API,
Vulkan/OpenGL device split, Java 25) and runs the LOD renderer natively on
Vulkan, on Minecraft's own device.

## State

| Item | State |
| --- | --- |
| `./gradlew build` | green, jar in `build/libs/voxy-0.2.20-beta-<sha>.jar` |
| Minecraft starts on Vulkan | yes (`Using graphics backend Vulkan`) |
| Voxy adopts Minecraft's `VkDevice` | yes (`Voxy initialised on the Vulkan backend`) |
| LOD terrain drawn on Vulkan | yes, thousands of frames without an error |
| Voxy's offscreen passes | dynamic rendering (`vkCmdBeginRenderingKHR`) |
| Descriptors | ordinary descriptor sets from a per-pipeline pool |
| Model bakery on Vulkan | yes (software bakery, atlas read through `vkCmdCopyImageToBuffer`) |
| Solidity pass (resize, long flight, world reload, soak, fallback) | passed, see below |
| Periodic stats line | yes, `Voxy VK stats: fps=..., frames=..., rssMb=..., chunks=..., vramUsedMb=...` |

Tested with Minecraft 26.4, Fabric Loader 0.20.1, fabric-api 0.169.3+26.4,
Sodium mc26.4-0.9.4-fabric, Graphics API = Vulkan, Mesa 26.2.4 on an Intel Arc
A750, Java 25.

## How it works

Minecraft creates the Vulkan device once, before any mod loads, and that device
was too small for Voxy: no dynamic rendering, no push descriptors, no storage
access from the vertex/fragment stages. Device features are fixed at creation
time, so Voxy now edits the create info in flight:

* `MixinVulkanBackend` redirects the single `vkCreateDevice` call of
  `com.mojang.renderpearl.backend.vulkan.VulkanBackend`, and
  `VulkanDevicePatcher` does the edit:
  * appends `VK_KHR_dynamic_rendering` to the requested device extensions when
    the GPU advertises it;
  * sets `dynamicRendering` in the feature chain, on Minecraft's own Vulkan 1.3
    feature struct when there is one, otherwise on a new
    `VkPhysicalDeviceDynamicRenderingFeatures` that carries only that flag;
  * turns on `vertexPipelineStoresAndAtomics` and `fragmentStoresAndAtomics` in
    `VkPhysicalDeviceFeatures`, but only when `vkGetPhysicalDeviceFeatures`
    reports them.
* `-Dvoxy.patchVulkanDevice=false` skips the whole patch, so Minecraft gets
  exactly the device it would have without Voxy. The mod then falls back to
  "no LOD renderer" and says why in one log line.

Everything the patch points at (feature struct, extension name array, the name
strings) is native memory kept in `VulkanDevicePatcher.KEEP_ALIVE`: LWJGL reads
that create info again after `vkCreateDevice` returns, to build the `VkDevice`
capability table, so a `MemoryStack` frame is too short-lived. The device
extension list is also read from native memory, because 206 `VkExtensionProperties`
entries do not fit in a stack frame.

The render core then records into Minecraft's frame command buffer, right after
the game closes its terrain pass (`MixinTerrainRenderPasses`):

* `VkDynamicRendering` calls `vkCmdBeginRenderingKHR`/`vkCmdEndRenderingKHR`
  through the driver's device-level pointers (`vkGetDeviceProcAddr`), so it does
  not depend on LWJGL's capability table, which is built for the API level
  Minecraft created the device with.
* `VkRenderPasses` keeps the four scope names (`DEPTH_CLEAR`, `SETUP`, `LOAD`,
  `COMPOSITE`) and turns them into `VkRenderingInfo` with the matching load
  operations.
* `VkShaderPipeline` builds pipelines with `VkPipelineRenderingCreateInfo`
  (colour/depth/stencil formats) instead of a `VkRenderPass`, and binds a
  descriptor set from a ring of 1024 sets per pipeline, allocated from a pool
  the pipeline owns.
* Voxy's offscreen targets stay raw `VkImage`s on the game's device; nothing is
  allocated outside Minecraft's device and memory allocator.

## What blocked it before, and what each step showed

1. **Dynamic rendering was not reachable.** `VK_KHR_dynamic_rendering` was
   advertised by the GPU but not enabled, so `vkCmdBeginRenderingKHR` resolved to
   null (probe output: `vkCmdBeginRenderingKHR -> null`). Enabling the extension
   in the create info fixed it (`vkCmdBeginRenderingKHR -> 0x...`).
2. **Classic render passes crashed the driver.** With passes instead of dynamic
   rendering, any pass with a depth attachment segfaulted inside
   `vkCmdBeginRenderPass2` (`libvulkan_intel.so`), with `D32_SFLOAT_S8_UINT` and
   with `D32_SFLOAT` depth only, on a fresh image and a fresh command buffer.
   Dynamic rendering avoids that path completely.
3. **Push descriptors were not enabled.** `vkCreateDescriptorSetLayout` returned
   `VK_ERROR_EXTENSION_NOT_PRESENT` (-1000011001) for
   `VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR`. Replaced by pooled
   descriptor sets.
4. **Feature-dependent pipelines.** `vkCreateGraphicsPipelines(cullraster)` then
   failed with the same code; the Khronos validation layers gave the VUID:
   `vertexPipelineStoresAndAtomics`/`fragmentStoresAndAtomics` were not enabled
   on the device, and Voxy's cull-raster and terrain shaders write the visibility
   buffer. Enabling the two bits in the create info fixed it.
5. **Descriptor pool details.** `pSetLayouts`/`ppEnabledExtensionNames` were built
   with absolute puts and then `flip()`ed without setting the position, so Vulkan
   saw zero elements (`descriptorSetCount must be greater than 0`, "asked for 0
   device extensions"). Both now set the position before the flip, and the ring
   buffers are native allocations because they do not fit in LWJGL's memory
   stack frame.
6. **Fluid quads without material info.** 26.4 hands the bakery fluid
   `BakedQuad`s with a null `MaterialInfo`, which threw on the bakery thread;
   `ReuseVertexConsumer` now null-checks it.
7. **Device patch memory lifetime.** The first solidity build crashed at launch
   twice: `OutOfMemoryError: Out of stack space` in `supportsExtension` (the
   206-entry extension list) and then `SIGSEGV` in `MemoryUtil.strlenNT1` from
   `VK.getEnabledExtensionSet`, which parses `ppEnabledExtensionNames` after
   `vkCreateDevice` returned, i.e. after the stack frame had been popped. The
   patch now allocates from native memory and keeps it for the process.

## Solidity pass, 2026-12-12

Session: Minecraft 26.4, Vulkan, Intel Arc A750, Mesa 26.2.4, Java 25,
`-Dvoxy.debug=true`, game dir `voxy-test/` next to this checkout, world
`sp:voxy-vk-test`.
Every number below comes from the `Voxy VK stats` line or a capture.

### 1. Window resize

`/voxyresize` set 320x240, then 1920x1080, then 1280x720, then 854x480, 4-5 s
apart. Each capture had the requested size (`320x240`, `1920x1080`, `1280x720`,
`854x480`), the terrain and the LOD were still drawn, no black frame, and
`vramUsedMb` stayed at 3439 MB across all four resizes, so no pass or target
leaked. No exception in the log around any resize.

### 2. Long flight

Creative mode, ten teleports of 450/180 blocks along +X/+Z, 8 s apart, plus
altitude passes: 4500 blocks of world travelled, through jungle, ocean and
coastline.

| | start | end of flight | after 2.5 min idle |
| --- | --- | --- | --- |
| fps | 59.6 | 30.0 | 30.0 |
| rssMb | 2248 | 3448 | 3138 |
| vramUsedMb | 3439 | 3512 | 3439 |
| chunks | 1057 | 1416 | 1337 |

Video memory rose by 73 MB and then came back to its baseline, RSS fell back
after the Java heap was collected: no line climbs while travelling. The 30.0 fps
readings are exactly on a 30 Hz cap (150 frames per 5 s); a fresh join measured
51.8 fps, and the value never decays during the soak, so this is the compositor
or the unfocused-window throttle, not a slowdown of the renderer.

### 3. World round trip, twice

`/voxyleave` to the title screen and the same save loaded again, two times.
The log shows exactly one `Voxy VK device patch` block (the device is created
once per process) and a clean pair per session:

```
Creating Voxy pure-Vulkan render core
Shutting down Voxy pure-Vulkan render core
Creating Voxy pure-Vulkan render core
Shutting down Voxy pure-Vulkan render core
Creating Voxy pure-Vulkan render core
```

One core at a time, no duplicate, no exception. The LOD came back after each
reload (capture from y=304 over the coastline), fps 51.8 after the first reload.

`/voxyleave` uses `Minecraft.disconnect(...)`: `disconnectWithSavingScreen()`
hangs when a command calls it, its saving progress screen waits on the
integrated server and never returns to the title screen.

### 4. Short soak

About 3.5 min in the world with the flight and both reloads in the same session,
then `grep -E 'Exception|ERROR|Validation Error'`: 15 lines, all of them Realms
and auth (`RealmsServiceException`, `HTTP 401`, `InvalidCredentialsException`)
from the offline test account. Zero lines match Voxy, the Vulkan core or any
`Vk*` call, and no `Validation Error` at all.

### 5. Fallback, `-Dvoxy.patchVulkanDevice=false`

Started with the property off: zero `Voxy VK device patch` lines, one clear
warning, and a playable world:

```
WARN  LevelRenderer: Not creating the Voxy renderer: Minecraft's Vulkan device does not enable VK_KHR_dynamic_rendering
```

No LOD (expected), vanilla terrain draws normally, no exception, no stats line
because there is no Vulkan render core. This is the safety net: a driver or a
future Minecraft build that Voxy cannot extend still gives a working game.

## Fluid check, 2026-12-12

A report of broken water (flat opaque water surface, holes along the coast,
submerged terrain missing) came from a Windows session on an Arc B580, fresh
world, render distance 5, no Iris. The water path was then checked here on an
Arc A750 with the same build and backend.

What the mod does with water, read from the log with `-Dvoxy.debugFluid=true`:

* Bake: `minecraft:water` gives `layer=TRANSLUCENT translucent=true
  fullyOpaque=false alpha=180..180` and metadata `0x33` (biome tint, translucent,
  isFluid, cullsSame). Lava bakes as `CUTOUT`, which is opaque in vanilla too.
* Mesh: sections that hold water get translucent quads (for example 37 and 53 in
  one section), the bucket the translucent pass draws.
* Draw: the Vulkan translucent pipeline is the only blended one, and water quads
  reach it (`getQuadTyping` returns 0 for a translucent model).

A/B on one fixed camera pose in `voxy-test`, on a real coast at -64/-160 and on a
built pond with gold and black concrete under one block of water:

* Voxy on at render distance 5 (all LOD) against Voxy off at 20 (all vanilla):
  mean absolute channel difference per screen cell is 0 over the whole water
  area, at most 18 in the terrain silhouette.
* The gold floor still shows through one block of LOD water: 13 492 gold pixels
  with Voxy against 5 714 without it, so the LOD frame shows more floor, not
  less.

The scene was then set up the way the report describes it: render distance 3, so
the whole view is LOD, camera 120 blocks above the sea at pitch 30 looking at the
coast, then the same spot at eye level.

* Same pose, Voxy on at 3 against Voxy off at 16: mean absolute channel
  difference is 0 to 3 over the whole eye-level frame and 0 to 5 over most of
  the high frame.
* The high frame differs by 11 to 59 in a band on the horizon. Vanilla at render
  distance 3 has sky there (184,210,255); Voxy has the fogged far LOD
  (140..172, 154..196, 176..236). Sky pixels are 40% of the vanilla frame and
  35% of the Voxy frame, which is the far terrain the LOD adds.
* Sections whose only quads are translucent are not skipped: `counts.x` in the
  section metadata carries the translucent count, and the draw call builder emits
  the translucent command from it alone, with no opaque quad needed.

So on this machine the LOD water is translucent, the terrain under it and behind
it is drawn, and the reported artifact did not reproduce at render distance 3 or
5. The report gave its own camera (F3: 53.9 / 99.6 / 708.4, facing north, chunk
3 6 44), so the same setup was rebuilt in this world: camera 37 blocks above the
sea at (-64,100,-229.5) facing north at a cut coast, then again at eye level
(-64,66,-229.5), Voxy on at 5 against Voxy off at 16.

* Eye level: mean absolute channel difference 0 to 2 over the whole frame. Sky is
  28%, water 40% and land 30% of the frame on both sides.
* The water region alone: 83 936 vanilla pixels, mean (52,96,129), standard
  deviation 9.8, luminance 55 to 134; 83 915 Voxy pixels, mean (52,96,129),
  standard deviation 10.0, luminance 56 to 135. The same contrast, so the sea
  floor shows through: the surface is not a flat sheet.
* From 100 blocks up at pitch -12: 0 to 19 per channel, 46 in one cell at the far
  shore edge.

### The `doubled` counter

`-Dvoxy.debugFluid` used to print a field named `doubled`. It is not a duplicate
count. `quadCounters` has one slot per geometry bucket: `emitQuad` sets
`bufferIdx` to 0 for translucent, 1 for double-sided, and 2..7 for the six face
directions. So the field is the number of double-sided quads in the section
(grass, flowers and the other cross models). The line now says `doubleSided` and
also prints `faces`, the single-sided quads. `translucent=2 doubled=46 total=500`
in the report is 2 water quads and 46 cross-model quads in one section.

### With the reported seed

The seed from the report (-544800896489296177) was rebuilt as a fresh save: a
copy of `level.dat` plus `data/minecraft/world_gen_settings.dat` with only the
seed long replaced (that file holds the seed in 26.4, not `level.dat`), then the
terrain regenerates from that seed. At
53.9 / 99.6 / 708.4 facing north, the scene is the reported one: water under the
camera, a grass coast with bays about 100 blocks north, water at y=62.

Voxy on at 5 against Voxy off at 16 at that pose: 0 to 2/255 over most of the
frame, and 9 to 66 in one band along the shoreline (row 5 of 10 at pitch 0, row
7 at pitch -15), where the coarse LOD shoreline cuts across the fine one. Water
pixels: mean (56,72,131) vanilla against (57,73,131) Voxy, standard deviation
18.0 against 19.5, so the sea floor shows through with the same contrast.

Counts at that pose, Voxy on: `translucent=10 doubleSided=9 faces=339 total=358`
for one section, up to `translucent=39 doubleSided=167` at 64-block detail. The
report had `translucent=11 doubled=9` and up to `translucent=64 doubled=131`, so
the same range, and no section shows a quad counted twice.

### Two switches for a machine we cannot test

Both are off by default, read once at startup, and change nothing when absent.

* `-Dvoxy.debugWaterAlpha=<0..255>` forces the alpha of the fluid pixels in the
  baked model texture (`ModelFactory.processTextureBakeResult`, just before
  `MipGen.putTextures` writes that texture into the upload buffer). Water's 180
  comes from there, so a low value makes water much more clear when blending
  works, and changes nothing when the driver ignores the blend.
* `-Dvoxy.debugWaterNoBlend=true` drops `blend` from the translucent terrain
  pipeline (`VkTerrainRenderer`), so water turns solid where that pass reaches
  the screen. If the frame does not change at all, that pass is not drawn.

Both were tried here in the seed world, the same pose every time (53.9 / 250 /
708.4, pitch -80, so the whole frame is LOD water), each run with one flag:

| run | frame centre | mean difference from the run without flags |
| --- | --- | --- |
| no flag | (127,172,255) | 0 |
| `debugWaterAlpha=40` | (143,188,255) | 1/255 |
| `debugWaterNoBlend=true` | (143,188,255) | 1/255 |

So both switches reach the picture, but they gave the same frame, and that is
worth knowing before reading a report: on this machine a low alpha and no blend
look alike, so a change does not tell which of the two caused it. Only "no change
at all" is a clean answer, and it means the water is not drawn by that pass.

Both switches only touch LOD water past the vanilla render distance. The water
right below the camera stays vanilla, so a test has to look at the far part of
the water, not at the near part.

### A colour switch, to find where the blue comes from

`-Dvoxy.debugTranslucentTint=r,g,b` (also off by default) paints every fragment
of the translucent terrain pass a flat colour. `VkTerrainRenderer` hands the
three values to `quads.frag` as `#define`s when it builds that pipeline, and the
shader writes `vec4(r, g, b, 1.0)` in place of the sampled, biome-tinted,
alpha-blended colour. Magenta where the water was means this pass does draw that
water, and the fault is in its colour or its alpha. No magenta, with
`Voxy debug: translucent pass painted 255,0,255` in the log, means the pass does
not draw it and the blue comes from somewhere else.

Checked here in the seed world at 53.9 / 99.6 / 708.4 with
`-Dvoxy.debugTranslucentTint=255,0,255`: the log line appears, and the water
pixels the translucent pass draws do turn magenta, 6 to 11 of them under the
camera, in three views (north, south, west). The open sea in those views stays
blue and identical to the run without the switch. That is not a failure of the
switch: this machine keeps render distance 16 (Minecraft rewrites
`renderDistance` in `options.txt` at startup, so an edit before launch is
undone), the sea inside 256 blocks is vanilla, and the LOD water that is left
sits in the fog band at the horizon as a few rows of pixels. A large magenta sea
cannot be produced here without lowering the render distance, which this client
resets.

On a machine at render distance 5 the LOD starts 80 blocks out, so the water
just past that line is close enough to keep its colour under the fog, and the
switch answers the question in one screenshot.

Still unverified: the same scene on the reporting machine, and the LOD levels
past 5, which a render distance of 3 or 5 does not reach.

To collect data on another machine, start the game with
`-Dvoxy.debugFluid=true`, then send the `Voxy fluid bake:` and `Voxy fluid
mesh:` lines together with a screenshot.

### One tinted pass at a time, and a mark on the water

With several tints on in one frame the SSAO pass decides the picture: it repaints
every shaded quad red, and every pixel Voxy left empty red too, so the opaque
tint is invisible and the frame says nothing about it. The translucent pass is
the exception: it draws onto the SSAO output after the SSAO pass, and the
composite only samples that output. Nothing can cover it. So a translucent tint
that never shows on screen means that pass painted no pixel.

Two switches make one frame readable:

* `-Dvoxy.debugTintOnly=<pass>` paints that one path and leaves every other path
  its normal colour. It overrides `voxy.debugPassTint`, and it is off by default.
* `-Dvoxy.debugWaterNoCull=true` draws the translucent pass with no depth test,
  no stencil test and no depth write, and `quads.frag` paints a marked quad
  before its discards. Together with `-Dvoxy.debugFluidMarker=true` it shows the
  water quads the draw received, not the ones that survived the tests.

The water mark is `(0, 255, 40)`: green enough to stand out, and 40 on blue
keeps it apart from the debug-text green `(0,255,0)` and the sky cyan
`(0,250,250)`, so a pixel counter can look for green with blue between 30 and 90
and pick up neither.

`-Dvoxy.debugFluidStats=true` (or the mark switch) also logs
`waterQuadsDrawn=`, the marked quads the translucent vertex shader saw in the
last frame it read back. That number is after culling: a section the traversal
drops is not counted.

## Debug overlay, world caches and pregeneration

The [F3 entries](../src/main/java/me/cortex/voxy/client/DebugEntries.java)
include the Voxy version and `voxy:debug`. Enable `voxy:debug` to see the
ingest and save queues, active worlds and renderer status. The renderer
determines which counters appear. `voxy:gpu_debug` controls timing collection.

The integrated server and client use the same obfuscated biome seed and
dimension key. Remote connections use the [server address or Realm and slot](../src/main/java/me/cortex/voxy/client/ServerCachePath.java).
The [multiplayer cache instructions](../README.md#multiplayer-terrain-caches)
cover older caches and worlds behind a proxy. Run `./gradlew checkWorldIdentity`
to check folder selection in all three dimensions.

With Chunky installed, the [Fabric hook](../src/main/java/me/cortex/voxy/commonImpl/mixin/chunky/MixinFabricWorld.java)
passes fully generated chunks to Voxy before Chunky releases its ticket.
Workers receive copies of the server's section palettes and light data.
Use `-Dvoxy.debugChunky=true` to log the first queued chunk at INFO level.

In a singleplayer test with Chunky Fabric 1.5.123, preloading a square of
radius 64 blocks at (12000, 12000) completed 81 Overworld chunks. After
shutdown, the same cache the client had opened contained 300 full-detail
sections across all 25 affected Voxy columns. The original copy had none
at those coordinates.

## Iris on Vulkan and Mac OpenGL 4.1

On Minecraft 26.4 with Sodium, open **Options > Video Settings > General > Graphics API**.
Choose **Prefer Vulkan** or **Prefer OpenGL**, select **Apply**, and restart Minecraft.

Both backends read the pack's `voxy.json` and shader sources through Iris.
The pack supplies the material IDs, frame uniforms, textures, output buffers
and blending rules. Unbound and Reimagined r5.10.1 write terrain to buffers
0 and 6 and water to buffer 0. BSL 10.1.10 uses buffers 16 and 1 for water
with its default settings. Voxy falls back to its own lighting when the
shader pack lacks a compatible patch.

Voxy uses the shorter of the loaded terrain distance and Iris's shadow coverage
as the crossover distance. From 82% to 126% of that distance, it blends Iris
shadows with shadows from cached terrain. A hill outside the camera view can
cast a shadow onto distant terrain. Voxy leaves the pack's own maps unchanged.

The [shadow builder](../src/main/java/me/cortex/voxy/client/core/TerrainShadowMap.java)
projects columns of voxels toward the light in Iris's shadow view. It uses
six scales from 1 to 32 blocks per texel. Each scale has separate 512 × 512
depth maps for leaves and solid blocks. Foliage casts a partial shadow.
A wall behind it still casts its full shadow. Together the maps use 12 MiB.
One worker builds them as terrain, the camera or the light changes.
The renderer uploads each completed set with its matching transform.

Shadows depend on cached terrain. Thin features can disappear at coarse detail.
The search radius is finite, so a high ridge can cast a longer shadow than
the map captures at low sun angles. Entities and water do not cast these shadows.
After a teleport or a large change in sunlight, shadows resume when a new map is ready.

Under **Voxy > Rendering**, choose **Fog and fade** or **Fog only** to use
**Nether fog distance** and **End fog distance**. Each slider accepts
**Vanilla** or 1 to 128 chunks. Vanilla follows Minecraft's atmospheric fog,
including the shorter distance during the dragon fight. A custom End distance
also applies during the fight. The sliders leave fog from liquids, powder snow
and status effects alone.

With Complementary Unbound or Reimagined r5.10.1, these distances apply even
when the pack's border fog is off. Voxy changes the fog calculation in memory
and keeps the pack's sky colors. Other packs may use their own fog calculations.

### How Vulkan and Mac OpenGL share distant terrain with Iris

On Vulkan with Iris 1.12.4, Voxy draws after
Minecraft's opaque terrain pass closes and before Iris starts deferred
shading. The [Iris hook](../src/main/java/me/cortex/voxy/client/mixin/iris/MixinIrisRenderingPipeline.java)
selects the current color and material targets after Iris prepares them.
The [Vulkan renderer](../src/main/java/me/cortex/voxy/client/core/vk/render/VkIrisTerrain.java)
then supplies the pack with three sets of data.

1. The pack's opaque shader writes directly to the active Iris buffers
   in the order declared by `opaqueDrawBuffers`. Voxy saves opaque depth.
2. Water and other translucent materials use `translucentDrawBuffers` and
   the blend rule for each output location. Voxy saves depth again and
   writes projected depth to Minecraft when the pack requests it.
3. Iris exposes both depth textures and the matching camera matrices to
   the pack. Iris converts Vulkan's reversed depth when the pack samples
   `vxDepthTexOpaque` and `vxDepthTexTrans`. The pack can now apply fog
   and End beams across both sides of the terrain boundary.

Voxy keeps Complementary's normal End beam range in memory. Scaling the
beam calculation to the whole terrain cache made the beams too faint.
This adjustment depends on the pack's shader source. It leaves the files
in the shader pack unchanged.

Mac OpenGL 4.1 attaches the selected Iris buffers to separate opaque and
translucent framebuffers. On hardware limited to 16 fragment samplers, Voxy
can combine two depth reads in a pack pass into one two-channel texture.
OpenGL 4.1 lacks compute shaders and shader storage buffers. A pack that
requires those features still needs a backend that provides them.

On Vulkan, if the layout is unsupported or the terrain shader fails to compile, Voxy
can still draw after Iris finishes. On that path it estimates End beam
lighting from the surrounding sky when the pack supports it.

In the Overworld, with Complementary's border fog enabled, Voxy moves the pack's border fog
to the larger of the two terrain distances. This keeps the ridge visible
beyond the loaded chunks. The change applies in memory to compatible shader
sources. The pack still controls weather, atmospheric fog and exposure.
On Mac OpenGL the pack's cloud pass respects terrain depth beyond the
loaded chunks. This keeps clouds behind the ridge when the camera is low.

On the fallback path, Vulkan draws into a separate target after Iris finishes.
Voxy measures color,
brightness and local contrast on both sides of the boundary in 48-pixel tiles.
A second pass combines nearby measurements. The compositor interpolates the
correction between tiles and fades it by three times the loaded terrain
distance. It softens excess detail on opaque foliage using samples at similar
depths. Rain increases the contribution of the pack's sky to the distant haze.
The color measurements and the final image use the same blend. During rain,
the compositor samples both sides of the canopy every six pixels. It estimates
the background haze from the surrounding tiles. A depth-tested pass reduces
excess light on the loaded side without changing Minecraft's depth buffer.
The distant side blends toward the same haze estimate.
In clear daylight, Vulkan gives the pack's sky more weight in low valleys.
It uses each surface's height relative to sea level and its distance from
the camera. The same calculation applies to the boundary measurements and
the final image. This reduces the effect of nearby hills on valley colors.
This approximation can differ from the pack's final effects, especially
where the terrain meets water or the sky.

Vulkan reads Minecraft's cutout leaves setting when it builds the block models.
It can keep one-block geometry up to eight chunks beyond loaded terrain while
a block still covers at least a quarter of a pixel in projected area. This extra
detail ends at 24 chunks from the camera. Both renderers sample a finer leaf
texture while individual holes in the canopy remain visible. Vulkan averages
the coverage of dark cutout leaves separately from their color when it builds
smaller texture levels. One-block meshes keep the faces between adjacent
leaves so an opening reveals the next layer. Coarser meshes skip these faces.

Without Iris, Vulkan copies color and opacity from Minecraft's leaf textures
where the samples agree. If a whole face maps to one texel at the last
texture level, Vulkan uses that texel even when it is transparent black.
For mixed samples it averages the four texels from the previous level.
When the atlas supports this last level, other cutout blocks such as grass
and flowers also use a whole-face average at grazing angles. The model
builder keeps texture coordinates through holes in the original plant
texture so smaller texture levels can supply their own opacity.

With smooth lighting enabled, Vulkan interpolates skylight and shade across
each full-resolution leaf or solid face. This also lights the trunks and
ground visible through the leaves. Faces with varying skylight store four
corner sums before the draw data. Uniform faces can still merge. These
surfaces cast screen-space shadows according to their coverage. They skip
the second application of ambient occlusion because their corner lighting
already includes shade from adjacent blocks.

With Iris installed, the model store keeps its generated texture levels
so changing packs does not require rebuilding the store.

Both Iris renderers use the light at the leaf face to distinguish exposed tops
from sheltered sides. Leaf tops retain diffuse skylight. The sides respond
more strongly to variations in local light. Vulkan uses the projected block
size to preserve contrast when texture filtering starts to blur the leaves.
Near the loaded edge it adjusts brightness relative to the local background.
This preserves the position of individual leaves. The adjustment fades out
in rain and where the surfaces differ too much for a reliable comparison.
Both renderers measure texture gradients before wrapping the coordinates at
each block edge. On coarse meshes Vulkan tests small gaps again at a coarser texture level.
If the wider sample fills the gap, it supplies the missing color. The compositor
also compares each bright point with its four neighbors. At the loaded edge it
uses the local background estimate for neighbors in Minecraft's active framebuffer.
The filter skips sky and translucent neighbors and reduces its effect at night.
The Vulkan fallback also uses the previous frame when Iris pack lighting is active. It
projects opaque terrain into the previous view and checks its depth. Linear
interpolation preserves fractional camera motion between pixel centers.
The shader measures how much of that sample comes from leaves at a compatible
depth. It gives these samples more weight as a hole moves across a crown.
The depth check rejects distant layers when a nearer surface covers them.
The shader limits the old color to the range of nearby pixels in the current
frame. It also reduces isolated bright and dark points where the two views
meet. For a bright point inside an enclosed gap, it checks for distant
terrain diagonally and up to two pixels away. It also checks for opaque leaves
in the next ring when a gap spans a full leaf face. It never reuses a corrected
sky or loaded pixel as distant terrain.

Voxy discards the previous view after a resize, a skipped frame, a viewport
change or a camera jump of eight blocks or more. The two buffers together
use 16 bytes per pixel, about 25 MiB at 1708 × 960. Vulkan uses only the
current frame if allocation fails or the view exceeds 16,777,216 pixels.

The first distant shadow map can finish loading while the camera moves.
Both renderers fade its shadows in over half a second. Later updates keep
the full shadow strength.

On Mac OpenGL 4.1, Voxy checks for isolated highlights during Complementary's
temporal antialiasing pass. This pass sees leaves from both renderers. It
compares each candidate with its neighbors and the reprojected history.
A pixel in a gap must have at least two neighboring leaves to qualify.
The filter also checks the leaf material itself. It leaves nearby blocks,
clouds and highlights supported by earlier frames alone.
Where the current leaf color is close to the previous frame's color, the
filter keeps more of the earlier sample. It leaves the pack's blending
unchanged on large brightness changes.

### Mac rendering settings and frame capture

Mac OpenGL 4.1 uses the subdivision setting to choose mesh detail. Its CPU
mesh cache covers up to 512 chunks. Selecting this renderer preserves any
higher distance saved for Vulkan. With shaders off, the fog and fade options
control the outer edge. Screen-space ambient occlusion uses a fragment
shader. Basic, Better and Best use 1, 12 and 24 samples respectively.

Recording mods can enable Flawless Frames through the Fabric entrypoint.
Mac OpenGL finishes pending meshes for the selected terrain and keeps
cached coverage near the camera during a teleport. Vulkan prepares the
current view in separate Voxy command buffers. It advances Sodium's indirect
buffer once per frame, including when capture requires several terrain updates.
Vulkan limits retries and logs a warning if terrain is still pending.
New chunks can still add detail after the first frame on either backend.

On Mac OpenGL 4.1, Voxy builds meshes on the CPU. It retains individual blocks
near loaded chunks and uses the block's biome tint, corner shading and skylight.
The mesh keeps layers behind transparent leaf pixels and draws grass and
flowers on crossed planes. Thin leaf litter and petals give way to the ground
beneath them. A section switches to finer geometry once its occupied child
sections are ready. The renderer prioritizes the nearest canopies and can
request up to 768 additional occupied sections to preserve their outlines.
On one-block meshes OpenGL samples leaf color and opacity together. It
recovers the center of each sprite in texels and insets the edges by
1/16 of a texel. Each layer uses the same opacity threshold. The mesh stores
skylight in quarter levels at each leaf corner and fills missing light from
the dimmest nonzero sample. Coarser meshes lack inner leaf layers. They use the longer
axis of the projected pixel for opacity and a second sample along the
shorter axis for color. OpenGL samples the whole leaf sprite once the
texture becomes too small to resolve. Coarse leaves
also use corner shading and the skylight stored in the terrain data.
When the camera changes the level of detail, OpenGL keeps the previous
meshes for each affected region until their replacements are ready.
The opaque surface and water switch together.
Without an active Iris pipeline, OpenGL aligns exposed water cells containing
the sea surface block to the dimension's sea level. This closes the gap where
the height of a coarse cell differs from the adjacent one-block surface.
The aligned ocean keeps its projected depth. Moving it behind the loaded
water would let the later translucent pass blend the same surface twice.
Without Iris installed, the renderer gives nearby water sections any remaining
space in the detail cache after it selects the tree sections. This keeps
the bed visible through the surface at the same detail for longer.
Distant terrain uses the pack's camera offset for temporal antialiasing. When Iris's
material buffer is available, the opaque pass supplies material and skylight
data for later pack effects.
Voxy draws the ground first, then blends water over it. The pack can sample a
copy of the opaque color and depth for water depth and reflections.
The distance limit is 8,192 blocks.

For an in-game comparison, keep the camera and time fixed. Use the following
Java properties one at a time, then remove them to restore normal rendering.

| Property | Effect |
| --- | --- |
| `-Dvoxy.disableIrisIntegration=true` | Draws Vulkan terrain after Iris for comparison with the earlier renderer. |
| `-Dvoxy.disableTransition=true` | Skips Vulkan color and detail matching or uses coarse OpenGL meshes and center samples. |
| `-Dvoxy.disableShadowMaps=true` | Disables Iris shadow map sampling on distant terrain. |
| `-Dvoxy.disableTerrainShadows=true` | Disables shadows cast by cached terrain. |
| `-Dvoxy.opaqueWater=true` | Disables blending in the OpenGL 4.1 water pass. |

### Check the Vulkan rendering order

Run `bash tools/check-iris-vulkan.sh` with `glslangValidator` and `spirv-val`
on your path to validate both transfer shaders. To check rendering order and
pack lighting too, pass one or more Vulkan test driver logs that include
active shader checks, frame counters and a completed run.

1. **Populate the cache** by visiting terrain beyond eight chunks in a test world.
2. **Set render distance** to eight chunks. From a fixed viewpoint, check that
   distant terrain appears beyond nearby blocks with the pack active.
3. **Toggle shaders** off and on in the same world. Check the `Voxy frames`
   entries every 600 images. With a compatible pack, `beforeDeferred` should
   advance. With the fallback, `afterIris` should advance. With shaders off
   or Iris absent, `atPass` should advance on Sodium 0.9.4. Each image
   should use only one path.
4. **Switch packs and reload** while looking across a water surface and
   an End pillar at two chunks. Confirm the water stays visible and the
   lighting stays continuous across the loaded terrain boundary.

### Check the MoltenVK primitive restart warning

If the console reports `Metal does not support disabling primitive restart`,
compare launches with and without Voxy. Capture both standard output and
standard error from startup through shutdown. MoltenVK writes this warning
outside Minecraft's logger.

Use a fresh copy of the same world for each launch. Keep the camera, render
distance and shader pack settings fixed. Check for `Using graphics backend Vulkan`
and confirm the loaded mods before counting the warning in each console log.

On an Apple M1 Max with Minecraft 26.4 and MoltenVK 1.4.2, the test driver
opened the Overworld at five chunks, waited for terrain to load and took a
screenshot. Each row shows one launch per configuration.

| Mods loaded with Fabric Loader and the test driver | Without Voxy | With Voxy |
| --- | ---: | ---: |
| No additional mods | 3 | Requires Sodium and Fabric API |
| Fabric API and Sodium 0.9.4 | 3 | 3 |
| Fabric API, Sodium 0.9.4 and Iris 1.12.4 with Complementary Unbound r5.10.1 | 18 | 18 |

Adding Voxy did not change the count in either pair. These counts describe
this scene only. If adding Voxy increases the count, compare the pipeline
creation messages around each warning before changing the renderer.

## Still open

| Item | What is missing |
| --- | --- |
| Iris | Other packs and versions need separate testing. Distant geometry does not populate the Iris shadow maps. |
| Window resize | Only exercised by `/voxyresize` on a headless session; a real compositor resize (drag, maximise) is untested. |
| Memory budget | `vramUsedMb` needs `VK_EXT_memory_budget`; without it the field is absent from the stats line. |

## Provenance / license

* Base: `PandaRouxGK/vulxy` (fork of `Flomaster7/vulxy`), branch `vulkan-support`,
  same license as Voxy ("Copyright 2025 MCRcortex, all rights reserved").
* `me.cortex.voxy.client.core.vk.**`, `VoxyGraphicsBackend`, `IRenderList`,
  `IDeviceBuffer`, `IModelStore`, `AbstractUploadStream`/`AbstractDownloadStream`,
  `BufferArena`, `ModelStore`, `ModelFactory`, `ModelBakerySubsystem`,
  `bounding/*`, `INodeGpuOps`, `GlNodeGpuOps`, `AsyncNodeManager`, `NodeCleaner`,
  `HierarchicalOcclusionTraverser`, `AbstractSectionRenderer`,
  `MDICSectionRenderer`, `geometry/*`, `GlBuffer`, `PrintfInjector`,
  `VoxyTerrainRendering` and the Vulkan shader assets come from the
  `vistaero/Voxyrium` fork, which descends from Voxy and carries the same license.
* New in this branch: `VulkanDevicePatcher`, `MixinVulkanBackend`,
  `VkDynamicRendering` (pointer-based entry points), the dynamic-rendering
  `VkRenderPasses`, the descriptor-set ring in `VkShaderPipeline`, the 26.4
  adaptations, `VkDeviceProbe` and the fallback logic.

## Reproduce

```
# the toolchain used here: Temurin 25.0.5.1+2, kept outside the checkout
export JAVA_HOME=../../tools/jdk-25
./gradlew build
# jar: build/libs/voxy-0.2.20-beta-<sha>.jar
# test instance: ../voxy-test (game dir), copy the jar into mods/voxy.jar
```

Start the game with the Vulkan graphics API, join a world, and fly up: the LOD
terrain fills the distance beyond the vanilla render distance.

With `-Dvoxy.debug=true` two client commands exist for a headless session:
`/voxyresize <w> <h>` and `/voxyleave` (back to the title screen).
`-Dvoxy.patchVulkanDevice=false` starts the fallback: no LOD renderer, one log
line that says why.

To get the Vulkan validation output used above without root:

```
# LunarG SDK unpacked anywhere (for example /tmp/vulkan-sdk/1.4.363.1), the
# layer JSON copied to a folder with an absolute library_path
export VK_LAYER_PATH=/tmp/vulk-validate
export VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation
```

## Water sheet joins: closed, with a known price

The thin dark dashes on the LOD water were small holes **in** the sheet, not a height
step: with `-Dvoxy.debugWaterOnly=true` the dark pixels are painted by no water quad and
the water sits right above them, so they are the seabed seen through the holes. The holes
are two cells wide at a level boundary.

Growing every water quad past its cells (`FLUID_EDGE_EPSILON = 2.0` in
`lod/quad_util.glsl`) closes them. Measured with `tools/voxywater.py` (fixed cameras,
settled LOD, three runs of the same build to prove the reference):

| growth | eye-level pose | view from above |
| --- | --- | --- |
| 0.25 cell | 109 dark pixels | 80 dark pixels |
| 0.5 cell | 86 | 5 |
| 1.0 cell | 41 | 2 |
| **2.0 cells (shipped)** | **2** | **0** |

What is left to know:

* **2 dark pixels remain at the eye-level pose**, and they are outside the water, so they
  belong to the terrain at the LOD edge, not to the sheet. The view from above is at 0.
* **The price is a double blend.** Two water quads overlap on the band, so the water is
  blended twice there and the far sheet reads **4/255 darker in red** on average. No shift
  is visible in the capture. This is accepted for now.
* **The clean fix would be to emit the missing cells in the mesher** instead of growing
  the quads, so no pixel is blended twice. That is not done.

Reference point for any later change: **2 dark pixels at the eye-level pose and 0 from
above**, counted by `tools/voxywater.py`, same two cameras, same regions.

## Water: one tile per block, and it moves

Reported in game on 2026-12-13, with a capture at 53.894 / 99.59598 / 708.445, yaw 180,
pitch -10, render distance 5: the LOD water looked like **one water tile stretched over
the whole merged quad**, and it was **dead**, while the water next to it moved.

### The tile is now the size of one block

`lod/quad_util.glsl` gave a fluid quad `textureQuadSize = 1`, so its UV covered one tile
over the whole span, and the flags word only allowed tile 0, so the fragment shader threw
away every tile after the first. A merged water quad is `quadSize` LOD cells wide, each
cell `2^lodLevel` blocks, so the fix is one tile per **block**:

* `textureQuadSize = quadSize`, as for any other merged quad (the flags keep the cell
  span, which the fade below and the bounds check read).
* fluid UV: `uvCorner = -FLUID_EDGE_EPSILON*lodScale`, span
  `(quadSize + 2*FLUID_EDGE_EPSILON)*lodScale`. The tile is then exactly one block wide at
  every LOD level, and it starts where the grown geometry starts, so the tile grid stays
aligned to the world instead of to the quad.
* `lod/gl46/quads.frag` wraps a fluid UV with `fract()` (`modf()` keeps the sign of its
  input, and the grown edge starts negative) and skips the model-tile bounds check, which
  belongs to the 16x16 tile of the model and not to a repeating water surface. Bit 11 of
  `interData.w` says the quad is a fluid; the low byte stays 0 so the alpha addin of the
  opaque path is untouched, and bits 12 and 16..23 stay as they are for Cubism's patch.

Measured with `tools/voxywater.py` on `water-test` (port 25609, a copy of `voxy-test`),
fixed cameras, render distance 5, clouds off, 854x480:

| measure | before (`840da57f`) | after |
| --- | --- | --- |
| eye-level pose, water band 600..840 x 355..400: pixels in one colour over 64 px | 5 815 | 5 088 (-12.5%) |
| eye-level pose, LOD sheet 700..840 x 355..400: same count | 4 019 | 3 292 (-18.1%) |
| eye-level pose, LOD sheet: colours in the frame | 180 | 125 |
| view from above, water 500..660 x 245..305: same count | 0 | 0 |

The last row is honest about the limit of the metric: from 250 blocks up the LOD water
already had cells smaller than 64 px per colour, so the count cannot separate the two
builds there. What separates them is the picture: in `captures/voxy/` the pose sheet goes
from one flat colour to the water pattern, and the water under the camera from one
stretched tile per LOD cell to the tile repeated per block. Most of the eye-level water
band is still one colour in both builds because it is seen at a grazing angle, where
vanilla water also converges to its average colour.

### The water moves

The baked model texture is a copy of the block atlas, and Minecraft keeps only the
**current** frame of an animated sprite in that atlas, so the copy froze on one frame.
`FluidAnimation` reads the sprite sheet and its `.mcmeta` itself (32 frames of 2 ticks
for `water_still`), and `ModelFactory` keeps every fluid model with an animated sprite.
When the frame of the client tick changes, the bake thread writes that frame into the CPU
copy of the atlas and bakes the fluid models again, then uploads only their texture: the
frame does not change the depth data, so no mesh is touched. The tick comes from
`level.getGameTime()` through `ModelBakerySubsystem.tick`, so the speed is the client
tick, one frame step per `frametime`, as vanilla does it.

Two captures of the same camera 3 s apart, water band 700..840 x 355..375 (pure LOD
water), mean absolute channel difference and changed pixels:

| build | mean diff | changed pixels |
| --- | --- | --- |
| before (`840da57f`, static texture) | 0.0 | 9 of 2 800 |
| after | 0.1 | 638 of 2 800 |

A tighter band (720..830 x 360..380) gives 0 changed pixels before and 223 of 2 200
after. The numbers are small because that water is 80+ blocks away and mipped to a nearly
uniform colour; the point of the row is 0 against non-zero, not the size.

### The transition: same pass, but no cross-fade

What the report asked for first is already true and was measured earlier in this file:
the LOD water is a TRANSLUCENT model, `getQuadTyping` puts it in the translucent bucket,
and the translucent pass is the only blended pass, sorted back to front
(`MDICSectionRenderer.renderTranslucent`).

The cross-fade over the overlap band is **not** shipped, and this is why. The alpha ramp
was written and measured: a quad stays opaque over its own cells and fades to nothing over
the `FLUID_EDGE_EPSILON` cells it was grown over. It produces a soft edge, but it also
re-opens the holes that the growth was added to close: at a LOD level boundary the crack
is **outside** both quads' cells, so any fade there makes it visible again. Measured with
the ramp in place, the view from above gained 118 dark pixels (0 before) and the captures
show thin black lines along the level boundaries. The ramp was removed again.

A fade that does not touch the growth band has to key on the distance to the vanilla
render distance, and that value is not in the shader: the scene block is
`mat4 MVP, ivec3 baseSectionPos, uint frameId, vec3 cameraSubPos` (96 bytes), and Cubism's
patch appends its own fields at byte 96 (`VoxySectionRendererMixin` uploads the face
region there).

### The distance fade was built and measured, and it is not shipped

The value now reaches the shader **without touching the 96 byte block**: the Vulkan
terrain pipeline pushes `float start, float width` as an 8 byte push constant
(`VkShaderPipeline.Desc.pushConstantBytes`, pushed in `VkTerrainRenderer.renderTerrain`
right after `pipeline.bind`), and the GL terrain shader gets two plain uniforms
(`Shader.setUniformFloat`, set in `MDICSectionRenderer`). `WaterFade` reads
`options.getEffectiveRenderDistance()*16` once and logs it. In `quads3.vert` the fade is
`clamp((cameraDistance - start)/width, 0, 1)`, interpolated to `quads.frag`, which
multiplies it into the alpha **after** `computeColour` (that call sets the water alpha, so
an earlier multiply is overwritten). Only fluid quads get a value below 1; the pass
constant stays 1, and the opaque and temporal passes push a start far behind the camera.
Both facts were proven in game: the log line printed the value, and a debug tint
(`-Dvoxy.debugWaterFadeTint=true`, red where the fade is below 1) painted the band, 27
pixels at the eye-level pose.

It is not shipped, because it does not do the job and it breaks the other rule. Same two
cameras, `water-test`, 854x480, LOD sheet band 500..854 x 335..380:

| build | dark pixels in the band | largest row-to-row colour step (x 660..850, y 335..380) |
| --- | --- | --- |
| no fade (shipped) | 2 | 7.3 |
| ramp of 16 blocks | 2 | 7.3 |
| ramp of 32 blocks | 2 | 7.8 |
| ramp of 64 blocks | **52** | 8.3 |

* The step does **not** go down, it goes up: the water alpha is already small, so
  multiplying it moves the picture by at most **4.3/255** along 25 rows, and the dark dip
  at the seam gets deeper, not softer ((62,80,150) becomes (61,77,141) at y 350).
* A ramp wide enough to be seen **re-opens the holes**: 50 dark pixels appear in the band,
  the sea bed and the foliage behind the water show through where the sheet thins out.
  The narrow ramps keep 2 dark pixels only because they change the picture by about
  1/255 over 3 or 4 rows, which is invisible at this render distance (16 chunks here, so
  the vanilla boundary sits two rows under the horizon).

So the LOD/vanilla water seam is not an alpha step that a ramp can smooth. It is a
colour and texture difference between the flat LOD sheet and the textured near water at
the same distance. The measurement is kept in `tools/waterfadeband.py` and
`tools/voxywater.py --grad`, so the next attempt starts from these numbers.

### The dissolve: built, measured, and not shipped either

After a retest in game the report was: the LOD water **covers what is in front of it**,
it is **too pale and too opaque**, and the seam is still a hard step. The proposed tool
was a dissolve: keep or drop each water pixel by a stable screen-space noise against its
coverage, so the edge becomes a grain that thins out and a dropped pixel shows what is
already drawn under it.

It was built as one feature, with the value still outside the 96 byte scene block (8 byte
push constant on Vulkan, two uniforms on GL, `WaterFade` logs `Voxy water dissolve starts at
256.0 blocks, over 64.0 blocks`). Water coverage was the product of two ramps:

* the **grown band**: a water quad grows `FLUID_EDGE_EPSILON` cells past its own cells to
  close the cracks of a level boundary; the outer part of that band is diced out with the
  noise, the inner 55% stays opaque so the cracks stay closed;
* the **distance**: full coverage past the vanilla render distance, diced in from there.

Measured on `water-test`, 854x480, same two cameras:

| measure | before | with the dissolve |
| --- | --- | --- |
| dark pixels, eye-level pose region 600..850 x 320..400 | 24 | **189** |
| dark pixels, view from above region 560..850 x 235..345 | 0 | **7** |
| colour gap sheet / near water, eye-level (mean channel) | 40.5 | 41.2 |
| largest row-to-row step at the seam | 4.6 | 4.7 |
| pale pixels inside the near-water box | 608 | 609 |

It is **not shipped**: three of the four numbers get worse or stay the same. Thinning the
water over the sea removes the surface and shows the sea bed, which is dark, so the
coverage route cannot soften this seam. The gap of 40.5 between the sheet and the near
water at the same distance is a **colour** gap, not a coverage gap.

One finding is worth keeping for the next attempt: the far sheet reads **(199,202,218)**,
almost grey, against **(167,192,239)** for the near water, and the vanilla render-distance
fog is switched off on purpose (`MixinFogRenderer` sets `renderDistanceStart/End` to
999999999). So the LOD water is drawn without the biome water tint and without the haze
that makes the near water dark blue. Tinting the fluid quads with the biome water colour,
the way vanilla does it, is the next thing to try: it is a bake-side change in
`ModelFactory`, it cannot open a hole, and it targets the colour gap directly.

### The water tint was already the vanilla one

The next step was to tint the LOD water quads with the biome water colour at bake time.
A log line in `ModelFactory` (one per fluid model, `Voxy fluid tint: ...`) shows it is
already the case, straight from vanilla:

```
Voxy fluid tint: Block{minecraft:water}[level=0] sources=1 biomeDependent=true plains=0xff3f76e4
Voxy fluid tint: Block{minecraft:lava}[level=0] sources=none biomeDependent=false plains=0xffffffff
```

`0xff3f76e4` is the plains water colour, the same value `BlockTintSources.water()` gives,
and the model is marked biome dependent, so each section gets its own biome colour from
the LUT. Lava has no tint source and keeps its sprite colour; ice and the other blocks are
not fluids and never take this path.

A fallback was added for a fluid whose model has no tint source (use
`BlockTintSources.water()` for water only), then removed: it never triggers, and two
captures of the two builds differ by less than the session to session spread, so it had no
gain (see the numbers below). The tint is therefore not the cause of the pale sheet.

### The fog was not added, on purpose

`MixinFogRenderer` sets `renderDistanceStart/End` to 999999999 so the vanilla chunks do not
fade out at the render distance. That is the whole point of voxy: the LOD replaces the
fade. Adding the vanilla distance fog to the LOD water only would make the LOD water fade
while the vanilla water next to it does not, which is a new colour step, not a smaller one.
Nothing was added.

### Where the colour gap still comes from

Same two cameras, `water-test`, 16 chunks, 854x480. `tools/waterseam.py` prints the four
numbers of the report; it takes the sheet box and the near-water box below.

| run | gap sheet / near (pose) | largest row step | dark (pose) | dark (from above) | sheet over near water |
| --- | --- | --- | --- | --- | --- |
| `r5base`, first session | 40.5 | 4.6 | 24 | 0 | 608 |
| `ref_a`, same build as delivered | 41.2 | 4.5 | 2 | 0 | 611 |
| `ref_b`, same build | 41.2 | 4.6 | 2 | 0 | 608 |
| `ref_c`, same build | 41.2 | 4.7 | 2 | 0 | 609 |
| `tint1`, with the tint fallback | 41.3 | 4.5 | 2 | 0 | 601 |

Three launches of one build give the same gap to a tenth and the same dark count, so the
reference is 41.2 / 4.6 / 2 / 0 and the 24 of the first session was an outlier. The tint
fallback lands inside that spread, which is why it was thrown away. Two captures of the same scene show the far sheet at **(69,88,156)** against
**(34,48,109)** for the near water, and the opaque pass tinted green
(`-Dvoxy.debugPassTint=opaque`) shows that the pale area in the view from above is **not**
LOD opaque terrain. The remaining causes to look at, in this order: the mip level of the
water sprite at 256 blocks (the LOD sheet is flat, the near water is not), and what sits
behind the surface at a high LOD level, where the water column has no bed under it, so the
sheet blends over the sky instead of over the dark sea bed.

### The 41.2 gap was measuring vanilla water, not the LOD sheet

The sheet box used until now starts at y 340 and holds **vanilla** water out to the
render distance (16 chunks = 256 blocks), with the LOD sheet only in its top rows. The
tint capture `-Dvoxy.debugPassTint=translucent` marks exactly the pixels the LOD water
pass draws (magenta), so the two can be separated: `tools/waterseam.py` now takes that
capture as a mask and prints the LOD water colour on those pixels only.

| run (same build) | LOD water | near water | gap | old sheet-box gap |
| --- | --- | --- | --- | --- |
| `ref_a` | (50,68,139) | (34,48,109) | **21.8** | 41.2 |
| `ref_b` | (50,68,139) | (34,48,109) | **21.7** | 41.2 |
| `ref_c` | (50,68,139) | (35,48,109) | **21.6** | 41.2 |

So the real reference to beat is **21.7**, not 41.2, over 1 598 masked pixels.

### Cause 1, the mip level: measured, no gain, thrown away

Water sampled the atlas with `textureGrad` over the whole merged span, so at 256 blocks
the sprite collapsed to its lowest mip. Sampling the finest mip for water
(`textureLod(..., 0.0)`, water only, in `quads.frag`) gives a gap of **21.1** against
21.7, which is 3% and inside what one launch can tell. The change was reverted.

### Cause 2, what sits behind the surface: the sky is not it

`-Dvoxy.debugWaterNoBlend=true` draws the translucent pass without blending, so the same
pixels show the raw water colour: **(84,105,180)** blended against **(50,68,139)** drawn.
The water is therefore **darker** than its own colour because something dark is already
behind it: it is not blending with the sky. Emitting a water bottom quad would fix a
problem that does not exist, so nothing was emitted and no depth was invented.

`-Dvoxy.debugWaterAlpha=64` (forces the baked fluid alpha) leaves the sheet at 21.6, so
the baked sprite alpha is not the lever either. What is left to explain is why the LOD
water blends over its dark backdrop **less** than vanilla water does at 40 blocks: either
the blend factor the pass uses, or the colour of what is behind it at that LOD level.
That is the open item.

### The vanilla water at the same distance is the witness, and the water colour matches it

Three colours from the same frame (`pose`, 256 blocks to the horizon), read on the
pixels the water pass draws (magenta mask) and on the flat vanilla sea under it:

| water | colour |
| --- | --- |
| LOD water, drawn (`ref_a`) | (50,68,139) |
| LOD water, no blend (`noblend`) | (84,105,180) |
| vanilla water at ~250 blocks (`ref_a`, outside the mask) | (84,104,179) |

So the LOD water's own colour is the vanilla one to the unit: the sprite, the biome
tint and the baked light are right, and cause 1 (lighting) gives nothing to fix. The
whole gap comes from the **blend**: vanilla water is dark at 40 blocks (34,48,109) and
bright at 250 blocks (84,104,179) in the same frame, so vanilla water itself moves by
50 over that distance. The LOD sheet, which is blended over a dark backdrop, lands at
(50,68,139): **inside the vanilla spread**, 21,7 from the near water and 34 from the
vanilla water at its own distance.

That is why nothing was shipped: matching the near water exactly would need the sheet
to be brighter than vanilla water at the same distance. What the pass does with alpha
is still not explained: `-Dvoxy.debugWaterAlpha=64` changes nothing, so the translucent
alpha does not come from the baked sprite alpha. That is the open item.

### The sheet does not draw over vanilla terrain: the number is zero

Masked count of LOD water pixels against what the plain frame shows under them:

| view | LOD water pixels | on terrain | on sky | on water |
| --- | --- | --- | --- | --- |
| `pose` | 7 574 | **0** | 0 | 7 574 |
| `down30` | 15 116 | **0** | 15 (pale water) | 15 101 |

The stencil test (LOD water only where the vanilla depth is FAR) holds, so no LOD water
pixel is drawn over vanilla terrain. The old "608 pixels of sheet over near water" was
the contaminated box, not an overlap. In `pose` the LOD band spans rows 318–368 and the
vanilla water starts at 369, so the two do not even meet; in `down30` the sheet's stair
edge stops at the island coast and its grid of one-block tiles is the LOD water itself.
So what Killian sees close up is the **grown edge band** of the quads seen at close
range (`FLUID_EDGE_EPSILON`, two cells at 256 blocks), not the sheet covering the near
world. Captures: `captures/voxy/seam_zone_ref_a.png`, `seam_zone_noblend.png`,
`seam_zone_ref_a_down30.png`.

### The dark band was the blend, and the fix is drawn opaque

Killian saw no change at all, and he was right: every water turn so far ended in "no
clear gain" and was thrown away. So the test changed. A difference on the crops comes
first, the numbers only check that nothing got worse.

Two candidates were built, captured and rejected on sight (`captures/voxy/coast4x_*`,
`coast_down30_*`):

| candidate | far-water holes, eye level / from above | what it looked like |
| --- | --- | --- |
| bounding the grown band (alpha fade inside it) | 76 / 362 | white speckles and black lines in the band |
| edge fade over the last 64 blocks | 342 / 4 546 | the water disappears before the border, the bed shows |
| **water drawn opaque** (shipped) | **2 / 0** | smooth deep blue, no grid, no stripes |

The cause of the grid of one-block tiles and of the dark striped band was the blend
itself: the sheet is blended over the sea bed, not over more water, so every tile shows
the dark bed under it. Drawing the water at its own colour (`colour.a = 1.0` for fluid
quads in the translucent pass) removes the grid and the stripes, and it never opens a
hole: the far-water hole count stays at 2 pixels at eye level and 0 from above, the
seam step stays at 4,6 and the LOD water still draws 0 pixels over vanilla terrain.

### Water alpha has a floor, and the biome tint table no longer shifts

Drawing the water at alpha 1 removed the dark band, but it also removed the depth and
the relief under the surface: at LOD range the sprite alpha is low enough that the dark
sea bed shows through and the sheet turns into a dark band with a grid of one-block
tiles over it. Both are true at once, so the alpha has a floor instead
(`WATER_MIN_ALPHA_VALUE`, 0.90 in `lod/gl46/quads.frag`): the water is drawn translucent,
and never so translucent that the bed shows as a band. Measured against the opaque build
of `57ee53a8`: far-water holes 2 and 0, seam step 4,3 against 4,6, LOD sheet against near
water 19,5 against 20,2. A floor of 0.82 was captured first (`captures/voxy/alpha82_*`)
and rejected on sight: the stripes come back in the far water.

The biome tint table had two real faults, both in Java:

* `ModelFactory` skipped the write of a null biome slot **and** the pointer advance with
  it, so every biome after the first empty slot landed one slot early. Water then took a
  neighbouring biome's colour, which is exactly a hard band where two biomes meet.
* kelp and other plants that hold water are not biome coloured, so packing cleared their
  biome bits; the fluid mesher swaps in the water model and kept biome 0. Their cells
  drew with the colour of biome 0. `RenderDataFactory.restoreFluidBiome` takes the biome
  back from the raw cell.

The tint mixture itself is still one colour per quad: vanilla blends the water tint over a
few blocks, and a LOD cell is 2^level blocks wide, so a border is still a stepped line at
quad scale. Blending it needs a per-vertex tint, which is not written yet.

### Render distance 5 cannot be set in this client

Every retest asks for a measurement at 5 chunks. `water-test/options.txt` is written with
`renderDistance:5` (and `simulationDistance:5`) after the client is stopped, and 26.4
**rewrites the file to 16 and 12 at load**, every time: 5, 8 and 12 all come back as 16,
while `maxFps` and the other keys written next to them are kept, so the file is read and
these two keys are clamped. The log then says `Changing view distance to 16, from 10`.
`tools/voxywater.py` now stops the client before it writes the file (its own shutdown used
to put the old value back over the new one), which removed that race but not the clamp.
All the captures above are therefore at 16 chunks, where the vanilla boundary sits two
pixels under the horizon at the eye-level pose.

## Planet-face masking on the Vulkan core

Cubism draws the cube planet once per face and masks the faces the camera cannot see.
On the Vulkan core that was impossible, because the geometry contract lived inside the
setup pass. It is exposed now, see `docs/voxy-vulkan-face-masking.md` in the Cubism repo:

* `VkCompositor.ensureSetupPipeline` declares bindings **0** (current face depth), **1**
  and **2** (depth of the faces already drawn) and a **12 byte** push constant
  (`vec2 scaleFactor` + `uint faceIndex`). SPIR-V refuses a global for the face index.
* `post/setup_stencil_depth.frag` masks the pixel where an earlier face is closer than
  the current one when `faceIndex > 0`. With `faceIndex == 0` it runs the old test
  (`discard` where the vanilla depth is `FAR`), byte for byte the same behaviour, which is
  the path every other user takes.
* `VkRenderCore.renderFrame(..., VkFaceMask)` is the entry point: pass
  `VkFaceMask.NONE` for the normal frame, or the face index and the two earlier depth
  images. `VkRenderCore.depthTarget()` gives Voxy's own per-face depth target.
* `-Dvoxy.debugFaceIndex=1` forces the masked branch with the current depth as both
  earlier faces, which draws the LOD over the vanilla terrain; a frame that changes that
  way proves the push constant and the bindings reach the shader. Off by default.

### The contract, in three lines

1. Pass one thing: `VkRenderCore.renderFrame(..., int faceIndex)` at your opaque
   render point, with the face you are drawing (0 means "no masking", 1 and up mask).
2. Voxy keeps its own two depth images: it copies the face's depth itself and feeds it to
   the next face, so you provide no depth view and no layout.
3. The only thing reported back is the counter line `Voxy VK face mask: N fragments
   rejected by the mask`, one per 20 frames while a face index above 0 is in use.

Measured counter (`-Dvoxy.debugFaceMaskStats=true`): **0 fragments rejected at face index
0**, and 308 410 to 409 920 per pass (mean 335 557 over 179 passes) with the masked branch
forced. That forced run shifts the earlier faces on purpose, so 22 655 of 248 000 pixels in
the eye-level capture differ from the unmasked one: the mask does reach the picture. It is a
probe of the branch, not a face result. A real "back face not drawn, no hole on the front"
picture needs two real faces, so it needs Cubism to call the entry point.
