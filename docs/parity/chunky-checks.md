# Chunky generation, interruption and failures

**bu14, da39, in32, in33.** Voxy 26.4 `d5f3c34e` with Chunky 1.5.123 preserved all 33 completed chunks through an active disconnect. In a separate fault test, two rejected ingestion calls left exactly those two chunks absent. Chunky finished generating the world in both tests.

Each run used an isolated copy of a test world, the [packaged JAR](current-package.json), Java 25 and the GL 4.1 terrain path on Mesa llvmpipe without Iris. The clients ran one at a time with three JVM processors and two Mesa threads. All three exited with status 0. The target was a 9 × 9 square of chunks centered at block (12000, 12000), 64 blocks in radius.

## Disconnect and continue

The [first client](../../../../runtime/chunky-interrupt-d5f3c34e-a/client.log) limited generation to three chunks per second. The progress command reported 26 of 81. Quitting the game disconnected the player with work still active. [Chunky recorded a pause](../../../../runtime/chunky-interrupt-d5f3c34e-a/game/saves/check/chunky/tasks.log) at 33. The [second client](../../../../runtime/chunky-continue-d5f3c34e-a/client.log) opened a copy of the saved world, ran `chunky continue`, removed the rate limit and [completed all 81](../../../../runtime/chunky-continue-d5f3c34e-a/game/saves/check/chunky/tasks.log). The [input audit](../../../closure/chunky/audit-a.log) matched all 145 original fixture files and all 158 reopened files by SHA-256.

| [Decoded level-0 data](../../../closure/chunky/verify-a.log) | Sections | Occupied columns | Occupied chunks | Non-air cells |
| --- | ---: | ---: | ---: | ---: |
| Before | 0 | 0 | 0 | 0 |
| Interrupted | 120 | 10 | 33 | 1,052,833 |
| Continued | 300 | 25 | 81 | 2,578,958 |

The [cache check](../../../closure/chunky/CheckInterrupted.java) reopened copies of the RocksDB stores with the packaged decoder. All 3,244,032 packed values in the 33 interrupted chunks matched after continuation, including air, block IDs, biome IDs and light.

## Controlled ingestion failures

A separate [driver mixin](../../../closure/chunky/FailFirstTwo.java) threw two runtime exceptions at entry to `VoxelIngestService.tryIngestChunk` in the actual Chunky callback. It checked the target coordinates and the calling class. The [mod files](../../../../runtime/chunky-failure-d5f3c34e-a/inputs.sha256) retained their original hashes except for the test driver. The [client log](../../../../runtime/chunky-failure-d5f3c34e-a/client.log) shows one Voxy warning for two failures at (749, 749) and (751, 747), then 79 successful callbacks. Chunky reported 81 of 81. The [post-shutdown check](../../../closure/chunky/check-fault-a.log) found exactly those 79 accepted positions in Voxy. The failed positions did not retry during this run. Whole-column counts alone would have missed both gaps.

This verifies orderly shutdown and callback failure isolation. It does not exercise a process crash or a backend failure after the asynchronous queue accepts a chunk.

## Repeat in the local evidence workspace

From the repository root, use a fresh suffix for each sequence. Progress at shutdown varies with scheduling.

```sh
cd ../closure/chunky
bash client.sh interrupt b
bash client.sh continue b
bash verify.sh b > verify-b.log 2>&1
python3 -B audit.py b
bash failure.sh b
bash check-fault.sh b
```
