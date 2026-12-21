# Configuration, commands and optional mods

For the current menu reset options, file recovery and Java interface checks, see the [current results](current-results.md). The tests below describe earlier builds.

These tests cover the 26.4 port with Java 25. The live profiles use disposable worlds with Mesa llvmpipe on the GL 4.1 CPU terrain path and the GL 4.5 compute path. The results below distinguish development snapshots from the packaged build. Repeat the checks on any distribution candidate.

## Changes and checks

| Audit IDs | Evidence and scope |
| --- | --- |
| co01–co09, co11–co15, in06, in30, in34 | Nine controls used the value at menu creation as the reset target. All eleven now declare factory values. Slider position 37 restores the exact default of 64 instead of 63.49775. The live driver opens Mod Menu, checks inherited enable rules, cancels staged edits, applies changes, counts two actual dedicated workers after changing from one, resets all eleven bindings, toggles the main instance and renderer, reloads and checks persisted values. The fog and SSAO controls follow the active pack state. These checks cover binding and lifecycle behavior. Render quality requires separate comparisons. |
| co02–co03, co09–co10 | [Settings tests](../../../closure/config/replay-tests.log) passed 256 combinations of booleans, fog and SSAO with numeric values, all 101 subdivision steps and six malformed inputs. Invalid or unreadable files are preserved through save callbacks. Voxy uses temporary defaults until the file is repaired or moved and the client restarted. Ordinary saves stage a sibling file before replacement. The GL distance cap remains in force. The default now references `DEFAULT_SUBDIVISION_SIZE`, whose value is 64. |
| co18–co28 | The actual Brigadier command tree accepted valid syntax and rejected malformed arguments across 21 cases, including the dependency-sensitive Distant Horizons import. Repeat runs [with dependencies](../../../closure/config/replay-tests.log) and [without SQLite or optional renderer mods](../../../closure/config/minimal.log) exercised both states. Directory suggestions were also applied and parsed. Parsing alone cannot establish successful import. |
| co31, co34, in47 | The debug identifier and identifier-based rebuild call again match 26.3. The registry mixin uses a separate 26.4 resource-key path. The live fixture calls both and checks the identifier. Both sources return zero and false for the occlusion switches. No upstream key binding was found. |
| co35, in04 | GL and Vulkan use one process lock helper. Four separate JVMs exercised a busy lock, acquisition, reacquisition after process exit and an invalid path. Repeated attempts never truncated the existing file. GPU startup was outside this lock test. |
| bu07, in02, in44 | All 48 registered mixins were checked against 64 simulated dependency masks, yielding 3,072 decisions. The test reads both actual registration files. A loaded mixin target still needs matching game and mod versions. |

## Live sessions

The settings probe had SHA-256 `e543c53206c6970d7f092a8ca0636577b78eecac90d13415e4108339f8120bc4`. These three sessions used Sodium 0.9.4, Lithium 0.27.0 and Mod Menu 22.0.0-rc.1. Each passed terrain depth queries, two 854 × 480 captures, settings checks and shutdown. The follow-up harness now packages the test driver as a separate mod.

| State | Result |
| --- | --- |
| [Iris absent](../../../closure/config/menu-2.log) | Factory defaults, cancel, apply, worker count, lifecycle and file contents passed. |
| [Iris installed, shaders off](../../../closure/config/menu-bobby.log) | With Bobby 5.2.18+mc26.4, 876 chunk additions and 254 captures before unload returned success. The alternate Sodium removal hook made zero ingest calls. The counts describe events during teleports and reloads. A chunk can appear more than once. Remote server caches were outside this test. This covers in22–in24. |
| [Iris active](../../../closure/config/menu-unbound.log) | The Unbound fixture exercised the shared menu with a real pack active. [Client log](../../../closure/config/menu-unbound/game-test/client.log) records shader-state confirmation and the two renderer transitions. |

### Replay cache selection

