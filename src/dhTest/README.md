# Distant Horizons regression tests

Run `./gradlew check` for the parser, renderer and save tests. Gradle enables
native access for libraries on the test classpath and sets `voxy.standaloneTest=true`
in each test JVM. Voxy logs `Running Voxy tests without Minecraft` at INFO level
when these tests start outside Minecraft.

`./gradlew checkMemoryCopy` checks native copies, array offsets, overlapping
ranges and invalid sizes. Run `./gradlew jmh -PvoxyBenchmark=MemoryCopyJMH`
to measure the five copy paths at 64 bytes, 4 KiB and 256 KiB. To compare
revisions, use the same benchmark source, Java version and machine for both.
Keep Minecraft closed during timing runs.

`./gradlew checkDuplicateRequests` uses a simulated clock to check that repeated
requests share one set of mesh builds. Duplicates log at debug level. Voxy warns
if tracking is inconsistent or a request waits 30 seconds without progress.
A new required child, removal or first mesh result restarts the timer.
An empty top-level section can wait for terrain indefinitely.

## Repeat overlapping imports in Minecraft

Use a **disposable instance and world**. The test writes to Voxy’s terrain cache.
The test mod stays out of the regular Voxy JAR.

1. Run `./gradlew build importRegressionJar`. Install the normal Voxy JAR with
   its dependencies, Fabric API and `build/import-test/voxy-import-test.jar`.
2. Copy two Overworld databases into the instance as `a.sqlite` and `b.sqlite`.
   Choose databases with different terrain in the full-detail section at (0, 0).
   Each must have enough populated sections to keep several workers busy.
   Get the expected chunk counts from separate successful imports.
3. Set `ingest_enabled` to `false` in `config/voxy-config.json`. Launch the game
   with `-Dvoxy.verifyNodeManager=true -Dvoxy.testChunksA=557 -Dvoxy.testChunksB=4761`.
   Replace the sample counts with the expected counts for your two files.
4. Open a disposable single-player world whose folder is `saves/voxy-import-test`.
   Stay in the Overworld. The test alternates A, B, A, B and changes Minecraft’s
   and Voxy’s render distances during each import. It compares the blocks, biome
   IDs and light across the 64 by 64 area at the origin after both B imports.
5. Wait for `[ImportTest] PASS`, quit the game normally and save the console
   output as `import.log`. Capture standard output and standard error because
   macOS OpenGL texture warnings can be missing from `logs/latest.log`.
   Add `-Dvoxy.testReload=true` to the same launch arguments and reopen the world.
   Quit after `[ImportTest] Reloaded terrain hash` and save the output as `reload.log`.
6. Run `bash tools/check-import-regression.sh /path/to/import.log /path/to/reload.log`
   from the repository. The check fails on renderer or save warnings covered by
   these tests, missing results or a different terrain hash after restart.
