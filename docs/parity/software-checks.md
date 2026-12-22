# Processor discovery, mod compatibility and package contents

The CPU and replay comparisons used [Voxy 26.4 at 307d50e0](../../../closure/combined/voxy-26.4-307d50e0.jar). The [clean build](../../../closure/continuation/init-307d50e0.log) also ran both regressions. The [compiled class comparison](../../../closure/continuation/software/software-classes.log) found identical bytes in 20 classes for CPU layout, cache selection, viewport selection and optional mod hooks at `307d50e0` and `72e1391d`. The tests used disposable worlds, metadata and processor files.

## Linux CPU layout (da43)

The [paired comparison](../../../closure/continuation/software/paired-cpu-307d50e0.log) tested 256 simulated Linux processor layouts. The 26.3 reference used its OSHI 6.9.0 parser to read the synthetic sysfs files. A [fixture adapter](../../../closure/continuation/software/Direct.java) supplied the results to the [extracted upstream ordering code](../../../closure/continuation/software/compare.py). Each layout had four physical cores. The fixtures varied both the presence of a second hardware thread per core and the capacity flags. The original 26.4 sysfs code at `2385215f` disagreed in 224 cases. The [current code](../../src/main/java/me/cortex/voxy/common/util/cpu/CpuLayout.java) matched the reference ordering and flags in all 256.

The 26.3 rule identifies a core as an efficiency core only when its capacity is zero and some other core reports a nonzero capacity. Two nonzero capacities, such as 512 and 1,024, do not imply different classes under this rule. Unknown capacities default to zero. The comparison exercises this specific rule and does not establish its suitability for every processor.

Additional [regressions](../../src/dhTest/java/me/cortex/voxy/common/util/cpu/CpuLayoutTest.java) cover missing topology, explicitly offline processors, repeated core IDs across sockets, unsigned bit 63, sparse CPU sets and simultaneous multithreading across 64-bit words. An independent fixture with IDs 0, 1, 64, 128 and 129 marked 128 offline. The previous port counted four cores. The current code counted three physical cores and returned the three mask words `[3, 1, 2]` for the four online threads. The public core record exposes its first mask. Selecting the whole core includes siblings in later words.

## Windows grouping and macOS behavior (da44)

The [Windows comparison](../../../closure/continuation/software/windows.log) used the same JNA record types as the mod. The [adapter](../../../closure/continuation/software/check-windows.py) extracted the 26.3 and 26.4 sorting and mask logic, supplied simulated processor relationships and intercepted the argument arrays before the Windows API call. Both implementations agreed on all 256 layouts and 3,840 affinity selections across two processor groups. The new version also rejected two deliberately inconsistent records.

On this Mac the JVM processor count remained the fallback. Actual Linux sysfs access, affinity changes, Windows native calls and scheduler behavior still require those operating systems.

## Flashback recordings and reset identities (in15, in36, in37, x13)

A recording without a world name or a server report used to store only a cache path. Changing the server configuration after recording could direct playback to a new world's terrain. The [recorder](../../src/main/java/me/cortex/voxy/client/mixin/flashback/MixinFlashbackRecorder.java) now saves the numeric cache selector for unnamed worlds, including zero. It uses the configured legacy biome value if present, otherwise the level's obfuscated biome value. The recorder never reads the world generation seed. The [metadata](../../src/main/java/me/cortex/voxy/client/compat/IFlashbackMeta.java) stores this signed 64-bit value as a decimal string in `voxy_biome_seed`.

| Recording | Playback behavior |
| --- | --- |
| Named world | Use the recorded world name. |
| Server supplies a world identifier | Use the recorded report scope. The raw report stays out of the recording. |
| New unnamed world | Use the recorded numeric selector, even when the current configuration specifies a different name or seed. |
| Older recording containing only a path | Preserve the previous fallback to the current configuration. Its original numeric identity cannot be recovered from that path alone. |
| Invalid numeric metadata, conflicting selectors or missing cache | Skip opening storage. |

The [paired replay check](../../../closure/continuation/software/paired-id-307d50e0.log) tested four selectors across Overworld, Nether and End. Each case changed the configured seed and tested both with and without a new named alias. Before the fix, all 24 derived cache directories changed. After the fix, all 24 retained their recorded identity. The [test](../../../closure/continuation/software/ReplayComparison.java) runs the actual metadata serializer and world ID formatter from each JAR. It reproduces the older constructor's fallback and calls the new selection methods. It does not launch a client. The [regression](../../src/dhTest/java/me/cortex/voxy/client/compat/ReplayCacheTest.java) also covers reused metadata, signed limits, malformed values and compatibility with earlier recordings.

The [42-step client test](../../../closure/continuation/307d50e0-replay.log) passed with a named recording, Flashback, Bobby and Iris installed with shaders disabled. The [44-step client fixture](../../../closure/continuation/software/unnamed-driver/CheckReplayInGame.java) extends the existing named replay route. It checks the exported ZIP, changes the saved world name and seed, then opens both the original and a copy with its new metadata removed. It verifies the selected directories and checks that replay cannot ingest new terrain. Its final step attempts a replay with missing storage.

