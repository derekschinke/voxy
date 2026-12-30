package me.cortex.voxy.commonImpl.importers;

import com.mojang.serialization.Lifecycle;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.lmdb.LMDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.ReadonlyCachingLayer;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.thread.UnifiedServiceThreadPool;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.SectionSavingService;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.zstd.Zstd;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class WorldImportTest {
    public static void main(String[] args) throws Exception {
        testStreamingCodec();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        me.cortex.voxy.common.world.StorageBoundaryTest.testIdleWorlds();
        checkVerifierShutdown();
        checkMappingRecovery();
        checkCachedMigration();
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        var registry = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
        biomes.register(Biomes.PLAINS, registry.getOrThrow(Biomes.PLAINS).value(), RegistrationInfo.BUILT_IN);
        var desert = biomes.register(Biomes.DESERT, registry.getOrThrow(Biomes.DESERT).value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
        var factory = PalettedContainerFactory.create(biomes);
        me.cortex.voxy.common.voxelization.PaletteConversionTest.run(factory);
        var pool = new UnifiedServiceThreadPool();
        var saves = new SectionSavingService(pool.serviceManager);
        pool.setNumThreads(4);
        var dir = Files.createTempDirectory("voxy-import-");
        try {
            checkIngestion(factory, Files.createDirectory(dir.resolve("ingest")));
            Path database = Files.createDirectory(dir.resolve("cache"));
            var writes = new java.util.concurrent.atomic.AtomicInteger();
            var engine = new WorldEngine(new SectionSerializationStorage(new LMDBStorageBackend(database.toString())) {
                @Override public void saveSection(WorldSection section) {
                    if (writes.incrementAndGet() == 1) throw new IllegalStateException("Injected first-write failure");
                    super.saveSection(section);
                }
            });
            engine.setSaveCallback(saves::enqueueSave);
            byte[] region = region(factory);
            Files.write(dir.resolve("r.0.0.mca"), region);
            Files.write(dir.resolve("r.1.1.mca"), new byte[4096]);
            var folder = new WorldImporter(engine, factory, pool.serviceManager, () -> true);
            folder.importRegionDirectoryAsync(dir.toFile());
            run(folder, IDataImporter.Outcome.PARTIAL, 1);
            checkBase(engine, false);
            Path zip = dir.resolve("world.zip");
            try (var archive = new ZipOutputStream(Files.newOutputStream(zip))) {
                archive.putNextEntry(new ZipEntry("world/region/r.0.0.mca"));
                archive.write(region);
                archive.putNextEntry(new ZipEntry("world/region2/r.0.0.mca"));
                archive.write(region);
            }
            var archive = new WorldImporter(engine, factory, pool.serviceManager, () -> true);
            archive.importZippedRegionDirectoryAsync(zip.toFile(), "world/region");
            run(archive, IDataImporter.Outcome.COMPLETED, 1);
            Files.delete(zip);

            for (int format = 1; format <= 3; format++) {
                for (int compression : new int[]{3, 4}) {
                    var sqlite = dir.resolve("DH " + format + "-" + compression + ".sqlite");
                    makeDH(sqlite, format, compression);
                    byte[] original = Files.readAllBytes(sqlite);
                    var importer = new DHImporter(sqlite.toFile(), engine, biomes, BuiltInRegistries.BLOCK,
                            0, 16, pool.serviceManager, () -> true);
                    run(importer, IDataImporter.Outcome.COMPLETED, 1);
                    checkBase(engine, true);
                    var cancelled = new DHImporter(sqlite.toFile(), engine, biomes, BuiltInRegistries.BLOCK,
                            0, 16, pool.serviceManager, () -> false);
                    run(cancelled, IDataImporter.Outcome.CANCELLED, 0);
                    check(Arrays.equals(original, Files.readAllBytes(sqlite)), "Input database modified");
                    System.out.println("DH format " + format + " codec " + compression + " read-only and cancellation passed");
                }
            }
            checkRegionVariants(engine, factory, desert, pool, Files.createDirectory(dir.resolve("more-regions")));
            checkConcurrentUpdates(engine);
            saves.shutdown();
            pool.shutdown();
            check(writes.get() > 1, "No save retry");
            check(!engine.isWorldUsed(), "Importer leaked a reference");
            engine.free();
            var reopened = open(database);
            checkBase(reopened, true);
            checkRegionData(reopened);
            reopened.free();
            System.out.println("Terrain and mapping persisted through LMDB reopen");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void checkVerifierShutdown() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var unblock = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var session = new VoxyInstance() {
            @Override protected SectionSerializationStorage createStorage(WorldIdentifier id) {
                return new SectionSerializationStorage(new MemoryStorageBackend()) {
                    @Override public void iteratePositions(int level, java.util.function.LongConsumer consumer) {
                        if (level != WorldEngine.MAX_LOD_LAYER) return;
                        calls.incrementAndGet();
                        entered.countDown();
                        try {
                            if (!unblock.await(10, TimeUnit.SECONDS)) throw new AssertionError("Blocked verifier");
                        } catch (InterruptedException failure) {
                            throw new AssertionError(failure);
                        }
                    }
                };
            }
        };
        var engine = session.getOrCreate(new WorldIdentifier(Level.OVERWORLD, 786, null));
        me.cortex.voxy.common.DebugUtils.verifyAllTopLevelNodes(engine, true);
        var shutdown = new CompletableFuture<Void>();
        try {
            check(entered.await(5, TimeUnit.SECONDS), "Verifier did not run");
            shutdown = CompletableFuture.runAsync(session::shutdown);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (session.isRunning() && System.nanoTime() < deadline) Thread.sleep(1);
            check(!session.isRunning() && !shutdown.isDone() && engine.isLive(), "Premature world close");
            me.cortex.voxy.common.DebugUtils.verifyAllTopLevelNodes(engine, false);
        } finally {
            unblock.countDown();
            if (session.isRunning()) session.shutdown();
        }
        shutdown.get(10, TimeUnit.SECONDS);
        me.cortex.voxy.common.DebugUtils.verifyAllTopLevelNodes(engine, false);
        check(!engine.isLive() && calls.get() == 1, "Verification started after shutdown");
        System.out.println("PASS reload drains active verifier and rejects late requests");
    }

    private static void checkIngestion(PalettedContainerFactory factory, Path dir) throws Exception {
        var session = new VoxyInstance() {
            boolean fail = true;
            @Override protected SectionSerializationStorage createStorage(WorldIdentifier id) {
                if (this.fail) {
                    this.fail = false;
                    throw new IllegalStateException("Injected storage open failure");
                }
                return new SectionSerializationStorage(new LMDBStorageBackend(dir.toString()));
            }
        };
        var id = new WorldIdentifier(Level.OVERWORLD, 123, null);
        try {
            session.getOrCreate(id);
            throw new AssertionError("Missing create failure");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().startsWith("Injected"), "Unexpected startup error");
        }
        var engine = CompletableFuture.supplyAsync(() -> session.getOrCreate(id)).get(5, TimeUnit.SECONDS);
        var section = new LevelChunkSection(factory);
        var block = new DataLayer(6);
        var sky = new DataLayer(8);
        for (int i = 0; i < 100; i++) {
            section.setBlockState(0, 0, 0, (i % 2 == 0 ? Blocks.STONE : Blocks.DIRT).defaultBlockState());
            check(VoxelIngestService.rawIngest(engine, section, 0, 0, 0, block, sky), "Raw ingestion rejected");
        }
        check(session.getIngestService().getTaskCount() == 1, "Pending snapshots were not coalesced");
        block.fill(0);
        sky.fill(0);
        section.setBlockState(0, 0, 0, Blocks.AIR.defaultBlockState());
        // With no workers, shutdown must drain the accepted snapshot itself.
        CompletableFuture.runAsync(session::shutdown).get(10, TimeUnit.SECONDS);
        check(!VoxelIngestService.rawIngest(engine, section, 0, 0, 0, block, sky), "Accepted work after shutdown");
        var reopened = open(dir);
        var base = reopened.acquire(0, 0, 0, 0);
        try {
            long data = base._unsafeGetRawDataArray()[0];
            check(reopened.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(data)).is(Blocks.DIRT),
                    "Ingest did not snapshot latest block");
            check(Mapper.getLightId(data) == 0x68, "Ingest did not snapshot lights");
        } finally {
            base.release();
            reopened.free();
        }
        System.out.println("100 queued snapshots coalesced, last accepted state and lighting persisted on shutdown");
    }

    private static void checkMappingRecovery() throws Exception {
        var storage = new MemoryStorageBackend() {
            boolean fail;
            @Override
            public void putIdMapping(int key, ByteBuffer value) {
                if (this.fail) throw new IllegalStateException("Injected mapping failure");
                super.putIdMapping(key, value);
            }
        };
        try {
            var missing = new CompoundTag();
            missing.putString("id", "absent_mod:missing_block");
            var record = new CompoundTag();
            record.putInt("id", 1);
            record.put("block_state", missing);
            record.putInt("version", SharedConstants.getCurrentVersion().dataVersion().version());
            var bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(record, bytes);
            int key = (1 << 30) | 1;
            storage.putIdMapping(key, ByteBuffer.allocateDirect(bytes.size()).put(bytes.toByteArray()).flip());
            var mapper = new Mapper(storage);
            check(mapper.getBlockStateFromBlockId(1).isAir(), "Unresolved modded state randomized");
            storage.fail = true;
            try {
                mapper.getIdForBlockState(Blocks.STONE.defaultBlockState());
                throw new AssertionError("Failed mapping write reported success");
            } catch (IllegalStateException failure) {
                check("Injected mapping failure".equals(failure.getMessage()), "Unexpected mapping failure");
            }
            storage.fail = false;
            check(mapper.getBlockStateCount() == 2, "Published a block after storage failure");
            check(mapper.getIdForBlockState(Blocks.STONE.defaultBlockState()) == 2, "Failed mapping left an ID gap");
            mapper.forceResaveStates();
            check(Arrays.equals(bytes.toByteArray(), storage.getIdMappingsData().get(key)), "Lost original modded mapping");
            System.out.println("Unknown modded mapping preserved byte-for-byte through resave");
        } finally {
            storage.close();
        }
    }

    private static void checkCachedMigration() throws Exception {
        var source = new MemoryStorageBackend();
        var cache = new MemoryStorageBackend();
        var storage = new ReadonlyCachingLayer(cache, source);
        try {
            int key = (1 << 30) | 1;
            byte[] stone = new Mapper.StateEntry(1, Blocks.STONE.defaultBlockState()).serialize();
            var old = NbtIo.readCompressed(new ByteArrayInputStream(stone), NbtAccounter.create(4096));
            old.putInt("version", SharedConstants.getCurrentVersion().dataVersion().version() - 1);
            var bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(old, bytes);
            source.putIdMapping(key, ByteBuffer.allocateDirect(bytes.size()).put(bytes.toByteArray()).flip());
            for (int i = 0; i < 2; i++) {
                var mapper = new Mapper(storage);
                check(mapper.getBlockStateFromBlockId(1).is(Blocks.STONE), "Migration changed block identity");
                check(Arrays.equals(cache.getIdMappingsData().get(key), stone), "Missing migrated cache entry");
                check(Arrays.equals(source.getIdMappingsData().get(key), bytes.toByteArray()), "Rewrote read-only source");
                mapper.close();
            }
            byte[] dirt = new Mapper.StateEntry(1, Blocks.DIRT.defaultBlockState()).serialize();
            cache.putIdMapping(key, ByteBuffer.allocateDirect(dirt.length).put(dirt).flip());
            try {
                new Mapper(storage);
                throw new AssertionError("Conflicting cache state accepted");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Conflicting cached mapping"), "Unexpected cache failure");
            }
            old.putInt("version", SharedConstants.getCurrentVersion().dataVersion().version() + 1);
            bytes.reset();
            NbtIo.writeCompressed(old, bytes);
            cache.putIdMapping(key, ByteBuffer.allocateDirect(bytes.size()).put(bytes.toByteArray()).flip());
            try {
                new Mapper(cache);
                throw new AssertionError("Newer block mapping downgraded");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Newer block mapping"), "Unexpected migration failure");
                check(Arrays.equals(cache.getIdMappingsData().get(key), bytes.toByteArray()), "Rewrote newer block mapping");
            }
            System.out.println("Read-through migration reopened with unchanged source, rejected conflicting block and preserved newer mapping");
        } finally {
            storage.close();
        }
    }

    private static void testStreamingCodec() throws Exception {
        byte[] input = new byte[200_000];
        new java.util.Random(44).nextBytes(input);
        byte[] frame = compress(input, 4, true);
        try (var stream = DHImporter.decompress(frame, "Data", 4)) {
            check(Arrays.equals(input, stream.readAllBytes()), "Zstd multi-buffer decode");
        }
        try {
            DHImporter.decompress(Arrays.copyOf(frame, frame.length - 1), "Data", 4);
            throw new AssertionError("Truncated Zstd stream");
        } catch (java.io.IOException expected) {
            // Decoding must fail before any columns are written.
        }
    }

    private static WorldEngine open(Path database) {
        return new WorldEngine(new SectionSerializationStorage(new LMDBStorageBackend(database.toString())));
    }

    private static void run(IDataImporter importer, IDataImporter.Outcome expected, int chunks) throws Exception {
        var completion = new CompletableFuture<Integer>();
        importer.runImport((processed, total) -> {}, completion::complete);
        if (expected == IDataImporter.Outcome.CANCELLED) importer.shutdown();
        int actual = completion.get(15, TimeUnit.SECONDS);
        check(!importer.isRunning(), "Importer still running");
        check(expected == importer.outcome(), "Outcome " + importer.outcome() + ", expected " + expected);
        check(actual == chunks, "Imported " + actual + " chunks instead of " + chunks);
    }

    private static CompoundTag chunk(PalettedContainerFactory factory, int xPos, ChunkStatus status) {
        var chunk = new CompoundTag();
        chunk.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        chunk.store(SerializableChunkData.STATUS_TAG, ChunkStatus.CODEC, status);
        chunk.putInt("xPos", xPos);
        chunk.putInt("zPos", 0);
        var section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        var states = factory.createForBlockStates();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) states.set(x, 0, z, Blocks.STONE.defaultBlockState());
        section.store("block_states", factory.blockStatesContainerCodec(), states);
        section.store("biomes", factory.biomeContainerCodec(), factory.createForBiomes());
        var sections = new ListTag();
        sections.add(section);
        chunk.put("sections", sections);
        return chunk;
    }

    private static byte[] region(PalettedContainerFactory factory) throws Exception {
        var chunk = chunk(factory, 0, ChunkStatus.FULL);
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(chunk, bytes);
        var file = ByteBuffer.allocate(3 * 4096);
        file.putInt((2 << 8) | 1).position(8192).putInt(bytes.size() + 1).put((byte) 1).put(bytes.toByteArray());
        return file.array();
    }

    private static byte[] encode(CompoundTag chunk, int codec) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var stream = new DataOutputStream(RegionFileVersion.fromId(codec).wrap(bytes))) {
            NbtIo.write(chunk, stream);
        }
        return bytes.toByteArray();
    }

    private static void checkRegionVariants(WorldEngine engine, PalettedContainerFactory factory,
                                            net.minecraft.core.Holder<Biome> desert, UnifiedServiceThreadPool pool, Path dir) throws Exception {
        // Each chunk has a separate level-zero section. Detect partial writes by checking the untouched ones.
        var region = ByteBuffer.allocate(4096 * 16);
        for (int i = 1; i <= 14; i++) {
            int x = i * 2;
            var input = chunk(factory, x, i == 2 ? ChunkStatus.EMPTY : i == 5 ? ChunkStatus.LIGHT : ChunkStatus.FULL);
            var sections = input.getList("sections").orElseThrow();
            var base = (CompoundTag) sections.getFirst();
            base.putByteArray("BlockLight", new DataLayer(6).getData());
            base.putByteArray("SkyLight", new DataLayer(10).getData());
            switch (i) {
                case 1, 14 -> {
                    // Minecraft 26.3 stored an uppercase status key.
                    input.putInt("DataVersion", 5023);
                    input.remove(SerializableChunkData.STATUS_TAG);
                    input.putString("Status", i == 1 ? "minecraft:full" : "minecraft:light");
                    var noise = factory.createForNoiseBiomes();
                    noise.set(1, 0, 0, desert);
                    base.store("biomes", factory.noiseBiomeContainerCodec(), noise);
                }
                case 6 -> {
                    var damaged = base.copy();
                    damaged.putByte("Y", (byte)1);
                    damaged.put("block_states", new CompoundTag());
                    sections.add(damaged);
                }
                case 7 -> input.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version() + 1);
                case 8 -> sections.add(base.copy());
                case 9 -> input.putInt("xPos", 20); // Valid region, wrong slot
                case 10, 11 -> {
                    input.store(SerializableChunkData.STATUS_TAG, ChunkStatus.CODEC, ChunkStatus.NOISE_BIOMES);
                    var noise = factory.createForNoiseBiomes();
                    noise.set(1, 0, 0, desert);
                    base.remove("biomes");
                    base.store("noise_biomes", factory.noiseBiomeContainerCodec(), noise);
                    base.putInt("Y", i == 10 ? -4096 : 4095);
                }
                case 12, 13 -> {
                    var overflow = base.copy();
                    overflow.putInt("Y", i == 12 ? -4097 : 4096);
                    sections.add(overflow);
                }
            }
            int codec = i <= 4 ? i : 1;
            var bytes = encode(input, codec);
            int sector = i + 1;
            region.putInt(x * 4, (sector << 8) | 1);
            region.position(4096 * sector);
            if (i == 2 || i == 3) {
                region.putInt(1).put((byte) (codec | 128));
                Files.write(dir.resolve("c." + x + ".0.mcc"), bytes);
            } else {
                check(bytes.length <= 4091, "Inline region fixture too large");
                region.putInt(bytes.length + 1).put((byte) codec).put(bytes);
            }
        }
        Files.write(dir.resolve("r.0.0.mca"), region.array());
        var folder = new WorldImporter(engine, factory, pool.serviceManager, () -> true);
        folder.importRegionDirectoryAsync(dir.toFile());
        run(folder, IDataImporter.Outcome.PARTIAL, 6);
        checkRegionData(engine);

        Path zip = dir.resolve("region.zip");
        try (var archive = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String file : new String[]{"r.0.0.mca", "c.4.0.mcc", "c.6.0.mcc"}) {
                archive.putNextEntry(new ZipEntry("sample/region/" + file));
                Files.copy(dir.resolve(file), archive);
                archive.closeEntry();
            }
        }
        var zipped = new WorldImporter(engine, factory, pool.serviceManager, () -> true);
        zipped.importZippedRegionDirectoryAsync(zip.toFile(), "sample/region/");
        run(zipped, IDataImporter.Outcome.PARTIAL, 6);
        checkRegionData(engine);
        var cancelled = new WorldImporter(engine, factory, pool.serviceManager, () -> false);
        cancelled.importRegionDirectoryAsync(dir.toFile());
        run(cancelled, IDataImporter.Outcome.CANCELLED, 0);
        checkRegionData(engine);
        System.out.println("PASS Anvil old, EMPTY, FULL, NOISE_BIOMES, signed height limits, skipped LIGHT, codecs 1-4, external folder and ZIP, cancellation and malformed inputs");
    }

    private static void checkRegionData(WorldEngine engine) {
        for (int i = 1; i <= 14; i++) {
            boolean noise = i == 10 || i == 11;
            int y = i == 10 ? -4096 : i == 11 ? 4095 : 0;
            var base = engine.acquire(0, i, y >> 1, 0);
            try {
                check(base.getNonEmptyBlockCount() == (i <= 4 || noise ? 256 : 0), "Unexpected Anvil write at section " + i);
                if (i > 4 && !noise) continue;
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    long data = base._unsafeGetRawDataArray()[WorldSection.getIndex(x, (y & 1) * 16, z)];
                    check(engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(data)).is(Blocks.STONE),
                            "Incorrect Anvil palette");
                    check(Mapper.getLightId(data) == 0x6A, "Incorrect Anvil lighting");
                    boolean desert = (i == 1 || noise) && z < 4 && x >= 4 && x < 8;
                    var biome = engine.getMapper().getBiomeEntries()[Mapper.getBiomeId(data)].biome;
                    check(biome.equals(desert ? "minecraft:desert" : "minecraft:plains"), "Incorrect Anvil biome");
                }
            } finally {
                base.release();
            }
        }
    }

    private static void checkBase(WorldEngine engine, boolean sparse) {
        var base = engine.acquire(0, 0, 0, 0);
        try {
            check(base.getNonEmptyBlockCount() == 256, "Incorrect block count " + base.getNonEmptyBlockCount());
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                long value = base._unsafeGetRawDataArray()[WorldSection.getIndex(x, 0, z)];
                boolean edited = sparse && x == 1 && z == 1;
                var expected = edited ? Blocks.DIRT : Blocks.STONE;
                check(engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(value)).is(expected), "Column mismatch");
                if (edited) check(Mapper.getLightId(value) == 0xBF, "Light fields changed");
            }
        } finally {
            base.release();
        }
    }

    private static void checkConcurrentUpdates(WorldEngine engine) throws Exception {
        int stone = engine.getMapper().getIdForBlockState(Blocks.STONE.defaultBlockState());
        long value = Mapper.composeMappingId((byte) 15, stone, 0);
        var writers = new CompletableFuture<?>[4];
        for (int i = 0; i < writers.length; i++) {
            int writer = i;
            writers[i] = CompletableFuture.runAsync(() -> {
                var update = VoxelizedSection.createEmpty().setPosition(-1, -1, -1);
                var present = new boolean[256];
                present[writer] = true;
                for (int n = 0; n < 128; n++) {
                    update.section[writer] = (n & 1) == 0 ? 0 : value;
                    WorldUpdater.insertUpdate(engine, update, present);
                }
            });
        }
        CompletableFuture.allOf(writers).get(20, TimeUnit.SECONDS);
        var base = engine.acquire(0, -1, -1, -1);
        try {
            check(base.getNonEmptyBlockCount() == 4, "Sparse writers lost a column");
            for (int i = 0; i < 4; i++) {
                check(base._unsafeGetRawDataArray()[WorldSection.getIndex(16 + i, 16, 16)] == value, "Wrong sparse offset");
            }
        } finally {
            base.release();
        }
        for (int level = 1; level <= WorldEngine.MAX_LOD_LAYER; level++) {
            var parent = engine.acquire(level, -1, -1, -1);
            try {
                check(parent.getNonEmptyChildren() != 0, "Lost LOD occupancy");
            } finally {
                parent.release();
            }
        }
        System.out.println("512 overlapping writes at negative coordinates preserved columns and LOD occupancy");
    }

    private static void makeDH(Path path, int format, int codec) throws Exception {
        var mapping = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(mapping)) {
            output.writeInt(1);
            output.writeUTF("minecraft:plains_DH-BSW_minecraft:dirt");
        }
        byte[] columns;
        if (format == 1) {
            var data = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(data)) {
                for (int i = 0; i < 4096; i++) {
                    output.writeShort(i == 65 ? 1 : 0);
                    if (i == 65) output.writeLong(0xBF_000_001_00000000L);
                }
            }
            columns = data.toByteArray();
        } else {
            columns = new byte[62*62 + 4];
            columns[0] = 1;
            System.arraycopy(new byte[]{3, 1, 2, (byte) 0xBF}, 0, columns, 62*62, 4);
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + path);
             var create = db.createStatement()) {
            create.execute("CREATE TABLE FullData (DetailLevel,PosX,PosZ,CompressionMode,DataFormatVersion,Mapping,Data,NorthAdjData,SouthAdjData,EastAdjData,WestAdjData)");
            try (var insert = db.prepareStatement("INSERT INTO FullData VALUES(0,0,0,?,?,?,?,?,?,?,?)")) {
                insert.setInt(1, codec);
                insert.setInt(2, format);
                insert.setBytes(3, compress(mapping.toByteArray(), codec, false));
                insert.setBytes(4, compress(columns, codec, format == 3));
                for (int i = 5; i <= 8; i++) insert.setBytes(i, compress(new byte[64], codec, false));
                insert.executeUpdate();
            }
        }
    }

    static byte[] compress(byte[] data, int codec, boolean unknown) throws Exception {
        if (codec == 3) {
            var bytes = new ByteArrayOutputStream();
            try (var stream = new XZOutputStream(bytes, new LZMA2Options(1))) { stream.write(data); }
            return bytes.toByteArray();
        }
        var src = MemoryUtil.memAlloc(data.length).put(data).flip();
        var dst = MemoryUtil.memAlloc((int) Zstd.ZSTD_compressBound(data.length));
        long context = Zstd.ZSTD_createCCtx();
        try {
            if (unknown) Zstd.ZSTD_CCtx_setParameter(context, Zstd.ZSTD_c_contentSizeFlag, 0);
            long length = Zstd.ZSTD_compress2(context, dst, src);
            if (Zstd.ZSTD_isError(length)) throw new AssertionError(Zstd.ZSTD_getErrorName(length));
            byte[] result = new byte[(int) length];
            dst.get(result);
            return result;
        } finally {
            MemoryUtil.memFree(src);
            MemoryUtil.memFree(dst);
            Zstd.ZSTD_freeCCtx(context);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
