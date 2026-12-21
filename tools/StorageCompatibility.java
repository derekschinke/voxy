import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.lmdb.LMDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.world.SaveLoadSystem3;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Compile separately against each release. Uses only disposable, generated sections. */
public final class StorageCompatibility {
    private static void require(boolean pass, String msg) {
        if (!pass) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var version = SharedConstants.getCurrentVersion();
        require(version.name().equals(args[0]), "Wrong game version " + version.name());
        boolean write = switch (args[1]) {
            case "write" -> true;
            case "read" -> false;
            default -> throw new IllegalArgumentException("Expected write or read");
        };
        Path root = Path.of(args[2]);
        try (var out = new DataOutputStream(Files.newOutputStream(Path.of(args[3])))) {
            for (var dimension : java.util.List.of(Level.OVERWORLD, Level.NETHER, Level.END)) {
                for (long seed : new long[] {0, 17, -84, Long.MIN_VALUE, Long.MAX_VALUE}) {
                    var id = new WorldIdentifier(dimension, seed, null);
                    out.writeUTF(id.getWorldId());
                    out.writeLong(id.getLongHash());
                }
            }
            for (int i = 0; i < WorldSection.SECTION_VOLUME; i++) {
                int z = SaveLoadSystem3.lin2z(i);
                require(SaveLoadSystem3.z2lin(z) == i, "Coordinate transform failed");
                out.writeInt(z);
            }

            var biomes = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
            for (String kind : new String[]{"rocks", "lmdb"}) {
                Path database = root.resolve(kind);
                if (write) Files.createDirectory(database);
                else require(Files.isDirectory(database), "No generated fixture");
                var storage = new SectionSerializationStorage(new CompressionStorageAdaptor(
                        new ZSTDCompressor(1), kind.equals("rocks") ? new RocksDBStorageBackend(database.toString())
                        : new LMDBStorageBackend(database.toString())));
                try {
                    var mapper = new Mapper(storage);
                    var blocks = java.util.List.of(Blocks.STONE, Blocks.DIRT, Blocks.WATER, Blocks.TINTED_GLASS,
                            Blocks.OAK_SLAB, Blocks.REDSTONE_LAMP, Blocks.GRASS_BLOCK, Blocks.OAK_STAIRS,
                            Blocks.LAVA, Blocks.SAND, Blocks.OAK_LEAVES, Blocks.PISTON);
                    int id = 0;
                    if (!write) require(mapper.getBlockStateCount() > 1, "No block mappings");
                    for (var block : blocks) {
                        for (var state : block.getStateDefinition().getPossibleStates()) {
                            id++;
                            if (write) require(mapper.getIdForBlockState(state) == id, "Unexpected ID");
                            require(state.equals(mapper.getBlockStateFromBlockId(id)), "Migrated state differs at " + id);
                            out.writeUTF(state.toString());
                        }
                    }
                    require(mapper.getBlockStateCount() == id + 1, "Different number of mappings");
                    var biomeKeys = java.util.List.of(Biomes.PLAINS, Biomes.DESERT, Biomes.JUNGLE, Biomes.THE_END);
                    if (!write) require(mapper.getBiomeEntries().length == biomeKeys.size(), "Lost biome mapping");
                    for (int i = 0; i < biomeKeys.size(); i++) {
                        var key = biomeKeys.get(i);
                        require(mapper.getIdForBiome(biomes.getOrThrow(key)) == i, "Biome mismatch");
                        out.writeUTF(mapper.getBiomeEntries()[i].biome);
                    }
                    var random = new Random(42);
                    for (int n = 0; n < 150; n++) {
                        int level = n % 5, x = (random.nextInt() >> 8), y = (byte) random.nextInt(), z = random.nextInt() >> 8;
                        var section = WorldSection._createRawUntrackedUnsafeSection(level, x, y, z);
                        require(WorldEngine.getLevel(section.key) == level && WorldEngine.getX(section.key) == x
                                && WorldEngine.getY(section.key) == y && WorldEngine.getZ(section.key) == z, "Bad key");
                        var data = section._unsafeGetRawDataArray();
                        int occupied = 0;
                        for (int i = 0; i < data.length; i++) {
                            int block = n == 0 ? 0 : random.nextInt(id + 1);
                            if (block != 0) occupied++;
                            data[i] = Mapper.composeMappingId((byte) random.nextInt(), block, random.nextInt(4));
                        }
                        byte children = level == 0 ? (byte)(occupied > 0 ? -1 : 0) : (byte)random.nextInt();
                        section._unsafeSetNonEmptyChildren(children);
                        if (write) storage.saveSection(section);
                        var read = WorldSection._createRawUntrackedUnsafeSection(level, x, y, z);
                        require(storage.loadSection(read) == 0, "Lost cache entry");
                        require(Arrays.equals(read._unsafeGetRawDataArray(), data), "Voxel mismatch");
                        require(read.getNonEmptyChildren() == children, "Child mismatch");
                        if (level == 0) require(read.getNonEmptyBlockCount() == occupied, "Occupation mismatch");
                        var encoded = SaveLoadSystem3.serialize(read).asByteBuffer();
                        var bytes = new byte[encoded.remaining()];
                        encoded.get(bytes);
                        out.writeInt(bytes.length);
                        out.write(bytes);
                    }
                    mapper.close();
                    storage.flush();
                    System.out.printf("PASS %s %s %s %d states, %d biomes, 150 sections, 4915200 voxels%n",
                            version.name(), args[1], kind, id, biomeKeys.size());
                } finally {
                    storage.close();
                }
            }
        }
    }
}
