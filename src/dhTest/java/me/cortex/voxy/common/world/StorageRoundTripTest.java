package me.cortex.voxy.common.world;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.compressors.LZ4Compressor;
import me.cortex.voxy.common.config.compressors.StorageCompressor;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.config.storage.lmdb.LMDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.BasicPathInsertionConfig;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.other.FragmentedStorageBackendAdaptor;
import me.cortex.voxy.common.config.storage.other.ReadonlyCachingLayer;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

public final class StorageRoundTripTest {
    public static void main(String[] args) throws Exception {
        testSectionKeys();
        testStorage(new MemoryStorageBackend(), null);
        testStorage(new CompressionStorageAdaptor(new LZ4Compressor(), new MemoryStorageBackend()), null);
        testStorage(new CompressionStorageAdaptor(new ZSTDCompressor(3), new MemoryStorageBackend()), null);
        testStorage(new ReadonlyCachingLayer(new MemoryStorageBackend(), new MemoryStorageBackend()), null);
        testDisk(LMDBStorageBackend::new);
        testDisk(RocksDBStorageBackend::new);
        testReadThrough(new MemoryStorageBackend(), new MemoryStorageBackend());
        testCompressionLayers(LZ4Compressor::new);
        testCompressionLayers(() -> new ZSTDCompressor(3));
        testFragments();
        testFailedBuilds();
        testBadData();
        testFailedLoad();
        StorageBoundaryTest.main(args);
    }

    private static void testSectionKeys() {
        for (int y = -2048; y <= 2047; y++) {
            for (int level = 0; level <= WorldEngine.MAX_LOD_LAYER; level++) {
                for (int x : new int[]{-8388608, -1, 0, 1, 8388607}) {
                    int z = ~x;
                    long key = WorldEngine.getWorldSectionId(level, x, y, z);
                    check(WorldEngine.getLevel(key) == level && WorldEngine.getY(key) == y &&
                            WorldEngine.getX(key) == x && WorldEngine.getZ(key) == z, "Coordinate wrap");
                    int hi = (int)(key >>> 32), lo = (int)key;
                    check(hi >>> 28 == level && hi << 4 >> 20 == y && lo << 8 >> 8 == x &&
                            ((hi << 8 | lo >>> 24) << 8 >> 8) == z, "Shader decode");
                    long legacy = SaveLoadSystem3.legacyKey(key);
                    check(SaveLoadSystem3.fromLegacyKey(legacy) == key, "Storage key wrap");
                    if ((byte)y == y) {
                        long original = (long)level << 60 | (y & 255L) << 52 |
                                (z & 0xffffffL) << 28 | (x & 0xffffffL) << 4;
                        check(legacy == original, "26.3 cache address changed");
                    }
                }
            }
        }
        for (boolean modern : new boolean[]{false, true}) {
            var backend = new MemoryStorageBackend();
            var storage = new SectionSerializationStorage(backend, modern);
            try {
                int[] heights = {-2048, -257, -129, -128, -1, 0, 127, 128, 255, 256, 2047};
                var expected = new HashSet<Long>();
                for (int y : heights) {
                    var section = WorldSection._createRawUntrackedUnsafeSection(0, 31, y, -33);
                    section.data[0] = Mapper.composeMappingId((byte)0, y + 2049, 1);
                    storage.saveSection(section);
                    expected.add(section.key);
                }
                var found = new HashSet<Long>();
                storage.iteratePositions(0, found::add);
                check(found.equals(expected), "Mixed-height iteration");
                backend.iteratePositions(-1, key -> check(expected.contains(modern ? key :
                        SaveLoadSystem3.fromLegacyKey(key)), "Unexpected physical key"));
                for (int y : heights) {
                    var section = WorldSection._createRawUntrackedUnsafeSection(0, 31, y, -33);
                    check(storage.loadSection(section) == 0 && Mapper.getBlockId(section.data[0]) == y + 2049,
                            "Sections at different heights collided");
                }
            } finally {
                storage.close();
            }
        }
        System.out.println("PASS 102400 packed positions, legacy keys, shader decode and both storage layouts");
    }

    private static WorldSection section(int level) {
        return WorldSection._createRawUntrackedUnsafeSection(level, -1789, -4, 8000);
    }