The replay probe had SHA-256 `65b34244686eeffa3b4f96f81bf6517e5d34df9ef90472710e05f61e4aca81b3`. For in36, in37 and x13, the client resolves the recorded path and world ID together. Without a local cache and configuration, it skips opening storage for the replay. A loaded replay cannot ingest new terrain. The [regression](../../../closure/config/replay-tests.log) covers absent metadata, nonexistent paths, a regular file instead of a cache, a missing configuration, named and legacy identities, and stale fields on reused metadata.

The live runs used the Minecraft 26.4 build of Flashback 0.50.0, version ID `x7BfcoDE`. The driver checks the SHA-512 digest from the [published file metadata](../../../closure/config/flashback-meta.json). The offline compile dependency, also numbered 0.50.0, targets 26.3. Its pin is unchanged.

Both the [GL 4.1 CPU run](../../../closure/config/menu-flashback4/game-test/client.log) and the [GL 4.5 compute run](../../../closure/config/menu-compute/game-test/client.log) completed all 37 steps in packaged Fabric. For in40–in42, the driver enabled Flashback’s `PerfectFrames` callbacks, captured a frame with render distance set to two and 49 chunks loaded, then disabled the callbacks. Each run recorded a session, exported its ZIP and verified its metadata. After changing the configured world ID, the driver reopened the recording and verified that Voxy selected the recorded ID and path and rejected ingestion. A second replay with a missing cache opened without creating a directory or a Voxy instance.

An [earlier development run](../../../closure/config/menu-flashback2/game-test/client.log) failed a Lattice key binding self-test and did not produce replay metadata. The driver now launches as a packaged mod and finishes the recording tick before export. The successful runs cover local named worlds. Remote proxy playback, final video export and Vulkan or MoltenVK submission timing require separate checks.

### Packaged retest

The [combined build’s repeat test](../../../closure/config/f5b5abc-tests.log) used commit `f5b5abcd`, SHA-256 `7ba4b764f5decda93c3fa46ef76fc21f833bd7f0b3ace7a83599bbd53d251575`. Settings, directory suggestions, process locks, optional integrations and the debug identifiers passed. The [42-step run](../../../closure/config/menu-f5b5abc.log) loaded both Bobby and Flashback with Iris installed and shaders off on GL 4.5. It observed 1,496 accepted arrivals and 546 accepted pre-unload captures, zero Sodium duplicates, three screenshots and both replay outcomes.

The [newer packaged build](../../../closure/config/a0d0e20d-tests.log) at `a0d0e20d`, SHA-256 `2b8b1fa32ac647006bcc28c6d5b485717c01b631b968597263a66b9429e3e867`, passed the settings, command, integration, transfer range and legacy interface tests. Its [compiled API results](../../../closure/config/a0d0e20d-abi.tsv) match the alignment probe below. The [42-step packaged run](../../../closure/config/menu-a0d0e20d.log) repeated the GL 4.5 menu, alignment, Bobby and Flashback checks in one client. It logged 1,390 accepted arrivals and 504 accepted unloads, zero Sodium duplicates, three screenshots and both expected replay outcomes. The client shut down with status 0.

### Language resources and fallback (co17)

The [resource comparison](../../../closure/config/co17-resources.log) checked upstream `1db539c0` against `a0d0e20d`. Both ship only `assets/voxy/lang/en_us.json`. All 29 original keys retain their complete values, including case, spacing and punctuation. The port adds four command messages, two fog labels with two tooltips, and three distance formats. The only format token is a single `%s` in `voxy.config.general.fogDistance.chunks`. The comparison rejected duplicate or blank entries and verified all 20 literal translation references and 11 tooltip keys. No upstream translation is missing. No language file was added or rewritten.

The [French Canadian client](../../../closure/config/menu-a0d0e20d/game-test/client.log) ran the packaged `a0d0e20d` build with Iris installed and shaders off on GL 4.5. The [disposable test driver](../../../closure/config/lang-driver/CheckConfigInGame.java) verified the selected `fr_ca` locale and the game’s own `gui.done` label against its language asset. All 40 Voxy messages matched English fallback text, including the four fog and four SSAO enum values. The real fog distance formatter returned `Vanilla`, `1 chunk`, `2 chunks`, `14 chunks` and `64 chunks`. An earlier fixture left `en_us` selected and failed the locale assertion before the driver was corrected. These checks cover translation and substitution. They do not measure text clipping at other UI scales.

