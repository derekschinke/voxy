# Windows native verification, Minecraft 26.4

**Experimental build. Feature parity remains incomplete.** The [case matrix](windows/summary.md)
is the authority for evidence scope. The [feature inventory](windows/features.csv) links
333 features to [3,996 cases](windows/cases.csv). See the
[Windows instructions](../../tools/windows/README.md) for client setup and the
[serial timing report](windows-performance.md) for FPS, stutters and memory.

## Revisions and hardware

| Item | Value |
| --- | --- |
| Initial checkout | `14238b42949a7c5fca78cfb770177a8394f1975a` on `parity/coverage-and-capture` |
| Historical test | `13880c95dbae817a7c232bbd0702017ccad9f55d` |
| Unmodified Minecraft 26.3 reference | `1db539c05e86e9d655f4ba4af1a349ef239c938f` |
| Latest fetched upstream dev | `62d5ef5d1c7b9120595c85d3d42fbd846db37a1b` |
| Packaged source | `e759e726913061a79d54d376090e69a5dc3da196` |
| Test JAR | `voxy-0.2.21-beta-e759e72.jar` |
| SHA-256 | `3ad2709d46cb89a30fe59bd82d2af7d29a04945e3a4c434d1da7a0cb8f2ae974` |
| Device | Windows, Intel Core i9-13900KS, NVIDIA RTX 5090, 32,607 MiB reported, driver 621.47 |
| Runtime | Temurin 25.0.0.36, Minecraft 26.4, Fabric Loader 0.20.1, Fabric API 0.169.3, Sodium 0.9.4, optional Iris 1.12.4 |
| Graphics | NVIDIA OpenGL 3.3 context with extensions, Vulkan 1.4.357 |

The Gradle build succeeded with 39 actionable tasks. The candidate has 15 nested dependencies.
A separate run exercised the packaged code in the 31 registered regression suites.
The initial checkout used a 26.1 Nvidium compile dependency. The current integration
targets 0.4.5-beta1-26.4 and accepts the RenderPearl frontend pass.

The [six upstream commits](windows/upstream.csv) include a 26.4 port, import changes,
taller section coordinates and different cache identities. Upstream explicitly rejects the
Vulkan backend in its Minecraft mixin. Its unmodified 26.4 client failed to compile at
two removed GL state manager calls. A [diagnostic patch](../../tools/windows/dev-probe.patch)
removed those two calls in a separate worktree. That run used the port's 26.4 runtime
libraries. It cannot serve as an unmodified reference. The original 26.3 control built
and ran without source changes.

## Visual controls

The camera was at (16.5, 170, 6.5), yaw 0°, pitch 20°, with HUD and clouds hidden,
noon and clear weather, seed 2604. The inputs were copies of one frozen 26.3 spectator
save created without Voxy. The recorded profile was `seed2`. That generator saved and
closed the world but crashed on a subsequent render after premature atlas shutdown.
The driver now requests normal shutdown. Both control runs reopened the same saved
bytes and completed. The driver holds the three views for at least 15, 7 and 7 seconds.
It requires 329, 49 and 329 loaded chunks. The old Mac save and frame counts differ.

Each entry counts pixels among 409,920 with a maximum absolute RGB channel difference
above 32 against `ref2`. [The manifest](windows-views.json) also records counts above
1, mean absolute RGB errors, input hashes, image hashes, actual devices and frame timings.
These functional trials overlapped with other workloads. Use serial trials for timing.

| Profile | 8 | 2 | 8 restored |
| --- | ---: | ---: | ---: |
| Repeat upstream 26.3 | 0 | 0 | 0 |
| Patched upstream 26.4 diagnostic | 0 | 8 | 0 |
| Desktop GL, default | 105 | 1,185 | 105 |
| Desktop GL, upstream preset | 0 | 1 | 0 |
| Vulkan, default | 23,541 | 27,748 | 23,541 |
| Vulkan, upstream preset before producer fix (07bafcd0) | 91 | 2,161 | 91 |
| Vulkan, upstream preset | 83 | 161 | 83 |
| CPU terrain on NVIDIA, default | 22,599 | 24,056 | 22,599 |
| CPU terrain on NVIDIA, upstream preset | 95 | 3,351 | 95 |
| Desktop GL with Nvidium, default | 109 | 1,185 | 109 |

The second control had 297 differences above 1 on return. The GL preset still had
2,286 differences above 1 at two chunks. The Vulkan preset had 4,335. The default
Vulkan path stretches clear-air fog and uses per-corner light records. The upstream
preset now requests ordinary quads from the mesher so the screen-space ambient
occlusion pass can shade those surfaces. Changing only the shader had increased
the short-view count to 3,064. The producer fix reduced it by 92.5% compared to
the previous preset without changing defaults. A diagnostic water tint changed
80 of the remaining 161 pixels above the threshold. That localizes the difference
to fluid coverage without proving which image is correct.

## What changed

- **Lighting.** The comparison setting selects upstream light reduction for newly built
  sections. Default behavior stays different. Existing cache entries are not rewritten.
  Use a fresh world copy when comparing lighting policies.
- **OpenGL.** A strict version gate had rejected the native device even though the 26.3
  control used compute and counted indirect draws. The port now checks extension entry
  points and probes GLSL compilation before selection. The CPU path crashed at a
  missing core indexed blend function. It now uses the ARB equivalents when needed.
  A forced CPU run on this card cannot validate macOS drivers.
- **Settings.** Reset returns to the values present when the menu opened. An invalid
  regular settings file is backed up before defaults are written. The previous behavior
  remains available with `-Dvoxy.upstreamConfig=false`.
