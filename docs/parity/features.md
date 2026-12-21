# Feature index for the 26.4 candidate

Use the ID to find the twelve renderer and Iris dispositions in [cases.csv](cases.csv). The [register](register.json) holds the reference, original behavior, scoped revision history and remaining checks. A row can have several distinct backend changes. The summary shows the latest recorded observation.

## Build and packaging

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| bu01 | Minecraft target | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu02 | Loader and API | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu03 | Sodium dependency | Targets 0.9.4 for 26.4. Removes the explicit 0.9.3 allowance. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| bu04 | Iris distribution | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu05 | Java and build tooling | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu06 | Entry points and server provider | The packaged client loaded the access widener, 48 mixin registrations and 15 bundled libraries. Optional target-specific and server paths require separate tests. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu07 | Client and common mixins | The packaged client loaded the access widener, 48 mixin registrations and 15 bundled libraries. Optional target-specific and server paths require separate tests. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu08 | Custom uniform access | Removes the accessor. Retains the requested pack dependencies and consumes Iris frame uniforms with explicit dynamic values. | [iris.md](iris.md) |
| bu09 | Game access rules | The packaged client loaded the access widener, 48 mixin registrations and 15 bundled libraries. Optional target-specific and server paths require separate tests. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu10 | Base native packages | The packaged client loaded the access widener, 48 mixin registrations and 15 bundled libraries. Optional target-specific and server paths require separate tests. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu11 | Additional architectures | Same option, avoids duplicating the Apple silicon declarations. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu12 | Native graphics libraries | Also compiles against Shaderc and VMA supplied by the game at runtime. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu13 | Database and codec dependencies | The packaged client loaded the access widener, 48 mixin registrations and 15 bundled libraries. Optional target-specific and server paths require separate tests. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| bu14 | Optional Chunky dependency | Uses a string-targeted mixin. A developer can supply runtime.chunky_version for local launches. | [storage.md](storage.md) |
| bu15 | Benchmark suite | Retains both and adds MemoryCopyJMH. Select with -PvoxyBenchmark=MemoryCopyJMH. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| bu16 | Regression suite | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu17 | Shader and capture tooling | Two identical builds from clean Git archives with verified pinned dependencies and 24 regression entry points. See runtime table for actual client scope. | [verified-rebuild.log](../../../verification-26.4/parity-implementation/verified-rebuild.log) |
| bu18 | GitHub Actions | CI includes shader tools and registry-backed imports. Hosted workflow not run. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| bu19 | Documentation and license files | Expanded README and three port and water notes. License file unchanged. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |

