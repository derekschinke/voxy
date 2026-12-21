package me.cortex.voxy.commonImpl.importers;

import com.mojang.serialization.Lifecycle;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.thread.UnifiedServiceThreadPool;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.SectionSavingService;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Tests a disposable copy of a 26.3 vanilla Anvil fixture with inline chunks. */
public final class RegionCompatibility {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME).listElements().forEach(
                biome -> registry.register(biome.key(), biome.value(), RegistrationInfo.BUILT_IN));
        registry.freeze();
        var factory = PalettedContainerFactory.create(registry);
        Path source = Path.of(args[0]);
        var dir = Files.createTempDirectory("voxy-legacy-");
        try {
            var engine = open(dir);
            var pool = new UnifiedServiceThreadPool();
            var saves = new SectionSavingService(pool.serviceManager);
            engine.setSaveCallback(saves::enqueueSave);
            pool.setNumThreads(4);
            int count;
            try {
                var importer = new WorldImporter(engine, factory, pool.serviceManager, () -> true);
                importer.importRegionDirectoryAsync(source.toFile());
                var completed = new CompletableFuture<Integer>();
                try {
                    importer.runImport((n,total) -> {}, completed::complete);
                    count = completed.get(180, TimeUnit.SECONDS);
                } finally {
                    importer.shutdown();
                }
                System.out.println("Imported " + count + " chunks, outcome " + importer.outcome());
                if (importer.outcome() != IDataImporter.Outcome.COMPLETED) throw new AssertionError("Import failed");
            } finally {
                saves.shutdown();
                pool.shutdown();
                engine.free();
            }
            var reopened = open(dir);
            try {
                verify(reopened, factory, source, count);
            } finally {
                reopened.free();
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static WorldEngine open(Path dir) {
        return new WorldEngine(new SectionSerializationStorage(new CompressionStorageAdaptor(
                new ZSTDCompressor(1), new RocksDBStorageBackend(dir.toString()))));
    }

    private static void verify(WorldEngine engine, PalettedContainerFactory factory, Path path, int imported)
            throws Exception {
        var mapper = engine.getMapper();
        var biomes = mapper.getBiomeEntries();
        int chunks = 0, skipped = 0, sections = 0, blocks = 0;
        long badStates = 0, badLights = 0, badBiomes = 0;
        try (var paths = Files.list(path)) {
            for (var region : paths.filter(f -> f.toString().endsWith(".mca")).sorted().toList()) {
                var raw = Files.readAllBytes(region);
                var header = ByteBuffer.wrap(raw);
                for (int slot = 0; slot < 1024; slot++) {
                    int location = header.getInt(slot * 4);
                    if (location == 0) continue;
                    int pos = (location >>> 8) * 4096;
                    int length = header.getInt(pos) - 1;
                    var codec = RegionFileVersion.fromId(raw[pos+4] & 255);
                    CompoundTag chunk;
                    try (var input = new DataInputStream(codec.wrap(new ByteArrayInputStream(raw, pos+5, length)))) {
                        chunk = NbtIo.read(input, NbtAccounter.create(64L << 20));
                    }
                    if (chunk.getIntOr("DataVersion", 0) != 5023) throw new AssertionError("Wrong source version");
                    String status = chunk.getStringOr("Status", "");
                    if (!status.equals("minecraft:full") && !status.equals("minecraft:empty")) {
                        skipped++;
                        continue;
                    }
                    chunks++;
                    int cx = chunk.getInt("xPos").orElseThrow(), cz = chunk.getInt("zPos").orElseThrow();
                    for (var item : chunk.getList("sections").orElseThrow()) {
                        var section = item.asCompound().orElseThrow();
                        if (!section.contains("block_states")) continue;
                        int cy = section.getInt("Y").orElseThrow();
                        var states = factory.blockStatesContainerCodec().parse(NbtOps.INSTANCE,
                                section.getCompound("block_states").orElseThrow()).getOrThrow();
                        var noise = factory.noiseBiomeContainerCodec().parse(NbtOps.INSTANCE,
                                section.getCompound("biomes").orElseThrow()).getOrThrow();
                        var block = section.getByteArray("BlockLight").map(DataLayer::new).orElseGet(DataLayer::new);
                        var sky = section.getByteArray("SkyLight").map(DataLayer::new).orElseGet(DataLayer::new);
                        sections++;
                        var base = engine.acquire(0, cx >> 1, cy >> 1, cz >> 1);
                        try {
                            int offset = WorldSection.getIndex((cx & 1) * 16, (cy & 1) * 16, (cz & 1) * 16);
                            for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                                var expected = states.get(x,y,z);
                                long data = base._unsafeGetRawDataArray()[offset + WorldSection.getIndex(x,y,z)];
                                var actual = mapper.getBlockStateFromBlockId(Mapper.getBlockId(data));
                                if (expected.isAir() ? !actual.isAir() : !actual.equals(expected)) badStates++;
                                if (Mapper.getLightId(data) != ((block.get(x,y,z) << 4) | sky.get(x,y,z))) badLights++;
                                if (!expected.isAir()) {
                                    blocks++;
                                    var biome = noise.get(x >> 2, y >> 2, z >> 2).unwrapKey().orElseThrow().identifier();
                                    int index = Mapper.getBiomeId(data);
                                    if (index >= biomes.length || !biome.toString().equals(biomes[index].biome)) badBiomes++;
                                }
                            }
                        } finally {
                            base.release();
                        }
                    }
                }
            }
        }
        System.out.printf("26.3 regions: eligible %d skipped %d sections %d voxels %d occupied %d%n",
                chunks, skipped, sections, sections * 4096L, blocks);
        System.out.printf("Mismatches: state %d light %d biome %d%n", badStates, badLights, badBiomes);
        if (chunks == 0 || chunks != imported || blocks == 0 || badStates + badLights + badBiomes != 0)
            throw new AssertionError("Region comparison failed");
        System.out.println("PASS 26.3 Anvil import and RocksDB reopen");
    }
}
