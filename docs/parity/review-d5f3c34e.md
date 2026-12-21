# Earlier Voxy 26.4 review at d5f3c34e

This is a historical checkpoint. The [newer review](current-results.md) supersedes the limits on GL 4.1 range and Java compatibility. The tables and commands below refer to the archived source checkout at commit 04c7b432.

**Test build only.** Three clean builds produced identical bytes. The local checks cover the data conversions, real offscreen clients, SwiftShader commands, and the regression cases below. Native graphics and a compatible upstream Iris comparison are still missing. Software rendering does not establish release performance.

| Item | Identity |
| --- | --- |
| 26.3 reference | Voxy `1db539c05e86e9d655f4ba4af1a349ef239c938f` |
| 26.4 source | Local branch `parity/coverage-and-capture`, commit `d5f3c34ebe6ab414982dc84d18750987303c00b5` |
| Test package | [voxy-26.4-d5f3c34e.jar](../../../closure/combined/voxy-26.4-d5f3c34e.jar) · [SHA-256](../../../closure/combined/voxy-26.4-d5f3c34e.jar.sha256) · package metadata at commit 04c7b432 |
| SHA-256 | `1149647e7df28c4f06a8b99e6a67561231d91ce92c98625c740ced62ac7316c8` |
| Test inputs | Java 25, Minecraft 26.4, Fabric Loader 0.20.1, Sodium 0.9.4 and Iris 1.12.4 where installed. All game profiles and cache writes were disposable. |

## What changed after the first combined build

The earlier package `a0d0e20d` passed the pack switch route but sent a noise texture and a shadow texture to two depth inputs during a later pass. An instrumented comparison of the **actual GL bindings** exposed the problem. The renderer now updates the game’s texture cache when a pack uses high-numbered 2D units. The fix applies by sampler type. It leaves pack files and lighting choices untouched.

