# Voxy 26.4 compared with 26.3

**This is a local test build. Full feature parity and release readiness remain unverified.** Rendering, shader fallback, save selection and failure recovery improved. Residual image differences are measurable. No installed instance, user save or shader archive was replaced.

| Identity | Value |
| --- | --- |
| Reference | Minecraft 26.3, Voxy `1db539c05e86e9d655f4ba4af1a349ef239c938f` |
| Source | `parity/coverage-and-capture` at `13880c95dbae817a7c232bbd0702017ccad9f55d` |
| Package | [voxy-26.4-13880c95.jar](../../../closure/combined/voxy-26.4-13880c95.jar) · [checksum](../../../closure/combined/voxy-26.4-13880c95.jar.sha256) · [metadata](current-package.json) |
| SHA-256 | `44bae4ba0d2f5a821a872f53d5642994d76f333b3eb8b49223c1fa80c43a0cf3` |
| Review | [case index](current-cases.csv) · [evidence hashes](current-evidence.json) · [declarations](current-declarations.csv) · [properties](current-properties.csv) · [earlier review](review-2385215f.md) |

## Direct comparison with 26.3

Each count is the number of pixels out of 409,920 for which any RGB channel differed by more than 32 on a scale of 0 to 255. The same coastal camera moved from eight chunks to two and back. The unmodified 26.3 JAR used a 512 MiB geometry budget. The 26.4 clients used 128 MiB. All runs in this table used Mesa software rendering with Iris absent. The GL 4.1 label identifies the port's CPU mesh renderer. Both 26.3 controls needed diagnostic GL 4.6 and GLSL 460 overrides.

| 26.4 renderer and settings | 8 chunks | 2 chunks | 8 restored |
| --- | ---: | ---: | ---: |
| [Desktop GL 13880c95, defaults](../../../closure/comparison/fork-13880c95-default.csv) | 111 | 1,074 | 100 |
| [Desktop GL 307d50e0, 26.3 option](../../../closure/comparison/fork-307d50e0-policy.csv) | 20 | 13 | 9 |
| [Desktop GL ef85c1b2, 26.3 option](../../../closure/comparison/fork-ef85c1b2-policy.csv) | 13 | 6 | 17 |
| [Desktop GL 13880c95, 26.3 option](../../../closure/comparison/fork-13880c95-policy.csv) | 15 | 3 | 6 |
| [GL 4.1 13880c95, defaults](../../../closure/continuation/gl41/fork-gl41-13880c95-default.csv) | 22,534 | 31,514 | 22,527 |
| [GL 4.1 2385215f, 26.3 option](../../../closure/continuation/gl41/fork-gl41-2385215f-policy.csv) | 368 | 5,501 | 365 |
| [GL 4.1 307d50e0, 26.3 option](../../../closure/continuation/gl41/fork-gl41-307d50e0-policy.csv) | 214 | 1,839 | 211 |
| [GL 4.1 1d5b0841, 26.3 option](../../../closure/continuation/gl41/fork-gl41-1d5b0841-policy.csv) | 171 | 1,101 | 359 |
| [GL 4.1 2fbaadae, 26.3 option](../../../closure/continuation/gl41/fork-gl41-2fbaadae-policy.csv) | 167 | 1,095 | 356 |
| [GL 4.1 13880c95, 26.3 option](../../../closure/continuation/gl41/fork-gl41-13880c95-policy.csv) | 135 | 876 | 324 |

The default settings retain the port’s lighting, fog and geometry choices. With the 26.3 option, large GL 4.1 differences at two chunks fell from 5,501 to 876 (84.1%). Desktop GL fell from 13 to 3 after correcting water geometry, sort order and sampling of projected cutouts. A one-level threshold still detects 91,800 changed GL 4.1 pixels and 2,663 changed desktop pixels. Distances and renderer settings matter. Counts in the first and last views can vary between runs.

The intermediate desktop run at `2fbaadae` first matched three large differences at two chunks. The [full view measurements](../../../closure/comparison/fork-2fbaadae-policy.csv) include all low-level RGB differences.

