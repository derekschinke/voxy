import com.google.gson.internal.UnsafeAllocator;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** CPU replay. The cache contains no atlas or baked model table, so compare fixed material policies. */
public final class Payload {
    private static Field field(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static ModelFactory materials(Mapper mapper, boolean leaves, boolean water) throws Exception {
        // No Minecraft instance or graphics device is created. Supply only the lookup data used by the mesher.
        var models = UnsafeAllocator.INSTANCE.newInstance(ModelFactory.class);
        int[] ids = new int[mapper.getBlockStateCount()];
        int[] fluids = new int[ids.length];
        long[] metadata = new long[ids.length];
        var tints = new AtomicReferenceArray<int[]>(ids.length);
        var registry = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
        int[] palette = new int[mapper.getBiomeEntries().length];
        for (var entry : mapper.getBiomeEntries()) {
            var biome = registry.getOrThrow(ResourceKey.create(Registries.BIOME, Identifier.parse(entry.biome)));
            palette[entry.id] = 0xff000000 | biome.value().getWaterColor();
        }
        for (int i = 1; i < ids.length; ++i) {
            var state = mapper.getBlockStateFromBlockId(i);
            if (state.isSolidRender()) {
                metadata[i] = 0x070707070707L | (1L << 54) | (1L << 62);
            } else if (leaves && state.getBlock() instanceof LeavesBlock) {
                metadata[i] = 0x060606060606L | (1L << 48) | (1L << 53) | (1L << 59) | (1L << 62) | (1L << 63);
            } else if (water && state.is(Blocks.WATER)) {
                metadata[i] = 0x060606060606L | (51L << 48);
                fluids[i] = i;
                tints.set(i, palette);
            } else continue;
            ids[i] = i;
        }
        field(ModelFactory.class, "idMappings").set(models, ids);
        field(ModelFactory.class, "fluidStateLUT").set(models, fluids);
        field(ModelFactory.class, "faceDepthCache").set(models, new byte[6 * ids.length]);
        field(ModelFactory.class, "metadataCache").set(models, metadata);
        field(ModelFactory.class, "waterBlendRadius").setInt(models, water ? 2 : 0);
        field(ModelFactory.class, "waterTints").set(models, tints);
        return models;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var world = new WorldEngine(new SectionSerializationStorage(new CompressionStorageAdaptor(
                new ZSTDCompressor(1), new RocksDBStorageBackend(args[0]))));
        try {
            var keys = new LongArrayList();
            world.storage.iteratePositions(-1, keys::add);
            keys.sort(null);
            if (keys.isEmpty()) throw new AssertionError("No stored terrain");
            var sky = field(RenderDataFactory.class, "cornerSkyRecords");
            var current = field(VoxyGraphicsBackend.class, "current");
            VoxyGraphicsBackend.resolveRenderer(VoxyGraphicsBackend.RendererMode.NATIVE, true);
            for (int mode = 0; mode < 3; ++mode) {
                var models = materials(world.getMapper(), mode >= 1, mode == 2);
                var factory = new RenderDataFactory(world, models, false);
                try {
                    long[][][] totals = new long[2][2][5];
                    for (long key : keys) {
                        var section = world.acquireIfExists(key);
                        if (section == null) throw new AssertionError("Missing section");
                        try {
                            for (int api = 0; api < 2; ++api) {
                                current.set(null, api == 0 ? VoxyGraphicsBackend.OPENGL : VoxyGraphicsBackend.VULKAN);
                                var mesh = factory.generateMesh(section);
                                try {
                                    var row = totals[api][section.lvl == 0 ? 0 : 1];
                                    row[0]++;
                                    if (mesh.isEmpty()) continue;
                                    long prefix = mesh.offsets[0] * 8L;
                                    long shading = ((LongArrayList)sky.get(factory)).size() * 8L;
                                    long tint = prefix - shading;
                                    if (tint < 0 || tint % 24 != 0 || prefix > mesh.geometryBuffer.size
                                            || (mode != 2 && tint != 0) || (api == 0 && shading != 0))
                                        throw new AssertionError("Invalid geometry split");
                                    row[1] += mesh.geometryBuffer.size - prefix;
                                    row[2] += shading;
                                    row[3] += tint;
                                    row[4] += mesh.geometryBuffer.size;
                                } finally {
                                    mesh.free();
                                }
                            }
                        } finally {
                            section.release();
                        }
                    }
                    for (int api = 0; api < 2; ++api) for (int level = 0; level < 2; ++level) {
                        var row = totals[api][level];
                        if (row[1] + row[2] + row[3] != row[4]) throw new AssertionError("Byte mismatch");
                        System.out.printf("PAYLOAD %d %d %d %d %d %d %d %d%n", mode, api, level,
                                row[0], row[1], row[2], row[3], row[4]);
                    }
                } finally {
                    factory.free();
                }
            }
        } finally {
            world.free();
        }
    }
}
