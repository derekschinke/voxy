# Iris parity on Minecraft 26.4

The feature IDs refer to the supplied `Voxy-evidence/features.csv`. The changes below apply to the local parity branch. Runtime evidence lives under `../verification-26.4/parity-implementation` relative to the Git root. Each run describes a specific build and device. Source inspection, standalone tests and in-game captures answer different questions.

## Choosing a Mac test

The [Mac runner](../../../verification-26.4/parity-implementation/mac-release.py) uses disposable profiles. Each mode has a different scope. The [native report](native.md) records the M1 Max results for 18222d6c.

| Question | Option | Coverage |
| --- | --- | --- |
| Can Apple link the staged programs? | `--link-only` | Six hardware links in separate processes. No game. |
| Does switching packs preserve Voxy lighting? | `--packs` | Six links followed by one game with three packs, shaders off and back on, and a reload. |
| Does the distance change still draw terrain? | `--unbound` | Six links and a single Unbound game at 8, 2 and 8 chunks. |
| Do absent Iris, disabled shaders and active shaders start independently? | `--retest` | Three fresh OpenGL sessions. |
| Do both builds and both Mac rendering backends work? | `--run` | Clean builds and six separate Mac games. |

The [software switching control](../../../verification-26.4/parity-implementation/native-review/linker/switch.log) passed all seven ordered states and six image checks on 18222d6c. The three packs exercised their own opaque and water targets. This sequence still needs native hardware verification.

The first two modes skip the network and Vulkan probes. The link check uses previously captured shader pairs, with a manifest binding them to one JAR. Capture fresh pairs after changing shader generation or pack settings. A link cannot test draw output, dynamic bindings or reload behavior. Switching off cannot simulate launching without the Iris mod installed.

## A failure that passed the draw counter

With Complementary Unbound r5.10.1 and two chunks of vanilla terrain, the first GL 4.1 compatibility build submitted faces and still showed only sky. The compatibility renderer was running on Mesa 23.3.1 llvmpipe with a 4.5 core context. It used a minus-one-to-one projection while the context had zero-to-one clipping. Commit `fb233a38` corrected the projection, the matrices supplied to Iris and depth writeback. A check that counted the first successful fragments then passed. The image at two chunks remained empty.

A diagnostic run recorded the scene projection, depth and color for individual frames. The incoming comparison changed from `GL_GEQUAL` to `GL_LEQUAL` on frame four at two chunks. Minecraft retained its reverse-Z projection and a clear depth of zero. Voxy misread that zero as loaded terrain and discarded the distant landscape. Commit `1160b239` reads the game's depth convention independently of the last draw and restores the caller's comparison afterward.

The repeat used `round2.jar` with the GL 4.1 classes at `1160b239`, without the diagnostic readbacks. The camera was stationary at (16.5, 170, 6.5), yaw 0 and pitch 20. Each capture followed 16 rendered frames at its distance. Both the forest and the distant peak were visible at two and eight chunks. The process exited normally. The comparison in `iris/clip-comparison.csv` uses the percentage of adjacent horizontal pixel pairs with a change of at least 4/255 in any color channel in two forest regions. See `runtime/scene-profile.md` for the regions.

| Run under `runtime/` | Vanilla chunks | Left texture | Right texture | Forest luma |
| --- | ---: | ---: | ---: | ---: |
| `clip-settled`, clip correction alone | 2 | 0.15% | 0.15% | 189.21 |
| `iris2-verified`, both corrections | 2 | 56.48% | 57.64% | 98.05 |
| `iris2-verified`, both corrections | 8 | 62.60% | 59.58% | 95.97 |
| `settled-desktop`, desktop GL comparison | 2 | 59.46% | 53.07% | 127.19 |

These measurements identify missing terrain in this scene. The compatibility image is darker than desktop GL. Timing, renderer and mesh differences prevent a claim of matching appearance. Mesa software rendering also leaves Apple OpenGL, native desktop drivers and Vulkan image quality unverified by this test.

## Feature evidence

