package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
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
import java.util.HashMap;
import java.util.Map;

import static me.cortex.voxy.client.core.Gl41SectionEdges.*;

final class Gl41TerrainMesh {
    static final int WORDS = 5;
    private static final int FLUID = 1;
    private static final int CROSS = 2;
    private static final int LEAVES = 4;
    private static final int GROUND_COVER = 8;
    private static final int BLOCKS_LIGHT = 16;
    private static final int PARTIAL = 32;
    private static final int INVISIBLE = 64;
    private static final int SHADE_SHIFT = 7;
    record Data(int[] faces, int opaqueCount, int children, boolean canopy) {
        static final Data EMPTY = new Data(new int[0], 0, 0, false);
    }

    private static final Direction[] DIRECTIONS = {
            Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH
    };
    private record Surface(int tint, int slot, int uv, int flags, int emission, boolean translucent, int plane) {
        boolean leaves() {
            return (flags & Integer.MIN_VALUE) != 0;
        }
    }
    private record Layer(int direction, int cullFace, Surface surface) {}
    private record Model(Surface[] cube, Layer[] detail, Surface liquid, boolean shaded) {}
    private record ModelKey(int modelId, boolean translucent, BakedQuad quad) {}

    private final long[] blocks = new long[SIZE];
    private final int[] types = new int[SIZE];
    private final int[] typeById = new int[1 << 20];
    private final byte[] liquidHeight = new byte[1 << 20];
    private final IntArrayList opaque = new IntArrayList();
    private final IntArrayList translucent = new IntArrayList();
    private final Gl41Translucency order = new Gl41Translucency();
    private final Int2ObjectOpenHashMap<Model> models = new Int2ObjectOpenHashMap<>();
    private final Map<ModelKey, Integer> descriptors = new HashMap<>();
    private final Gl41ModelTable table;
    private final WorldEngine world;
    private final Registry<Biome> registry;
    private final Biome[] biomes = new Biome[512];
    private boolean fullResolution;