## Settings and commands

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| co01 | Settings entry points | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| co02 | Global settings file | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co03 | Apply and reset | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co04 | Enable Voxy, enabled | Retained, subject to backend support and per-save opt-out. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| co05 | Service threads, service_threads | Retained. Changing the count updates the pool. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| co06 | Use Sodium threads, dont_use_sodium_builder_threads | Retained, including shared semaphore and reload. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| co07 | Chunk ingestion, ingest_enabled | Retained. Chunky checks the same instance gate. Manual imports have a separate gate. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| co08 | Voxy rendering, enable_rendering | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| co09 | Subdivision size, sub_division_size | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co10 | Render distance, section_render_distance | Same UI range on compute OpenGL and Vulkan. GL 4.1 caps the UI and terrain selection at 512 chunks. | [gl41.md](gl41.md) |
| co11 | Environmental fog, fog_mode, option ID voxy:eviromental_fog | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co12 | SSAO, ssao_mode | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co13 | Fog and SSAO availability with Iris | Guard compositor availability by patch presence. Allow a null engine during shutdown. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co14 | Nether fog, nether_fog_distance | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co15 | End fog, end_fog_distance | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co16 | Per-save config.json | Check nested config fields before opening databases. Refuse unimplemented routing. | [storage-structure.log](../../../verification-26.4/parity-implementation/storage-structure.log) |
| co17 | Languages | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co18 | Registration and permissions | Retained. Neither revision registers dedicated-server commands. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| co19 | /voxy reload | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| co20 | /voxy import world <world_name> | Completion and execution share a root. Paths round-trip through Brigadier and directory streams close. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| co21 | /voxy import bobby <world_name> | Completion and execution share a root. Paths round-trip through Brigadier and directory streams close. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| co22 | Save and Bobby completion | Completion and execution share a root. Paths round-trip through Brigadier and directory streams close. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| co23 | /voxy import raw <path> | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co24 | /voxy import zip <zipPath> [innerPath] | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co25 | /voxy import current | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co26 | /voxy import distant_horizons <sqlDbPath> | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co27 | /voxy import cancel | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| co28 | /voxy debug verifyTLNChildMask [attemptRepair] | Same handler and verifier. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co29 | /voxyresize <w> <h> | Test-only window resize with both dimensions in 64 to 8,192. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co30 | /voxyleave | Test-only queued disconnect to title screen. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co31 | Key bindings and occlusion switches | Unchanged. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co32 | F3 version | Same four states using 26.4 registry keys and debug groups. | [vulkan.md](vulkan.md) |
| co33 | F3 instance and rendering | Refresh material IDs without rebuilding meshes. Expose per-level accounting and nonblocking timing. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| co34 | F3 GPU debugging | Refresh material IDs without rebuilding meshes. Expose per-level accounting and nonblocking timing. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| co35 | exclusiveLock | Extended to GL 4.1 and Vulkan. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co36 | forceGpuSelectionIndex | Retained startup mixin. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co37 | geometryBufferSizeOverrideMB | Use the reported page size, clamp to the last byte and update commitment only after GL success. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| co38 | glDebug, hierarchicalShaderDebug, enableShaderDebugPrintf | Retained on the compute GL path. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co39 | verifyBuiltSectionOffsets, verifyMeshing, verifyNodeManager, checkSSBOMaxSize | Same property readers. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co40 | trackBuffers, ensureTrackedObjectsAreFreed, trackObjectAllocationStacks, verifyWorldSectionExecution | Retained. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co41 | Startup and tests | debug, standaloneTest, debugChunky | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co42 | API selection and device features | gl41, patchVulkanDevice (on), experimentalNativeVulkan | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co43 | Iris integration and material shading | disableIrisIntegration, disablePackLighting, disableTransition, opaqueWater | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co44 | Shadow isolation | disableDistantShadows, disableTerrainShadows, disableShadowMaps, disableShadowOverlap | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co45 | Coverage and timing | sodiumCoverage (on), gpuTimer, debugFogUnstretched, debugRecordAfterMainPass | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co46 | Depth hierarchy and face masks | hizSubgroup, hizCompare, depthSampleCombinedView, debugFaceIndex, debugFaceMask, debugFaceMaskOffset, debugFaceMaskStats | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co47 | Mesh and material diagnostics | debugBiomeTint, debugFluid, debugWaterAlpha, debugQuadCorners, debugQuadCounts, debugBlockQuads | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co48 | Fluid counters | debugFluidStats, debugFluidMarker, debugWaterOnly | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co49 | Pass diagnostics | debugPassTint, debugTintOnly, debugOpaqueTint, debugTranslucentTint, debugDrawCounts, debugLight | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co50 | Water diagnostics | debugWaterFace, debugWaterInvisible, debugWaterNoBlend, debugWaterNoCull, debugWaterTint, debugWaterTintByLevel | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co51 | Draw and depth probes | directDrawTest, directDrawOpaque, opaqueNoDepth, debugNoChunkBound, debugNoDepthTest, debugNoStencil | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co52 | Translucent ordering | translucentDepthPass (on), translucentBehindWater (on), translucentSkipBound (none), translucentHardcode, translucentNoSort, translucentPaintAll | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co53 | Water geometry and visibility | waterFirstMip, waterNoOcclusion, waterForceVisible, waterInOpaque, waterForceCenter, waterScale100, waterTopOnly, waterNoFragmentReject | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co54 | Water comparison and shading | waterDepthBias (16), waterDepthBiasSlope (1), waterDepthEqual, waterOnce (on), waterVanilla (on), waterBand (64), waterNoBorder, waterFlatLight, waterDirectOut | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| co55 | Flat ocean experiment | Recording follows resident geometry. After 100,000 replacements payload was zero by default and 96 bytes when enabled. | [flat-water.log](../../../verification-26.4/parity-implementation/flat-water.log) |