    private static void testDisk(Function<String, StorageBackend> factory) throws Exception {
        var root = Files.createTempDirectory("voxy-storage-");
        try {
            testStorage(factory.apply(root.toString()), () -> factory.apply(root.toString()));
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void testStorage(StorageBackend backend, java.util.function.Supplier<StorageBackend> reopen) {
        var stored = section(0);
        var other = section(4);
        Arrays.fill(other.data, Mapper.AIR);
        for (int i = 0; i < stored.data.length; i++) {
            stored.data[i] = Mapper.composeMappingId((byte)i, i % 17, i % 3);
        }
        stored.nonEmptyChildren = -1;
        var storage = new SectionSerializationStorage(backend);
        storage.saveSection(stored);
        storage.saveSection(other);
        storage.putIdMapping(56789, ByteBuffer.allocateDirect(3).put(new byte[]{4, 5, 6}).flip());
        storage.flush();
        if (reopen != null) {
            storage.close();
            backend = reopen.get();
            storage = new SectionSerializationStorage(backend);
        }
        try {
            var recovered = section(0);
            check(storage.loadSection(recovered) == 0, "Failed to read section");
            check(Arrays.equals(recovered.data, stored.data), "Voxel data changed");
            check(recovered.nonEmptyChildren == -1, "Lost occupied child bits");
            check(Arrays.equals(storage.getIdMappingsData().get(56789), new byte[]{4, 5, 6}), "Lost mapping");
            var found = new HashSet<Long>();
            storage.iteratePositions(4, found::add);
            check(found.equals(Set.of(other.key)), "Wrong level filter");
            found.clear();
            storage.iteratePositions(-1, found::add);
            check(found.equals(Set.of(other.key, stored.key)), "Wrong key enumeration");
            backend.deleteSectionData(SaveLoadSystem3.legacyKey(stored.key));
            check(storage.loadSection(recovered) == 1, "Delete failed");
            System.out.println("Round trip " + backend.getClass().getSimpleName());
        } finally {
            storage.close();
        }
    }

    private static void testCompressionLayers(java.util.function.Supplier<StorageCompressor> factory) {
        testReadThrough(new CompressionStorageAdaptor(factory.get(), new MemoryStorageBackend()),
                new CompressionStorageAdaptor(factory.get(), new MemoryStorageBackend()));
        testStorage(new CompressionStorageAdaptor(factory.get(),
                new CompressionStorageAdaptor(factory.get(), new MemoryStorageBackend())), null);
    }

    private static void testReadThrough(StorageBackend source, StorageBackend cache) {
        var storage = new SectionSerializationStorage(new ReadonlyCachingLayer(cache, source));
        try {
            var stored = section(0);
            Arrays.fill(stored.data, Mapper.AIR);
            stored.data[1203] = Mapper.composeMappingId((byte) 0x34, 88, 7);
            var target = section(0);
            new SectionSerializationStorage(source).saveSection(stored);
            check(storage.loadSection(target) == 0 && Arrays.equals(stored.data, target.data), "Miss corrupted data");
            storage.flush();
            var visited = new AtomicInteger();
            storage.iteratePositions(-1, key -> visited.incrementAndGet());
            check(visited.get() == 1, "Read-through returned duplicate key");
            source.deleteSectionData(SaveLoadSystem3.legacyKey(stored.key));
            Arrays.fill(target.data, 0);
            check(storage.loadSection(target) == 0 && Arrays.equals(stored.data, target.data), "Hit corrupted data");
        } finally {
            storage.close();
        }
    }

    private static void testFragments() {
        var explicit = new FragmentedStorageBackendAdaptor.Config();
        explicit.backends.add(new MemoryStorageBackend.Config());
        explicit.backends.add(new MemoryStorageBackend.Config());
        testStorage(explicit.build(new ConfigBuildCtx()), null);

        var automatic = new FragmentedStorageBackendAdaptor.Config2();
        automatic.basePath = "fragment";
        automatic.count = 4;
        automatic.delegate = new MemoryStorageBackend.Config();
        var storage = automatic.build(new ConfigBuildCtx());
        try {
            var fragments = storage.getChildBackends();
            storage.putIdMapping(7, ByteBuffer.allocateDirect(2).putShort((short) 5).flip().position(1));
            for (var child : fragments) {
                check(Arrays.equals(child.getIdMappingsData().get(7), new byte[]{5}), "Fragment lost mapping");
            }
            fragments.getFirst().putIdMapping(8, ByteBuffer.allocateDirect(1).put((byte) 3).flip());
            fragments.getFirst().putIdMapping(7, ByteBuffer.allocateDirect(1).put((byte) 6).flip());
            var recovered = storage.getIdMappingsData();
            check(Arrays.equals(recovered.get(7), new byte[]{5}), "Lost majority");
            check(Arrays.equals(recovered.get(8), new byte[]{3}), "Lost partially replicated ID");
            fragments.getLast().putIdMapping(7, ByteBuffer.allocateDirect(1).put((byte) 6).flip());
            try {
                storage.getIdMappingsData();
                throw new AssertionError("Arbitrary mapping on tied fragments");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Conflicting fragmented mapping"), "Unexpected mapping failure");
            }
        } finally {
            storage.close();
        }
    }

    private static void testFailedBuilds() {
        var ctx = new ConfigBuildCtx().pushPath("root");
        var opened = new AtomicInteger();
        var closed = new AtomicInteger();
        var delegate = new StorageConfig() {
            public StorageBackend build(ConfigBuildCtx context) {
                if (opened.get() == 1) throw new IllegalStateException("Failed second open");
                opened.incrementAndGet();
                return new MemoryStorageBackend() {
                    @Override public void close() {
                        closed.incrementAndGet();
                        super.close();
                    }
                };
            }
        };
        var automatic = new FragmentedStorageBackendAdaptor.Config2();
        automatic.delegate = delegate;
        automatic.basePath = "slice";
        for (int count : new int[]{0, -1, 3}) {
            automatic.count = count;
            try {
                automatic.build(ctx);
                throw new AssertionError("Invalid fragment count accepted");
            } catch (IllegalArgumentException expected) {
                check(opened.get() == 0, "Opened a database for invalid fragment count");
            }
        }
        automatic.count = 2;
        var explicit = new FragmentedStorageBackendAdaptor.Config();
        explicit.backends.add(delegate);
        explicit.backends.add(delegate);
        var cache = new ReadonlyCachingLayer.Config();
        cache.cache = cache.onMiss = delegate;
        var path = new BasicPathInsertionConfig();
        path.path = "nested";
        for (var config : java.util.List.of(automatic, explicit, cache)) {
            path.delegate = config;
            opened.set(0);
            closed.set(0);
            try {
                path.build(ctx);
                throw new AssertionError("Ignored storage open failure");
            } catch (IllegalStateException expected) {
                check("Failed second open".equals(expected.getMessage()), "Unexpected open failure");
                check(closed.get() == 1 && ctx.resolvePath().equals("root"), "Leaked storage or path");
            }
        }
        var failure = new MemoryStorageBackend() {
            @Override public void close() {
                super.close();
                throw new IllegalStateException("Failed close");
            }
        };
        opened.set(0);
        closed.set(0);
        try {
            new ReadonlyCachingLayer(failure, delegate.build(ctx)).close();
            throw new AssertionError("Ignored storage close failure");
        } catch (IllegalStateException expected) {
            check("Failed close".equals(expected.getMessage()) && closed.get() == 1, "Skipped second close");
        }
        System.out.println("Fragment replication, conflict handling and partial-open rollback passed");
    }

    private static void testBadData() {
        var raw = section(0);
        Arrays.fill(raw.data, Mapper.AIR);
        var data = SaveLoadSystem3.serialize(raw);
        check(!SaveLoadSystem3.deserialize(raw, data.createUntrackedUnfreeableReference().subSize(3)), "Short header");
        check(!SaveLoadSystem3.deserialize(raw, data.createUntrackedUnfreeableReference().subSize(data.size-1)), "Short palette");
        data.asByteBuffer().putShort(16, (short) 1);
        check(!SaveLoadSystem3.deserialize(raw, data), "Invalid palette index");
        try {
            SaveLoadSystem3.remap(data, new int[]{0}, null);
            throw new AssertionError("Remapping accepted corrupt input");
        } catch (IllegalArgumentException expected) {
            // Invalid indices are rejected before mutating the saved palette.
        }
        var lz4 = new LZ4Compressor();
        var zstd = new ZSTDCompressor(3);
        var bad = new MemoryBuffer(12).zero();
        try {
            for (var codec : java.util.List.of(lz4, zstd)) {
                try {
                    codec.decompress(bad);
                    throw new AssertionError("Invalid compressed data accepted");
                } catch (IllegalArgumentException expected) {
                    // Do not hand an invalid native buffer to deserialization.
                }
            }
        } finally {
            bad.free();
            lz4.close();
            zstd.close();
        }
    }

    private static void testFailedLoad() throws Exception {
        var ready = new CountDownLatch(1);
        var fail = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var errors = new AtomicInteger();
        var tracker = new ActiveSectionTracker(0, section -> {
            if (attempts.incrementAndGet() <= 2) {
                ready.countDown();
                try {
                    if (!fail.await(2, TimeUnit.SECONDS)) throw new AssertionError("Timed out");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                throw new IllegalStateException("Simulated I/O failure");
            }
            return 1;
        }, 1);
        Runnable task = () -> {
            try {
                tracker.acquire(0L, false).release();
            } catch (IllegalStateException expected) {
                errors.incrementAndGet();
            }
        };
        var first = Thread.ofPlatform().daemon().start(task);
        check(ready.await(2, TimeUnit.SECONDS), "Loader did not start");
        var second = Thread.ofPlatform().daemon().start(task);
        fail.countDown();
        first.join(2000);
        second.join(2000);
        check(!first.isAlive() && !second.isAlive() && errors.get() == 2, "Blocked or missing failed read");
        check(tracker.getLoadedCacheCount() == 0, "Failed read leaked a placeholder");
        attempts.set(2);
        tracker.acquire(0L, false).release();
        check(tracker.getLoadedCacheCount() == 0, "Failed read prevented retry");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