## Compatibility limits

[Source indexing](../../../closure/config/surface-align.log) found 40 of the original 58 changed declarations restored and two inherited methods. The [compiled check](../../../closure/config/align-abi.tsv) compared 281 public classes and 1,855 public or protected members against upstream `1db539c0`. Comparing upstream to itself produced zero exceptions. The [packaged build](../../../closure/config/f5b5abc-abi.tsv) produced 18. Restoring the GL upload alignment method left 17, including an internal Chunky mixin becoming abstract. The other 16 match the source differences.

The GL class once again exposes static `UploadStream.alignUpAlloc(int)`. Vulkan retains its device-specific `VkUploadStream.alignUpAlloc(int)` instance call. To support both while keeping the class hierarchy, the port’s `AbstractUploadStream.alignUpAlloc` takes a long byte count and checks that the aligned result fits in an int. Source calls using an int still compile. Binaries compiled directly against the port's earlier `AbstractUploadStream.alignUpAlloc(int)` instance method need recompilation. This base class did not exist upstream.

The [caller compiled against both builds](../../../closure/config/old-call.txt) produced identical class files with `invokestatic UploadStream.alignUpAlloc:(I)I`. The [post-change probe](../../../closure/config/menu-align.log), SHA-256 `d613e13bebb865e9f94ae347a181f473960127ca03715a9f5d2efe98d162c8c0`, passed the legacy interface and transfer range tests and repeated the 42-step run. Its [GL 4.5 session](../../../closure/config/menu-align/game-test/client.log) checked sizes 0, 1, 15, 16 and 17 through both entry points on a device with 16-byte alignment. Both replays passed again, with 1,354 accepted arrivals, 493 accepted unloads and no duplicate removal captures across the session.

| Declarations | Reason |
| ---: | --- |
| 6 | Buffer, render list and model store APIs accept multiple backends. A Vulkan resource cannot be returned as a concrete GL object. |
| 5 | GPU resources initialize lazily to avoid GL calls before a context exists. |
| 1 | The old shader support constant was always true. The port checks actual runtime capabilities. |
| 2 | Iris draw targets must track buffer swaps. Static integer arrays would go stale. |
| 2 | The old private Iris uniform map accessor and its interface are absent. |

This checks declared descriptors, inherited members and selected access flags. It does not establish complete binary compatibility. The Fabric release lists captured for this run show only 0.9.4 for [Sodium](../../../closure/config/sodium-versions.json) on 26.4 and no 26.4 releases for [Vivecraft](../../../closure/config/vivecraft-versions.json) or [Nvidium](../../../closure/config/nvidium-versions.json). Live VR, NVIDIA-specific rendering and physical-device checks remain separate.

## Reproduction

From the source tree, set `REFERENCE_JAR` to the 26.3 reference, `JAR` to a test build, and `OUT` to a fresh evidence directory. The live checks use the local runtime kit, its pinned dependency cache, Java 25 and the Mesa library. The bare run needs no production profile. Supply the two optional mod files via `BOBBY_JAR` and `FLASHBACK_JAR` for the corresponding tests. The driver checks their hashes and copies them into disposable profiles.

```sh
mkdir -p "$OUT"
./gradlew checkConfig checkCommandSuggestions checkClientIntegration checkLegacyInterface checkTransferRange
java tools/CheckClientAbi.java "$REFERENCE_JAR" "$JAR"
python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/bare"
python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/off" --pack off --bobby "$BOBBY_JAR"
python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/active" --pack unbound
python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/replay" --flashback "$FLASHBACK_JAR"
VOXY_GL41=false JAVA_TOOL_OPTIONS=-Dvoxy.geometryBufferSizeOverrideMB=128 python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/compute" --flashback "$FLASHBACK_JAR"
VOXY_GL41=false JAVA_TOOL_OPTIONS=-Dvoxy.geometryBufferSizeOverrideMB=128 python3 -B tools/check-config-game.py ../../runtime "$JAR" "$OUT/combined" --pack off --flashback "$FLASHBACK_JAR" --bobby "$BOBBY_JAR"
```