The port now projects stair bases and eligible crossed cutouts and changes equal-depth overlay order in the GL 4.1 comparison mode. The ambient pass skips duplicate shading when identical faces have a solid owner. For static matching 16 by 16 opaque and binary cutout sprites, the renderer composites the smaller texture levels within the existing model table. The path is limited to 128 pairs and a source snapshot of 16 MiB per renderer. It retains separate layers for unsupported formats, larger sources and a full table. See the [layer checks](../../../closure/continuation/gl41/layer-c/after.log). The [atlas edge test](../../../closure/continuation/atlas-edge-13880c95.log) matched all 5,760 texture samples, including 770 previously incorrect cases. The [desktop analysis](desktop-residuals.md) explains why two pixels still differ at a chunk boundary. The comparison keeps the port's correction for terrain visible behind openings.

Open the same camera view at native resolution to inspect the changed regions. The [first-hit estimates](../../../closure/continuation/13880c95-rays.log) provide one lead per large GL 4.1 difference at two chunks.

| Camera | Original 26.3 | Desktop GL with option | GL 4.1 with option |
| --- | --- | --- | --- |
| 8 chunks | [Reference](../../../closure/comparison/upstream512/game/screenshots/check-ridge.png) | [Desktop](../../../closure/comparison/fork-13880c95-policy/screenshots/check-ridge.png) | [GL 4.1](../../../closure/continuation/gl41/fork-gl41-13880c95-policy/screenshots/check-ridge.png) |
| 2 chunks | [Reference](../../../closure/comparison/upstream512/game/screenshots/check-short.png) | [Desktop](../../../closure/comparison/fork-13880c95-policy/screenshots/check-short.png) | [GL 4.1](../../../closure/continuation/gl41/fork-gl41-13880c95-policy/screenshots/check-short.png) |
| 8 restored | [Reference](../../../closure/comparison/upstream512/game/screenshots/check-restored.png) | [Desktop](../../../closure/comparison/fork-13880c95-policy/screenshots/check-restored.png) | [GL 4.1](../../../closure/continuation/gl41/fork-gl41-13880c95-policy/screenshots/check-restored.png) |

The [desktop comparison](../../../closure/comparison/policy-run.py) and [GL 4.1 comparison](../../../closure/continuation/gl41/paired-gl41.py) check the route, images and inputs. Both include a second 26.3 control with the eviction threshold adjusted for 128 MiB. At the original threshold the smaller 26.3 buffer discarded visible terrain. [Repeated desktop observations](../../../closure/continuation/reference/residuals/trial-counts.csv) separate consistent changes from scene variation. [GL 4.1 observations](gl41.md) use first-hit rays as estimates. A ray may hit a transparent surface before the visible pixel. The [layered texture experiment](gl41.md) reduced the number of large differences but increased the maximum single-channel error from 211 to 214. No pack-specific pixel overrides were used. These comparisons do not measure frame time, motion or hardware output.

## What changed

