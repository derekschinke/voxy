# Windows packaged rendering checks

The [machine-readable record](windows-render-results.json) pins the 26.3 reference
`1db539c05e86e9d655f4ba4af1a349ef239c938f` and the 26.4 candidate
`e759e726913061a79d54d376090e69a5dc3da196` by artifact hash. Raw output is in
`../render-3ad2709`. JDK 25, Windows x64, RTX 5090, driver 621.47 and the
isolated Khronos validation layer from LunarG 1.4.370.0 were used.

## Findings

- **Coarse light (da11), partially equivalent.** The default preserves brighter
  seabeds by selecting each channel's maximum. This changed lighting for
  129,510 of 196,608 reductions. Both the winning block and biome matched
  throughout. Either `-Dvoxy.upstreamMipLight=true` alone or
  `-Dvoxy.upstreamRendering=true` reproduced the full reference byte stream.
  Explicitly disabling the individual switch under the preset reproduced the
  default byte stream. Keep separate caches. Changing switches does not
  regenerate already stored reductions. The optional water-first rule changed
  143,595 block/biome selections and is excluded from upstream comparisons.
- **Models and storage inputs.** 35,721 matching state opacities and 1,298
  unchanged source PNGs agreed. The two jukebox states and two changed
  jukebox textures were excluded from that overlap. Migration and reopen
  succeeded for all 35,723 old states. The shared model fixture matched
  byte-for-byte. It excludes in-game effects such as dynamic resource packs.
- **26.4 updates through upstream 62d5ef5d.** The port now preserves default
  tint and discard metadata on quads lacking a material, avoids dereferencing
  the absent material during layer selection, and passes Sodium's water mask
  to begin when bypassing Sodium draws. The existing fluid path adds callback
  offsets without cloning quads. The test checks all four flag combinations,
  positions, and UVs. The sampler still clamps to the highest available atlas
  index, one below the mip count. The visible effect of this difference
  requires a reduced-mipmap comparison.
- **Native Vulkan.** Default and optional subgroup runs each completed four
  contexts, 512 queue dispatches, four dynamic rendering batches, 32- and
  64-thread traversal tests, and teardown with zero live buffers. The loader
  confirmed insertion of the Khronos device layer. Both runs completed
  synchronization validation without reported errors. The fixture caught a
  stale test vector after extending section Y coordinates. Its new input
  varies the position low nibble separately from the translucent overflow
  bits and checks the base vertex of each draw. The signed jitter, depth
  pyramids, masks, atlas, resize failure and shutdown checks exercise real
  Vulkan resources. They cannot certify a full Minecraft frame or an active
  Iris pack.

## Reproduce

Place the two checkouts in sibling directories named `reference` and `voxy`.
Set JAVA_HOME to JDK 25. Run from the candidate checkout with a new output
directory. Supply the folder with the validation layer DLL and manifest.

```powershell
$init = (Resolve-Path tools/windows/classpath.gradle).Path
Push-Location ../reference
.\gradlew.bat -I $init writeCp jar
Pop-Location
.\gradlew.bat -I $init writeCp jar
python tools/windows/render_tests.py ../render-repeat build/libs/voxy-0.2.21-beta-e759e72.jar --reference ../reference/build/libs/voxy-0.2.21-beta-1db539c.jar --layers ../vk-sdk/Bin
```

The runner skips Gradle main class directories and loads the tested classes
and shaders from packaged JARs. The two device settings differ only in
`voxy.vkSubgroupScan`, `voxy.vkTraversal64` and `voxy.hizSubgroup`.
Test duration includes compilation and readback and is unsuitable for FPS comparisons.

## Upstream ambient occlusion on Vulkan

The Vulkan mesh producer baked native corner shading even with upstream AO
selected. Removing only the shader interpretation left the packed fields
in place and increased the short-view count to 3,064 pixels in the diagnostic
run `probe-ao`. Commit `e759e726` instead gates corner packing in
`RenderDataFactory` on the AO policy. Native corner shading remains available
with the default settings.

On a copied world at (16.5, 170, 6.5), yaw 0 and pitch 20, the 26.3 OpenGL
reference and both 26.4 Vulkan candidates used matching route code and
854 by 480 captures. Both candidates used `-Dvoxy.upstreamRendering=true`.
The table counts pixels where any RGB channel differs from the reference by
more than 32. The last column counts the subset of remaining pixels that
also changed by more than 32 when adding `-Dvoxy.debugWaterTint=true` to the
same candidate. The diagnostic paints Voxy fluid quads magenta.

| View | Before (07bafcd) | After (e759e72) | Also changed with fluid tint |
| --- | ---: | ---: | ---: |
| Eight chunks | 91 | 83 | 77 |
| Two chunks | 2,161 | 161 | 80 |
| Eight restored | 91 | 83 | 77 |

The short view's mean maximum channel error fell from 1.35888 to 0.09248.
At pixel (617, 358) the reference RGB was (173, 203, 255), the candidate
(97, 130, 193), and the tinted capture (240, 37, 255). This implicates
visible LOD fluid at that location. The images alone cannot establish
whether the difference comes from geometry, depth testing or blending.
Next compare the fluid faces and levels in `lod/gl46/quads.frag` using
`voxy.debugWaterTintByLevel` alongside the tint switch, then inspect the
translucent pass in `VkTerrainRenderer` against upstream at the same pixels.
Check the short-view horizontal edges at rows 398 and 458 separately.

Recheck these saved profiles using Python, NumPy and Pillow from the
candidate checkout. The optional water comparison verifies the same mod
hashes and uncompressed route contents across the two final runs.

```powershell
python tools/windows/check_upstream_ao.py ../runs/ref2 ../runs/w-vkpolicy ../runs/final-vkpolicy --water ../runs/probe-waterpixels
```
