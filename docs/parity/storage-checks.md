# Storage and world import verification

Candidate `a0d0e20d` passed the [complete packaged run](../../../closure/storage/package-a0d0e20d-serial.log). The upstream cache migration, 26.3 region comparison and both Redis checks reproduced the results of the [previous candidate](../../../closure/storage/package-f5b5abcd.log). The JAR's [SHA-256](../../../closure/combined/voxy-26.4-a0d0e20d.jar.sha256) remained `2b8b1fa32ac647006bcc28c6d5b485717c01b631b968597263a66b9429e3e867` before and after testing. The [combined Gradle build](../../../closure/combined/gradle-test/package-a0d0e20d.log) also passed the world, import, storage, save, reload and palette regressions. The [multiplayer fixture](multiplayer-checks.md) covers remote identity and reconnects with the same JAR.

## 26.3 Anvil recovery

A copy of four Overworld region files from the disposable 26.3 reference contained 1,849 chunks. The [previous JAR](../../../closure/storage/real-before.log) reported success after importing **zero of the 441 finished chunks**. Minecraft 26.4 moves the old biome palette to `noise_biomes` during its data upgrade. A finished chunk temporarily has `NOISE_BIOMES` status and a regeneration target of `FULL`. The old status filter discarded it.

The importer now recognizes this specific upgrade case and reads the original 4 × 4 × 4 biome data when there is no final biome palette. A native 26.4 biome palette still takes precedence. All sections are decoded before publishing terrain so that a missing palette in a later section cannot overwrite earlier terrain. Newer data versions, duplicate section heights and invalid light lengths fail validation.

The [independent comparison](../../tools/RegionCompatibility.java) reads the original Anvil header and 26.3 status tags, bypasses the importer's region reader and data upgrade, and checks the resulting cache after a RocksDB close and reopen. The fixture uses vanilla data version 5023. Air variants normalize to air. The expected biomes come from the old source palette at four-block spacing. The comparison covers stored terrain. Regenerated 26.4 biome colors lie outside its scope.

| Measure | Previous JAR `0d0ace88` | [Corrected importer](../../../closure/storage/package-a0d0e20d-serial.log) |
| --- | ---: | ---: |
| Finished chunks imported | 0 | 441 |
| Unfinished chunks excluded | 1,408 | 1,408 |
| Block state mismatches across 43,352,064 voxels | 16,117,013 | 0 |
| Light mismatches across the same voxels | 38,807,190 | 0 |
| Biome mismatches across 16,117,013 occupied voxels | 16,117,013 | 0 |

The corrected run covered 10,584 sections. The [four file hashes](../../../closure/storage/regions/fixture.sha256) remained unchanged. No player save was opened.

## Coverage