## Worlds and integrations

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| in01 | Fabric initialization | Recognize core GL 4.6 draw count and prevent repeated renderer startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/rc1-mods/client.log) |
| in02 | Optional mixin selection | Same filter. Adds Minecraft device, pass, Realm and server-level hooks | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| in03 | Device initialization | Restore caller state after successful depth checks and shader failures. | [amd-probe-after.log](../../../verification-26.4/parity-implementation/amd-probe-after.log) |
| in04 | Exclusive cache lock | Same lock for all three paths | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| in05 | Login and session creation | Guard compositor availability by patch presence. Allow a null engine during shutdown. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in06 | Per-session enable and disable | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| in07 | World or dimension change | Guard compositor availability by patch presence. Allow a null engine during shutdown. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in08 | Failure during renderer construction | Undo successful allocations, stop workers and detach callbacks after a failed GL constructor. | [gl-rollback-mesa.log](../../../verification-26.4/parity-implementation/gl-rollback-mesa.log) |
| in09 | Login failure reporting | Clamp invalid values and preserve all 101 slider positions. Reload retries failed storage startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/mods-check2/client.log) |
| in10 | Renderer close and session disconnect | Same session transitions, with backend-specific renderer cleanup | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| in11 | Dedicated server or remote terrain delivery | Same. The new server-level identifier helps integrated servers. No dedicated factory or remote terrain streaming protocol is registered | [storage.md](storage.md) |
| in12 | In-memory identity and lookup | Same equality, lookup helpers and JSON representation. New setter replaces the identifier after level construction | [current-cache.log](../../../verification-26.4/parity-implementation/current-cache.log) |
| in13 | Singleplayer cache | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in14 | Dimension separation | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in15 | Remote automatic world discrimination | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in16 | Named worlds behind one address | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in17 | Older multiplayer caches | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in18 | Ordinary server address and port | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in19 | Missing server information | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in20 | Realms and minigames | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in21 | Per-save storage template | Use explicit saved-server names when configured. Keep old seed fallback and retain malformed or newer config bytes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in22 | Full chunk arrival | Resolve final biome palettes at block scale. Preserve noise palette behavior. | [biome-sampling.log](../../../verification-26.4/parity-implementation/biome-sampling.log) |
| in23 | Chunk departure | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| in24 | Bobby cache compatibility | Same, including coordinate verification on direct storage lookup | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| in25 | Block removal on a section boundary | Same filters and section-relative indexing | [gl41.md](gl41.md) |
| in26 | Section becoming invisible after upload | Same | [gl41.md](gl41.md) |
| in27 | Normal and fallback visible lists | Mask reported built Sodium sections and follow the current clip convention. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| in28 | Sodium terrain draw hook | Updates the signature for 26.4. Bypasses shadow passes, invokes GL 4.1 directly and captures Vulkan matrices for a later pass | [gl41.md](gl41.md) |
| in29 | Sodium mesh fade | Same upload argument adjustment for all active paths | [gl41.md](gl41.md) |
| in30 | Builder thread sharing | Same, including freeing the shared block on shutdown and updating after Sodium renderer initialization | [gl41.md](gl41.md) |
| in31 | Apple GL teardown with Iris | Detaches bound buffer textures on Mac GL 4.1 while preserving the active texture unit | [gl41.md](gl41.md) |
| in32 | Chunky pregeneration | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| in33 | Chunky disconnect and failure handling | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| in34 | Mod Menu | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| in35 | Lithium palettes | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| in36 | Flashback recording | Read and write optional proxy identity in replay metadata. Old recordings still read. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in37 | Flashback playback | Read and write optional proxy identity in replay metadata. Old recordings still read. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in38 | Vivecraft per-pass viewports | Desktop GL and Vulkan use the selector. GL 4.1 has no such selection. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| in39 | Nvidium alternate draw path | Same desktop GL hook. Neither new backend uses that viewport path | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| in40 | Flawless Frames registration | Uses a concurrent set. One consumer can release while another keeps capture active | [vulkan.md](vulkan.md) |
| in41 | Desktop GL frame completion | Retains the completion loop and GL synchronization | [vulkan.md](vulkan.md) |
| in42 | GL 4.1 capture | Processes a snapshot of selected CPU meshes. Later changes can wait until the next frame | [vulkan.md](vulkan.md) |
| in43 | Vulkan capture | Repeats Sodium preparation without rotating the command ring twice. Requests two quiet traversals with a 512-batch limit and a three-second time check | [vulkan.md](vulkan.md) |
| in44 | Other compatibility gates | Same | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| in45 | World and ingestion interfaces | GL upload and download overloads, world provider defaults and atlas entry points restored. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| in46 | Renderer access by other mods | Factory accepts the portable constructor and legacy ModelStore overload. Per-declaration disposition is in declarations.csv. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |
| in47 | Java binary compatibility | Factory accepts the portable constructor and legacy ModelStore overload. Per-declaration disposition is in declarations.csv. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |

