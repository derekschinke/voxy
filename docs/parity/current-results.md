# Voxy 26.4 and 26.3 compatibility review, December 21, 2026

**Test build. Native visual and performance equivalence remain open.** A client compiled against the upstream 26.3 classes now links to the tested 26.4 OpenGL and Iris entry points. The GL 4.1 path supports the full distance slider. The 26.3 rendering choices and the menu reset behavior can be selected independently. Existing world caches are left alone.

| Item | Identity |
| --- | --- |
| Reference | Voxy 26.3 at `1db539c05e86e9d655f4ba4af1a349ef239c938f` |
| Previous package | Voxy 26.4 at `d5f3c34e` · [earlier results](review-d5f3c34e.md) |
| Tested code | `parity/coverage-and-capture` at `2385215f86634dd32772911847b4be0041d168e7` |
| Package | [voxy-26.4-2385215f.jar](../../../closure/combined/voxy-26.4-2385215f.jar) · [checksum](../../../closure/combined/voxy-26.4-2385215f.jar.sha256) · [metadata](current-package.json) |
| SHA-256 | `1f259a795b1766dd194db8b8d1a7d21edd44c5d6e0ef1c61883cb57544270616` |
| Verification | [case index](current-cases.csv) · [archived file hashes](current-evidence.json) · [declarations](current-declarations.csv) · [system properties](current-properties.csv) |

## What moved closer to upstream

| Measure | Before | Current evidence | Limit |
| --- | --- | --- | --- |
| Upstream Java binary interface, in47 | [16 changed declarations and one class modifier](../../../closure/config/d5f3c34e-abi.tsv) | [Zero differences](../../../closure/reconciliation/2385215f-abi.tsv) across 281 public classes and 1,855 public or protected members. The [previous port comparison](../../../closure/reconciliation/2385215f-port-abi.tsv) also reported zero across 410 types and 2,915 members. | These checks compare descriptors and selected access flags. Native backend semantics and source recompilation need separate tests. |
| GL 4.1 render distance, co10 | 20 to 512 chunks | [All 1,015 settings](../../../closure/reconciliation/init-2385215f.log) from 20 to 2,048, plus 519,680 boundary checks. Both [GL 4.1](../../../closure/reconciliation/offscreen-2385215f---gl41.log) and [desktop GL](../../../closure/reconciliation/offscreen-2385215f---desktop.log) drew a distant tile at 32,752 blocks. | The default is 512 chunks. At higher settings, memory pressure can reduce the actual distance. Full-size native scenes have not been timed. |
| Coarse lighting, da11 | 129,510 of 196,608 single-step light values differed with fork defaults. A separate winner-light flag matched the reference. | The [combined rendering option](../../../closure/combined/model-2385215f.log) matches all 196,608 reference reductions for block, biome and light. | The default retains the brighter seabed policy. Only newly generated data uses the chosen policy. |
| World reset at the same address, in15 | Manual identity change or a different server entry | [40 loopback logins](../../../closure/multiplayer/2385215f-long.log) exercised server-provided reset IDs, aliases, seven respawns, 17 cache writes and 94,208 reopened voxels. | Vanilla 26.4 has no equivalent of the 26.3 login seed. An unchanged server address with no stable report still requires manual rotation. |
| Settings, co02 and co03 | Protected invalid files and factory resets only | [Regression checks](../../../closure/reconciliation/init-2385215f.log) cover 256 save and reopen combinations, six malformed originals backed up byte for byte and protection for symbolic links. [Live reset check](../../../closure/reconciliation/2385215f-settings.log) | The port keeps its safer defaults. File replacement and display scaling still need checking on other platforms. |

## Compatibility choices

Use these launch options only where the matching behavior is wanted. The tests used separate disposable profiles. No installed profile or user world was changed.

- `-Dvoxy.upstreamRendering=true` selects the 26.3 coarse light, the desktop GL cutout and ambient occlusion rules, and the unstretched clear-air range. Individual values of `voxy.upstreamMipLight`, `voxy.upstreamCutout`, `voxy.upstreamAO` and `voxy.debugFogUnstretched` take precedence. All 243 combinations of the five unset, true or false switches passed. Leave the separate `voxy.waterFirstMip` extension off for a reference comparison. Use a fresh cache for lighting comparisons.
- `-Dvoxy.upstreamConfig=true` uses the menu’s opening values as its reset targets. A malformed regular configuration file is moved to a unique backup before installing defaults. Symlinks and unreadable files are excluded. Normally a malformed file stays in place and the menu uses factory defaults.
- A server administrator can supply a stable, changing world identifier in a login report. The client has to select its field with `worldIdReportKey`. Missing or malformed configured reports fail closed. The configured key, server, local alias and value are isolated from legacy cache paths. See [world identity checks](multiplayer-checks.md) for an example. Use `worldId` for hosts with no such report.

### Java consumers and shader bindings

The [client checks](../../../closure/reconciliation/2385215f-callers.log) ran code separately compiled against 26.3 and the previous port. They exercised GL buffers, render lists, model getters and 500 changes of the Iris texture targets. The GL tests covered two stream lifetimes, four index layouts and 33 outer buffer allocations with retirement and fence recovery. The 16-bit index layout used by the old field is separate from the renderer’s 32-bit terrain layout.