| IDs | Check and result |
| --- | --- |
| da01, da02, in12, in14 | [Lifecycle](../../../closure/storage/world-final.log) exercised equal identifiers, separate dimensions, held references, active sections, idle cleanup, reopen and disconnect. The test moves the last-active timestamp five and twelve seconds back around the ten-second threshold. All three opened engines closed. |
| da03, da05, da06, da19, da20, da23, da24, da27, in13, in17 | [Upstream comparison](../../../closure/storage/package-a0d0e20d-serial.log) generated 150 sections in each of RocksDB and LMDB with Zstandard level 1. Two 26.4 JVMs independently checked migration and reopen of copies. All 90,810,216 bytes of serialized comparison output agreed with 26.3, including 300 sections, 9,830,400 voxels, 166 block states, four biomes, and 15 seed and dimension pairs. The comparison covers logical bytes. Database file layouts may vary. The [broader state comparison](equivalence-checks.md) covers the remaining vanilla states. |
| da07, da08, da09, in35, x05 | [Palette conversion](../../src/dhTest/java/me/cortex/voxy/common/voxelization/PaletteConversionTest.java) compared 13 vanilla palettes and eight actual Lithium palettes, totaling 86,016 block and light checks. The converter uses the shared indexed palette interface, snapshots the palette and storage together, and rejects invalid indices. This is a direct library test without Lithium's live mixins. |
| da14, da15, da16, da17 | [Cache and stress tests](../../../closure/storage/store-final.log) preserved missing sections as unknown on cold, secondary and 800 concurrent reads. Stored air remained readable. 16,384 acquisitions across 53 keys left no active references and at most eight secondary entries. [World updates](../../../closure/storage/world-final.log) verified 512 overlapping writes at negative positions, save retry and persistence. |
| da22, da23, da24, da26, da30, da32 | [Failures before correction](../../../closure/storage/negative.log) included loss of a newer write when a slow cache miss returned, repeated deletion in LMDB and a changed RocksDB mapping buffer position. [Further controls](../../../closure/storage/codec-before.log) found a slice lock held during in-memory callbacks and leaked resources on failed child open. [Corrected tests](../../../closure/storage/store-final.log) also exercised four failed RocksDB opens and a second process, four concurrent LMDB writers growing past 32 MiB, callback writes during enumeration and cleanup on codec errors. |
| da25 | [Live Redis](../../../closure/storage/redis-a0d0e20d-4.log) passed twice, once with the configured prefix and once with authentication via the programmatic constructor. Each run verified 768 binary sections, 1,536 readbacks, all level filters, independent world prefixes, pool reconnect, positioned mapping buffers, repeated deletion, invalid key lengths and an undersized read buffer. The isolated servers exited normally. |
| da28, da31, x04 | The [storage regression](../../../closure/storage/store-final.log) repeated nested LZ4 and Zstandard checks, read-through fills, failed partial opens, replication and conflicting mapping checks. Cross-database transactions remain non-atomic. |
| da35, da36, da37, da41, da42, da48 to da54, x11 | [Import tests](../../../closure/storage/world-final.log) covered queued snapshots, folder and ZIP sources, GZIP, Deflate, raw and LZ4 chunks, external files, legacy data, EMPTY and FULL chunks, skipped incomplete chunks, wrong slots, future versions, malformed palettes, duplicate heights and cancellation. Invalid inputs and an injected save failure intentionally generate warnings. [Lifecycle tests](../../../closure/storage/final.log) also cover coordinate limits and concurrent cancellation. |
| da55 to da65 | Six [SQLite combinations](../../../closure/storage/world-final.log) crossed three DH formats and two codecs. Cancellation, source integrity, sparse merging, occupied columns, lighting and LMDB reopen passed. The databases are generated fixtures. Unknown mod states and arbitrary third-party schema changes remain outside this comparison. |

## Reproduction

Use Java 25 and absolute `VOXY_CP_263` and `VOXY_CP_264` classpaths, each starting with that version's Voxy build. Include matching game and Fabric dependencies, RocksDB JNI 10.2.1, LWJGL core, the LMDB and Zstandard modules and platform natives. The candidate also needs Lithium 0.27.0 in its test classpath, SQLite JDBC, Jedis and Commons Pool. The comparison uses upstream `1db539c0`. Set `VOXY_REGION_263` to a disposable 26.3 Overworld region folder for the optional Anvil check.

```sh
./gradlew checkStorageRoundTrip checkWorldImport checkImportLifecycle checkDHColumns checkSaveRace
bash tools/check-storage-compat.sh
python3 -B tools/check-redis.py "$REDIS_SERVER"
```

The upstream 26.3 writer logs `Running voxy without minecraft` before writing its standalone fixture. Its two writes and both subsequent 26.4 comparisons completed. The [initial Redis stage](../../../closure/storage/package-a0d0e20d.log) and three subsequent attempts hit TCP connection timeouts during [high host load](../../../closure/multiplayer/host-check.log). Both the [standalone Redis run](../../../closure/storage/redis-a0d0e20d-4.log) and the full serial rerun passed both configurations with unmodified Jedis defaults. All disposable servers stopped.

The development runs used the pinned classpath and a local compilation of the edited classes. The packaged comparison above checks the integrated artifact. [Redis 8.12.2](https://download.redis.io/releases/redis-8.12.2.tar.gz) was compiled under the evidence directory after checking its [SHA-256](../../../closure/storage/redis/source.sha256) against the [Homebrew formula](../../../closure/storage/redis/formula.json). `REDIS_SERVER` is the local executable. The [runner](../../tools/check-redis.py) starts temporary loopback processes and terminates each on exit. No persistent Redis installation or existing server is required.

## Limits

No automatic server reset can be inferred when two remote worlds present an identical address and identifier. This check does not establish Realms or third-party proxy behavior, Linux and Windows native loading, platform-specific worker topology, or recovery from permanent media failure. Upstream has no conditional storage or LZMA2 storage implementation. DH import of XZ streams is a separate capability.
