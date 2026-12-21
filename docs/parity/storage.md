# Terrain, storage and import checks

The audit IDs refer to the original 26.3 versus 26.4 comparison. This record covers the changes on the 26.4 parity branch. Each test used generated data in temporary directories. No player saves were opened. The checks exercise storage independently of the renderer, shader pack and game UI.

## Repeat the checks

Run the following tasks with Java 25 and the project dependencies. They also run under `check`. For the offline build, use the pinned classpath and the Java test entry points declared in `build.gradle`.

```sh
./gradlew checkWorldIdentity checkStorageConfig checkStorageRoundTrip checkSaveRace \
  checkBiomeSampling checkImportLifecycle checkWorldImport checkDHColumns checkMemoryCopy
```

The standalone run used `javac --release 25` and `java --enable-native-access=ALL-UNNAMED -Dvoxy.standaloneTest=true`. See `storage-final.log` under the external evidence directory named in [README.md](README.md). The missing modded block, malformed region and first-write failure are deliberate test inputs. In the tables, **World** means `checkWorldImport`, **Store** means `checkStorageRoundTrip` and **Lifecycle** means `checkImportLifecycle`. Source review alone does not establish runtime behavior.

## Terrain and persistence

| Audit IDs | Findings, evidence and remaining checks |
| --- | --- |
| da01, da02 | **World** retries a failed world open, drains queued ingestion without workers, refuses new work after shutdown and reopens the cache. The ten-second idle threshold remains a source check. |
| da03, da04 | **Lifecycle** checks both signed chunk limits on X and Z and rejects each adjacent out-of-range value before it can wrap into another section. **World** covers negative offsets and nonempty parents through level 4. Level zero packs signed 24-bit section X and Z, each spanning two chunks. |
| da05, da06 | **World** preserves an absent mod's original record during resave, treats it as air and avoids publishing failed mapping writes. **Store** round-trips voxel fields. IDs retain 20 block bits, 9 biome bits and 8 light bits. A real mod upgrade with changed properties still needs testing. |
| da07, da08, da09 | **World** decodes vanilla palettes. `checkBiomeSampling` found 3,842 wrong samples out of 4,096 on a mixed 16³ final biome palette before the fix and zero after. The 4³ noise palette still passes. Re-ingestion is needed to repair old cached colors. Lithium and all vanilla palette transitions need live checks. |
| da10, da11, da12, da13 | Source review and `water-mipper.log` distinguish the default opacity and position choice from optional `voxy.waterFirstMip`. Non-air reductions take independent sky and block maxima, which still differ from upstream. Air-only reductions average the channels. Test visual differences separately. |
| da14, da15 | **World** verifies four overlapping writers making 512 updates without losing columns or parent occupancy. **Store** releases waiting readers after a failed load and permits a later retry. No prolonged cache eviction stress run. |
| da16, da17 | `checkSaveRace` covers delayed release and changes during a write. **World** injects a first-write failure and checks persistence after recursive saves drain. Three failed attempts log an error. Permanent device failure can still lose terrain. |
| da18, da19 | `checkStorageConfig` verifies preservation of invalid or newer JSON and rejects incomplete nested settings before opening a world. The default remains section serialization over Zstandard level 1 and RocksDB. |
| da20, da21, da22 | **Store** checks section bytes, occupied children, short data and invalid palette references before deserialization or remapping. Corrupt serialized entries can be removed. Automatic reconstruction from children remains unavailable. |
| da23, da24, da25, da26 | **Store** writes, filters by level, enumerates and deletes in memory, RocksDB and LMDB. Both disk databases reopen with mappings intact. Redis iteration now uses filtered, deduplicated HSCAN. No live Redis service was available. |
| da27, da28, da29 | **Store** checks LZ4 and Zstandard streams, invalid input, same-codec cache fills and nested layers. LZ4 now uses decoded length. Separate work buffers prevent overwriting the cache miss result. LZMA2 storage remains unimplemented. DH XZ import is separate. |
| da30, da31 | **Store** exercises explicit and automatic fragments, partial replication, majority recovery and conflicting ties. Invalid counts fail before opening a database. Failed nested opens restore the path and close earlier children. Replication across different databases is still non-atomic. |
| da32 | **Store** checks cache misses, hits, flush without closing and duplicate-free iteration. **World** reopens a migrated 5135 to 5136 block mapping without changing source bytes and rejects stone versus dirt for the same ID. See `cache-migration-before.log` and `cache-migration-after.log`. |
| da33, da34 | Source review found no conditional routing implementation or production caller for the per-world helper. Configuration validation rejects conditional routing. |

## Ingestion and workers

| Audit IDs | Findings, evidence and remaining checks |
| --- | --- |
| da35, da36, da37 | **World** queues 100 snapshots for one location, mutates the original blocks and light arrays and recovers the last accepted state with light 0x68. Whole chunks use the same snapshot queue. Empty unlit chunks queue clearing and return success. The live lighting-engine decision remains a game check. |
| da38, da39, da40 | `checkWorldIdentity` covers seed and dimension separation. The optional Chunky hook still depends on its target signature. The original audit's 81-chunk run predates these changes. Standalone server capture and remote pregeneration transfer remain outside the implemented client path. |
| da41, da42 | **Lifecycle** runs 100 rounds with four workers and checks that 128 jobs per round either run or remain accounted for at shutdown. This does not measure scheduler fairness. |
| da43, da44 | Source review only for Linux sysfs topology and Windows discovery. Verify on each host. No explicit macOS affinity control. |
| da45, da46, da47 | `checkMemoryCopy` covers restored native primitive access and array copies. Native allocation bounds and lifetime remain caller responsibilities. Standalone tests exercise the test startup switch. Production worker logging still depends on the logger configuration. |

## Anvil and Distant Horizons imports

| Audit IDs | Findings, evidence and remaining checks |
| --- | --- |
| da48 | **Lifecycle** rejects overlapping imports for one world and prevents a late cancellation from removing a replacement import. |
| da49, da50, da51 | **World** imports a GZIP chunk from a folder and a ZIP with a similarly named sibling directory. **Lifecycle** checks inline and external .mcc payloads, short reads, invalid allocations and cancellation. External chunks were tested at the reader boundary. The queued payload budget and individual external payload limit are each 64 MiB. |
| da52, da53, da54 | **World** uses a 26.4 FULL chunk and registry codecs. The importer also accepts EMPTY, checks the expected slot and rejects partial palettes. The older chunk data fixer and EMPTY path still need fixtures. |
| da55, da56, da57, da58 | **World** opens six generated SQLite databases read-only and verifies unchanged input bytes. Only detail level 0 is selected. `checkDHColumns` compares all 4,096 columns for legacy and split formats, including east/west corner priority. Real database coverage in the original audit is separate. |
| da59, da60, da61 | **World** crosses formats 1, 2 and 3 with XZ and Zstandard, checks unknown-size and truncated Zstandard frames, and verifies position and light 0xBF. Limits are 64 MiB of XZ decoder memory or 64 MiB per decoded Zstandard stream. Unknown DH blocks can become air and unmatched properties can use defaults. |
| da62, da63 | **World** changes a single column while preserving the other 255 and rebuilding parent levels. `checkDHColumns` rejects truncation, trailing data, invalid heights, out-of-range mappings and oversized counts. Complete populated columns replace existing data. |
| da64, da65 | **World** cancels each format and codec combination, checks released references and reopens LMDB after repeated imports. Cancellation leaves completed writes in place. Repeat the larger in-game A/B import and restart test for a direct upstream comparison. |