## Storage and imports

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| da01 | World creation and reuse | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da02 | Idle cleanup and disconnect | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da03 | Section coordinates | Reject coordinates beyond the signed 25-bit chunk range before section masking. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da04 | Terrain resolution | Same sizes and traversal | [storage.md](storage.md) |
| da05 | Block and biome registry | Keep unknown state records intact and publish IDs only after write acceptance. | [world-mapping.log](../../../verification-26.4/parity-implementation/world-mapping.log) |
| da06 | Voxel fields | Keep unknown state records intact and publish IDs only after write acceptance. | [world-mapping.log](../../../verification-26.4/parity-implementation/world-mapping.log) |
| da07 | Vanilla palettes | Resolve final biome palettes at block scale. Preserve noise palette behavior. | [biome-sampling.log](../../../verification-26.4/parity-implementation/biome-sampling.log) |
| da08 | Lithium palettes | Same source | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| da09 | Biome sampling | Resolve final biome palettes at block scale. Preserve noise palette behavior. | [biome-sampling.log](../../../verification-26.4/parity-implementation/biome-sampling.log) |
| da10 | Default coarse block and biome | Default block and biome choices matched for 65,536 reductions. The opposing-light and optional fluid policies differ deliberately. | [current-mipper.log](../../../verification-26.4/parity-implementation/current-mipper.log) |
| da11 | Coarse lighting with any non-air cell | Default block and biome choices matched for 65,536 reductions. The opposing-light and optional fluid policies differ deliberately. | [current-mipper.log](../../../verification-26.4/parity-implementation/current-mipper.log) |
| da12 | Coarse lighting with air only | Default block and biome choices matched for 65,536 reductions. The opposing-light and optional fluid policies differ deliberately. | [current-mipper.log](../../../verification-26.4/parity-implementation/current-mipper.log) |
| da13 | Fluid preference | Default block and biome choices matched for 65,536 reductions. The opposing-light and optional fluid policies differ deliberately. | [current-mipper.log](../../../verification-26.4/parity-implementation/current-mipper.log) |
| da14 | Incremental terrain updates | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da15 | Active and secondary caches | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da16 | Saving on last release | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da17 | Save queue and shutdown | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da18 | Storage configuration | Check nested config fields before opening databases. Refuse unimplemented routing. | [storage-structure.log](../../../verification-26.4/parity-implementation/storage-structure.log) |
| da19 | Default stack | Check nested config fields before opening databases. Refuse unimplemented routing. | [storage-structure.log](../../../verification-26.4/parity-implementation/storage-structure.log) |
| da20 | Section encoding | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da21 | Remapping | Accept migrated mappings with the same decoded identity. Reject conflicting states on the same ID. | [cache-migration-after.log](../../../verification-26.4/parity-implementation/cache-migration-after.log) |
| da22 | Failed section reads | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da23 | RocksDB | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da24 | LMDB | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da25 | Redis | Same backend | [storage.md](storage.md) |
| da26 | Memory | Storage integrity and round-trip checks, including failed-load recovery and LZ4 length validation. | [storage-after.log](../../../verification-26.4/parity-implementation/storage-after.log) |
| da27 | Zstandard | Separate nested compression work buffers. All four same-codec miss and hit probes passed. | [review-cache-after.log](../../../verification-26.4/parity-implementation/iris/review-cache-after.log) |
| da28 | LZ4 | Separate nested compression work buffers. All four same-codec miss and hit probes passed. | [review-cache-after.log](../../../verification-26.4/parity-implementation/iris/review-cache-after.log) |
| da29 | LZMA2 storage | Same limitation | [storage.md](storage.md) |
| da30 | Paths and delegation | Close previously opened children on failure and require a clear majority across conflicting replicas. | [storage-fragments.log](../../../verification-26.4/parity-implementation/storage-fragments.log) |
| da31 | Fragmentation | Close previously opened children on failure and require a clear majority across conflicting replicas. | [storage-fragments.log](../../../verification-26.4/parity-implementation/storage-fragments.log) |
| da32 | Read-through cache | Close previously opened children on failure and require a clear majority across conflicting replicas. | [storage-fragments.log](../../../verification-26.4/parity-implementation/storage-fragments.log) |
| da33 | Conditional routing | Check nested config fields before opening databases. Refuse unimplemented routing. | [storage-structure.log](../../../verification-26.4/parity-implementation/storage-structure.log) |
| da34 | Per-world config helper | Same source | [storage.md](storage.md) |
| da35 | Whole-chunk lighting | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da36 | Deferred conversion | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da37 | Raw section ingestion | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da38 | Integrated world seed | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da39 | Chunky generation | Snapshots preserve blocks and lights. Duplicate pending work is coalesced and drained before shutdown. | [ingestion.log](../../../verification-26.4/parity-implementation/ingestion.log) |
| da40 | Dedicated server and remote pregeneration | Same scope | [storage.md](storage.md) |
| da41 | Scheduling | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da42 | Service cleanup | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da43 | Linux core discovery | Changed. Read package and core IDs from sysfs, mark every core as non-efficiency. | [storage.md](storage.md) |
| da44 | Windows and fallback topology | Same paths | [storage.md](storage.md) |
| da45 | Native and array copying | Use MemorySegment for retained copies, reject nonempty null native ranges | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| da46 | Internal utility compatibility | Restored 15 primitive and array entry points with native-order MemorySegment access. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| da47 | Worker diagnostics | Adds lazy debug logging and a standalone-test startup flag | [storage.md](storage.md) |
| da48 | Import scheduling | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da49 | Region folders | Reject coordinates beyond the signed 25-bit chunk range before section masking. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da50 | ZIP region folders | Reject coordinates beyond the signed 25-bit chunk range before section masking. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da51 | Region contents | Reject coordinates beyond the signed 25-bit chunk range before section masking. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da52 | Legacy chunk upgrade | Same path with target game version's fixer | [storage.md](storage.md) |
| da53 | Chunk status | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da54 | Section decoding | Stream region payloads within a byte budget, close readers and separate overlapping import lifetimes. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da55 | Distant Horizons database access | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da56 | DH row selection | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da57 | DH format 1 | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da58 | DH formats 2 and 3 | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da59 | DH compression | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da60 | DH mappings | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da61 | DH position and light | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da62 | Sparse DH chunks | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da63 | Bad DH inputs | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da64 | DH completion and cancellation | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| da65 | Persistence after repeated imports | Bound streaming Zstandard decoding and merge sparse columns. Drain recursive saves. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |

## Rendering

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| re01 | Device selection | Recognize core GL 4.6 draw count and prevent repeated renderer startup. | [client.log](../../../verification-26.4/parity-implementation/runtime/rc1-mods/client.log) |
| re02 | Unsupported devices | GLSL 4.50 with ARB draw parameters now starts on Mesa. | [client.log](../../../verification-26.4/parity-implementation/runtime/settled-desktop/client.log) |
| re03 | World entry and exit | Track each MDIC shader and buffer from creation and unwind in reverse order after failure. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| re04 | Draw hook | GL and 4.1 draw there. VK captures the camera there and waits until it can record outside the game's open render pass. All three avoid drawing the normal scene during Iris shadows. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| re05 | Ordering against game transparency | Use frame-local targets and synchronize attachment stores before subsequent loads. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re06 | Camera motion and precision | GL and VK use the shared projection logic and viewport split. 4.1 subtracts the camera from each mesh origin and draws using the supplied projection or the pack's matrix. | [vulkan.md](vulkan.md) |
| re07 | Near and far clipping | Use the clamped far plane and inherit blend defaults on each active output. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| re08 | Depth convention | Derive reverse Z from the game projection across empty cutout passes. Both forest regions recovered. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| re09 | Multiple views and resizing | Roll back partial image sets on resize and exercise queue pressure. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re10 | Renderer state handoff | Track each MDIC shader and buffer from creation and unwind in reverse order after failure. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| re11 | Horizontal and vertical coverage | GL and VK keep the ring and configured range. 4.1 limits the radius to 512 chunks and selects columns around the centre of a 64-block cell. | [gl41.md](gl41.md) |
| re12 | Movement and distance changes | Prioritize siblings at the near boundary. Deck recovered after distance change. Timed ridge visibility still varies. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-priority-3/client.log) |
| re13 | Detail selection | GL retains this criterion. VK adds a near-detail test out to the smaller of 24 chunks or vanilla distance plus eight, with a projected area threshold. 4.1 uses a projected scale clamped to 1 through 4.5 and selects detail rings. | [gl41.md](gl41.md) |
| re14 | Close terrain refinement | Prioritize siblings at the near boundary. Deck recovered after distance change. Timed ridge visibility still varies. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-priority-3/client.log) |
| re15 | Missing child geometry | Prioritize siblings at the near boundary. Deck recovered after distance change. Timed ridge visibility still varies. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-priority-3/client.log) |
| re16 | Request pressure | Bound shader queues and respect indirect feature limits. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re17 | Dirty sections and adjacent blocks | Prioritize siblings at the near boundary. Deck recovered after distance change. Timed ridge visibility still varies. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-priority-3/client.log) |
| re18 | Late updates and empty nodes | GL and VK distinguish stale updates from inconsistent watches, recover missing leaf geometry and refresh the parent's eligibility for eviction. 4.1 uses its own cache. | [gl41.md](gl41.md) |
| re19 | Duplicate and stalled requests | GL and VK check request identity, masks and watches, log valid duplicates at debug level and warn after 30 seconds without child progress. A warning leaves the pending request alive. | [gl41.md](gl41.md) |
| re20 | Geometry memory policy | Separate logged prior errors from sparse page results. Detect a persistent error without looping indefinitely. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| re21 | Eviction under pressure | Use the reported page size, clamp to the last byte and update commitment only after GL success. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| re22 | Geometry transfer and readback | Roll back partial image sets on resize and exercise queue pressure. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re23 | Hierarchical traversal | Bound shader queues and respect indirect feature limits. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re24 | Depth pyramid for occlusion | GL retains the same HiZBuffer. VK uses an R32 float compute pyramid with optional reference comparisons. 4.1 has no hierarchical depth test. | [vulkan.md](vulkan.md) |
| re25 | Conservative culling near water | GL and VK expand culling bounds by the scaled fluid margin while measuring detail on the original cube. A corner behind the camera bypasses the hierarchical depth test. 4.1 uses a separate box test. | [vulkan.md](vulkan.md) |
| re26 | Loaded terrain mask | Sodium coverage reads the full translucent count. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| re27 | Whole-section coverage | Sodium coverage reads the full translucent count. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| re28 | Loaded chunk removal | Mask reported built Sodium sections and follow the current clip convention. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| re29 | Jittered visibility tests | GL keeps the hooks. VK has a shift for pack vertex drawing, but its traversal, bound and raster shader builders do not supply the same jitter hook. 4.1 uses a CPU frustum and can shift the drawn vertices. | [vulkan.md](vulkan.md) |
| re30 | Opaque and temporal draws | Bound shader queues and respect indirect feature limits. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re31 | Draw command generation | Read back counters, ordering, and draw commands on an ICD. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re32 | Indirect draw counts | Read back counters, ordering, and draw commands on an ICD. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re33 | Translucency sorting | Read back counters, ordering, and draw commands on an ICD. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re34 | Subgroup acceleration | GL retains that choice. VK includes subgroup shaders but VulkanContext.ENABLE_SUBGROUP_PATHS is false. The ordinary VK path uses the simple scan and 32-thread traversal. 4.1 uses neither. | [vulkan.md](vulkan.md) |
| re35 | Transparency and depth writes | Use active fluid depth and stencil defaults for optional overlay. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| re36 | Frame capture consistency | GL keeps this. VK waits for two quiet batches, subject to a 512-batch or three-second stopping condition, and can skip preparation for an open host submission. 4.1 drains selected mesh jobs for a snapshot. | [vulkan.md](vulkan.md) |
| re37 | Vanilla depth protection | Mask reported built Sodium sections and follow the current clip convention. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| re38 | Additional face masks | Carry full dense group counts through CPU packing, shader offsets and draw consumers. | [vulkan-compute-clean.log](../../../verification-26.4/parity-implementation/vulkan-compute-clean.log) |
| re39 | Game lighting | GL uses the updated texture view. VK binds the host lightmap and 4.1 samples it alongside the game block atlas. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| re40 | Ambient occlusion | GL retains that implementation. VK uses the shared compute shader when rendering without pack targets. 4.1 uses a separate fragment pass with 1, 12 or 24 samples outside Iris, skipping full-resolution meshes and flagged surfaces. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| re41 | Automatic occlusion quality | GL keeps the heuristic. VK selects Best below 50 million estimated samples at 24 per pixel, then Better below 150 million at 12 per pixel, otherwise Basic. 4.1 maps Auto to Basic. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| re42 | Final depth and alpha | GL and VK divide out previously applied alpha before blending again. GL also samples the separate sky texture when available. 4.1 handles depth and blending at draw time. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |
| re43 | Environmental fog | Bound only the rain interpolation step while Voxy is rendering. Six visible motion frames after the fix versus three previously. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-rain-bounded/client.log) |
| re44 | Dimension atmosphere | Align atmospheric fog scaling. Edited GL images still differ from the control. | [off.csv](../../../verification-26.4/parity-implementation/runtime/off.csv) |
| re45 | Outer fade | Align atmospheric fog scaling. Edited GL images still differ from the control. | [off.csv](../../../verification-26.4/parity-implementation/runtime/off.csv) |
| re46 | Boundary colour and weather | Bound only the rain interpolation step while Voxy is rendering. Six visible motion frames after the fix versus three previously. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-rain-bounded/client.log) |
| re47 | F3 status and memory | Refresh material IDs without rebuilding meshes. Expose per-level accounting and nonblocking timing. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| re48 | Per-level statistics and timing | Read back counters, ordering, and draw commands on an ICD. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| re49 | Occlusion freeze and wireframe | The fork keeps these inactive defaults. VK adds optional pass tints, counts and depth checks. | [surface.log](../../../verification-26.4/parity-implementation/surface.log) |