    Gl41TerrainMesh(WorldEngine world, Gl41ModelTable table) {
        this.table = table;
        this.world = world;
        this.registry = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME);
    }

    long scratchBytes() {
        return (long) blocks.length * Long.BYTES + (long) types.length * Integer.BYTES
                + ((long) opaque.elements().length + translucent.elements().length) * Integer.BYTES
                + order.scratchBytes();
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
        translucent.clear();
        order.clear();
        fullResolution = WorldEngine.getLevel(key) == 0;
        boolean canopy = false;
        for (int i = 0; i < VOLUME; i++) {
            classify(i);
            canopy |= (types[i] & LEAVES) != 0;
        }
        int neighbors = copyEdges(key);
        for (int i = 0; i < VOLUME; i++) {
            if (Mapper.isAir(blocks[i])) continue;
            int type = types[i];
            if ((type & (FLUID | INVISIBLE)) == INVISIBLE) continue;
            Model model = model(i);
            if (model.liquid != null) {
                for (int side = 0; side < 6; side++) {
                    int adjacent = neighbor(i, side);
                    // An absent section is unknown. Do not add a tinted wall along a cache boundary.
                    if (adjacent >= VOLUME && (neighbors & (1 << side)) == 0 && side != 3) continue;
                    if ((types[adjacent] & FLUID) != 0 && sameFluid(i, adjacent)) continue;
                    if (exposed(adjacent)) emit(i, side, adjacent, model.liquid, model);
                }
            }
            if ((type & INVISIBLE) != 0) continue;
            if ((type & CROSS) != 0) {
                emit(i, 6, i, model.cube[3], model);
                emit(i, 7, i, model.cube[3], model);
            } else if (fullResolution && model.detail != null) {
                for (Layer layer : model.detail) {
                    if (layer.cullFace >= 0 && !visible(i, layer.cullFace, neighbor(i, layer.cullFace))) continue;
                    // Interior quads (slab tops, fences, plants) receive the light in their own cell.
                    int light = layer.cullFace < 0 ? i : neighbor(i, layer.cullFace);
                    emit(i, layer.direction, light, layer.surface, model);
                }
            } else {
                for (int side = 0; side < 6; side++) {
                    int adjacent = neighbor(i, side);
                    if (visible(i, side, adjacent)) {
                        emit(i, side, adjacent, model.cube[side], model);
                    } else if (!fullResolution && adjacent >= VOLUME && (type & (PARTIAL | FLUID)) == 0
                            && !model.cube[side].translucent) {
                        int sample = seamLight(blocks, i, side, adjacent);
                        if (sample >= 0) emit(i, side, sample, model.cube[side], model);
                    }
                }
            }
        }
        int count = opaque.size() / WORDS;
        return new Data(order.combine(opaque, translucent), count, children, canopy);
    }

    // A coarse tile may abut finer terrain before or after its own children
    // arrive. A solid neighbour at our resolution can hide the edge of a step
    // even though the finer tile leaves part of that face exposed. Retain the
    // first rim of solid faces on both sides of the plane. When the neighbour
    // is solid these faces are internal. Never close a fluid or cutout surface.
    static int seamLight(long[] blocks, int center, int side, int adjacent) {
        int best = -1;
        for (int axis = 0; axis < 3; axis++) {
            if (axis == side / 2) continue;
            for (int step = 0; step < 2; step++) {
                int near = offset(center, axis, step != 0);
                int far = offset(adjacent, axis, step != 0);
                int sample = Mapper.isAir(blocks[far]) ? far : Mapper.isAir(blocks[near]) ? near : -1;
                if (sample != -1 && (best == -1 || (Mapper.getLightId(blocks[sample]) & 15)
                        > (Mapper.getLightId(blocks[best]) & 15))) best = sample;
            }
        }
        return best;
    }

    private int copyEdges(long key) {
        int present = 0;
        for (int side = 0; side < 6; side++) {
            int start = VOLUME + side * 1024;
            var section = world.acquireIfExists(adjacent(key, side));
            if (section == null) {
                java.util.Arrays.fill(blocks, start, start + 1024, Mapper.airWithLight(15));
                java.util.Arrays.fill(types, start, start + 1024, 15 << SHADE_SHIFT);
                continue;
            }
            try {
                var data = section._unsafeGetRawDataArray();
                for (int cell = 0; cell < 1024; cell++) blocks[start + cell] = data[sourceIndex(side, cell)];
            } finally {
                section.release();
            }
            for (int cell = 0; cell < 1024; cell++) classify(start + cell);
            present |= 1 << side;
        }
        return present;
    }

    private BlockState state(int i) {
        return world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(blocks[i]));
    }

    private void classify(int i) {
        int id = Mapper.getBlockId(blocks[i]);
        int type = typeById[id];
        if (type == 0) {
            var state = state(i);
            type = Math.round(15 * state.getShadeBrightness(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) << SHADE_SHIFT;
            if (!state.isLightPermeable()) type |= BLOCKS_LIGHT;
            if (!state.getFluidState().isEmpty()) {
                type |= FLUID;
                liquidHeight[id] = (byte) Math.clamp(Math.round(state.getFluidState().getOwnHeight() * 8), 1, 8);
            }
            if (!state.isSolidRender()) type |= PARTIAL;
            if (state.getRenderShape() == RenderShape.INVISIBLE) type |= INVISIBLE;
            if (crossedPlant(state)) type |= CROSS;
            if (state.is(BlockTags.LEAVES)) type |= LEAVES;
            if (state.getBlock() instanceof FlowerBedBlock || state.getBlock() instanceof LeafLitterBlock) {
                type |= GROUND_COVER;
            }
            typeById[id] = type;
        }
        // At coarse scales a few petals must not replace an entire ground voxel.
        if (!fullResolution && (type & GROUND_COVER) != 0) {
            blocks[i] = Mapper.airWithLight(Mapper.getLightId(blocks[i]));
            type = 15 << SHADE_SHIFT;
        }
        types[i] = type;
    }

    private boolean sameFluid(int a, int b) {
        if (Mapper.getBlockId(blocks[a]) == Mapper.getBlockId(blocks[b])) return true;
        return state(a).getFluidState().createLegacyBlock().getBlock()
                == state(b).getFluidState().createLegacyBlock().getBlock();
    }

    private boolean exposed(int adjacent) {
        int type = types[adjacent];
        if ((type & LEAVES) != 0) return fullResolution;
        return Mapper.isAir(blocks[adjacent]) || (type & (PARTIAL | CROSS | INVISIBLE)) != 0;
    }

    private boolean visible(int i, int side, int adjacent) {
        if (!exposed(adjacent)) return false;
        if (Mapper.isAir(blocks[adjacent]) || (types[adjacent] & (LEAVES | CROSS | INVISIBLE)) != 0) return true;
        return Block.shouldRenderFace(state(i), state(adjacent), DIRECTIONS[side]);
    }

    private static boolean crossedPlant(BlockState state) {
        var block = state.getBlock();
        return block instanceof TallGrassBlock || block instanceof FlowerBlock || block instanceof BushBlock
                || block == Blocks.TALL_GRASS || block == Blocks.SUGAR_CANE || block == Blocks.DEAD_BUSH
                || block == Blocks.FIREFLY_BUSH || block == Blocks.SHORT_GRASS || block == Blocks.FERN
                || block == Blocks.LARGE_FERN || block == Blocks.SHORT_DRY_GRASS || block == Blocks.TALL_DRY_GRASS;
    }

    private Model model(int index) {
        int biome = Mapper.getBiomeId(blocks[index]);
        int key = (biome << 20) | Mapper.getBlockId(blocks[index]);
        Model model = models.get(key);
        if (model == null) {
            model = surfaces(state(index), biome);
            models.put(key, model);
        }
        return model;
    }

    // A table index occupies at most 20 bits. Carry the unsmoothed sky sample
    // and model shading alongside it so Iris can still use the corner data.
    // A negative value is a direct model ID and must be preserved in full.
    static int faceSlot(int slot, int light, boolean shaded) {
        return slot < 0 ? slot : slot | ((light & 15) << 20) | (shaded ? 0 : 1 << 24);
    }

    private void emit(int index, int direction, int neighbor, Surface surface, Model model) {
        boolean liquid = surface == model.liquid;
        var into = surface.translucent ? translucent : opaque;
        int light = Math.max(Mapper.getLightId(blocks[neighbor]) >> 4, surface.emission) << 4
                | (Mapper.getLightId(blocks[neighbor]) & 15);
        boolean smooth = (fullResolution || surface.leaves()) && direction < 6 && into == opaque && !liquid;
        long corners;
        if (liquid) {
            // Preserve full sides inside a column. Only the exposed upper edge drops.
            corners = fluidCorners(index, direction, light & 15);
        } else if (smooth) {
            corners = cornerLight(neighbor, direction, surface.leaves());
        } else if (surface.leaves()) {
            corners = (0x40 | (light & 15) * 4) * 0x01010101L | (15L << 32);
        } else {
            corners = (0xf0 | (light & 15)) * 0x01010101;
        }
        int slot = RenderingPolicy.upstreamAmbientOcclusion()
                ? faceSlot(surface.slot, light, !liquid && model.shaded) : surface.slot;
        // The face stores block light in the high nibble. Leaves use the
        // remaining four bits for one extra shade bit per corner.
        if (surface.leaves()) light = (light & 0xf0) | (int) (corners >>> 32);
        if (surface.translucent) order.add(index, direction, surface.plane);
        into.add(index | (direction << 15) | (liquid ? 1 << 18 : 0) | surface.flags);
        into.add((surface.tint & 0xffffff) | (light << 24));
        into.add(slot);
        into.add(surface.uv);
        into.add((int) corners);
    }

    private int fluidCorners(int index, int face, int sky) {
        int height = fluidHeight(index);
        if (!fullResolution || height == 8 || face == 2) return ((height << 4) | sky) * 0x01010101;
        int result = 0;
        for (int corner = 0; corner < 4; corner++) {
            boolean x = face < 2 ? face == 1 : (corner & (face == 3 ? 2 : 1)) != 0;
            boolean z = face >= 4 ? face == 5 : (corner & (face == 3 ? 1 : 2)) != 0;
            int a = offset(index, 0, x), b = offset(index, 2, z), diagonal = offset(a, 2, z);
            int level = averageHeight(height, nearbyFluid(index, a), nearbyFluid(index, b),
                    diagonal == a ? 0 : nearbyFluid(index, diagonal));
            result |= ((level << 4) | sky) << (corner * 8);
        }
        return result;
    }

    private int nearbyFluid(int index, int adjacent) {
        return (types[adjacent] & FLUID) != 0 && sameFluid(index, adjacent) ? fluidHeight(adjacent) : 0;
    }

    private int fluidHeight(int index) {
        int above = offset(index, 1, true);
        if (above != index && (types[above] & FLUID) != 0 && sameFluid(index, above)) return 8;
        return fullResolution ? liquidHeight[Mapper.getBlockId(blocks[index])] : 7;
    }

    static int averageHeight(int center, int a, int b, int diagonal) {
        if (center == 8 || a == 8 || b == 8 || diagonal == 8) return 8;
        int n = 1 + Math.min(a, 1) + Math.min(b, 1) + Math.min(diagonal, 1);
        return (center + a + b + diagonal + n / 2) / n;
    }

    // Each corner averages the exterior cell, two edge cells and the diagonal.
    // Match the two in-plane axes used by the instanced quad in the vertex shader.
    private long cornerLight(int center, int direction, boolean leaves) {
        int first = (direction / 2 + 1) % 3;
        int second = (direction / 2 + 2) % 3;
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

    private Model surfaces(BlockState state, int biomeId) {
        var client = Minecraft.getInstance();
        var manager = client.getModelManager();
        var biome = biome(biomeId);
        Surface liquid = null;
        if (!state.getFluidState().isEmpty()) {
            var fluid = state.getFluidState();
            var legacy = fluid.createLegacyBlock();
            var model = manager.getFluidStateModelSet().get(fluid);
            var source = model.tintSource();
            int tint = source == null ? 0xffffff : source.colorInWorld(legacy, new TintContext(legacy, biome), BlockPos.ZERO);
            liquid = surface(legacy, tint, model.stillMaterial().sprite(), model.layer(), false, null);
        }
        if (state.getRenderShape() == RenderShape.INVISIBLE) return new Model(null, null, liquid, false);

        var model = manager.getBlockStateModelSet().get(state);
        var parts = new ArrayList<BlockStateModelPart>();
        model.collectParts(new SingleThreadedRandomSource(42L), parts);
        var sources = client.getBlockColors().getTintSources(state);
        var context = new TintContext(state, biome);
        boolean leaves = state.is(BlockTags.LEAVES);
        boolean plant = crossedPlant(state);
        boolean shaded = false;
        var cube = new Surface[6];
        var layers = new ArrayList<Layer>();
        for (int face = 0; face <= 6; face++) {
            for (var part : parts) {
                for (var quad : part.getQuads(face < 6 ? DIRECTIONS[face] : null)) {
                    var info = quad.materialInfo();
                    // Match the model-wide flag produced by ReuseVertexConsumer.
                    shaded |= info.shadeDirectionOverride() == null;
                    int index = info.tintIndex();
                    int tint = index >= 0 && index < sources.size() && sources.get(index) != null
                            ? sources.get(index).colorInWorld(state, context, BlockPos.ZERO) : 0xffffff;
                    int side = switch (quad.direction()) {
                        case WEST -> 0; case EAST -> 1; case DOWN -> 2; case UP -> 3; case NORTH -> 4; case SOUTH -> 5;
                    };
                    int fallback = plant ? 3 : face < 6 ? face : side;
                    if (cube[fallback] == null) {
                        cube[fallback] = surface(state, tint, info.sprite(), info.layer(), leaves, null);
                    }
                    if (!leaves && !plant) {
                        layers.add(new Layer(side, face < 6 ? face : -1,
                                surface(state, tint, info.sprite(), info.layer(), false, quad)));
                    }
                }
            }
        }
        var particle = model.particleMaterial();
        for (int i = 0; i < 6; i++) {
            if (cube[i] != null) continue;
            var layer = particle.forceTranslucent() ? ChunkSectionLayer.TRANSLUCENT
                    : ChunkSectionLayer.byTransparency(particle.sprite().contents().transparency());
            cube[i] = surface(state, 0xffffff, particle.sprite(), layer, leaves, null);
        }
        return new Model(cube, leaves || plant || layers.isEmpty() ? null : layers.toArray(Layer[]::new), liquid, shaded);
    }

    private Surface surface(BlockState state, int tint, TextureAtlasSprite sprite, ChunkSectionLayer layer,
                            boolean leaves, BakedQuad quad) {
        boolean blend = layer == ChunkSectionLayer.TRANSLUCENT && !leaves;
        int slot = descriptors.computeIfAbsent(new ModelKey(Block.getId(state), blend, quad),
                key -> table.append(key.modelId, key.translucent, key.quad));
        int flags = (Math.min(2047, sprite.contents().width()) << 19)
                | (layer == ChunkSectionLayer.CUTOUT || leaves ? 1 << 30 : 0) | (leaves ? 1 << 31 : 0);
        int emission = Math.max(state.getLightEmission(), quad == null ? 0 : quad.materialInfo().lightEmission());
        return new Surface(tint, slot, Gl41ModelTable.uv(sprite.getU(.5f), sprite.getV(.5f)), flags,
                Math.clamp(emission, 0, 15), blend, Gl41Translucency.plane(quad));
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
