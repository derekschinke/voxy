# Voxy 26.4 parity checkpoint

**Integrated build 4c553891.** The [water and configuration follow-up](windows-water.md)
supersedes the earlier package. See its [renderer matrix](windows-water/summary.md),
[333 features](windows-water/features.csv), [3,996 cases](windows-water/cases.csv)
and [evidence manifest](windows-water/evidence.json). It remains experimental.

**Windows RTX 5090 checkpoint.** See the [native report](windows-native.md), [case matrix](windows/summary.md), [storage trials](windows-storage.md) and [Windows runner](../../tools/windows/README.md). The tested Minecraft 26.4 build remains experimental.

**Earlier Mac candidate.** Read the [verification report](current-results.md) and [updated case index](current-cases.csv) for local build `13880c95`. Native graphics verification is still open. The links in this review use the surrounding verification workspace. Generated historical indexes use the original checkout layout.

**Earlier follow-up.** See the [ordered implementation results](ordered-results.md) for test candidate `0d0ace88`. The distribution, case counts and native evidence below describe the earlier Mac checkpoint.

**December 21, 2026. Test only.** On the M1 Max, 18222d6c linked the opaque and water programs from Unbound, Reimagined and BSL. Unbound also completed the 8 to 2 to 8 chunk game route with Voxy lighting and water active. The [Mac report](native.md) separates those checks from remaining visual and cross-device risks. Avoid 9e3b3bcc with active packs on Apple GL. It crashed in the native linker.