## Models and water

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| mo01 | Model requests and retries | Recheck completed bake under lock. Restore caller texture unpack and PBO bindings. | [model-upload.log](../../../verification-26.4/parity-implementation/model-upload.log) |
| mo02 | Atlas readback | Recheck completed bake under lock. Restore caller texture unpack and PBO bindings. | [model-upload.log](../../../verification-26.4/parity-implementation/model-upload.log) |
| mo03 | Storage and upload | Recheck completed bake under lock. Restore caller texture unpack and PBO bindings. | [model-upload.log](../../../verification-26.4/parity-implementation/model-upload.log) |
| mo04 | Model deduplication | Keep material and light distinctions in the cache and bound biome uploads. | [model-identity.log](../../../verification-26.4/parity-implementation/model-identity.log) |
| mo05 | Directional and multipart geometry | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo06 | Shape depth and bounds | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo07 | Stairs | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo08 | Invisible models and block entities | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo09 | Plants and ground cover | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo10 | Glass, stained glass and forced translucent layers | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo11 | Slime, honey and nested translucent parts | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo12 | Panes, bars and same-state culling | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo13 | Mip generation and resource packs | Upstream helper differential passed on generated planes, textures, tint masks and mip colors. Full modded model output remains open. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo14 | Alpha tests and coverage | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo15 | Leaf holes and canopy depth | Compute GL retains solid leaves. Vulkan allows cutout leaves when enabled. GL 4.1 keeps internal leaf faces at full detail and uses a coarser shell farther away. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo16 | Last leaf mip and shader switches | Vulkan can store an extra 1 × 1 value per face when Minecraft provides enough mip levels. Direct atlas replacement is disabled whenever Iris is installed. GL 4.1 samples the atlas for the whole sprite. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo17 | Greedy mesh generation | Upstream helper differential passed on generated planes, textures, tint masks and mip colors. Full modded model output remains open. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo18 | Visibility at section borders | Prioritize siblings at the near boundary. Deck recovered after distance change. Timed ridge visibility still varies. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-priority-3/client.log) |
| mo19 | Faces behind opaque holes | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo20 | Mesh layout and empty sections | Carry full dense group counts through CPU packing, shader offsets and draw consumers. | [vulkan-compute-clean.log](../../../verification-26.4/parity-implementation/vulkan-compute-clean.log) |
| mo21 | Oversized meshes | Carry full dense group counts through CPU packing, shader offsets and draw consumers. | [vulkan-compute-clean.log](../../../verification-26.4/parity-implementation/vulkan-compute-clean.log) |
| mo22 | Constant and biome tint providers | Upstream helper differential passed on generated planes, textures, tint masks and mip colors. Full modded model output remains open. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo23 | Partly tinted faces | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo24 | Water biome transitions | Restore biome on waterlogged face paths and anchor the optional ocean to camera sections. | [water-coverage.log](../../../verification-26.4/parity-implementation/water-coverage.log) |
| mo25 | Emission and sampled light | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo26 | Directional shade and smooth lighting | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo27 | Per-corner skylight | Vulkan adds corner records for full-detail cutout leaves and opaque blocks only when Iris is absent and the mesh retains its inner layers. GL 4.1 separately averages exterior samples for nearby opaque geometry and leaves. | [current-model.log](../../../verification-26.4/parity-implementation/current-model.log) |
| mo28 | Fluid models and waterlogged cells | Restore biome on waterlogged face paths and anchor the optional ocean to camera sections. | [water-coverage.log](../../../verification-26.4/parity-implementation/water-coverage.log) |
| mo29 | Water sides, bottom and underside | Remove overlapping water in the combined transparent pass. Ocean row variation declined in both camera positions. | [client.log](../../../verification-26.4/parity-implementation/runtime/water-grid-1/client.log) |
| mo30 | Surface height and shorelines | Sort translucent planes by view direction and reconstruct fluid corners. Intersections require review. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo31 | Lava and other opaque fluids | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo32 | Fluid texture scale and motion | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo33 | Ordering within a translucent section | Sort translucent planes by view direction and reconstruct fluid corners. Intersections require review. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| mo34 | Transparency through water | Remove overlapping water in the combined transparent pass. Ocean row variation declined in both camera positions. | [client.log](../../../verification-26.4/parity-implementation/runtime/water-grid-1/client.log) |
| mo35 | Opacity and loaded-chunk clipping | Remove overlapping water in the combined transparent pass. Ocean row variation declined in both camera positions. | [client.log](../../../verification-26.4/parity-implementation/runtime/water-grid-1/client.log) |
| mo36 | Experimental flat ocean | Use active fluid depth and stencil defaults for optional overlay. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| mo37 | Pool brightness near the join | Earlier fork captures at eight versus two chunks show Unbound falling from about 144 to 99 on both APIs. Reimagined falls from 143.93 to 102.55 on Vulkan and from 140.84 to 102.12 on GL 4.1. BSL stays near 72.4. | [archive-recheck.log](../../../verification-26.4/parity-implementation/runtime/archive-recheck.log) |
| mo38 | Shadows and lava at the join | At two chunks, roughly 23% of a sampled shadow brightened by over 40 levels versus eight chunks for Unbound and BSL on each API. Reimagined measured 0% in that patch. The two-chunk Reimagined lava color step measured 10.45 on Vulkan and 6.55 on GL 4.1. | [archive-recheck.log](../../../verification-26.4/parity-implementation/runtime/archive-recheck.log) |