The older GL getters require GL resources. Multi-backend callers should use the device accessors on Vulkan. Recompiled code that expected supplier arrays in the interim port should use the restored integer texture IDs directly. Iris 1.12 no longer has native per-uniform locations of the old type. The compatibility map exposes the Voxy patch indices. Shader support at runtime still depends on the active backend. Binaries compiled against the earlier, pre-`d5f3c34e` port’s `AbstractUploadStream.alignUpAlloc(int)` need recompilation.

A separate [instrumented Iris client](../../../../runtime/iris-api-bindings-a/client.log) checked 224 live opaque and translucent target pairs. It read 180, 180, 41, 41 and 180 bound uniform names and indices through Unbound, Reimagined, BSL, BSL reactivation and Unbound restoration. This [probe](../../../closure/iris-api/overlay.sh) used the Iris changes over `d5f3c34e`. It was a diagnostic build. All 33 steps completed, including seven captures. The new binding code chooses textures by type and actual target without checking the pack name.

### Distance under memory pressure

The GL 4.1 path gives priority to the existing terrain inside 512 chunks. Above that distance it orders the coarsest sections by distance and trims whole layers when necessary. The extra mesh budget defaults to 256 MiB with 32 MiB of temporary retirement space. A positive `voxy.geometryBufferSizeOverrideMB` is limited to 128 through 1,024 MiB on this path. This budget covers only the additional mesh data. A pressure test reduced 24,560 outer roots to a prefix of 20,972 and verified recovery. Real movement through a densely populated world and driver allocation failures on Apple silicon still need native measurements.

## Direct comparison with 26.3

The [paired route](../../../closure/combined/reference/paired.steps) uses one stationary camera looking over the same seed 2604 world. Each launch used a fresh copy, Sodium and no Iris. The client recorded 329, 49 and 329 loaded chunks. Each frame has 409,920 pixels. The table counts pixels where at least one RGB channel differs from the reference by more than 32 out of 255. A small count can still include highly visible differences. The metric has no approved release threshold.

| 26.4 run | 26.3 control | 8 chunks | 2 chunks | 8 restored |
| --- | --- | ---: | ---: | ---: |
| [Earlier defaults on a0d0e20d](../../../closure/comparison/pairs.csv) | Adjusted eviction threshold at 128 MiB | 109 | 1,074 | 105 |
| Earlier cutout option alone | Adjusted eviction threshold at 128 MiB | 17 | 53 | 13 |
| [Current defaults](../../../closure/comparison/fork-2385215f-default.csv) | Adjusted eviction threshold at 128 MiB | 108 | 1,074 | 99 |
| [Current defaults](../../../closure/comparison/fork-2385215f-default.csv) | Original 26.3 JAR at 512 MiB | 112 | 1,074 | 104 |
| [Current upstream rendering option](../../../closure/comparison/fork-2385215f-policy.csv) | Adjusted eviction threshold at 128 MiB | 29 | 13 | 5 |
| Current upstream rendering option | Original 26.3 JAR at 512 MiB | 32 | 13 | 10 |

The [default view](../../../closure/comparison/fork-2385215f-default/screenshots/check-short.png) and the [view with the option enabled](../../../closure/comparison/fork-2385215f-policy/screenshots/check-short.png) were captured at two chunks. On this JAR, enabling the option reduced the count against the original 26.3 JAR from 1,074 to 13 at two chunks, a 98.8% drop. Against that control, 2,371 pixels still differ by at least one level. Against the adjusted control, 3,569 differ. The cutout option alone had a lower large-difference count for the initial ridge than the combined option. The [earlier analysis](reference-comparison.md) investigated vegetation and water edges. It did not resolve every pixel.

Both reference runs needed diagnostic GL 4.6 and GLSL 460 version overrides on Mesa llvmpipe. The original 128 MiB run evicted visible geometry. One control changed only its eviction threshold. The other kept the original software and increased its buffer size. The 26.4 runs used 128 MiB with no version override. The [comparison program](../../../closure/comparison/policy-run.py) checks the camera, route, inputs, package and chunk counts. These results do not measure motion or performance.

The [earlier distant pool comparison](shader-checks.md) showed a brightness gap falling from 28.38 to 1.66 levels at two chunks. That comparison used two 26.4 renderers with a shader pack. A working 26.3 shader-on reference is still missing.

## Packaged checks

The package was tested with Java 25, Minecraft 26.4, Fabric Loader 0.20.1, Sodium 0.9.4 and, where installed, Iris 1.12.4.

