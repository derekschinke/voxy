# Model and terrain reduction checks

The [comparison](../../tools/check-model-parity.sh) compiles [ModelParity.java](../../tools/ModelParity.java) against the original Voxy 26.3 build at `1db539c0` and the 26.4 candidate. Each JVM boots its own game registry. The reference run omits Fabric startup, so upstream logs that Voxy is running without Minecraft. Both VoxelizedSection and Mapper come from the corresponding Voxy classes. An empty mapping backend discards registry writes. The script uses a temporary directory for binary comparisons and needs no game world or display.

## Results by scope

| IDs | Comparison | Result |
| --- | --- | --- |
| da04, da06 | All 1,048,576 block IDs with cycling biome and light fields. Four reductions of 256 sections, covering 149,760 coarse cells. | Packed values and the default per-level block and biome selections match. This tests valid fields and section layout. The voxel fixture stores eight actual block states. |
| da05 | Write every vanilla state through the 26.3 StateEntry serializer, then migrate, reserialize and decode it in 26.4. | All 35,723 states kept their IDs and opacity. Both old jukebox states retained their record flag with the new playlist property at its default. Reopening the records needed no second migration. |
| da10, da12 | Three sets of 65,536 reductions. Every pair of achievable total block and sky light values for eight air cells. | The default block and biome choices and all 14,641 air-light results match. The inputs cover ties, opposing channels, 0 and 15, leaves, glass, lava, water and waterlogged stairs. |
| da11, da13, co53 | Four lighting and fluid policy combinations. | The explicit upstream policy matches the original values byte for byte at all four levels. The table below separates disagreements from test failures. |
| mo06, mo13, mo14, mo23, mo25 | The shared software rasterizer API, model queries, face masks, depth, partial tint and the legacy four-level mip packing API. | Byte comparisons passed on 65,536 model flags, 1,536 face flags, 1,536 generated face textures, 256 packed atlases and 768 transformed raster passes. |
| mo17 | 1,024 generated 32 × 32 planes with row-bounded skips. | Emitted quad data, dimensions and order matched. Each quad was independently expanded to check coverage and overlap. |
| da10, mo13 | Vanilla state opacity and block texture resources. | 35,721 state names in common have identical opacity. The two remaining upstream states acquired the jukebox playlist property in 26.4. The two altered PNGs are the jukebox top and side. For the other 1,298 PNGs, all rasterized tile atlas hashes matched using the legacy mip API in both darkening modes. |

These are CPU data comparisons. Rasterized vanilla tiles use a full-face quad. The native comparison still needs the real stitched atlas, multipart model transforms, animated resource packs, final shader sampling and level transitions under motion. The 26.4-only states and assets have no corresponding 26.3 comparison.

## Light and fluid policy

The values below count changes against the 196,608 upstream single-step reductions. They exclude the separate multi-level checks.

| JVM properties set to true | Block or biome changes | Light changes |
| --- | ---: | ---: |
| None | 0 | 129,510 |
| `voxy.upstreamMipLight` | 0 | 0 |
| `voxy.waterFirstMip` | 143,595 | 129,510 |
| Both | 143,595 | 98,751 |

The default takes the highest block and sky light independently for any non-air reduction. The fork retained this policy because commit `ca1bef1a` records dark seabeds when the most opaque block wins and contributes its interior light. For the upstream policy use `-Dvoxy.upstreamMipLight=true` and leave fluid preference off. Optional fluid preference chooses a top-row fluid first, including waterlogged blocks. When both options are enabled the chosen fluid contributes its own light. All-air reductions always round block light down and sky light up. An independently coded reference checked all four policies.

These options apply when reducing new sections for ingestion and import. Existing cache entries keep their previous values. Compare each policy on a fresh disposable cache generated from the same input. Avoid mixing policies in an existing player cache.

## Additional regressions

The [model sampling tests](../../src/dhTest/java/me/cortex/voxy/client/core/model/ModelSamplingTest.java) run under `checkModelIdentity`.

- **mo17.** A value in row zero moved to row three after skipping 100 cells. The mesher now finishes the partial row before moving the cursor. 1,024 sparse planes passed reconstruction.
- **mo06, mo11, mo14, mo23.** A far-plane sample set the stencil count to 127 on its first hit. Another case wrapped to zero after 128 layers. Depth clamping now changes only the depth field and the count saturates at 127. Both tint states passed through 256 layers. Two translucent shell orders and an opaque occluder passed.
- **mo06, mo13, mo14, mo15.** Masks now include partial words and rectangular bounds use the row width. Tests exercised 289 dimensions in three modes, 16 leaf coverage patterns, and 72,576 alpha samples against the 26.4 MipmapGenerator for cutout and strict cutout, with and without bias.
- **mo32.** Animated fluids use the game's frame dimensions, including width-only or height-only metadata. The check covers frame timing, loop wrap, the ABGR atlas region and rejection of a mismatched sprite. A rejected fixture deliberately produces one warning. Live interpolation, reloads and GPU upload timing still need game comparisons.

## Reproduce

Use Java 25 with `VOXY_CP_263` and `VOXY_CP_264` set to absolute classpaths beginning with the respective Voxy artifacts and including that version's game client, Sodium, Fabric Loader, supporting libraries and LWJGL core native. The 26.3 run used Netty buffer and codec-base 4.2.16.Final and the cached 3.4.3-mojang macOS arm64 LWJGL native with LWJGL 3.4.3. Run from the repository root.

```sh
bash tools/check-model-parity.sh
./gradlew checkModelIdentity
```

The [differential and migration run](../../../closure/equivalence/compare-resumed.log) and [regression run](../../../closure/equivalence/regress-resumed.log) used locally compiled changed classes ahead of the previous `0d0ace88` JAR. The [before](../../../closure/equivalence/edges-before.log) probe used that JAR alone. These independent runs are separate from the integrated build.