## Iris shaders

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| ir01 | Optional Iris versions | Changed. Uses 1.12.4 for 26.4 and rejects versions below 1.12.3. | [iris.md](iris.md) |
| ir02 | Shader discovery and version | Retained. All three paths share the version and source list, with renderer-specific activation. | [iris.md](iris.md) |
| ir03 | Inline and external patch code | Validate shader bindings and pack inputs, include Apple GL in reload handling. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| ir04 | Required inputs and invalid packs | Validate shader bindings and pack inputs, include Apple GL in reload handling. | [first-pass.log](../../../verification-26.4/parity-implementation/first-pass.log) |
| ir05 | Missing patch or failed program | Invalidate incomplete groups and defer key publication. Release every successfully created pipeline before fallback. | [vulkan-fallback-validation.log](../../../verification-26.4/parity-implementation/vulkan-fallback-validation.log) |
| ir06 | Pack changes and teardown | Seven live shader checks and six textured views after 24 frames. Unbound changed above threshold after reload. | [final-sw24-states.csv](../../../verification-26.4/parity-implementation/runtime/final-sw24-states.csv) |
| ir07 | Toggling Voxy while a pack is selected | The compatibility path on Mesa loaded both mods, verified Unbound, applied both rendering states and reloaded. Apple hardware remains untested. | [client.log](../../../verification-26.4/parity-implementation/runtime/final-mods/client.log) |
| ir08 | View capture and draw timing | Seven live shader checks and six textured views after 24 frames. Unbound changed above threshold after reload. | [final-sw24-states.csv](../../../verification-26.4/parity-implementation/runtime/final-sw24-states.csv) |
| ir09 | Opaque fragment and optional water patch | Retained in code. Desktop GL uses the original path. GL 4.1 and Vulkan adapt the fragment functions and have built-in translucent fallbacks. | [iris.md](iris.md) |
| ir10 | Model ID, face, tile and UV coordinates | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| ir11 | Iris material ID | Refresh material IDs without rebuilding meshes. Expose per-level accounting and nonblocking timing. | [software-gl41.log](../../../verification-26.4/parity-implementation/mac/software-gl41.log) |
| ir12 | Sampled color, tint and lightmap | Use baked positions, actual atlas UVs, tint, layers and direction. Emit waterlogged geometry and neighbor planes. Coarse and dynamic models remain approximations. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-fluid-1/client.log) |
| ir13 | Named frame and custom uniforms | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir14 | Grouped declarations and matrix layout | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir15 | Camera transforms | Respect the current GL clip range when projecting terrain and exporting depth. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| ir16 | Render distance and clipping planes | Use the clamped far plane and inherit blend defaults on each active output. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir17 | Texture and comparison samplers | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir18 | Shader storage buffers | Partial. Desktop GL retains the mapping. Vulkan remaps slices starting at binding 22. GL 4.1 rejects any nonempty ssbos map and falls back. | [iris.md](iris.md) |
| ir19 | Temporal antialiasing offset | Partial. Desktop GL retains these hooks. GL 4.1 injects a vertex shift. Vulkan injects a terrain vertex shift for the early pack path. Equivalent pack jitter in every visibility step is unverified. | [iris.md](iris.md) |
| ir20 | Multiple color outputs | Use the clamped far plane and inherit blend defaults on each active output. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir21 | Global and per-output blending | Invalidate incomplete groups and defer key publication. Release every successfully created pipeline before fallback. | [vulkan-fallback-validation.log](../../../verification-26.4/parity-implementation/vulkan-fallback-validation.log) |
| ir22 | Resolution and resizing | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir23 | Opaque and translucent depth | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir24 | Depth access inside a patch | Handle masked depth, grouped uniform layout, dynamic views and scaled attachments. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| ir25 | Reversed depth transformation | Derive reverse Z from the game projection across empty cutout passes. Both forest regions recovered. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| ir26 | Masked depth override | Derive reverse Z from the game projection across empty cutout passes. Both forest regions recovered. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| ir27 | Writing to Minecraft depth | Respect the current GL clip range when projecting terrain and exporting depth. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| ir28 | Deferred translucency option | Same limitation. The commented option remains inactive. Vulkan drawing both passes before deferred lighting is a separate scheduling choice. | [iris.md](iris.md) |
| ir29 | Near shadows and caster overlap | Extended. The new paths admit up to 32 additional blocks of already meshed Sodium casters during shadow rendering, bounded by the pack's range. | [iris.md](iris.md) |
| ir30 | Shadows from saved terrain | Added. Six 512-pixel cascades separate canopy and solid depths. GL 4.1 and Vulkan blend these with near shadows in matching shader code. | [iris.md](iris.md) |
| ir31 | Water and reflections | Partial visual agreement. Both Apple paths run the pack water programs. Short-distance Complementary pools darken, and an angular ocean line was reported on GL 4.1. | [iris.md](iris.md) |
| ir32 | Cloud occlusion and leaf highlights | Added. GL 4.1 patches specific cloud and temporal filtering expressions. Both new routes adjust leaf transmission. | [iris.md](iris.md) |
| ir33 | Nether and End fog with shaders | Added with pack limits. Recognized fog code consumes voxyDimensionFog. Other packs can retain their own distance behavior. | [iris.md](iris.md) |
| ir34 | End light beams | Added. The new paths correct the recognized Complementary range expression before depth packing. | [iris.md](iris.md) |
| ir35 | Compatibility outside the three main packs | Photon 1.3b with SH_SKYLIGHT=false rendered on both GL paths. The default requires more shared memory than Mesa exposed. | [README.md](../../../verification-26.4/parity-implementation/runtime/README.md) |

