package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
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
    private record Surface(int tint, int slot, int uv, int flags, int emission, boolean translucent) {
        boolean leaves() {
            return (flags & Integer.MIN_VALUE) != 0;
        }
    }
    private record Layer(int direction, int cullFace, Surface surface) {}
    private record Model(Surface[] cube, Layer[] detail, Surface liquid) {}
    private record ModelKey(int modelId, int material, boolean translucent, BakedQuad quad) {}

    private final long[] blocks = new long[SIZE];
    private final int[] types = new int[SIZE];
    private final int[] typeById = new int[1 << 20];
    private final IntArrayList opaque = new IntArrayList();
    private final IntArrayList translucent = new IntArrayList();
    private final Int2ObjectOpenHashMap<Model> models = new Int2ObjectOpenHashMap<>();
    private final Map<ModelKey, Integer> descriptors = new HashMap<>();
    private final Gl41ModelTable table;
    private final WorldEngine world;
    private final Registry<Biome> registry;
    private final Biome[] biomes = new Biome[512];
    private final Object2IntMap<BlockState> materials;
    private boolean fullResolution;

    Gl41TerrainMesh(WorldEngine world, Gl41ModelTable table) {
        this.table = table;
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
        translucent.clear();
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
                    if (exposed(adjacent)) emit(i, side, adjacent, model.liquid, true);
                }
            }
            if ((type & INVISIBLE) != 0) continue;
            if ((type & CROSS) != 0) {
                emit(i, 6, i, model.cube[3], false);
                emit(i, 7, i, model.cube[3], false);
            } else if (fullResolution && model.detail != null) {
                for (Layer layer : model.detail) {
                    if (layer.cullFace >= 0 && !visible(i, layer.cullFace, neighbor(i, layer.cullFace))) continue;
                    // Interior quads (slab tops, fences, plants) receive the light in their own cell.
                    int light = layer.cullFace < 0 ? i : neighbor(i, layer.cullFace);
                    emit(i, layer.direction, light, layer.surface, false);
                }
            } else {
                for (int side = 0; side < 6; side++) {
                    int adjacent = neighbor(i, side);
                    if (visible(i, side, adjacent)) emit(i, side, adjacent, model.cube[side], false);
                }
            }
        }
        int count = opaque.size() / WORDS;
        opaque.addAll(translucent);
        return new Data(opaque.toIntArray(), count, children, canopy);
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
            if (!state.getFluidState().isEmpty()) type |= FLUID;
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

    private void emit(int index, int direction, int neighbor, Surface surface, boolean liquid) {
        var into = surface.translucent ? translucent : opaque;
        int light = Math.max(Mapper.getLightId(blocks[neighbor]) >> 4, surface.emission) << 4
                | (Mapper.getLightId(blocks[neighbor]) & 15);
        boolean smooth = (fullResolution || surface.leaves()) && direction < 6 && into == opaque && !liquid;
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
        into.add(index | (direction << 15) | (liquid && surface.translucent ? 1 << 18 : 0) | surface.flags);
        into.add((surface.tint & 0xffffff) | (light << 24));
        into.add(surface.slot);
        into.add(surface.uv);
        into.add((int) corners);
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
        if (state.getRenderShape() == RenderShape.INVISIBLE) return new Model(null, null, liquid);

        var model = manager.getBlockStateModelSet().get(state);
        var parts = new ArrayList<BlockStateModelPart>();
        model.collectParts(new SingleThreadedRandomSource(42L), parts);
        var sources = client.getBlockColors().getTintSources(state);
        var context = new TintContext(state, biome);
        boolean leaves = state.is(BlockTags.LEAVES);
        boolean plant = crossedPlant(state);
        var cube = new Surface[6];
        var layers = new ArrayList<Layer>();
        for (int face = 0; face <= 6; face++) {
            for (var part : parts) {
                for (var quad : part.getQuads(face < 6 ? DIRECTIONS[face] : null)) {
                    var info = quad.materialInfo();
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
        return new Model(cube, leaves || plant || layers.isEmpty() ? null : layers.toArray(Layer[]::new), liquid);
    }

    private Surface surface(BlockState state, int tint, TextureAtlasSprite sprite, ChunkSectionLayer layer,
                            boolean leaves, BakedQuad quad) {
        boolean blend = layer == ChunkSectionLayer.TRANSLUCENT && !leaves;
        int material = materials == null ? 0 : materials.getOrDefault(state, 0);
        int slot = descriptors.computeIfAbsent(new ModelKey(Block.getId(state), material, blend, quad),
                key -> table.append(key.modelId, key.material, key.translucent, key.quad));
        int flags = (Math.min(2047, sprite.contents().width()) << 19)
                | (layer == ChunkSectionLayer.CUTOUT || leaves ? 1 << 30 : 0) | (leaves ? 1 << 31 : 0);
        int emission = Math.max(state.getLightEmission(), quad == null ? 0 : quad.materialInfo().lightEmission());
        return new Surface(tint, slot, Gl41ModelTable.uv(sprite.getU(.5f), sprite.getV(.5f)), flags,
                Math.clamp(emission, 0, 15), blend);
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
