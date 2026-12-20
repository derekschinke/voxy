package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.FlowerBedBlock;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.level.block.LeafLitterBlock;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.util.ArrayList;

final class Gl41TerrainMesh {
    static final int WORDS = 5;
    private static final int WATER = 1;
    private static final int CROSS = 2;
    private static final int LEAVES = 4;
    private static final int GROUND_COVER = 8;
    private static final int BLOCKS_LIGHT = 16;
    private static final int SHADE_SHIFT = 5;
    private static final int[] AXIS_SHIFTS = {0, 10, 5};
    record Data(int[] faces, int opaqueCount, int children, boolean canopy) {
        static final Data EMPTY = new Data(new int[0], 0, 0, false);
    }

    private static final Direction[] DIRECTIONS = {
            Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH
    };
    private record Surface(int tint, int material, int uv, int flags) {
        boolean leaves() {
            return (flags & Integer.MIN_VALUE) != 0;
        }
    }

    private final long[] blocks = new long[WorldSection.SECTION_VOLUME];
    private final int[] types = new int[WorldSection.SECTION_VOLUME];
    private final int[] typeById = new int[1 << 20];
    private final IntArrayList opaque = new IntArrayList();
    private final IntArrayList fluid = new IntArrayList();
    private final Int2ObjectOpenHashMap<Surface[]> surfaces = new Int2ObjectOpenHashMap<>();
    private final WorldEngine world;
    private final Registry<Biome> registry;
    private final Biome[] biomes = new Biome[512];
    private final Object2IntMap<BlockState> materials;
    private boolean fullResolution;