- **Generic Iris support.** A missing Voxy patch could leave the desktop sky handle invalid. Fixing the handle alone left terrain in an unpresented color attachment. The fallback now selects the actual color target with compatible depth dimensions. Both software renderers completed missing-patch, opaque-only, depth-output, restoration and shader-off cases. The [six-package review](../../../closure/continuation/shaders/review-all-13880c95.log) covers 72 captures. On an older unpatched Reimagined pack, its own border fog hid the distant terrain at short distances. The test disabled that option in a disposable profile. No pack defaults were changed in the port. See the [Iris tests](iris-fallback-checks.md), [desktop log](../../../closure/continuation/shaders/package-13880c95/desktop/client.log) and [GL 4.1 log](../../../closure/continuation/shaders/package-13880c95/gl41/client.log).
- **Vulkan.** Corrected face visibility, synchronization, cropped history sampling and invalidation on host resize. The renderer now retains working resources if a replacement fails. The [packaged tests](../../../closure/combined/gpu-13880c95.log) and [second configuration](../../../closure/combined/gpu-13880c95-preset.log) use SwiftShader with synchronization validation. The [ambient occlusion comparison](../../../closure/continuation/13880c95-ssao.log) matched 26.3 across 40,158 pixels. A [separate depth test](../../../closure/continuation/vulkan/draw-compare-13880c95.log) matched 7,960 colors and depth decisions across 24 cases. These are isolated passes. See [Vulkan checks](vulkan-checks.md) for the original failures and coverage limits.
- **Replay and processor selection.** The [software checks](software-checks.md) cover 24 replay comparisons and three live game routes. The previous Linux implementation differed in 224 of 256 simulated CPU layouts. The new implementation matched all 256. Windows tests simulated processor groups. VR tests simulated pass selection. Fabric applied the Nvidium hook at all three return points. None of these tests ran on the corresponding physical targets.
- **Build and interface.** [Clean offline build](../../../closure/continuation/init-13880c95.log) and [independent repeat](../../../closure/continuation/13880c95-repeat.log) produced identical JARs. The [distance checks](../../../closure/continuation/init-13880c95.log) covered all 1,015 settings from 20 to 2,048 chunks. Full scene capacity still depends on memory and the driver. The [ABI checks](../../../closure/continuation/checked-13880c95.log) found no differences in the tested descriptors and flags for 281 public types and 1,855 members from 26.3, or 410 types and 2,915 members from the previous port at `d5f3c34e`. [Independently compiled callers](../../../closure/continuation/13880c95-callers.log) exercised 500 target changes and live GL objects. The [earlier Java compatibility notes](review-2385215f.md#java-consumers-and-shader-bindings) describe limits for interim API users.
- **Data and storage.** [Model checks](../../../closure/combined/model-13880c95.log) matched 196,608 reference reductions with upstream lighting enabled. [Storage checks](../../../closure/storage/package-13880c95-serial.log) include region import, RocksDB reopening and Redis with and without authentication. Two [earlier](../../../closure/continuation/root/storage-first-package-ef85c1b2-serial.log) [attempts](../../../closure/continuation/root/storage-second-package-ef85c1b2-serial.log) on `ef85c1b2` timed out while opening a connection to local Redis. The [isolated test](../../../closure/continuation/root/storage-redis-only-ef85c1b2.log) and [full rerun](../../../closure/storage/package-ef85c1b2-serial.log) both passed without timeout changes. The [loopback test](../../../closure/multiplayer/13880c95-long.log) covered 40 logins, seven respawns, 17 writes and 94,208 reopened voxels. Authenticated services were outside this test.
- **Mac checks.** The [Apple Software Renderer](../../../closure/continuation/13880c95-standalone.log) ran both rendering policies. [Six program pairs](../../../closure/continuation/13880c95-linksoftware.log) linked. The [packaged bare game](../../../closure/continuation/native-extra/recovery-13880c95-audit.log) passed startup, drawing, camera and shutdown checks at 427 by 240. The restored hill had 40.48% local texture after six frames. In the earlier [matched timing experiment](apple-software-checks.md), waiting only three frames missed much of the hill even with all chunks loaded. See [Apple software game runs](apple-software-checks.md) for shorter client checks and their limits. The [33-step Mesa route](../../../../runtime/ordered-pin-13880c95/client.log) captured seven views with shader changes and teardown. The driver logged 191 compiler warnings and Iris logged 3 block-map warnings. The 307d50e0 run had 245 compiler warnings, including 54 referring to Voxy variables. The latest run had 0 for those variables.

**Apple software with shaders active remains unresolved.** The [Unbound checks](../../../closure/continuation/native/timeout-checks.log) reached terrain submission on High with `1d5b0841` and Very Low with `13880c95`. Both stopped after 720 seconds without a camera image or a positive depth result. Both released their test worlds. Because the JAR and settings changed, this is not a controlled preset comparison. A wrapper error after the first timeout and a separate faulty test with an unbound matrix buffer are described in the [Apple report](apple-software-checks.md). The corrected offscreen test passed.

The archived runs identify their JARs. In particular, `307d50e0` supplied the replay and operating-system fixtures, initial shader coverage and first full camera comparisons. `72e1391d` added corrected Vulkan history. [Changed package entries](../../../closure/continuation/entries-13880c95.txt) list every packaged difference from `307d50e0`. The interim `ef85c1b2` and `1d5b0841` packages isolated water geometry and UV interpolation. The latest build also corrects tilted cutout coverage and prevents multiple shading passes for a single coplanar surface. Earlier coverage is reported separately and never counted as a run of a later JAR.

## Compatibility choices

The tests preserved the port's existing defaults. These options select the tested 26.3 behavior in a disposable profile.

- `-Dvoxy.upstreamRendering=true` selects coarse lighting, cutout and ambient occlusion rules, the unstretched fog range and the geometry changes above. Individual switches `voxy.upstreamMipLight`, `voxy.upstreamCutout`, `voxy.upstreamAO` and `voxy.debugFogUnstretched` override their respective choices. All 243 combinations of the group and four switches were checked. Use a fresh cache for lighting comparisons. Leave `voxy.waterFirstMip` off.
- `-Dvoxy.upstreamConfig=true` selects opening values as menu reset targets and backs up malformed ordinary settings files before replacing them. By default, malformed files are retained and the menu resets to factory values. See [configuration checks](config-checks.md) and the [in-game reset test](../../../closure/continuation/307d50e0-settings.log).
- A reset at an unchanged server address needs a new stable identity. Minecraft 26.4 lacks the 26.3 login seed. Configure `worldIdReportKey` if the server reports a changing ID, or rotate `worldId` manually. See [world identity checks](multiplayer-checks.md).

## Coverage and remaining limits

The [case index](current-cases.csv) lists every feature under four renderers and three Iris states. One observation appears in all twelve rows for its feature. These entries describe the evidence available. Dividing them by the total would give a misleading completion percentage.

| Scope | Features | Rows |
| --- | ---: | ---: |
| Paired data matched | 10 | 120 |
| Scoped local test | 103 | 1,236 |
| Local client test | 39 | 468 |
| Native comparison open | 171 | 2,052 |
| External environment needed | 1 | 12 |
| Behavior differs | 4 | 48 |
| No working upstream feature | 5 | 60 |
| Total | 333 | 3,996 |

The four differing behaviors are lighting, menu reset, malformed settings and same-address world replacement. Five proposed capabilities have no functioning upstream implementation to match. The [original audit](register.json) and [ordered observations](ordered-results.md) remain historical.

1. The [native preflight](../../../closure/continuation/mac-13880c95.log) verified the runtime files. This session reported zero displays and zero Metal devices. The [accelerated CGL attempt](../../../candidate-13880c95/link.log) stopped at pixel-format selection. An earlier outside-sandbox probe was rejected by automatic approval review because escalation is disabled. The results describe this session. Earlier native results came from another JAR.
2. A graphical Mac login is needed to run Apple GL and MoltenVK. Native Vulkan, desktop GL 4.6, VR, NVIDIA, target OS scheduling, performance and memory-pressure checks need their respective environments. [SwiftShader](../../../../runtime/swift-base/client.log) lacks the vertex attribute divisor and shader draw parameters required by the game.
3. A shader-enabled 26.3 baseline is unavailable. [Dependency checks](../../../closure/continuation/reference/README.md) show that Voxy rejects Iris 1.12 and later, and the available Sodium 0.9.3 and 0.9.4 reject Iris 1.11.7. [Fifteen descriptor fields](../../../closure/continuation/reference/verified.log) matched across three packs. A matching descriptor does not establish matching images. No dependency constraints were bypassed.
4. Authenticated Realms, a live proxy, a remote deployment with a changing identity and hosted CI need access to those services. The project and test packages remain local.

From the isolated source checkout, the first command verifies the [review](../../../closure/continuation/review.py) evidence. The second launches the supported clients if the graphical environment is available. It uses isolated test profiles.

```sh
python3 tools/parity-current.py ../closure/combined/voxy-26.4-13880c95.jar --evidence-root ../..
python3 tools/parity-mac.py --run
```