With the [original pack and the final JAR](shader-checks.md#final-package-with-unmodified-shader-packs), the two renderers now differ by 1.66 brightness levels on the distant pool at two chunks. The earlier gap was 28.38. At eight chunks the gap is 0.15. The near pool still follows the pack’s shadow fade. With shaders off, matching the clear-air fog range brought the eight-chunk forest difference from 48.20 to 3.67. It left a difference on the two-chunk wall. See the [fog control](shader-checks.md#clear-air-fog-with-shaders-disabled-re43-and-x02) for the six samples and the optional `-Dvoxy.debugFogUnstretched=true` comparison. The default keeps the longer view on GL 4.1 and Vulkan.

Vulkan also had an initialization gap. Iris could build its sampler heap before the first frame and receive two zero image handles. The fallback now initializes before that lookup. A failed resize keeps the previous valid view. The [constructor and failure tests](../../../closure/combined/gradle-test/new-descriptors-d5f3c34e.log) passed. Independent SwiftShader tests recovered all 128 depth pairs through the Iris sampler suppliers, including reversed view order and both masked-depth settings.

Only the package metadata and the class families for the desktop Iris pipeline data, the Vulkan frame and the Iris pipeline mixin differ from the preceding combined JAR. The verification script compares every entry before relying on that build’s no-Iris image comparisons.

## Which results carry over

The case index at commit 04c7b432 covers 333 features across four renderer targets and three Iris states. Each row links to a guide, records the original disposition, and carries the previous ordered outcome where applicable. A local observation about one feature is repeated in multiple rows for filtering. **The 3,996 rows are a coverage inventory.** They do not represent 3,996 successful executions. The evidence guide gives the revision, test conditions and remaining limits. The original [register](register.json), [case list](cases.csv) and [46-case review](ordered-results.md) remain historical.

| Scope in the index | Rows | Interpretation |
| --- | ---: | --- |
| Paired data matched | 120 | Ten cross-version fixture results repeated in 12 combinations each. These cover specific data and resource comparisons. |
| Scoped local test | 1,152 | Local regression or integration coverage for the feature group. Some variants still require device or deployment tests. |
| Local client test | 468 | A client exercised the feature on one or more software paths. Read the test scope before applying the result to a different backend. |
| Native comparison open | 2,049 | Native output, performance, or device capability still needs checking. |
| External environment needed | 84 | Platform builds, compatible dependencies, peripherals or a hosted workflow are required. |
| Behavior differs | 63 | Includes the GL 4.1 distance cap, remote identity, settings, lighting and binary interface differences described below. |
| No working upstream feature | 60 | Five original cases have no working equivalent to reproduce, including the commented-out LZMA2 store and unimplemented conditional routing. |

Counted once per feature, 145 have paired, local regression or client findings. Another 170 need native comparisons across their target rows, seven need external environments, five differ across all rows and five have no working upstream feature. The remaining feature, render distance, needs native comparisons on three targets and has a known GL 4.1 limit. Those categories cover all 333 features. They do not measure the percentage of work complete.

The [index checker](../../tools/parity-current.py) verifies the package hash and embedded commit, compares the two Git trees, and reconciles all case keys and the ordered subset. Of the 249 distinct paths cited by the inventory, 38 have identical contents to upstream, 129 changed and 82 are additions. All are present. This comparison only measures file identity. The declarations and property index at commit 04c7b432 separately cover the public surface and 99 property names.

## Results on the packaged revision

| Area | Evidence |
| --- | --- |
| Build and client integration | The [clean build](../../../closure/combined/gradle-test/package-d5f3c34e.log) and [forced rerun](../../../closure/combined/gradle-test/repeat-d5f3c34e.log) each passed 26 regression tasks. The [third build](../../../closure/combined/gradle-test/checked-d5f3c34e.log) included the new Vulkan depth fixtures and executed all 35 tasks. The [local shader workflow](../../../closure/combined/shader-ci-d5f3c34e.log) compiled coverage and Iris variants and passed all 20 compute variants. The hosted workflow was not launched. |
| Import, storage and Redis | [Storage checks](storage-checks.md) recovered 441 of 441 eligible chunks where the previous importer skipped every one. The other 1,408 were incomplete. Block and light values matched over 43,352,064 voxels, with biome checks over 16,117,013 occupied voxels. RocksDB and LMDB comparisons matched all 90,810,216 bytes. Both Redis modes passed on the [serial rerun](../../../closure/storage/package-d5f3c34e-serial.log). |
| Registries and coarse terrain | The [packaged comparison](../../../closure/combined/model-d5f3c34e.log) preserved all 35,723 states including the two jukebox migrations, all 1,048,576 packed block IDs and 14,641 all-air light combinations. See [equivalence checks](equivalence-checks.md) for input coverage and optional policies. |
| Client commands | The [40-step run](../../../../runtime/integration-commands-d5f3c34e/client.log) used the Fabric client dispatcher. It checked names with spaces, overlap refusal, cancellation, world, Bobby, raw, ZIP and Distant Horizons imports, in-progress mask verification, reload, two resizes and leave. The [earlier shutdown failure](../../../../runtime/closure-live-b/client.log) is covered by a thread synchronization regression. The rerun stopped the verifier, drained its world reference and released the instance cleanly. |
| Configuration, Bobby and Flashback | [Configuration checks](config-checks.md) include all 11 settings, file preservation and an actual 42-step replay and cache test. The [integration run](../../../closure/config/menu-d5f3c34e.log) checked Bobby arrivals and unloads and rejected duplicate Sodium captures. All 29 original language values matched. In French Canadian, a translated game control and all 40 English Voxy fallbacks resolved correctly. |
| Server and multiplayer | Both stock server [initialization paths](../../../closure/combined/boot-d5f3c34e.log) loaded the provider and stopped before world creation. No terms were accepted. The [loopback fixture](multiplayer-checks.md) on the [current build](../../../closure/multiplayer/d5f3c34e-long.log) exercised 23 logins, five respawns, 11 independent caches and 61,440 reopened voxels with the actual packet codecs and transformed callbacks. Local Realm metadata is a fixture. |
| Chunky | [Interrupt and resume](chunky-checks.md) stopped an 81-chunk task at 33, then completed all 81 on restart. The [cache comparison](../../../closure/chunky/verify-a.log) found zero changes in the 3,244,032 packed cells from the first session. A separate [failure test](../../../closure/chunky/check-fault-a.log) injected two exceptions into the ingestion calls. Generation finished, Voxy warned once and the cache held exactly the 79 successful chunks. The two failed chunks were absent. |
| Capacity and terrain | The [worker tests](pressure-checks.md) recovered 336 of 336 roots, a released slot, and parent coverage on a full heap. All 5,330 sibling allocation probes agreed with a bitmap oracle. The [GL fixtures](terrain-checks.md) found zero false culls in 50,000 cases after correcting shifted projections. |
| Vulkan | The [combined SwiftShader log](../../../closure/combined/gpu-d5f3c34e.log) includes 512 queue dispatches, 16 allocation failure rollbacks, 32 cross-eye geometry replacements, 4,096 uploads in one batch, 8,192 queued models and 261,120 atlas bytes. Synchronization validation reported zero errors and resource tracking returned to zero. See [Vulkan checks](vulkan-checks.md) and [terrain and upload checks](vulkan-terrain-checks.md) for the separate opt-in paths. |
| Shoreline | The [five-view route](../../../closure/combined/coast-d5f3c34e.csv) switched from eight chunks to two and back. All sampled windows passed with zero unintended sky, near-black pixels and green windows. This is a fixed-camera check. |
| Shader packs | Seven captured states on [CPU terrain](../../../../runtime/ordered-pin-d5f3c34e/client.log) and [desktop compute](../../../../runtime/integration-compute-d5f3c34e/client.log) covered Unbound, Reimagined, BSL, off, reactivation and restoration. All six actual opaque and water program pairs [passed GLSL linking](../../../candidate-d5f3c34e/pairs.log). The [shader analysis](shader-checks.md) also covers Photon and controlled changes in disposable pack copies. The desktop binding fix was tested with the original packs. See the [water controls](shader-checks.md) for the separate instrumented tests. |

Several parallel software clients temporarily overloaded the host. Local TCP connections timed out. Repeating the storage checks serially passed using unchanged Redis client defaults. The loopback fixture now allows 30 seconds for its own connections. No production timeout was raised.

## Interpreting differences

- **Images.** The [reference comparison](reference-comparison.md) uses the preceding `a0d0e20d` build without Iris. It separates the original 26.3 runs from a diagnostic that changes its geometry eviction threshold. At 128 MiB the original tried to clean an empty heap. The paired diagnostic uses Mesa version overrides and a matched fresh world. At two chunks 1,074 of 409,920 pixels differed by over 32 on at least one channel. With `-Dvoxy.upstreamCutout=true` this fell to 53. An additional test-only ambient occlusion change left 13. Neither the diagnostic nor these figures demonstrate native pixel equality.
- **Light.** By default the fork selects the two light channels independently to avoid dark seabeds. This changes 129,510 of 196,608 single-step light results. For an upstream comparison on a fresh test cache, use `-Dvoxy.upstreamMipLight=true` with fluid preference off. This matched the original reductions. Neither option rewrites existing caches. The optional desktop cutout rule also leaves the default 26.4 behavior intact.
- **API.** Of 58 original declaration differences, 40 were restored and two are inherited. The [compiled comparison](../../../closure/config/d5f3c34e-abi.tsv) still reports 16 differences plus one internal mixin modifier. Cached GL singletons and concrete GL handles cannot represent all current backends safely. Code compiled against the port's previous `AbstractUploadStream.alignUpAlloc(int)` needs recompilation. The original static GL signature works again.
- **Remote worlds.** The old automatic seed discriminator is absent from the 26.4 login data. A reset with the same address and world identity needs a separate configured identity or an independent signal. Existing aliases, dimensions, legacy seeds and replay paths were tested.
- **Limits.** The 512-chunk GL 4.1 safety cap remains. The depth and subgroup experiments stay opt-in. Dense native memory pressure and frame timing remain unmeasured. A temporary dark edge during refinement also reproduced with the upstream shaders. See [terrain checks](terrain-checks.md).

## Runs on related builds

The [Chunky test](../../../../runtime/closure-chunky-f5b5abcd/client.log) on `f5b5abcd` generated 81 chunks. The [cache check](../../../closure/combined/verify-chunky-f5b5abcd.log) found 300 populated sections across all 25 target columns, starting with none. A separate [dimension route](../../../../runtime/integration-dim-f5b5abcd/client.log) captured seven views across Overworld, Nether and End. The [benchmark smoke run](../../../closure/combined/bench/all-smoke.log) covered seven JMH methods with a working-tree build. Save/load now supplies the exact serialized length and checks all 100 decoded sections before timing. These runs establish functional coverage only.

## Remaining resources

1. A graphical Mac session with an accessible Metal device is needed for the current Apple GL and MoltenVK package. The [initial display probe](../../../closure/combined/display.log) and [final Cocoa probe](../../../closure/combined/display-d5f3c34e.log) both saw zero Metal devices and zero displays in the test session. The [accelerated check](../../../../mac-20261221-160542-qfxh__5c/linker/unbound-opaque.log) failed at CGL pixel format selection with code 10002. The earlier Mac pass belongs to a different JAR. The [pinned runner](../../../candidate-d5f3c34e/mac-ordered.py) checks the JAR and every captured shader before `--link-only` or `--packs`.
2. A supported Vulkan GPU and desktop GL 4.6 target are needed for actual game frames and representative timing. [SwiftShader device selection](../../../../runtime/swift-base/client.log) failed the game's required features. Isolated Vulkan commands are useful for validation but cannot exercise the complete game presentation path.
3. The original 26.3 Voxy package excludes Iris 1.12 and higher. [Sodium 0.9.4](../../../closure/combined/reference/ref3/client.log) and [0.9.3](../../../closure/combined/reference/ref4/client.log) reject the reference Iris 1.11.7. A compatible reference stack or recorded baseline is needed for shader-on equivalence. No mod compatibility declarations were bypassed.
4. Live VR and Nvidium need compatible releases and devices. Realms, an actual proxy and a dedicated server session need service access or an authorized test server. Windows and Linux packaging and a hosted workflow also need their respective environments.

The [Mac test command](../../tools/parity-mac.py) checks the pinned software, device and display before launching any clients. From the source checkout, `python3 tools/parity-mac.py --run` covers OpenGL and MoltenVK with Iris absent, off and active. If those six runs pass, it checks the accelerated links and switches all three packs in a fresh OpenGL profile. It uses the archived inputs next to this checkout. The [local attempt](../../../closure/combined/matrix-d5f3c34e.log) passed package and input checks and stopped before the first game launch. The native sequence remains untested on the current build.

The [local verification script](../../../closure/combined/check-results.py) reads the output files and checks key assertions. The [file manifest](../../../closure/combined/verified-d5f3c34e.json) pins the selected evidence. Paths outside this repository refer to the sibling verification workspace and are excluded from Git. All commits and packages remain local.

To check the inventory, JAR and archived hashes from the source checkout, run the command below. The evidence root is the directory containing `follow-up` and `runtime`.

```bash
python3 tools/parity-current.py ../closure/combined/voxy-26.4-d5f3c34e.jar --evidence-root ../..
```