    Gl41TerrainMesh(WorldEngine world) {
        this.world = world;
        this.registry = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME);
        this.materials = IrisUtil.irisPipelineActive() ? WorldRenderingSettings.INSTANCE.getBlockStateIds() : null;
    }

    Data build(long key) {
        var section = world.acquireIfExists(key);
        if (section == null) return Data.EMPTY;
        int children;
        try {
            section.copyDataTo(blocks);
            children = Byte.toUnsignedInt(section.getNonEmptyChildren());
        } finally {
            section.release();
        }
        opaque.clear();
        fluid.clear();
        fullResolution = WorldEngine.getLevel(key) == 0;
        boolean canopy = false;
        var mapper = world.getMapper();
        for (int i = 0; i < blocks.length; i++) {
            int id = Mapper.getBlockId(blocks[i]);
            if (typeById[id] == 0) {
                var state = mapper.getBlockStateFromBlockId(id);
                int type = Math.round(15 * state.getShadeBrightness(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) << SHADE_SHIFT;
                if (!state.isLightPermeable()) type |= BLOCKS_LIGHT;
                if (state.getBlock() == Blocks.WATER) type |= WATER;
                if (crossedPlant(state)) type |= CROSS;
                if (state.is(BlockTags.LEAVES)) type |= LEAVES;
                if (state.getBlock() instanceof FlowerBedBlock || state.getBlock() instanceof LeafLitterBlock) {
                    type |= GROUND_COVER;
                }
                typeById[id] = type;
            }
            types[i] = typeById[id];
            canopy |= (types[i] & LEAVES) != 0;
            // A few petals or leaves do not fill a voxel. Remove them only
            // from this mesh snapshot before face culling, so the block below
            // contributes its real surface and receives the original light.
            if ((types[i] & GROUND_COVER) != 0) {
                blocks[i] = Mapper.airWithLight(Mapper.getLightId(blocks[i]));
                types[i] = 15 << SHADE_SHIFT;
            }
        }
        for (int i = 0; i < blocks.length; i++) {
            if (Mapper.isAir(blocks[i])) continue;
            int x = i & 31;
            int z = (i >> 5) & 31;
            int y = i >> 10;
            if ((types[i] & CROSS) != 0) {
                // Use two intersecting cutout quads. The grass block below the
                // plant still supplies the solid ground and its own material.
                emit(opaque, i, 6, i);
                emit(opaque, i, 7, i);
                continue;
            }
            if ((types[i] & WATER) != 0) {
                // Only the exposed surface blends. Section walls would tint the same ray twice.
                if (y == 31 || Mapper.isAir(blocks[i + 1024])) {
                    emit(fluid, i, 3, y == 31 ? -1 : i + 1024);
                }
                continue;
            }
            face(i, 0, x == 0 ? -1 : i - 1);
            face(i, 1, x == 31 ? -1 : i + 1);
            face(i, 2, y == 0 ? -1 : i - 1024);
            face(i, 3, y == 31 ? -1 : i + 1024);
            face(i, 4, z == 0 ? -1 : i - 32);
            face(i, 5, z == 31 ? -1 : i + 32);
        }
        int count = opaque.size() / WORDS;
        opaque.addAll(fluid);
        return new Data(opaque.toIntArray(), count, children, canopy);
    }

    private void face(int index, int direction, int neighbor) {
        // Keep the riverbed and banks behind the blended surface.
        // Every internal leaf face can be seen through the holes in the leaf
        // in front. Keep those layers only in the full-resolution ring.
        int transparent = WATER | CROSS | (fullResolution ? LEAVES : 0);
        if (neighbor < 0 || (types[neighbor] & transparent) != 0 || Mapper.isAir(blocks[neighbor])) {
            emit(opaque, index, direction, neighbor);
        }
    }

    private static boolean crossedPlant(BlockState state) {
        var block = state.getBlock();
        return block instanceof TallGrassBlock || block instanceof FlowerBlock || block instanceof BushBlock
                || block == Blocks.TALL_GRASS || block == Blocks.SUGAR_CANE || block == Blocks.DEAD_BUSH
                || block == Blocks.FIREFLY_BUSH || block == Blocks.SHORT_GRASS || block == Blocks.FERN
                || block == Blocks.LARGE_FERN || block == Blocks.SHORT_DRY_GRASS || block == Blocks.TALL_DRY_GRASS;
    }

    private void emit(IntArrayList into, int index, int direction, int neighbor) {
        int id = Mapper.getBlockId(blocks[index]);
        int biome = Mapper.getBiomeId(blocks[index]);
        int key = (biome << 20) | id;
        Surface[] material = surfaces.get(key);
        if (material == null) {
            material = surfaces(world.getMapper().getBlockStateFromBlockId(id), biome);
            surfaces.put(key, material);
        }
        Surface surface = material[direction < 6 ? direction : 3];
        // At the section boundary use the leaf's stored light instead of
        // assuming that the entire canopy edge has an unobstructed sky.
        int light = neighbor >= 0 ? Mapper.getLightId(blocks[neighbor])
                : surface.leaves() ? Mapper.getLightId(blocks[index]) : 15;
        boolean smooth = (fullResolution || surface.leaves()) && neighbor >= 0 && direction < 6 && into == opaque;
        long corners;
        if (smooth) {
            corners = cornerLight(neighbor, direction, surface.leaves());
        } else if (surface.leaves()) {
            corners = (0x40 | (light & 15) * 4) * 0x01010101L | (15L << 32);
        } else {
            corners = (0xf0 | (light & 15)) * 0x01010101;
        }
        // The face stores block light in the high nibble. Leaves use the
        // remaining four bits for one extra shade bit per corner.
        if (surface.leaves()) light = (light & 0xf0) | (int) (corners >>> 32);
        into.add(index | (direction << 15) | ((types[index] & WATER) << 18) | surface.flags);
        into.add((surface.tint & 0xffffff) | (light << 24));
        into.add(surface.material);
        into.add(surface.uv);
        into.add((int) corners);
    }

    // Each corner averages the exterior cell, two edge cells and the diagonal.
    // Match the two in-plane axes used by the instanced quad in the vertex shader.
    private long cornerLight(int center, int direction, boolean leaves) {
        int first = AXIS_SHIFTS[(direction / 2 + 1) % 3];
        int second = AXIS_SHIFTS[(direction / 2 + 2) % 3];
        long packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            int a = offset(center, first, (corner & 1) != 0);
            int b = offset(center, second, (corner & 2) != 0);
            int diagonal = offset(a, second, (corner & 2) != 0);
            boolean blocked = leaves ? (types[a] & types[b] & BLOCKS_LIGHT) != 0
                    : types[a] >> SHADE_SHIFT < 15 && types[b] >> SHADE_SHIFT < 15;
            if (blocked) diagonal = a;
            int shade = (types[center] >> SHADE_SHIFT) + (types[a] >> SHADE_SHIFT)
                    + (types[b] >> SHADE_SHIFT) + (types[diagonal] >> SHADE_SHIFT);
            if (leaves) {
                // A full cube shades by .2 and air by 1. Four samples give
                // five possible averages. Keep all six bits of the sky sum.
                int ao = (shade + 6) / 12;
                int sky = leafSky(center, a, b, diagonal);
                packed |= (long) (((ao & 3) << 6) | sky) << (corner * 8);
                packed |= (long) (ao >> 2) << (32 + corner);
            } else {
                int sky = (sky(center, center) + sky(a, center) + sky(b, center) + sky(diagonal, center) + 2) >> 2;
                packed |= (long) ((((shade + 2) >> 2) << 4) | sky) << (corner * 8);
            }
        }
        return packed;
    }

    // Sodium fills missing light with the dimmest nonzero sample before
    // averaging. Keep a fully dark corner dark.
    private int leafSky(int center, int a, int b, int diagonal) {
        int c = Mapper.getLightId(blocks[center]) & 15;
        int x = Mapper.getLightId(blocks[a]) & 15;
        int y = Mapper.getLightId(blocks[b]) & 15;
        int d = Mapper.getLightId(blocks[diagonal]) & 15;
        int sum = c + x + y + d;
        if (sum == 0 || (c != 0 && x != 0 && y != 0 && d != 0)) return sum;
        int floor = Math.min(Math.min(c == 0 ? 15 : c, x == 0 ? 15 : x),
                Math.min(y == 0 ? 15 : y, d == 0 ? 15 : d));
        return Math.max(c, floor) + Math.max(x, floor) + Math.max(y, floor) + Math.max(d, floor);
    }

    private int sky(int index, int center) {
        int light = Mapper.getLightId(blocks[index]);
        // A fully occluding cell has no light sample of its own.
        if (light == 0 && types[index] >> SHADE_SHIFT < 15) light = Mapper.getLightId(blocks[center]);
        return light & 15;
    }

    private static int offset(int index, int shift, boolean positive) {
        int coordinate = (index >> shift) & 31;
        if (coordinate == (positive ? 31 : 0)) return index;
        return index + ((positive ? 1 : -1) << shift);
    }

    private Surface[] surfaces(BlockState state, int biomeId) {
        var client = Minecraft.getInstance();
        var models = client.getModelManager();
        var block = state.getBlock();
        var model = models.getBlockStateModelSet().get(state);
        var sprite = model.particleMaterial().sprite();
        var parts = new ArrayList<BlockStateModelPart>();
        int tint = 0xffffff;
        var sources = client.getBlockColors().getTintSources(state);
        var context = new TintContext(state, biome(biomeId));
        if (block == Blocks.WATER || block == Blocks.LAVA) {
            var fluidModel = models.getFluidStateModelSet().get(state.getFluidState());
            sprite = fluidModel.stillMaterial().sprite();
            if (fluidModel.tintSource() != null) {
                tint = fluidModel.tintSource().colorInWorld(state, context, BlockPos.ZERO);
            }
        } else {
            model.collectParts(new SingleThreadedRandomSource(42L), parts);
        }
        int material = materials == null ? 0 : materials.getOrDefault(state, 0);
        boolean leaves = state.is(BlockTags.LEAVES);
        var result = new Surface[6];
        for (int i = 0; i < result.length; i++) {
            // Use the directional model sprite when available. A particle sprite alone
            // makes grass tops look like dirt and gives logs bark on their cut ends.
            TextureAtlasSprite texture = sprite;
            int color = tint;
            for (var part : parts) {
                var quads = part.getQuads(crossedPlant(state) ? null : DIRECTIONS[i]);
                if (quads.isEmpty() && leaves) quads = part.getQuads(null);
                if (quads.isEmpty()) continue;
                var info = quads.getFirst().materialInfo();
                texture = info.sprite();
                int index = info.tintIndex();
                if (index >= 0 && index < sources.size() && sources.get(index) != null) {
                    color = sources.get(index).colorInWorld(state, context, BlockPos.ZERO);
                }
                break;
            }
            int uv = Math.round(texture.getU(.5f) * 65535f) | Math.round(texture.getV(.5f) * 65535f) << 16;
            boolean cutout = ChunkSectionLayer.byTransparency(texture.contents().transparency()) == ChunkSectionLayer.CUTOUT;
            int flags = (Math.min(2047, texture.contents().width()) << 19)
                    | (cutout ? 1 << 30 : 0) | (leaves ? 1 << 31 : 0);
            result[i] = new Surface(color, material, uv, flags);
        }
        return result;
    }

    // Apply Minecraft's own tint providers to the saved biome. A distant chunk
    // may already be absent from the live level when the worker builds it.
    private record TintContext(BlockState state, Biome biome) implements BlockAndTintGetter {
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return resolver.getColor(biome, pos.getX(), pos.getZ());
        }
        public BlockState getBlockState(BlockPos pos) { return state; }
        public FluidState getFluidState(BlockPos pos) { return state.getFluidState(); }
        public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
        public LevelLightEngine getLightEngine() { return LevelLightEngine.EMPTY; }
        public int getBrightness(LightLayer layer, BlockPos pos) { return 0; }
        public int getHeight() { return 0; }
        public int getMinY() { return 0; }
    }

    private Biome biome(int id) {
        if (biomes[id] == null) {
            var entries = world.getMapper().getBiomeEntries();
            var plains = registry.getOrThrow(Biomes.PLAINS);
            biomes[id] = id < entries.length
                    ? registry.get(Identifier.parse(entries[id].biome)).orElse(plains).value()
                    : plains.value();
        }
        return biomes[id];
    }
}
