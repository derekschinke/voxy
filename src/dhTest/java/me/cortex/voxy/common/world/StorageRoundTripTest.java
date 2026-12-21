package me.cortex.voxy.common.world;

import me.cortex.voxy.common.config.compressors.LZ4Compressor;
import me.cortex.voxy.common.config.compressors.StorageCompressor;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.config.storage.lmdb.LMDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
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
        testStorage(new MemoryStorageBackend(), null);
        testStorage(new CompressionStorageAdaptor(new LZ4Compressor(), new MemoryStorageBackend()), null);
        testStorage(new CompressionStorageAdaptor(new ZSTDCompressor(3), new MemoryStorageBackend()), null);
        testStorage(new ReadonlyCachingLayer(new MemoryStorageBackend(), new MemoryStorageBackend()), null);
        testDisk(LMDBStorageBackend::new);
        testDisk(RocksDBStorageBackend::new);
        testReadThrough(new MemoryStorageBackend(), new MemoryStorageBackend());
        testCompressionLayers(LZ4Compressor::new);
        testCompressionLayers(() -> new ZSTDCompressor(3));
        testBadData();
        testFailedLoad();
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
            backend.deleteSectionData(stored.key);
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
            source.deleteSectionData(stored.key);
            Arrays.fill(target.data, 0);
            check(storage.loadSection(target) == 0 && Arrays.equals(stored.data, target.data), "Hit corrupted data");
        } finally {
            storage.close();
        }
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