| Area | What was checked |
| --- | --- |
| Build | [Clean offline build](../../../closure/reconciliation/init-2385215f.log) and [forced repeat](../../../closure/reconciliation/repeat-2385215f.log). Each executed 29 regression tasks. The JARs were byte-identical. The [public surface scan](../../../closure/combined/surface-2385215f.log) found 56 restored declarations, two inherited static members, 102 system property names and 50 registered mixins. |
| Saves | [Storage and Redis](../../../closure/storage/package-2385215f-serial.log) matched 90,810,216 bytes from 26.3 over two reopens of RocksDB and LMDB. The Anvil test imported all 441 eligible chunks, 10,584 sections and 43,352,064 voxels. It skipped 1,408 ineligible chunks. Both authenticated and unauthenticated Redis tests passed with 768 sections and 1,536 reads each. |
| Registry and startup | [State migration](../../../closure/combined/model-2385215f.log) reopened 35,723 vanilla states. [Server bootstrap](../../../closure/combined/boot-2385215f.log) was checked for both game versions without loading a world. |
| Settings and optional mods | The [alternate reset route](../../../closure/reconciliation/settings-2385215f/game-test/client.log) verified all eleven opening values. The [42-step default route](../../../closure/config/menu-2385215f.log) exercised 1,495 Bobby chunk arrivals and 546 unloads, Flashback recording, cache lookup and missing cache handling. |
| Vulkan | [Software validation](../../../closure/combined/gpu-2385215f.log) covered 128 Iris depth pairs, four contexts and 512 queue dispatches with zero synchronization errors and no remaining buffers. [Shader checks](../../../closure/combined/shader-ci-2385215f.log) compiled the local variants. This does not cover a working game swapchain. |
| OpenGL and Iris | The [GL 4.1 software client](../../../../runtime/ordered-pin-2385215f/client.log) captured seven views across off, Unbound, Reimagined, BSL, reactivation and restoration. [Six program pairs](../../../candidate-2385215f/pairs.log) captured from the packaged client passed GLSL linking. These samples test the generic path. They cannot certify every pack. |

The software GL run logged 199 high-severity compiler warnings, including possibly uninitialized shader variables. The messages and their frequencies matched the [previous run](../../../../runtime/ordered-pin-d5f3c34e/client.log). Both runs also logged three Iris block map warnings about the missing `variant` property on `stone_slab`. Offline service discovery failed. The clients still completed all seven captures. The native driver must be checked separately.

## How much remains

The [case index](current-cases.csv) repeats each feature across four backends and three Iris states. Each feature is counted once below. A check on one backend does not clear all twelve combinations. The index includes earlier scoped checks with their original build IDs in the linked guides.

| Scope | Features | Rows |
| --- | ---: | ---: |
| Paired data matched | 10 | 120 |
| Scoped local test | 97 | 1,164 |
| Local client test | 39 | 468 |
| Native comparison open | 171 | 2,052 |
| External environment needed | 7 | 84 |
| Behavior differs | 4 | 48 |
| No working upstream feature | 5 | 60 |
| Total | 333 | 3,996 |

The four behavior differences are menu reset targets, malformed file handling, coarse lighting and identity after a world reset. The options above cover the first three on the tested inputs. Detecting a reset at an unchanged address needs a new identity from the server or the user. Five features have no working upstream implementation. The remaining counts describe evidence scope and cannot be converted to a completion percentage. The original [register](register.json), [case list](cases.csv) and [46-case report](ordered-results.md) are historical.

## What requires another environment

1. A graphical Mac session with an accessible display and Metal device is needed to check the current JAR on native Apple GL and MoltenVK. The [device probe](../../../closure/reconciliation/mac-2385215f.log) saw no displays or Metal devices. The [accelerated link attempt](../../../candidate-2385215f/link.log) stopped at [CGL pixel format selection](../../../../mac-20261221-172416-l_fi42l9/linker/unbound-opaque.log) with error 10002. The [independent read-only probe](../../../closure/reconciliation/sandbox-native.log) gave the same counts. Automatic approval review rejected an outside-sandbox probe because escalation is disabled. These counts describe this session only. The earlier successful Apple test used another JAR.
2. Actual Vulkan presentation and desktop GL 4.6 need capable GPUs. [SwiftShader](../../../../runtime/swift-base/client.log) lacks features required to launch the game. Measure frame times, movement, dense terrain and memory pressure on the target hardware.
3. A compatible shader-enabled 26.3 reference or recorded baseline is needed. The original mod excludes Iris 1.12 and later. [Sodium 0.9.4](../../../closure/combined/reference/ref3/client.log) and [0.9.3](../../../closure/combined/reference/ref4/client.log) reject Iris 1.11.7. The tests left dependency checks intact.
4. VR and Nvidium need compatible builds and devices. Authenticated Realms, a proxy and a live dedicated server require access to those services. Windows and Linux package checks and hosted CI need those environments.

From this checkout, the [Mac runner](../../tools/parity-mac.py) verifies the package, shader inputs and device access. With a display and Metal it runs two backends with Iris absent, off and active, then checks accelerated linking and pack changes. The [software review](../../../closure/reconciliation/review.py) and [inventory verifier](../../tools/parity-current.py) check the archived results. The evidence root contains `runtime` and `follow-up` outside the Git checkout. All packages and commits remain local.

```sh
python3 tools/parity-current.py ../closure/combined/voxy-26.4-2385215f.jar --evidence-root ../..
python3 tools/parity-mac.py --run
```