| ID | Implementation and checks | Remaining scope |
| --- | --- | --- |
| ir01, ir02 | The 26.4 runs used Iris 1.12.4. Pack discovery retains version 1 of the patch format. | Test the minimum accepted Iris version separately. |
| ir03, ir04 | `IrisShaderPatchRegression` exercises absent and blank JSON, inline sources, the three external files, multiline comments, invalid targets, missing inputs, invalid scales and broken blend rules. The source list now includes `voxy_taa.glsl`. | A parser rejection checks the input boundary. The in-game error dialog and all malformed-pack recovery paths need separate tests. |
| ir05, ir06 | GL 4.1 rebuilds pack programs on pipeline replacement and can use terrain lighting on failure. Vulkan can fall back to a late composite. The desktop `round2-switch` log verified Unbound, Reimagined, BSL, shaders off, BSL again, Unbound and a reload. | A selected pack alone does not establish which outputs are visible. See the switching caveat below. |
| ir07, in08 | The reload helper now includes GL 4.1 when Voxy is switched off as well as on. The GL failure helper can disable Iris on this path before the renderer retries. Vulkan construction failures still propagate. | The pack-switch run changes Iris settings. Voxy's own toggle and an injected renderer-construction failure remain distinct checks. |
| ir08, ir09 | GL 4.1 uses Sodium's cutout hook, desktop GL captures the Iris view, and the Vulkan early path uses prepared targets before deferred lighting. Parser tests accept an opaque-only patch. Unbound exercised both GL 4.1 shaders. | The built-in water fallback and late Vulkan composite have different outputs from a complete early pack pass. |
| ir10, ir11 | GL 4.1 sends a block-state model ID, unsigned face, tile and atlas UV, with a separate Iris material ID. The offscreen test exercises opaque and translucent IDs and the material table. | Model numbering is renderer-specific. A full table degrades to sprites without the custom shape or Iris material. |
| ir12 | `Gl41OffscreenTest` draws a translucent slab and checks its alpha and silhouette. The ridge comparison measured a darker forest on GL 4.1. | More comparisons are needed for biome tint, leaf shading and the lightmap. |
| ir13, ir14 | The standalone test checks grouped uniform declarations, 48-byte std140 mat3 storage and final block alignment. Both additional paths preserve pack-only uniforms. | Per-pack values still depend on Iris custom expressions and update timing. |
| ir15, ir16 | Tests cover camera history and conversion of all four combinations of forward or reversed depth and clip intervals. The three paths share the near-plane rule and calculate the dynamic far plane from the effective draw distance. | The game capture used reverse Z and zero-to-one clipping. |
| ir17, ir18 | Unbound activated shadow map and water bindings. A GLSL header at SSBO index -1 works on GL 4.1. A real storage buffer still requires desktop GL or Vulkan, where bindings start at 22 for pack buffers. | The GL 4.1 renderer reports unsupported storage bindings and uses terrain lighting. Sampler counts and texture types are driver limits. |
| ir19 | The external TAA source now participates in discovery and overrides the inline offset in the parser test. GL 4.1 and early Vulkan apply the shift to terrain vertices. | Exact jitter agreement in culling and temporal movement needs motion captures. |
| ir20, ir21 | Unbound activated opaque outputs 0 and 6 and translucent output 0. The parser and `VulkanParityTest` cover 19 blend factors. `Gl41OffscreenTest` checks default alpha on a secondary output, per-output overrides and forced opaque state. | Independent attachments and dual-source blending still require hardware features and appropriate shader outputs. |
| ir22 | Tests cover single and unequal scale factors, texture limits and oversized or undersized attachments. Vulkan permits larger targets and retries unavailable ones. Frame samplers report the selected depth extent. | Live resizing and pack-specific viewport behavior remain separate from integer size checks. |
| ir23, ir24 | The regression checks paired, direct depth reads, nested calls and a missing Vulkan frame. GL 4.1 can combine direct reads into RG32F. Opaque patches use available scene depth and translucent patches can read the completed opaque pass. | A shader that accesses the sampler indirectly can still need a separate texture unit. There is no simultaneous read of the attachment being written. |
| ir25, ir26, ir27 | The GL 4.1 masked-depth override seeds the near sentinel before opaque drawing and copies it to translucent depth. Writeback skips both sentinel values. The probe linked the mask and reprojection programs and compiled depth writes for GL 4.1, desktop GL and Vulkan. | The game run used Unbound's exclusion of LODs from vanilla depth. Synthetic shader compilation leaves custom depth-write packs and the masked override open for pixel checks. |
| ir28 | The commented defer-translucency option remains inactive as in the reference. | The Vulkan early pass has its own scheduling. |

## Pack-specific behavior

| ID | Evidence and limits |
| --- | --- |
| ir29, ir30 | The compatibility run logged Iris shadow maps and updates of the saved-terrain shadow map. Near-shadow overlap uses already meshed sections within the pack's range. Shadow fidelity, caster boundaries and the six-cascade transition still need direct comparisons. |
| ir31 | An active water shader does not verify reflection brightness or seam removal. The original reports of dark short-distance pools and an angular ocean line require water-specific views. |
| ir32 | The cloud and leaf substitutions recognize particular Complementary source expressions. A visible snowy peak in `iris2-verified` is one camera check. Other cloud routines and temporal highlight stability need separate tests. |
| ir33, ir34 | Dimension fog and End beam adjustments also depend on recognized source expressions. An Overworld pipeline log cannot establish the Nether or End result. |
| ir35 | On desktop Mesa, stock Photon 1.3b failed to link deferred4_a because its shared-memory use was 36,860 bytes against a 32,768-byte limit. The `round2-photon-low` run activated Photon with the pack's own `SH_SKYLIGHT=false` option. This records one workaround for that device. It does not establish default support. |

The short desktop switching run confirmed shader activation but lost much of the right hill after switches. The foreground texture check missed this case. With the same build and a wait of 24 rendered frames, all six captures in `round2-sw24` passed the right-hill texture check, including BSL after reactivation and Unbound after reload. Compare `runtime/switch.csv` with `runtime/switch-settled.csv`. Frames can still be incomplete soon after switching.

The Photon 1.3b follow-up used `SH_SKYLIGHT=false` for both paths. Desktop GL passed the eight, two and restored eight chunk captures in `runtime/photon.csv`. The compatibility run used `rc1.jar` (SHA-256 prefix `75aa761c`). Its log recorded opaque output 1 and translucent outputs 13 and 16. Both captures passed the camera, active-shader and texture checks in `runtime/iris-rc1-photon.csv`. At two chunks the forest luma was 42.08 on the compatibility path and 43.59 on desktop. The snowy peak silhouette differed, and the water boundary on the right was more angular in the compatibility image. The runs used different builds and frame waits.

## Rechecking

Use the checkout's standalone test classpath with Java 25. Run `me.cortex.voxy.client.iris.IrisShaderPatchRegression` and `me.cortex.voxy.client.core.vk.render.VulkanParityTest`. The optional `me.cortex.voxy.client.core.Gl41OffscreenTest` takes the absolute path to an OSMesa library. The external `iris/` folder holds the shader probe, shader sources, validation logs and ridge comparison. Each named game run has its own steps, input hashes, client log and screenshots. Compare the actual captures even when the driver exits successfully.