- **World identity.** Existing layouts remain the default. The per-world
  `upstreamWorldPaths` option selects upstream's newer layout and height encoding.
  Replacing a remote world at an unchanged address with indistinguishable metadata
  still requires a server-provided identity change or a manual cache change.
- **Imports.** Completed trailing records in open Anvil files are accepted even before
  sector padding is written. Truncated inputs still fail. Upgraded unfinished chunks
  are filtered before the new status can cause spurious imports.
- **Evidence.** See [settings and storage](windows-storage.md), [work rates](windows-rates.md),
  [payload counters](windows-payload.json), [render results](windows-render.md)
  and [the inventory of upstream changes](windows/upstream.csv) for scopes and versions.

## Scope and exclusions

The isolated 26.3 Loader run `ref-iris` rejected Iris 1.11.7 because Sodium 0.9.4
rejects Iris through 1.12.0. Voxy 26.3 rejects Iris 1.12 and later. No metadata
constraints were bypassed. Pack activation, lighting hooks and screenshots provide
local compatibility observations only. Online Realms and authenticated services were
not exercised. Offline profiles can log authorization failures.

The [initial extended comparison](windows-scenes.json) used 07bafcd0. It included
1280 × 720 resize, 3840 × 2160 fullscreen, return to 854 × 480, weather, a temporary
water pool, glass, ice, leaves, dimension changes and a resource reload. The underground
spectator view had 100,994 pixels above 32 between GL and Vulkan. It looks through
solid terrain into unloaded space. Sky on GL and background surfaces on Vulkan were
visibly different. The [flight trial](windows-flight.json) used a2ae4130. Recorded
positions diverged slightly between runs, so moving captures are descriptive.

The [32-chunk streaming trial](windows-stream.json) used a2ae4130 with the default
Vulkan policy. It lasted 318.6 seconds including startup and shutdown. Loaded chunks
reached 4,308, fell to 49 and rose to 3,725 before returning to 329. Process RSS
peaked at 6.41 GiB. HotSpot reported 5,879,900,072 committed bytes at exit.
The process was still generating terrain during much of this run. This is insufficient
to establish long-session memory stability. Concurrent clients shared device memory.
An initial validation process exited during resource loading without a diagnostic.
The repeated run reached shutdown with the validation layer attached. Two additional
profiles paused during concurrent launches and were excluded. The JAR was never
installed in an existing player profile.

## Final artifact checks

The final JAR ran the default and comparison routes on all three local renderer
paths. In the [desktop GL versus Vulkan shader tour](windows-switch-final.json)
and the [forced CPU shader tour](windows-switch-cpu.json), the client started
with Iris off, activated Unbound r5.10.1, switched to Reimagined r5.10.1 and
BSL v10.1.10, reloaded BSL, disabled shaders and restored eight chunks. Fresh
Iris-off starts were also tested. The 26.3 dependency conflict prevents
equivalence claims. The NVIDIA CPU-path run does not establish Apple support.

Both `final-validation` and `final-validation-policy` loaded
`VK_LAYER_KHRONOS_validation` as a device layer with synchronization validation
requested. Both exited with status 0 after three captures. Neither console
logged a VUID, synchronization hazard or validation error. These sessions
cover the 8 → 2 → 8 route only.

The packaged desktop GL and Vulkan clients each dispatched 18 commands.
Seven imports completed and two cancelled per client. Both verified
nonempty storage after reopening. The GL run used the default layout and
Vulkan used the new dimension paths. See the command records in
[the evidence manifest](windows/evidence.json). These checks exercise
separate settings and do not establish that the storage layouts are identical.

The [Vulkan extended route](windows-vulkan-scenes.json) compared 18 views to
[26.3](windows-ref-scenes.json). In 4K fullscreen, 2,511 pixels exceeded 32.
The forest view labeled coast differed at 42,282 pixels. The screenshots show
different tree placement in terrain generated outside the original frozen area.
[The initial GL tour](windows-gl-scenes.json) stayed at 3840 × 2160 after
windowing was requested. The comparator excluded the 15 mismatched sizes.
[An immediate explicit exit and resize](windows-gl-repeat.json) also stayed at
3840 × 2160. The driver logged a minimized window during fullscreen entry.
The [third GL run](windows-gl-sdl.json) detected SDL's minimized flag, restored
that test window and waited one second before resizing it. All 18 image sizes
then matched. The restored window differed at three pixels above 32. The far
view had different chunk counts. The underground spectator scene still
differed at 123,634 pixels. This is an automation fix and does not establish
recovery from arbitrary display loss in the mod.

### Frozen shoreline

A second fixture uses a completed copy of the 26.3 tour world with its Voxy cache
excluded. Each entry counts pixels with maximum channel change above 32 against
the first 26.3 ocean run. Compare the [repeat reference](windows-ref-b-ocean.json),
[OpenGL](windows-final-ocean-gl.json) and [Vulkan](windows-final-ocean-vk.json)
with the same upstream preset on the port.

| View | 26.3 repeat | GL | Vulkan |
| --- | ---: | ---: | ---: |
| Birch forest | 59 | 116 | 41* |
| Shore | 113 | 172 | 3,283* |
| Ocean | 3,834 | 1,128 | 6,811* |
| Surface | 4,003 | 1,829 | 6,764* |
| Submerged | 7,878 | 4,365 | 3,140* |
| Raised | 160 | 1,098 | 5,172* |
| Two chunks | 252 | 1,319 | 9,540 |
| Restored | 359 | 1,158 | 5,903 |

An asterisk marks a loaded-chunk count mismatch. Do not treat these entries as
controlled equivalence evidence. Freezing the forest reduced the large placement
difference. At two chunks the outline and shading of distant water still diverge
far beyond the repeat difference. The two captures show differences in how much
of the underwater terrain remains visible and where the distant water ends.
This remains open. No thresholds or images were adjusted.