## Additional findings

| ID | Feature | Current observation | Evidence |
| --- | --- | --- | --- |
| x01 | Staging allocation arithmetic | Both APIs reject overflowing staging and target ranges before narrowing. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| x02 | Shader-off atmosphere after pack switching | Align atmospheric fog scaling. Edited GL images still differ from the control. | [off.csv](../../../verification-26.4/parity-implementation/runtime/off.csv) |
| x03 | GL 4.5 program startup | GLSL 4.50 with ARB draw parameters now starts on Mesa. | [client.log](../../../verification-26.4/parity-implementation/runtime/settled-desktop/client.log) |
| x04 | Nested compression aliasing | Nested cache probes pass without aliasing. | [review-cache-after.log](../../../verification-26.4/parity-implementation/iris/review-cache-after.log) |
| x05 | Final biome resolution | Zero mismatches across the 4,096-cell final palette. | [biome-sampling.log](../../../verification-26.4/parity-implementation/biome-sampling.log) |
| x06 | Invalid storage configuration | Check nested config fields before opening databases. Refuse unimplemented routing. | [storage-structure.log](../../../verification-26.4/parity-implementation/storage-structure.log) |
| x07 | Ocean grid with shaders off | Remove overlapping water in the combined transparent pass. Ocean row variation declined in both camera positions. | [client.log](../../../verification-26.4/parity-implementation/runtime/water-grid-1/client.log) |
| x08 | Sky-only GL41 after distance change | Derive reverse Z from the game projection across empty cutout passes. Both forest regions recovered. | [clip-comparison.csv](../../../verification-26.4/parity-implementation/iris/clip-comparison.csv) |
| x09 | AMD depth probe isolation | Restore caller state after successful depth checks and shader failures. | [amd-probe-after.log](../../../verification-26.4/parity-implementation/amd-probe-after.log) |
| x10 | Persistent overlay migration | Migrated mappings reopen. A different state on the same ID is rejected. | [cache-migration-after.log](../../../verification-26.4/parity-implementation/cache-migration-after.log) |
| x11 | Out-of-range Anvil coordinates | Out-of-range inputs fail before the signed key wraps. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| x12 | Eviction and sparse page growth | Separate logged prior errors from sparse page results. Detect a persistent error without looping indefinitely. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| x13 | Replay proxy cache choice | Read and write optional proxy identity in replay metadata. Old recordings still read. | [final-build.log](../../../verification-26.4/parity-implementation/final-build.log) |
| x14 | Borrowed Vulkan attachments | Use frame-local targets and synchronize attachment stores before subsequent loads. | [vulkan-attachment-validation.log](../../../verification-26.4/parity-implementation/vulkan-attachment-validation.log) |
| x15 | Terrain after pack switch | Seven live shader checks and six textured views after 24 frames. Unbound changed above threshold after reload. | [final-sw24-states.csv](../../../verification-26.4/parity-implementation/runtime/final-sw24-states.csv) |
| x16 | Night and rain at low frame rates | Bound only the rain interpolation step while Voxy is rendering. Six visible motion frames after the fix versus three previously. | [client.log](../../../verification-26.4/parity-implementation/runtime/mac-rain-bounded/client.log) |
| x17 | Rollback after rejected blend configuration | Invalidate incomplete groups and defer key publication. Release every successfully created pipeline before fallback. | [vulkan-fallback-validation.log](../../../verification-26.4/parity-implementation/vulkan-fallback-validation.log) |
| x18 | Renderer constructor rollback | Track each MDIC shader and buffer from creation and unwind in reverse order after failure. | [verified-build.log](../../../verification-26.4/parity-implementation/verified-build.log) |
| x19 | Remote mountain arrival | The 24-frame repeat on Mesa yielded 0% peak texture at first load and 29.55% on return, against 81.37% in the matched baseline. | [verified-peaks.csv](../../../verification-26.4/parity-implementation/runtime/verified-peaks.csv) |