| Item | Reproducible reference |
| --- | --- |
| Upstream dev | [1db539c0](https://github.com/MCRcortex/voxy/commit/1db539c05e86e9d655f4ba4af1a349ef239c938f), Minecraft 26.3 |
| Fork vulkan-26.4-fixes | [dfcd3742](https://github.com/derekschinke/voxy/commit/dfcd3742c700a5efc67758771d47fea1388a8bd6), Minecraft 26.4 |
| Local branch | `parity/26.4-dfcd3742` in `voxy-merged`. All commits are local and unsigned. No branch was pushed. |
| Packaged source | `18222d6c32f3154944d1f468cf22af61a71ff323`. Later documentation and evidence commits do not change the mod. |
| Distribution | [voxy-26.4-parity-18222d6c.jar](../../../../../../dist/parity-implementation/voxy-26.4-parity-18222d6c.jar) with [checksum](../../../../../../dist/parity-implementation/voxy-26.4-parity-18222d6c.jar.sha256) |
| SHA-256 | `ab47e7ccd4f003388082550a4fa40b1603c423f727fcfc4920f5bf9596060012` |
| Decision | Keep as a test build. Native-device coverage, matching reference images, performance and the unresolved implementation cases are required before a parity release. |

Both GitHub branch heads matched the supplied audit. The local checkout started clean at the fork tip. Upstream was already its ancestor, with 0 missing and 307 additional fork commits. The [sibling worktree comparison](../../../../other-worktrees.txt) includes the GL, Vulkan, Mac and route experiments. No unrelated tree was reset or merged wholesale. The original fork commit remains a recovery point.

## Read the evidence

- [Feature index](features.md) covers 308 original IDs and 25 additional findings. [Register](register.json) preserves the 91 retained, 118 changed, 58 limited, 33 added and 8 open classifications, along with per-feature sources and revision histories. [Case list](cases.csv) has one row for each of 3,996 unique renderer and Iris combinations.
- The initial classification describes the old fork. Read the scoped history for changes. An ID can cover several implementations. The latest note in the index summarizes one observation. The full history takes precedence for other renderers. A source-only review, retained symbol or successful load cannot establish visual equivalence. An implementation can still need hardware checks even when the case names a different primary blocker.
- Of 65 cases marked verified improvement, 60 repeat five renderer-independent results over twelve combinations each. These address native memory utility behavior, nested compression, biome resolution, overlay migration and region coordinates. Three cover the Apple upload crash on one Mac in three Iris states. Two more cover the opaque face compilation and program link fixes under active Iris on the same Mac. None establish full renderer parity.
- [Storage](storage.md), [GL 4.1](gl41.md), [Vulkan](vulkan.md), [Iris](iris.md), [API declarations](declarations.csv) and [system properties](properties.csv) describe the implementation and outstanding checks. [Comparison](comparison.md) connects the runtime results to the exact builds and captures.
- The [runtime archive](../../../../runtime/README.md) includes significant earlier builds. Directories beginning with `final-` refer to the review revision `0c15b7cf`. The `rc-` group used `efce55ab`, except the old `rc-control`. The `verified-` group used `49abc165`. The `package-` and `mac-20261221-123209-46pgyt3a-` groups used `c88e9a2a`. The `repair-` and `mac-20261221-124917-enu45xl1-` groups used `93c5ba1e`. The `face-` group, `coast-face-off` and `mac-20261221-130555-armmt4c5-opengl-unbound` used `9e3b3bcc`. The three named `link-` pack tests and `mac-20261221-131549-_b5kidej-opengl-unbound` used `18222d6c`. The `link-orig-unbound` directory is a diagnostic copy of the earlier build. Use the input hashes for every comparison.

| Primary status | Cases |
| --- | ---: |
| Implemented, verification pending | 1,915 |
| Investigating | 1,178 |
| Requires hardware verification | 599 |
| Blocked by external dependency | 192 |
| Verified improvement | 65 |
| Implementation required | 46 |
| Architecturally constrained | 1 |
| Verified equivalent or confirmed equivalent | 0 |

The 46 cases explicitly requiring implementation concern co10, co38, ir19, ir25, ir31, re09, re11, re24, re29, re34 and re36. The other open statuses can also require code changes. Use [cases.csv](cases.csv) to filter by ID, backend and mode. The 192 external cases include automatic reset detection in15. The server-name mapping in16 is a manual alternative.

The [current software checks](../../../../native-review/linker/register.log) include an eight and two chunk view per pack and a single six-image switching sequence. The [Apple hardware checks](../../../../native-review/linker/native.log) cover six links and one game launch. The previous [9e3b3bcc build](../../../../native-review/face/register.log) completed three active pack sessions and a shaders-off shoreline check with 11 total captures. The shoreline and skyline still show intermittent defects. The previous 93c5ba1e JAR completed five offscreen sessions with 13 captures across all three Iris states. See the [93c5ba1e session checks](../../../../native-review/repair-register.log). The earlier c88e9a2a JAR completed 13 offscreen client sessions with 46 captures. The [session and file checks](../../../../package-register.log) verify the tested artifact and requested outputs. The [image review](comparison.md) records failed comparisons separately, including an invalid ocean shot, a mismatched cross-build driver and visible changes on reload.

## What changed

| Area | Before | Candidate and evidence |
| --- | --- | --- |
| World identity, import and storage | Proxy destinations could share data. Nested compression and mappings could corrupt cache reads. Sparse imports overwrote unrelated columns. | Server-entry mapping, optional replay identity, structural validation, independent codec buffers, bounded imports, partial-column merge, failed-write recovery and controlled shutdown. Four writers completed 512 overlapping updates. Six DH format and codec pairs were tested with cancellation and persistence. |
| Biome data | The final 16³ biome palette was sampled like a 4³ noise palette. | Mismatches fell from 3,842 of 4,096 to zero. The 4³ control stayed exact. Existing incorrectly tinted caches need fresh ingestion. |
| Flat ocean | Replacing one wet location 100,000 times retained 9,600,000 bytes even when the draw pass was off. | Resident geometry owns recording. Default payload is zero, opt-in payload is 96 bytes for that location. After 20 synthetic distance cycles, the payload cap was 4,800,000 bytes and shutdown left zero native geometry delta. The cap excludes map overhead and unrelated driver allocations. |
| Models and CPU geometry | Directional, multipart, translucent and waterlogged cases used simplified geometry. Terrain could be missing just beyond loaded sections. | Baked positions, UVs, tint, material lookup, sorted transparency, mixed block and fluid surfaces, border planes, mask updates, visible-region scheduling and 32-bit indices. The larger shared index buffer costs about 8 MiB more per active backend. |
| Compute GL | GL 4.5 could fail on GLSL 4.60. Small geometry limits could cause constant eviction. Startup failures could leave workers and resources. | GL 4.50 with draw parameters, core 4.6 draws, bounded storage, sparse growth, prior error isolation, transfer checks, unpack restoration and partial-start rollback. A 128 MiB Mesa client drew terrain and reloaded. Physical sparse GL is untested. |
| Vulkan | Blend conversion rejected source-one factors. Attachment lifetime, partial allocation and queue pressure had failure paths. | All 19 parsed factors mapped with device checks, scoped targets, explicit dependencies, rollback and statistics. Software Vulkan validated 512 dispatches, 24 dynamic rendering scopes and four draw batches across four contexts, with zero reported synchronization errors and zero live tracked buffers. |
| Iris and fog | Switching packs exposed stale IDs, missing depth branches, a sky-only scene and unstable rain in long frames. | Parser validation, uniform layout, per-output blend defaults, depth conventions, scaled attachments, refreshed material IDs and bounded rain interpolation. Rain modifies only the rendering interpolation step while Voxy is active and the frame exceeds five ticks. The six-frame failure reproduced and the rerun showed six visible frames. |
| Settings, commands and interfaces | Completion and execution roots differed. Invalid configs could block startup or be replaced. 58 source declarations differed. | Shared path handling, preserved invalid per-save storage configs, reload retry and 101 slider positions tested. 37 declarations restored and two static methods inherited. The remaining 19 include changed descriptors, dynamic objects, a generic change and removed Iris internals. Full binary interchangeability is not established. |

The reference scripts matched 65,536 model flag combinations, 1,536 face patterns, 1,024 mesh planes, 1,024 textures and 131,072 mip color comparisons. For 65,536 generated reductions the default block and biome matched upstream. The deliberate independent light maxima differ for 65,535 opposing-light cases. The optional fluid-priority policy changes 44,628 block or biome choices in that fixture. These are explicit differences from upstream.

## Installation and repeatability

Use a separate Minecraft 26.4 profile and Java 25. Copy only the candidate JAR into its mods directory alongside Fabric API and Sodium 0.9.4. The recorded game launches used Loader 0.20.1 and Fabric API 0.169.4+26.4.1. The pinned compile API is 0.169.3+26.4. Optional Iris was 1.12.4, Lithium 0.27.0 and Mod Menu 22.0.0-rc.1. Use one Voxy build at a time. The version remains 0.2.21-beta, so identify this build by its filename and embedded commit. No user installation or player save was changed.

Read the [configuration guide](../../README.md) before opening older or multiplayer caches. Back up the entire cache and config. A malformed global `voxy-config.json` can still be reset to defaults on load. The preservation test applies to per-save storage configuration. An explicit `worldIdsByServerName` map must include each participating saved server name. A missing mapping fails closed. Assign a new ID after a reset. Do not guess a legacy seed. Keep the experimental flat ocean off for ordinary playback. A rollback should use the pre-test cache copy.

In the Mac Terminal, both 1db539c0 and c88e9a2a passed clean Gradle builds. The sandboxed `./gradlew --offline clean build` failed before task execution. The local sandbox refused the Gradle lock service socket even with a private cache. See [gradle-baseline.log](../../../../gradle-baseline.log). The offline builder reads a fresh Git archive, checks the recorded classpath hashes and compiles the main and test trees from source. It imports just the 15 nested dependencies and their manifest information from the audited distribution, verifies resources, entry points, mixins and class versions and checks the complete output ZIP. Two runs produced identical bytes. Hosted Actions and a normal Loom build of the repaired revision remain outstanding.

From `voxy-merged` with Java 25, Python 3, glslangValidator and spirv-val on PATH, use a fresh output name for each build.

```bash
ev="$PWD/../verification-26.4/parity-implementation"
kit="$ev/Voxy-evidence"
rev=18222d6c32f3154944d1f468cf22af61a71ff323
jar="$PWD/../dist/parity-implementation/voxy-26.4-parity-18222d6c.jar"
tmp=$(mktemp -d)
python3 tools/offline-26.4.py "$kit" "$tmp/candidate.jar" --revision "$rev"
cmp "$tmp/candidate.jar" "$jar"
python3 tools/parity-surface.py "$kit"
python3 tools/parity-register.py "$kit"
python3 "$ev/native-review/verify-results.py"
python3 "$ev/native-review/face/verify.py"
python3 "$ev/native-review/linker/verify.py"
python3 "$ev/native-review/linker/verify-native.py"
python3 "$ev/native-review/linker/verify-switch.py"
python3 tools/parity-verify.py "$jar" link-unbound link-reimagined link-bsl link-switch
export VOXY_TEST_CP="$(python3 "$kit/classpath.py")"
bash "$kit/model-compare.sh" 1db539c05e86e9d655f4ba4af1a349ef239c938f "$rev"
python3 "$ev/current-mipper.py"
git diff --check dfcd3742..HEAD
```

Run the original `bash "$kit/audit.sh"` with the classpath above to reproduce the old fork, including its seven checks and two defect probes that assert the historical behavior. The original flat-water and blend probes explicitly expect the old defects. The candidate's regression programs assert the corrected behavior. The original evidence kit remains unchanged. Historical screenshots were remeasured separately. Test drivers, downloaded mods, test worlds and diagnostic overrides are excluded from the candidate.

## Release gates and next work

1. **Reference and GPU matrix.** The 26.3 reference and client are now available. Complete its asset and native dependencies and use a GL 4.6 host. Run identical camera routes, saves and weather on native desktop GL, Apple GL 4.1, native Vulkan and MoltenVK. The Mac Terminal saw one display and one Metal device. The sandbox exposed neither. The isolated Vulkan ICD lacks Minecraft's required `shaderDrawParameters` and `vertexAttributeInstanceRateDivisor`. The desktop GL substitute was Mesa software rendering on a test surface. The device failures are in the [comparison report](comparison.md).
2. **Visible differences.** Check the brightness gap, angular water boundary, reload differences, short-distance pools, shadow wall, lava and the exact arrival time of distant terrain. Compare material and depth data before changing lighting. The software camera checks detect gross omissions but cannot certify identical depth or motion.
3. **CPU rendering.** Preserve the 512-chunk safety limit while testing cache eviction under pressure, per-eye resize, conservative depth tiles, non-cubic coarse meshes, transparency intersections and resource-pack animation. Integer 2D lookup textures and CPU meshing supply vertex data. Arbitrary writable shader storage still needs a compatible implementation or pack fallback. Check pack switches and reloads on Apple GL and reproduce the shoreline observation at fixed frame intervals.
4. **Vulkan.** Match traversal and culling jitter to pack vertices, measure count fallback during rapid movement, verify subgroup results per device, and validate capture completion with outstanding submissions. Test real independent and dual-source attachments, failed shader fallback, repeated allocation pressure and destruction under validation. The menu checks terrain-patch presence and can still disagree with a late compositor fallback.
5. **Integration and portability.** Live Redis, multiplayer resets and Realm changes, Chunky, Flashback, Vivecraft, Nvidium, Flawless Frames, actual heavy storage migration and additional native architectures need compatible environments. The client-only architecture provides no remote terrain protocol. Conditional storage and LZMA2 storage were unimplemented upstream. XZ import is a separate path.
6. **Distribution.** Run Gradle clean build and check, the hosted workflow, native library startup, paired resource-pack captures and prolonged stress in disposable profiles. Keep shader warnings and failed probes alongside successful runs. Recheck after every source change. A new package needs a new commit hash and a fresh evidence row.

Independent review found the cache-upgrade conflict, masked coordinate alias, incomplete group cleanup, stale sparse errors, leaked startup resources and missing hill despite positive draw counters. Corrections and regression tests are recorded under x04 to x19. The follow-up x20 records delayed compute refinement at two chunks. The Mac sessions added x21 for the GL driver crash, x22 for the Unbound canopy transition, x23 for the Apple shader error, x24 for the shoreline gap and x25 for the Apple program linker crash. Remaining risks include allocation failure inside other partially constructed components and optional mod-specific lifecycle paths. No release or upstream submission was made.