The [unnamed recording](../../../closure/continuation/307d50e0-unnamed.log) completed all 44 steps. The new metadata reopened the original cache with prefix `6bd294aa`. The copy without the selector used the new configuration and opened `786cf9a5`. Playback skipped storage for the copy with a missing directory. The [explicit zero variant](../../../closure/continuation/307d50e0-zero.log) also passed all 44 steps. It reopened `1649b5d2` before checking the same legacy fallback. These prefixes identify the cache directories in this fixture.

These fixtures do not verify a live proxy or an authenticated server reset. New multiplayer sessions still need an independent identity when an address is reused. See [multiplayer checks](multiplayer-checks.md).

## Vivecraft pass selection (in38)

The [selector comparison](../../../closure/continuation/software/viewport.log) loaded each packaged Voxy viewport selector and the real render-pass enum from the pinned Vivecraft compile dependency. It simulated mod presence, pass selection, shadow state and viewport allocation. It did not load Vivecraft into the game. In each of 48 shuffled rounds the [test](../../../closure/continuation/software/viewport/CheckViewport.java) checked ten enum values plus a null pass with shadows both active and inactive.

Each JAR passed 1,056 selections with the simulated integration present and another 1,056 with it absent. Both produced identical viewport selection sequences. All 11 allocated viewports in the active case and both in the inactive case were released. The 26.4 test additionally exercised GL 4.1 eye selection, depth handle replacement, size mismatches and teardown using synthetic texture handles. Real stereo rendering still needs a compatible Vivecraft build and headset.

## Nvidium render hook (in39)

The [Fabric client loader check](../../../closure/continuation/software/nvidium-72e1391d/transform.log) used the [packaged 72e1391d JAR](../../../closure/combined/voxy-26.4-72e1391d.jar), the local Nvidium 0.4.4-beta8-26.4 build from commit `a763f55`, Sodium 0.9.4 and Fabric API 0.169.4. The [input hashes](../../../closure/continuation/software/nvidium-72e1391d/mods.sha256) identify all four. This Nvidium build declares 26.4 support and uses the RenderPearl sampler.

The [probe](../../../closure/continuation/software/NvidiumLaunch.java) loaded the transformed pipeline without initializing it. The exported bytecode contained one Voxy handler, invoked immediately before all three returns from `renderFrame`. Its descriptor matched the target plus Mixin's callback argument. It referenced viewport setup, both texture views and the opaque draw call. This verifies the injection and its call sites. The test did not start the game, open an OpenGL context or execute the draw. A supported NVIDIA GPU is still required.

## Optional integration rules (in44)

The [packaged metadata check](../../../closure/continuation/software/mod-gate.log) evaluated the VoxyWorldGenV2 restriction in both JARs using Fabric's version parser. Both rejected 2.2.2 and its build metadata variant and allowed all five other probes, including 2.2.2-beta.1. The [test](../../../closure/continuation/software/ModGate.java) also read the compiled Mine in Abyss compatibility field. It remains a constant set to false in both versions. These checks cover the declared rules only. They do not test either optional mod in a game.

## Additional native architectures (bu11)

The [previous offline build](../../../closure/continuation/software/arm-baseline.log) could not resolve the Linux ARM64 development copy of LWJGL core on macOS. The [build script](../../build.gradle) now requests that classifier only for Linux ARM64 development with `-PincludeOtherArchs=true`. The expanded build still includes ARM64 LMDB and Zstd for every build host. A [simulated dependency check](../../../closure/continuation/software/host-matrix.log) exercised both flag values for six combinations of host OS and architecture using the [actual dependency declarations](../../../closure/continuation/software/host-matrix.groovy).

The [packaged comparison](../../../closure/continuation/307d50e0-arches.log) verified the standard and [expanded](../../../closure/continuation/voxy-26.4-307d50e0-all.jar) builds at `307d50e0`. Both have 589 identical Java classes. The standard JAR retained all 17 original 26.3 native binaries and all 41 previous 26.4 native binaries byte for byte. The expanded JAR contained 54 native binaries. The [checker](../../../closure/continuation/software/check-packaging.py) verified AArch64 ELF headers for LMDB, Zstd, RocksDB, LZ4 and SQLite. Packaging these libraries does not demonstrate a successful native launch or database operation on a different architecture.

## Reproduction

Use the source checkout, Java 25 and the adjacent verification workspace. The CPU comparison requires the cached OSHI dependency used by 26.3. The Nvidium probe requires a new output directory and the local 26.4 Nvidium build. The commands below rerun the isolated comparisons and inspect the packaged builds.

```sh
folder=../closure/continuation/software
jar=../closure/combined/voxy-26.4-307d50e0.jar
python3 -B "$folder/compare.py" "$jar"
python3 -B "$folder/check-windows.py"
bash "$folder/run-id-check.sh" "$jar"
bash "$folder/mod-gate.sh"
bash "$folder/check-viewport.sh"
python3 -B "$folder/check-nvidium.py" ../closure/combined/voxy-26.4-72e1391d.jar "$folder/nvidium-recheck"
python3 -B "$folder/check-packaging.py" "$jar" ../closure/continuation/voxy-26.4-307d50e0-all.jar
```

The [live test launcher](../../../closure/continuation/software/unnamed.sh) needs the pinned Flashback and Bobby files, the local OSMesa library and a new output folder per run.

```sh
bash "$folder/unnamed.sh" "$jar" "$folder/unnamed-recheck" local
bash "$folder/unnamed.sh" "$jar" "$folder/zero-recheck" zero
```
