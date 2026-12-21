package me.cortex.voxy.common.world;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.compressors.CompressorConfig;
import me.cortex.voxy.common.config.compressors.LZ4Compressor;
import me.cortex.voxy.common.config.compressors.StorageCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.config.storage.lmdb.LMDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.other.ReadonlyCachingLayer;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.world.level.Level;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class StorageBoundaryTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("locked")) {
            checkLocked(args[1]);
            return;
        }
        testMissingSection();
        var dir = Files.createTempDirectory("voxy-disks-");
        try {
            testContention(Files.createDirectory(dir.resolve("rocks")));
            testGrowth(Files.createDirectory(dir.resolve("lmdb")));
        } finally {
            try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        testCacheRace();
        testMemoryIteration();
        testEviction();
        testCodecCleanup();
    }

    private static void testMissingSection() throws Exception {
        long key = WorldEngine.getWorldSectionId(2, 0, 0, -1);
        var loads = new AtomicInteger();
        var cache = new ActiveSectionTracker(2, section -> {
            loads.incrementAndGet();
            return 1;
        }, 4);
        check(cache.acquire(key, true) == null, "Missing section returned on first lookup");
        check(cache.acquire(key, true) == null, "Missing section became known on second lookup");
        var pending = cache.acquire(key, false);
        try {
            var readers = new CompletableFuture<?>[8];
            for (int i = 0; i < readers.length; i++) {
                readers[i] = CompletableFuture.runAsync(() -> {
                    for (int n = 0; n < 100; n++) check(cache.acquire(key, true) == null, "Missing neighbor appeared");
                });
            }
            CompletableFuture.allOf(readers).get(10, TimeUnit.SECONDS);
            check(pending.getRefCount() == 1 && loads.get() == 1, "Missing lookup leaked a ref or reloaded");
            pending.set(5, 2, 1, 44);
            pending.markDirty();
            pending.setNotDirty();
        } finally {
            pending.release();
        }
        var known = cache.acquire(key, true);
        check(known != null && known.data[WorldSection.getIndex(5, 2, 1)] == 44, "Updated section remained unknown");
        known.release();
        var empty = new ActiveSectionTracker(1, section -> {
            java.util.Arrays.fill(section.data, 0);
            return 0;
        }, 1);
        var storedAir = empty.acquire(key, true);
        check(storedAir != null, "Persisted air was mistaken for a missing section");
        storedAir.release();
        System.out.println("PASS missing neighbor across cold, secondary and 800 concurrent reads, update and persisted air");
    }

    // The caller initializes the Minecraft registries.
    public static void testIdleWorlds() throws Exception {
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var session = new VoxyInstance() {
            @Override protected SectionSerializationStorage createStorage(WorldIdentifier id) {
                opens.incrementAndGet();
                return new SectionSerializationStorage(new MemoryStorageBackend() {
                    @Override public void close() {
                        closes.incrementAndGet();
                        super.close();
                    }
                });
            }
        };
        var id = new WorldIdentifier(Level.OVERWORLD, 42, null);
        var same = new WorldIdentifier(Level.OVERWORLD, 42, null);
        var different = new WorldIdentifier(Level.NETHER, 42, null);
        try {
            var world = session.getOrCreate(id, true);
            try {
                check(session.getOrCreate(same) == world, "Equal identifier returned a different engine");
                check(session.getOrCreate(different) != world, "Different dimension shared engine");
                world.lastActiveTime = System.currentTimeMillis() - 12000;
                session.cleanIdle();
                check(world.isLive(), "Closed referenced world");
            } finally {
                world.releaseRef();
            }
            var section = world.acquire(0, 0, 0, 0);
            try {
                world.lastActiveTime = System.currentTimeMillis() - 12000;
                session.cleanIdle();
                check(world.isLive(), "Closed world with active section");
            } finally {
                section.release();
            }
            world.lastActiveTime = System.currentTimeMillis() - 5000;
            session.cleanIdle();
            check(world.isLive(), "Premature idle eviction");
            world.lastActiveTime = System.currentTimeMillis() - 12000;
            session.cleanIdle();
            check(!world.isLive() && session.getNullable(same) == null, "Stale cached world after eviction");
            var fresh = session.getOrCreate(id);
            check(fresh != world && fresh.isLive() && fresh == session.getNullable(same), "Stale reference on reopen");
        } finally {
            session.shutdown();
        }
        check(!session.isRunning() && session.getOrCreate(id) == null, "Reopened after disconnect");
        check(opens.get() == 3 && closes.get() == 3, "World open/close imbalance");
        System.out.println("PASS idle eviction, held reference, held section, dimension isolation, reopen and shutdown");
    }

    private static void checkLocked(String dir) {
        try {
            var second = new RocksDBStorageBackend(dir);
            second.close();
            throw new AssertionError("Acquired locked database");
        } catch (RuntimeException expected) {
            if (!(expected.getCause() instanceof org.rocksdb.RocksDBException)
                    || !expected.getCause().getMessage().contains("LOCK")) throw expected;
        }
    }

    private static void testContention(Path dir) throws Exception {
        var owner = new RocksDBStorageBackend(dir.toString());
        try {
            var bytes = ByteBuffer.allocateDirect(4).putInt(0x11223344).flip().position(1);
            owner.putIdMapping(9, bytes);
            check(bytes.position() == 1, "RocksDB changed caller position");
            for (int i = 0; i < 4; i++) checkLocked(dir.toString());
            var other = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-Dvoxy.standaloneTest=true", "-cp",
                    System.getProperty("java.class.path"), StorageBoundaryTest.class.getName(), "locked", dir.toString())
                    .inheritIO().start();
            try {
                check(other.waitFor(20, TimeUnit.SECONDS) && other.exitValue() == 0, "Second process failed lock check");
            } finally {
                if (other.isAlive()) other.destroyForcibly();
            }
        } finally {
            owner.close();
        }
        var reopened = new RocksDBStorageBackend(dir.toString());
        try {
            check(java.util.Arrays.equals(reopened.getIdMappingsData().get(9), new byte[]{0x22,0x33,0x44}),
                    "Lock failures changed data");
        } finally {
            reopened.close();
        }
        System.out.println("PASS RocksDB four failed opens, second process excluded, mapping retained after reopen");
    }

    private static void testGrowth(Path dir) throws Exception {
        int size = 256 * 1024, count = 136;
        var backend = new LMDBStorageBackend(dir.toString());
        try {
            backend.deleteSectionData(-1);
            var jobs = new CompletableFuture<?>[4];
            for (int i = 0; i < jobs.length; i++) {
                int offset = i;
                jobs[i] = CompletableFuture.runAsync(() -> {
                    var buffer = new MemoryBuffer(size).zero();
                    try {
                        for (int key = offset; key < count; key += jobs.length) {
                            buffer.asByteBuffer().putInt(key).putInt(size - 4, ~key);
                            backend.setSectionData(key, buffer);
                        }
                    } finally {
                        buffer.free();
                    }
                });
            }
            CompletableFuture.allOf(jobs).get(45, TimeUnit.SECONDS);
            backend.flush();
        } finally {
            backend.close();
        }
        var reopened = new LMDBStorageBackend(dir.toString());
        var scratch = new MemoryBuffer(size);
        try {
            var seen = new java.util.HashSet<Long>();
            reopened.iteratePositions(-1, key -> {
                check(seen.add(key), "Repeated LMDB key");
                var bytes = reopened.getSectionData(key, scratch.createUntrackedUnfreeableReference()).asByteBuffer();
                check(bytes.remaining() == size && bytes.getInt(0) == key && bytes.getInt(size - 4) == ~key,
                        "Resize lost payload " + key);
            });
            check(seen.size() == count, "Resize lost keys");
            reopened.deleteSectionData(86);
            reopened.deleteSectionData(86);
            check(reopened.getSectionData(86, scratch.createUntrackedUnfreeableReference()) == null, "Delete failed");
        } finally {
            scratch.free();
            reopened.close();
        }
        System.out.println("PASS LMDB 4 writers, 34 MiB growth, reopen, nested read and repeated deletion");
    }

    private static void testCacheRace() throws Exception {
        var started = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var source = new MemoryStorageBackend() {
            @Override public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
                var result = super.getSectionData(key, scratch);
                started.countDown();
                try {
                    check(proceed.await(5, TimeUnit.SECONDS), "Cache test stalled");
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                return result;
            }
        };
        var cache = new ReadonlyCachingLayer(new MemoryStorageBackend(), source);
        var payload = new MemoryBuffer(8).zero();
        var scratch = new MemoryBuffer(8);
        try {
            source.setSectionData(87, payload);
            var read = CompletableFuture.runAsync(() -> cache.getSectionData(87, scratch.createUntrackedUnfreeableReference()));
            check(started.await(5, TimeUnit.SECONDS), "Missing cache miss");
            payload.asByteBuffer().putLong(99);
            var write = new CompletableFuture<Void>();
            var writer = Thread.ofPlatform().daemon().start(() -> {
                try {
                    cache.setSectionData(87, payload);
                    write.complete(null);
                } catch (Throwable t) {
                    write.completeExceptionally(t);
                }
            });
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!write.isDone() && writer.getState() != Thread.State.BLOCKED && System.nanoTime() < until)
                Thread.yield();
            proceed.countDown();
            CompletableFuture.allOf(read, write).get(5, TimeUnit.SECONDS);
            var value = cache.getSectionData(87, scratch.createUntrackedUnfreeableReference()).asByteBuffer();
            check(value.getLong() == 99, "Read-through miss overwrote a later write");
        } finally {
            proceed.countDown();
            scratch.free();
            payload.free();
            cache.close();
        }
        System.out.println("PASS read-through fill racing a newer write");
    }

    private static void testMemoryIteration() {
        var memory = new MemoryStorageBackend(0);
        var payload = new MemoryBuffer(4).zero();
        try {
            for (int i = 0; i < 200; i++) memory.setSectionData(i, payload);
            var seen = new java.util.HashSet<Long>();
            memory.iteratePositions(-1, key -> {
                if (seen.isEmpty()) {
                    // A callback can wait for another thread needing this same slice.
                    var probe = CompletableFuture.runAsync(() -> memory.deleteSectionData(-1));
                    try {
                        probe.get(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError("Memory callback holds the slice lock", e);
                    }
                }
                check(seen.add(key), "Repeated key");
                memory.deleteSectionData(key);
            });
            check(seen.size() == 200, "Skipped keys during iteration");
            memory.iteratePositions(-1, key -> { throw new AssertionError("Key remained " + key); });
        } finally {
            payload.free();
            memory.close();
        }
        System.out.println("PASS in-memory iteration with 200 callback deletions");
    }

    private static void testCodecCleanup() {
        var closed = new AtomicInteger();
        var config = new CompressionStorageAdaptor.Config();
        config.compressor = new CompressorConfig() {
            @Override public StorageCompressor build(ConfigBuildCtx ctx) {
                return new LZ4Compressor() {
                    @Override public void close() {
                        closed.incrementAndGet();
                        throw new IllegalStateException("Codec cleanup failure");
                    }
                };
            }
        };
        config.delegate = new StorageConfig() {
            @Override public StorageBackend build(ConfigBuildCtx ctx) {
                throw new IllegalStateException("Storage creation failure");
            }
        };
        try {
            config.build(new ConfigBuildCtx());
            throw new AssertionError("Ignored child open failure");
        } catch (IllegalStateException expected) {
            check("Storage creation failure".equals(expected.getMessage()) && closed.get() == 1
                    && expected.getSuppressed().length == 1, "Lost codec or first failure");
        }
        var storage = new CompressionStorageAdaptor(config.compressor.build(new ConfigBuildCtx()),
                new MemoryStorageBackend() {
                    @Override public void close() {
                        super.close();
                        closed.incrementAndGet();
                    }
                });
        try {
            storage.close();
            throw new AssertionError("Ignored codec close failure");
        } catch (IllegalStateException expected) {
            check("Codec cleanup failure".equals(expected.getMessage()) && closed.get() == 3, "Leaked child on close");
        }
        System.out.println("PASS compressor cleanup after failed open and failed close");
    }

    private static void testEviction() throws Exception {
        var reads = new AtomicInteger();
        var tracker = new ActiveSectionTracker(4, section -> {
            reads.incrementAndGet();
            section.data[0] = section.key;
            return 0;
        }, 8);
        var workers = new CompletableFuture<?>[4];
        for (int i = 0; i < workers.length; i++) {
            int worker = i;
            workers[i] = CompletableFuture.runAsync(() -> {
                for (int n = 0; n < 4096; n++) {
                    var key = WorldEngine.getWorldSectionId(0, (n + 7 * worker) % 53, -4, 11);
                    var section = tracker.acquire(key, false);
                    try {
                        check(section.key == key && section.data[0] == key, "Evicted wrong key");
                    } finally {
                        section.release();
                    }
                }
            });
        }
        CompletableFuture.allOf(workers).get(30, TimeUnit.SECONDS);
        check(tracker.getLoadedCacheCount() == 0 && tracker.getSecondaryCacheSize() <= 8, "Leaked cache resources");
        check(reads.get() > 53, "No eviction occurred");
        System.out.println("PASS 16384 concurrent acquisitions over 53 keys with an eight-section cache");
    }

    private static void check(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
