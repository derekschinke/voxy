package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.mixin.minecraft.AccessorBlockBehaviour;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.other.Mapper;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;

import static me.cortex.voxy.client.core.model.IModelStore.MODEL_SIZE;
import static org.lwjgl.opengl.ARBDirectStateAccess.nglTextureSubImage2D;
import static org.lwjgl.opengl.GL11.*;

//Manages the storage and updating of model states, textures and colours

//Also has a fast long[] based metadata lookup for when the terrain mesher needs to look up the face occlusion data

//TODO: support more than 65535 states, what should actually happen is a blockstate is registered, the model data is generated, then compared
// to all other models already loaded, if it is a duplicate, create a mapping from the id to the already loaded id, this will help with meshing aswell
// as leaves and such will be able to be merged



//TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
// this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
public class ModelFactory {
    public static final int MODEL_TEXTURE_SIZE = 16;
    public static final int LAYERS = Integer.numberOfTrailingZeros(MODEL_TEXTURE_SIZE);

    // Keep modded fluids in the minecraft:water tag eligible for water rendering.
    private static final TagKey<Fluid> WATER_TAG = TagKey.create(Registries.FLUID, Identifier.withDefaultNamespace("water"));

    // Equal projections do not imply equal materials. The GPU reads a single material,
    // emission and lighting policy per model, as does the mesher for face culling.
    record Material(int shaderId, int emission, ChunkSectionLayer layer,
                    boolean shaded, boolean ambientOcclusion, boolean smoothLighting, boolean darkened,
                    boolean shadeAdjacent, boolean fluidOverlay, boolean cutoutLeaves, boolean forceOpaque,
                    boolean cullsSame, int visibleAgainstSelf, boolean tinted, @Nullable Block biomeSource,
                    @Nullable Block animatedFluid, float alphaCutoff, float alphaBias) {}

    record ModelEntry(ColourDepthTextureData down, ColourDepthTextureData up, ColourDepthTextureData north,
                      ColourDepthTextureData south, ColourDepthTextureData west, ColourDepthTextureData east,
                      int fluidBlockStateId, int tintingColour, Material material) {
        ModelEntry(ColourDepthTextureData[] textures, int fluidBlockStateId, int tintingColour, Material material) {
            this(textures[0], textures[1], textures[2], textures[3], textures[4], textures[5],
                    fluidBlockStateId, tintingColour, material);
        }
    }

    private final Biome DEFAULT_BIOME = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME).getValue(Biomes.PLAINS);

    public final SoftwareModelTextureBakery bakery2;
    private final long bakeScratchBuffer = MemoryUtil.nmemAlloc(MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*8*6);


    //Model data might also contain a constant colour if the colour resolver produces a constant colour, this saves space in the
    // section buffer reverse indexing

    //model data also contains if a face should be randomly rotated,flipped etc to get rid of moire effect
    // this would be done in the fragment shader

    //The Meta-cache contains critical information needed for meshing, colour provider bit, per-face = is empty, has alpha, is solid, full width, full height
    // alpha means that some pixels have alpha values and belong in the translucent rendering layer,
    // is empty means that the face is air/shouldent be rendered as there is nothing there
    // is solid means that every pixel is fully opaque
    // full width, height, is if the blockmodel dimentions occupy a full block, e.g. comparator, some faces do some dont and some only in a specific axis

    //FIXME: the issue is e.g. leaves are translucent but the alpha value is used to colour the leaves, so a block can have alpha but still be only made up of transparent or opaque pixels
    // will need to find a way to send this info to the shader via the material, if it is in the opaque phase render as transparent with blending shiz

    //TODO: ADD an occlusion mask that can be queried (16x16 pixels takes up 4 longs) this mask shows what pixels are exactly occluded at the edge of the block
    // so that full block occlusion can work nicely


    //TODO: what might work maybe, is that all the transparent pixels should be set to the average of the other pixels
    // that way the block is always "fully occluding" (if the block model doesnt cover the entire thing), maybe
    // this has some issues with quad merging
    //TODO: ACTUALLY, full out all the transparent pixels that are _within_ the bounding box of the model
    // this will mean that when quad merging and rendering, the transparent pixels of the block where there shouldent be
    // might still work???

    // this has an issue with scaffolding i believe tho, so maybe make it a probability to render??? idk
    private final long[] metadataCache;
    //Per model and face, how far the face plane lies inside the block from the face's own side, in 64ths of a block.
    // RenderDataFactory sorts translucent quads far to near by it
    private final byte[] faceDepthCache;
    private final int[] fluidStateLUT;

    //Provides a map from id -> model id as multiple ids might have the same internal model id
    private final int[] idMappings;
    private final Object2IntOpenHashMap<ModelEntry> modelTexture2id = new Object2IntOpenHashMap<>();

    //Contains the set of all block ids that are currently inflight/being baked
    // this is required due to "async" nature of gpu feedback
    private final IntOpenHashSet blockStatesInFlight = new IntOpenHashSet();
    private final ReentrantLock blockStatesInFlightLock = new ReentrantLock();

    private final List<Biome> biomes = new ArrayList<>();
    public final int waterBlendRadius;
    private final AtomicReferenceArray<int[]> waterTints = new AtomicReferenceArray<>(1 << 16);
    private final List<Pair<Integer, BlockState>> modelsRequiringBiomeColours = new ArrayList<>();
    //-Dvoxy.debugBiomeTint=true prints the per-biome tint row of every fluid, so the
    //biome id to colour mapping can be checked in game for a shifted row.
    private static final boolean DEBUG_BIOME_TINT = Boolean.getBoolean("voxy.debugBiomeTint");

    private static final ObjectSet<BlockState> LOGGED_SELF_CULLING_WARNING = new ObjectOpenHashSet<>();

    private final Mapper mapper;
    private final IModelStore storage;

    //Read once, as Sodium's BlockRenderer does: changing the option calls LevelExtractor.allChanged, which recreates
    // Voxy's renderer and this factory with it, so every model is baked with the value in use
    private final boolean cutoutLeaves = Minecraft.getInstance().options.cutoutLeaves().get();

    private final ConcurrentLinkedDeque<BlockBake> bakeQueue = new ConcurrentLinkedDeque<>();

    //A baked fluid texture holds one frame of its animated sprite, so it would look
    //dead next to the near water. Every fluid model that uses an animated sprite is
    //kept here and re-baked when the frame of that sprite changes.
    private final List<AnimatedFluid> animatedFluids = new ArrayList<>();
    //The animation of each animated fluid sprite, empty for a static one. It belongs to this factory and its atlas
    // copy: a static map outlived the factory, so after F3+T or a pack change the next factory wrote frames at the
    // old atlas position and skipped the first bake when the old uploaded frame matched the current one
    private final Map<Identifier, Optional<FluidAnimation>> fluidAnimationsBySprite = new HashMap<>();
    //The client tick the render thread last saw; read by the bake thread.
    private volatile long clientTick;

    //tintBitInjectionMask is the one the first bake passed to MipGen.putTextures, so a re-bake writes the same tint bits
    private record AnimatedFluid(int modelId, BlockState state, boolean darkened,
                                 ColourDepthTextureData[] textureData, int tintBitInjectionMask,
                                 FluidAnimation animation) {}

    private final ConcurrentLinkedDeque<ResultUploader> uploadResults = new ConcurrentLinkedDeque<>();

    private volatile Object2IntMap<BlockState> customBlockStateIdMapping;

    /** Keep the upstream OpenGL constructor descriptor for existing integrations. */
    public ModelFactory(Mapper mapper, ModelStore storage) {
        this(mapper, (IModelStore) storage);
    }

    //TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
    // this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
    public ModelFactory(Mapper mapper, IModelStore storage) {
        this.mapper = mapper;
        this.storage = storage;
        // Minecraft rebuilds the renderer when Biome Blend changes. Every worker uses the same radius.
        this.waterBlendRadius = Minecraft.getInstance().options.biomeBlendRadius().get();
        this.bakery2 = new SoftwareModelTextureBakery();
        this.bakery2.setupTexture(this.cutoutLeaves && storage.needsWholeLeafMip());

        this.metadataCache = new long[1<<16];
        this.faceDepthCache = new byte[6<<16];
        this.fluidStateLUT = new int[1<<16];
        this.idMappings = new int[1<<20];//Max of 1 million blockstates mapping to 65k model states
        Arrays.fill(this.idMappings, -1);
        Arrays.fill(this.fluidStateLUT, -1);

        this.modelTexture2id.defaultReturnValue(-1);
        this.addEntry(0);//Add air as the first entry
    }

    public void setCustomBlockStateMapping(Object2IntMap<BlockState> mapping) {
        this.customBlockStateIdMapping = mapping;
    }

    static record BlockBake(int blockId, BlockState state) {
        // Called under the in-flight lock. A bake may have completed while
        // addEntry resolved the fluid, so recheck before reserving a slot.
        static boolean reserve(int blockId, int[] mappings, IntOpenHashSet inFlight) {
            return mappings[blockId] == -1 && inFlight.add(blockId);
        }
    }

    public boolean addEntry(int blockId) {
        if (this.idMappings[blockId] != -1) {
            return false;
        }



        var blockState = this.mapper.getBlockStateFromBlockId(blockId);
        if (blockState.getBlock() instanceof StairBlock sb) {
                /*
                if (sb.baseState.hasProperty(BlockStateProperties.WATERLOGGED)) {
                    blockState = sb.baseState.setValue(BlockStateProperties.WATERLOGGED, blockState.getValue(BlockStateProperties.WATERLOGGED));
                } else {
                    blockState = sb.baseState;
                }*/
            blockState = sb.baseState.getBlock().withPropertiesOf(blockState);
        }

        //We do this first so that it is always guarenteed that fluid models are ordered before the block models

        //Before we enqueue the baking of this blockstate, we must check if it has a fluid state associated with it
        // if it does, we must ensure that it is (effectivly) baked BEFORE we bake this blockstate
        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            if (this.idMappings[fluidStateId] == -1) {
                //Dont have to check for inflight as that is done recursively :p

                //This is a hack but does work :tm: due to how the download stream is setup
                // it should enforce that the fluid state is processed before our blockstate
                addEntry(fluidStateId);
            }
        }

        // Reserve and enqueue together to keep fluid bakes ahead of dependent blocks.
        this.blockStatesInFlightLock.lock();
        try {
            if (!BlockBake.reserve(blockId, this.idMappings, this.blockStatesInFlight)) {
                return false;
            }
            this.bakeQueue.add(new BlockBake(blockId, blockState));
            return true;

        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    private boolean processModelResult() {
        var bake = this.bakeQueue.poll();
        if (bake == null) return false;
        ColourDepthTextureData[] textureData = new ColourDepthTextureData[6];

        int flags = this.bakery2.renderToOutput(bake.state, this.bakeScratchBuffer);


        for (int face = 0; face < 6; face++) {//Create texture data
            textureData[face] = readBakedFace(this.bakeScratchBuffer, face);
        }


        boolean hasDarkenedTextures = (flags&2)!=0;
        boolean isShaded = (flags&1)!=0;
        boolean usesAmbientOcclusion = (flags&SoftwareModelTextureBakery.USES_AMBIENT_OCCLUSION)!=0;
        ChunkSectionLayer layer = null;
        if (layer==null && (flags&4)!=0) {
            //we do an extra check here to be sure texture is translucent

            //A model whose translucent-layer quads show stays translucent even when every texel it draws is fully
            // opaque. Glass and panes are like that: in the solid layer their faces were drawn opaque wherever the
            // border texels of the glass landed, a pattern of bright lines from far away, where loaded chunks show
            // faint glass
            boolean anyTranslucent = (flags&SoftwareModelTextureBakery.TRANSLUCENT_LAYER_SHOWS)!=0;
            for (var face : textureData) {
                if (anyTranslucent) break;
                anyTranslucent|=TextureUtils.hasTranslucentPixel(face);
            }
            if (anyTranslucent) {
                layer = ChunkSectionLayer.TRANSLUCENT;
            } else {
                boolean solid = true;
                for (var face : textureData) {
                    solid&=TextureUtils.isSolidWhereDrawn(face);
                    if (!solid) break;
                }
                if (solid) {
                    layer = ChunkSectionLayer.SOLID;
                } else {
                    layer = ChunkSectionLayer.CUTOUT;
                }
            }
        }
        if (layer==null && (flags&8)!=0) {
            layer = ChunkSectionLayer.CUTOUT;
        }
        boolean leaves = bake.state.is(BlockTags.LEAVES);
        if (leaves) {
            // The bakery keeps the sprite's alpha even when it writes every texel to the stencil.
            layer = this.cutoutLeaves && this.storage.supportsCutoutLeaves()
                    ? ChunkSectionLayer.CUTOUT : ChunkSectionLayer.SOLID;
        }
        if (layer == null) {
            layer = ChunkSectionLayer.SOLID;
        }


        //Only a model that culls itself on all six sides is marked to hide its faces next to an equal block
        // (ModelQueries.cullsSame). Panes and iron bars do so only when they connect on all four sides; a straight
        // pane wall never hides the faces between its panes. Between two such equal blocks, Sodium leaves out only the
        // quads whose cullface is the shared face; a quad without a cullface is always drawn. Two kinds of such quads
        // show at LOD range, and a face that has them is also meshed there (ModelQueries.faceShowsNextToEqualBlock):
        // - pixels deeper than 1/16 inside the block, like the glass sheet that a connected pane shows to its neighbour
        // - quads that lie on the face itself: the top and bottom edges of panes and iron bars connected on all four
        //   sides, which loaded chunks draw between stacked ones, as at the crossings of pane walls and inside a block
        //   of panes or bars
        //Such a face is baked without the quads whose cullface is that face, such as the 2 pixel edge at the end of a
        // connected pane's arm. Sodium also leaves those quads out next to a block with a full occluding face and next to
        // two blocks in BlockTags.BARS, but draws them next to glass, ice, slime, walls and panes of another colour;
        // there the face lacks them.
        //Quads without a cullface that lie inside the block and that the first bake hides, such as the inner cube of
        // slime and honey, are left out: those blocks keep one flat picture per face. Solid-layer models are left out:
        // no vanilla solid-layer block that culls itself has quads without a cullface on its faces.
        boolean[] facesShowNextToEqualBlock = new boolean[6];
        if (!leaves && layer != ChunkSectionLayer.SOLID && !(bake.state.getBlock() instanceof LiquidBlock) && cullsItselfOnAllSides(bake.state)) {
            var deepestDepths = computeModelDepth(textureData, TextureUtils.WRITE_CHECK_ALPHA, TextureUtils.DEPTH_MODE_MAX);
            for (int face = 0; face < 6; face++) {
                boolean hasDeepPixels = deepestDepths[face] > DEEP_PIXEL_DEPTH;
                //The second bake drops the face's colours per mip level, which belong to the face as first baked
                int[] mipColoursOfFirstBake = this.bakery2.getSpriteMipColours()[face];
                this.bakery2.renderFaceWithoutItsCullfaceQuads(bake.state, face, this.bakeScratchBuffer);
                var faceWithoutCullfaceQuads = readBakedFace(this.bakeScratchBuffer, face);
                boolean hasQuadsWithoutCullface = TextureUtils.getWrittenPixelCount(faceWithoutCullfaceQuads, TextureUtils.WRITE_CHECK_ALPHA) != 0;
                boolean quadsWithoutCullfaceLieOnFace = hasQuadsWithoutCullface
                        && TextureUtils.computeDepth(faceWithoutCullfaceQuads, TextureUtils.DEPTH_MODE_MAX, TextureUtils.WRITE_CHECK_ALPHA) < ON_FACE_DEPTH;
                facesShowNextToEqualBlock[face] = hasDeepPixels || quadsWithoutCullfaceLieOnFace;
                if (facesShowNextToEqualBlock[face] && hasQuadsWithoutCullface) {
                    textureData[face] = faceWithoutCullfaceQuads;
                } else {
                    this.bakery2.getSpriteMipColours()[face] = mipColoursOfFirstBake;
                }
            }
        }

        var bakeResult = this.processTextureBakeResult(bake.blockId, bake.state, textureData, isShaded, usesAmbientOcclusion,
                hasDarkenedTextures, layer, facesShowNextToEqualBlock);
        if (bakeResult!=null) {
            this.uploadResults.add(bakeResult);
        }
        return !this.bakeQueue.isEmpty();
    }

    private final ConcurrentLinkedDeque<Mapper.BiomeEntry> biomeQueue = new ConcurrentLinkedDeque<>();
    public void addBiome(Mapper.BiomeEntry biome) {
        this.biomeQueue.add(biome);
    }

    public boolean processAllThings() {
        this.processFluidAnimations();
        var biomeEntry = this.biomeQueue.poll();
        while (biomeEntry != null) {
            var biomeRegistry = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME);
            var mcbiomeEntry = biomeRegistry.get(Identifier.parse(biomeEntry.biome));
            if (!mcbiomeEntry.isPresent()) {
                Logger.warn("Could not find biome: " + biomeEntry.biome + " using default");
            }
            var res = this.addBiome0(biomeEntry.id, mcbiomeEntry.isPresent()?mcbiomeEntry.orElseThrow().value():DEFAULT_BIOME);
            if (res != null) {
                this.uploadResults.add(res);
            }
            biomeEntry = this.biomeQueue.poll();
        }

        while (this.processModelResult());
        return this.pendingBakes() != 0 || !this.bakeQueue.isEmpty() || !this.biomeQueue.isEmpty();
    }

    public void processUploads() {
        this.processUploads(null);
    }

    private boolean deferredUploads;

    boolean hasDeferredUploads() {
        return this.deferredUploads;
    }

    void processUploads(java.util.function.BooleanSupplier allowUpload) {
        this.deferredUploads = drainUploads(this.uploadResults, this.storage, allowUpload);
    }

    /** True when the next queued item must wait for a fresh staging batch. */
    static boolean drainUploads(ConcurrentLinkedDeque<ResultUploader> queue, IModelStore storage,
                                java.util.function.BooleanSupplier allowUpload) {
        // A single consumer drains this FIFO. Keep ownership with the queue
        // until all parts of the next upload can fit the same recording.
        var upload = queue.peek();
        if (upload == null) return false;
        if ((allowUpload != null && !allowUpload.getAsBoolean()) || !upload.canStage(storage)) return true;

        storage.beginTextureUploads();
        try {
            do {
                queue.removeFirst();
                try {
                    upload.upload(storage);
                } finally {
                    upload.free();
                }
                // A producer can keep refilling the queue during capture.
                upload = queue.peek();
            } while (upload != null && (allowUpload == null || allowUpload.getAsBoolean()) && upload.canStage(storage));
        } finally {
            storage.endTextureUploads();
        }
        storage.finishUploads();
        return upload != null;
    }

    interface ResultUploader {
        boolean canStage(IModelStore store);
        void upload(IModelStore store);
        void free();
    }

    private static final class ModelBakeResultUpload implements ResultUploader {
        private final MemoryBuffer model = new MemoryBuffer(MODEL_SIZE).zero();
        private final MemoryBuffer texture = new MemoryBuffer((2L*3*computeSizeWithMips(MODEL_TEXTURE_SIZE))*4);

        public int modelId = -1;

        public int biomeUploadIndex = -1;
        public @Nullable MemoryBuffer biomeUpload;

        public boolean canStage(IModelStore store) {
            return store.canStageModel(true, this.biomeUpload == null ? 0 : this.biomeUpload.size);
        }

        public void upload(IModelStore store) {//Uploads and resets for reuse
            store.uploadModelData(this.modelId, this.model, this.biomeUploadIndex, this.biomeUpload, this.texture);
            this.modelId = -1;
        }

        public void free() {
            this.model.free();
            this.texture.free();
            if (this.biomeUpload != null) {
                this.biomeUpload.free();
            }
        }
    }

    //-1 keeps the baked alpha; read once at startup
    private static final int FLUID_ALPHA_OVERRIDE = Math.clamp(Integer.getInteger("voxy.debugWaterAlpha", -1), -1, 255);
    private static final java.util.concurrent.atomic.AtomicBoolean FLUID_ALPHA_LOGGED = new java.util.concurrent.atomic.AtomicBoolean();

    private ModelBakeResultUpload processTextureBakeResult(int blockId, BlockState blockState, ColourDepthTextureData[] textureData, boolean isShaded, boolean usesAmbientOcclusion, boolean darkenedTinting, ChunkSectionLayer layer, boolean[] facesShowNextToEqualBlock) {
        if (this.idMappings[blockId] != -1) {
            //This should be impossible to reach as it means that multiple bakes for the same blockId happened and where inflight at the same time!
            throw new IllegalStateException("Block id already added: " + blockId + " for state: " + blockState);
        }

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.contains(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();

        //TODO: add thing for `blockState.hasEmissiveLighting()` and `blockState.getLuminance()`

        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        int modelId = -1;


        int clientFluidStateId = -1;

        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            clientFluidStateId = this.idMappings[fluidStateId];
            if (clientFluidStateId == -1) {
                throw new IllegalStateException("Block has a fluid state but fluid state is not already baked!!!");
            }
        }

        var tintSources = getTintSources(blockState);

        boolean isBiomeColourDependent = false;
        if (tintSources != null) {
            isBiomeColourDependent = isBiomeDependentColour(tintSources, blockState);
        }

        var mapping = this.customBlockStateIdMapping;
        // A stair can use its base block's projection and still have its own pack material.
        var original = this.mapper.getBlockStateFromBlockId(blockId);
        int shaderId = mapping == null ? 0 : mapping.getOrDefault(original, mapping.getOrDefault(blockState, 0));
        boolean cutoutLeaves = layer == ChunkSectionLayer.CUTOUT && blockState.is(BlockTags.LEAVES);
        boolean cullsSame = cutoutLeaves || cullsItselfOnAllSides(blockState);
        boolean hasShadeBrightnessBelowOne = ((AccessorBlockBehaviour) blockState.getBlock())
                .voxy$getShadeBrightness(blockState, EmptyBlockGetter.INSTANCE, BlockPos.ZERO) < 1.0f;
        boolean usesSmoothLighting = isFluid ? blockState.getFluidState().is(WATER_TAG)
                : usesAmbientOcclusion && blockState.getLightEmission() == 0;
        int visibleAgainstSelf = 0;
        for (int i = 0; i < facesShowNextToEqualBlock.length; i++) {
            if (facesShowNextToEqualBlock[i]) visibleAgainstSelf |= 1 << i;
        }
        var material = new Material(shaderId, getBlockLightEmission(blockState), layer, isShaded,
                usesAmbientOcclusion, usesSmoothLighting, darkenedTinting, hasShadeBrightnessBelowOne,
                FluidRenderingRegistry.isBlockTransparent(blockState.getBlock()), cutoutLeaves,
                layer == ChunkSectionLayer.SOLID && ModelBlockRenderer.forceOpaque(this.cutoutLeaves, blockState),
                cullsSame, visibleAgainstSelf, tintSources != null,
                isBiomeColourDependent ? blockState.getBlock() : null, isFluid ? blockState.getBlock() : null,
                this.bakery2.getAlphaCoverageCutoff(), this.bakery2.getAlphaCutoffBias());
        int tint = isBiomeColourDependent || tintSources == null ? -1
                : captureColourConstant(tintSources, blockState, DEFAULT_BIOME) | 0xFF000000;
        ModelEntry entry;
        {//Deduplicate same entries
            entry = new ModelEntry(textureData, clientFluidStateId, tint, material);
            int possibleDuplicate = this.modelTexture2id.getInt(entry);
            if (possibleDuplicate != -1) {//Duplicate found
                this.idMappings[blockId] = possibleDuplicate;
                modelId = possibleDuplicate;
                //Remove from flight
                this.blockStatesInFlightLock.lock();
                if (!this.blockStatesInFlight.remove(blockId)) {
                    this.blockStatesInFlightLock.unlock();
                    throw new IllegalStateException();
                }
                this.blockStatesInFlightLock.unlock();
                return null;
            } else {//Not a duplicate so create a new entry
                modelId = this.modelTexture2id.size();
                if (modelId >= this.metadataCache.length) {
                    throw new IllegalStateException("Model atlas exhausted at " + modelId + " while baking " + original);
                }
                if (tintSources != null && (isBiomeColourDependent || (clientFluidStateId >= 0
                        && ModelQueries.isBiomeColoured(this.getModelMetadataFromClientId(clientFluidStateId))))) {
                    IModelStore.checkColourCapacity(this.modelsRequiringBiomeColours.size() + 1, this.biomes.size());
                }
                this.modelTexture2id.put(entry, modelId);
                // Fluid rebakes and debug alpha overrides mutate colour arrays. Keep
                // the six images in the deduplication table immutable.
                if (isFluid) textureData = Arrays.stream(textureData)
                        .map(ColourDepthTextureData::clone).toArray(ColourDepthTextureData[]::new);
            }
        }

        if (isFluid) {
            this.fluidStateLUT[modelId] = modelId;
        } else if (clientFluidStateId != -1) {
            this.fluidStateLUT[modelId] = clientFluidStateId;
        }


        int checkMode = layer==ChunkSectionLayer.SOLID?TextureUtils.WRITE_CHECK_STENCIL:TextureUtils.WRITE_CHECK_ALPHA;




        ModelBakeResultUpload uploadResult = new ModelBakeResultUpload();
        uploadResult.modelId = modelId;
        long uploadPtr = uploadResult.model.address;

        //TODO: implement;
        // TODO: if it has a constant colour instead... idk why (apparently for things like spruce leaves)?? but premultiply the texture data by the constant colour

        //If it contains fluid but isnt a fluid
        if ((!isFluid) && (!blockState.getFluidState().isEmpty()) && clientFluidStateId != -1) {

            //Or it with the fluid state biome dependency
            isBiomeColourDependent |= ModelQueries.isBiomeColoured(this.getModelMetadataFromClientId(clientFluidStateId));
        }



        //TODO: special case stuff like vines and glow lichen, where it can be represented by a single double sided quad
        // since that would help alot with perf of lots of vines, can be done by having one of the faces just not exist and the other be in no occlusion mode

        var depths = computeModelDepth(textureData, checkMode, layer!=ChunkSectionLayer.SOLID?TextureUtils.DEPTH_MODE_MIN:TextureUtils.DEPTH_MODE_AVG);

        //TODO: THIS, note this can be tested for in 2 ways, re render the model with quad culling disabled and see if the result
        // is the same, (if yes then needs double sided quads)
        // another way to test it is if e.g. up and down havent got anything rendered but the sides do (e.g. all plants etc)
        boolean needsDoubleSidedQuads = (depths[0] < -0.1 && depths[1] < -0.1) || (depths[2] < -0.1 && depths[3] < -0.1) || (depths[4] < -0.1 && depths[5] < -0.1);


        //Each face gets 1 byte, with the top 2 bytes being for whatever
        long metadata = 0;
        metadata |= isBiomeColourDependent?1:0;
        metadata |= layer == ChunkSectionLayer.TRANSLUCENT?2:0;
        metadata |= needsDoubleSidedQuads?4:0;
        metadata |= ((!isFluid) && !blockState.getFluidState().isEmpty())?8:0;//Has a fluid state accosiacted with it and is not itself a fluid
        metadata |= isFluid?16:0;//Is a fluid

        metadata |= cullsSame?32:0;

        boolean fullyOpaque = true;

        //TODO: FIXME faces that have the same "alignment depth" e.g. (sizes[0]+sizes[1])~=1 can be merged into a double faced single quad

        //TODO: add a bunch of control config options for overriding/setting options of metadata for each face of each type
        int injectTintBitMask = 0;
        int alphaTestedFaceMask = 0;
        for (int face = 5; face != -1; face--) {//In reverse order to make indexing into the metadata long easier
            long faceUploadPtr = uploadPtr + 4L * face;//Each face gets 4 bytes worth of data
            metadata <<= 8;
            float offset = depths[face];
            if (offset < -0.1) {//Face is empty, so ignore
                metadata |= 0xFF;//Mark the face as non-existent
                this.faceDepthCache[modelId*6+face] = 0;
                //Set to -1 as safepoint
                MemoryUtil.memPutInt(faceUploadPtr, -1);

                fullyOpaque = false;
                continue;
            }
            var faceSize = TextureUtils.computeBounds(textureData[face], checkMode);
            int writeCount = TextureUtils.getWrittenPixelCount(textureData[face], checkMode);

            boolean faceCoversFullBlock = faceSize[0] == 0 && faceSize[2] == 0 &&
                    faceSize[1] == (MODEL_TEXTURE_SIZE-1) && faceSize[3] == (MODEL_TEXTURE_SIZE-1);

            //TODO: use faceSize and the depths to compute if mesh can be correctly rendered

            metadata |= faceCoversFullBlock?2:0;

            //TODO: add alot of config options for the following
            boolean occludesFace = true;
            occludesFace &= layer != ChunkSectionLayer.TRANSLUCENT;//If its translucent, it doesnt occlude
            //A fluid occludes nothing, as in vanilla. The LOD draws its surface below the top of its cell (the surface
            // drop in lod/fluid.glsl), so a stone face culled against lava left an open band above the lava at a pool rim
            occludesFace &= !isFluid;
            // Even dense leaves can reveal a branch through a few transparent texels.
            occludesFace &= !cutoutLeaves;

            //TODO: make this an option, basicly if the face is really close, it occludes otherwise it doesnt
            occludesFace &= offset < 0.1;//If the face is rendered far away from the other face, then it doesnt occlude

            if (occludesFace) {
                occludesFace &= ((float)writeCount)/(MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE) > 0.9;// only occlude if the face covers more than 90% of the face
            }
            metadata |= occludesFace?1:0;
            fullyOpaque &= occludesFace;



            boolean canBeOccluded = true;
            //TODO: make this an option on how far/close
            canBeOccluded &= offset < 0.3;//If the face is rendered far away from the other face, then it cant be occluded

            metadata |= canBeOccluded?4:0;

            //Only a face set back from the block border takes the light of its own block. A flat face, translucent ones
            // included (ice, honey, slime, stained glass), takes the light of the block it looks into, as Sodium lights
            // it. Its own cell holds less light: ice and honey tops came out about 10 luma darker than loaded chunks
            metadata |= (offset > 0.01)?0b1000:0;

            //Sodium draws some of the face's quads even against an equal neighbour, see processModelResult
            metadata |= facesShowNextToEqualBlock[face]?0b10000:0;



            if (MODEL_TEXTURE_SIZE-1 != 15) {
                //Scale face size from 0->this.modelTextureSize-1 to 0->15
                for (int i = 0; i < 4; i++) {
                    faceSize[i] = Math.round((((float) faceSize[i]) / (MODEL_TEXTURE_SIZE - 1)) * 15);
                }
            }

            int faceModelData = 0;
            faceModelData |= faceSize[0] | (faceSize[1]<<4) | (faceSize[2]<<8) | (faceSize[3]<<12);
            //Change the scale from 0->1 (ends inclusive)
            // this is cursed also warning stuff at 63 (i.e half a pixel from the end will be clamped to the end)
            int enc = Math.round(offset*64);
            faceModelData |= Math.min(enc,62)<<16;
            this.faceDepthCache[modelId*6+face] = (byte) Math.max(0, Math.min(enc, 62));
            //Still have 11 bits free

            //Stuff like fences are solid, however they have extra side piece that mean it needs to have discard on
            int area = (faceSize[1]-faceSize[0]+1) * (faceSize[3]-faceSize[2]+1);
            boolean needsAlphaDiscard = ((float)writeCount)/area<0.9;//If the amount of area covered by written pixels is less than a threashold, disable discard as its not needed

            needsAlphaDiscard |= layer != ChunkSectionLayer.SOLID;
            needsAlphaDiscard &= layer != ChunkSectionLayer.TRANSLUCENT;//Translucent doesnt have alpha discard
            faceModelData |= needsAlphaDiscard?1<<22:0;

            boolean alphaDiscardOnMergedQuads = (!faceCoversFullBlock)&&layer != ChunkSectionLayer.TRANSLUCENT;
            faceModelData |= alphaDiscardOnMergedQuads?1<<23:0;//Alpha discard override, translucency doesnt have alpha discard

            //quads.frag drops a pixel of these faces where the mipped alpha is below one half, so their mip levels must
            // keep the share of the face that passes that test (MipGen.putTextures)
            if ((needsAlphaDiscard || alphaDiscardOnMergedQuads) && !isFluid) {
                alphaTestedFaceMask |= 1<<face;
            }

            //Bits 24,25 are tint metadata
            if (tintSources!=null) {//We have a tint
                int tintState = TextureUtils.computeFaceTint(textureData[face], checkMode);
                if (tintState == 2) {//Partial tint
                    faceModelData |= 1<<24;
                    injectTintBitMask |= 1<<face;
                } else if (tintState == 3) {//Full tint
                    faceModelData |= 2<<24;
                }
            }

            MemoryUtil.memPutInt(faceUploadPtr, faceModelData);
        }

        metadata |= fullyOpaque?(1L<<(48+6)):0;

        //Sodium's smooth lighting darkens a face that looks into a block whose shade brightness is below 1 (ice, slime,
        // leaves: BlockBehaviour.getShadeBrightness gives 0.2 for any full collision shape; glass and honey give 1).
        // Bit 59 is for blocks that are not fully opaque; a face that looks into an opaque block is culled. Leaves are
        // baked fully opaque, so they carry only bit 62, which the faces behind their holes read
        metadata |= (!fullyOpaque && hasShadeBrightnessBelowOne)?(1L<<(48+11)):0;
        metadata |= hasShadeBrightnessBelowOne?(1L<<(48+14)):0;

        boolean canBeCorrectlyRendered = true;//This represents if a model can be correctly (perfectly) represented
        // i.e. no gaps

        //block emission
        metadata |= ((long)material.emission())<<(48+7);

        //Sodium asks the Fabric API registry whether a fluid face against this block shows the overlay texture
        // (glass, ice, leaves), and leaves out the inward copy of such a face (RenderDataFactory.inwardCopyOfFace)
        metadata |= material.fluidOverlay()?(1L<<(48+12)):0;

        // A solid bake can hide faces behind gaps that Minecraft leaves open.
        // Cutout leaves already expose those faces through the ordinary mesh path.
        boolean hasHolesDrawnOpaque = false;
        if (layer == ChunkSectionLayer.SOLID && !material.forceOpaque()) {
            for (var face : textureData) {
                hasHolesDrawnOpaque |= TextureUtils.hasTransparentPixelWhereDrawn(face);
            }
        }
        metadata |= hasHolesDrawnOpaque?(1L<<(48+13)):0;

        if (cutoutLeaves) metadata |= ModelQueries.CUTOUT_LEAVES;
        this.metadataCache[modelId] = metadata;

        uploadPtr += 4*6;
        //Have 40 bytes free for remaining model data
        // todo: put in like the render layer type ig? along with colour resolver info
        int modelFlags = 0;
        modelFlags |= tintSources != null?1:0;
        modelFlags |= isBiomeColourDependent?2:0;//Basicly whether to use the next int as a colour or as a base index/id into a colour buffer for biome dependent colours
        modelFlags |= layer == ChunkSectionLayer.TRANSLUCENT?4:0;//Is translucent


        //TODO: THIS
        modelFlags |= isShaded?8:0;//model has AO and shade
        modelFlags |= isFluid?16:0;//fluid side faces need their geometry snapped to block boundaries
        modelFlags |= needsDoubleSidedQuads?32:0;//keep crossed/partial models when rejecting rear-facing quads
        //Whether Sodium lights the block smoothly, which is also when loaded chunks draw ambient occlusion on it: models
        // that turn ambient occlusion off (iron bars, panes, plants, rails, ladders) and blocks that give light have none.
        // Sodium lights water smoothly too and every other fluid flat (DefaultFluidRenderer), as the OpenGL port does
        // with its flag 32. The SSAO pass reads the flag (quad_util.glsl), so dense bar fields are not darkened by an
        // occlusion that loaded chunks never draw; water is translucent and never reaches that pass. The shade of the
        // block in front (computeAdjacentBlockShade) also applies only to models with the flag
        modelFlags |= usesSmoothLighting?64:0;
        modelFlags |= cutoutLeaves ? 128 : 0;
        // At grazing angles a pixel can cover a whole flower or grass face.
        if (!cutoutLeaves && layer == ChunkSectionLayer.CUTOUT && !isFluid && this.storage.needsWholeLeafMip()) {
            modelFlags |= 256;
        }

        //modelFlags |= blockRenderLayer == RenderLayer.getSolid()?0:1;// should discard alpha
        MemoryUtil.memPutInt(uploadPtr, modelFlags); uploadPtr += 4;

        //-Dvoxy.debugWaterAlpha=<0..255> forces the alpha of fluid pixels in the
        //baked model texture, which is where the 180 of water comes from. It is
        //here so a machine whose water looks solid can be told apart: if a low
        //value makes the water clear, blending works and the value is the cause;
        //if nothing changes, the blend is ignored by the driver.
        if (isFluid && FLUID_ALPHA_OVERRIDE >= 0) {
            for (var td : textureData) {
                int[] clr = td.colour();
                for (int i = 0; i < clr.length; i++) {
                    if ((clr[i] >>> 24) == 0) continue;//leave unwritten pixels alone
                    clr[i] = (clr[i] & 0x00FFFFFF) | (FLUID_ALPHA_OVERRIDE << 24);
                }
            }
            if (FLUID_ALPHA_LOGGED.compareAndSet(false, true)) {
                Logger.info("Voxy debug: fluid alpha forced to " + FLUID_ALPHA_OVERRIDE);
            }
        }

        if (isFluid && Boolean.getBoolean("voxy.debugFluid")) {
            int minA = 255, maxA = -1, written = 0;
            for (var td : textureData) {
                for (int i = 0; i < td.colour().length; i++) {
                    if ((td.depth()[i] & 0xFF) == 0) continue;
                    int a = td.colour()[i] >>> 24;
                    minA = Math.min(minA, a);
                    maxA = Math.max(maxA, a);
                    written++;
                }
            }
            Logger.info("Voxy fluid bake: " + blockState + " layer=" + layer
                    + " translucent=" + ((modelFlags & 4) != 0) + " fullyOpaque=" + fullyOpaque
                    + " writtenPixels=" + written + " alpha=" + minA + ".." + maxA
                    + " meta=0x" + Long.toHexString(metadata));
        }


        //Temporary override to always be non biome specific
        if (tintSources == null) {
            MemoryUtil.memPutInt(uploadPtr, -1);//Set the default to nothing so that its faster on the gpu
        } else if (!isBiomeColourDependent) {
            MemoryUtil.memPutInt(uploadPtr, entry.tintingColour);
        } else {
            //Populate the list of biomes for the model state
            int biomeIndex = this.modelsRequiringBiomeColours.size() * this.biomes.size();
            MemoryUtil.memPutInt(uploadPtr, biomeIndex);
            this.modelsRequiringBiomeColours.add(new Pair<>(modelId, blockState));
            if (!this.biomes.isEmpty()) {
                uploadResult.biomeUploadIndex = biomeIndex;
                long clrUploadPtr = (uploadResult.biomeUpload = new MemoryBuffer(4L * this.biomes.size())).address;
                this.writeBiomeColours(clrUploadPtr, modelId, tintSources, blockState);
            }
        }
        uploadPtr += 4;

        //have 32 bytes of free space after here

        if (isFluid) {
            this.registerFluidAnimation(modelId, blockState, darkenedTinting, textureData, injectTintBitMask);
        }

        MemoryUtil.memPutInt(uploadPtr, material.shaderId());
        uploadPtr += 4;

        //Note: if the layer isSolid then need to fill all the points in the texture where alpha == 0 with the average colour
        // of the surrounding blocks but only within the computed face size bounds

        //TODO callback to inject extra data into the model data


        var alphaTestedFaces = new MipGen.AlphaTestedFaces(alphaTestedFaceMask, this.bakery2.getAlphaCoverageCutoff(),
                this.bakery2.getAlphaCutoffBias(), cutoutLeaves);
        MipGen.putTextures(darkenedTinting, textureData, this.bakery2.getSpriteMipColours(), injectTintBitMask,
                alphaTestedFaces, uploadResult.texture);
        if (cutoutLeaves || ((modelFlags & 256) != 0 && !usesAmbientOcclusion)) {
            this.storage.prepareLeafMips(uploadResult.texture, this.bakery2.getSpriteMipColours());
        }

        //glGenerateTextureMipmap(this.textures.id);

        // Publish the complete CPU model before exposing the mapping to RenderDataFactory.
        this.storage.stageModelData(modelId, uploadResult.model, uploadResult.biomeUploadIndex,
                uploadResult.biomeUpload, uploadResult.texture);
        if (cutoutLeaves && this.storage.needsWholeLeafMip()) {
            this.storage.applyWholeLeafMip(uploadResult.model, this.bakery2.getSpriteMipColours());
        }

        //Set the mapping at the very end
        this.idMappings[blockId] = modelId;

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.remove(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();

        return uploadResult;
    }

    private void registerFluidAnimation(int modelId, BlockState state, boolean darkened, ColourDepthTextureData[] textureData,
                                        int tintBitInjectionMask) {
        if (this.bakery2.atlasTexels() == null) return;
        var sprite = Minecraft.getInstance().getModelManager()
                .getFluidStateModelSet()
                .get(state.getFluidState())
                .stillMaterial()
                .sprite();
        FluidAnimation animation = this.fluidAnimationsBySprite.computeIfAbsent(sprite.contents().name(),
                id -> Optional.ofNullable(FluidAnimation.load(sprite, this.bakery2.atlasWidth(), this.bakery2.atlasHeight())))
                .orElse(null);
        if (animation == null) return;//Static fluid texture, nothing to animate
        this.animatedFluids.add(new AnimatedFluid(modelId, state, darkened, textureData, tintBitInjectionMask, animation));
    }

    /**
     * Sets the client tick the fluids follow. Called from the render thread; the
     * bake thread does the work when it is unparked. Returns true when the tick
     * moved and there is something to animate.
     */
    public boolean setClientTick(long tick) {
        if (tick == this.clientTick) return false;
        this.clientTick = tick;
        return !this.animatedFluids.isEmpty();
    }

    //Runs on the bake thread. Writes the current frame of every animated fluid into
    //the CPU atlas copy and bakes that fluid's models again. The depth data does not
    //change with the frame, so the meshes stay valid and only the texture is uploaded.
    private void processFluidAnimations() {
        if (this.animatedFluids.isEmpty()) return;
        long tick = this.clientTick;
        List<FluidAnimation> handled = new ArrayList<>();
        for (var fluid : this.animatedFluids) {
            if (handled.contains(fluid.animation)) continue;
            handled.add(fluid.animation);
            int frame = fluid.animation.frameAt(tick);
            if (frame == fluid.animation.uploadedFrame()) continue;
            this.bakery2.setFluidFrame(fluid.animation, frame);
            for (var other : this.animatedFluids) {
                if (other.animation == fluid.animation) this.rebakeFluidTexture(other);
            }
            fluid.animation.setUploadedFrame(frame);
        }
    }

    private void rebakeFluidTexture(AnimatedFluid fluid) {
        this.bakery2.renderToOutput(fluid.state, this.bakeScratchBuffer);
        long ptr = this.bakeScratchBuffer;
        final int FACE_SIZE = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
        for (int face = 0; face < 6; face++) {
            long faceDataPtr = ptr + (FACE_SIZE * 4L) * face * 2;
            int[] colour = fluid.textureData[face].colour();
            for (int i = 0; i < FACE_SIZE; i++) {
                colour[i] = (int) MemoryUtil.memGetLong(faceDataPtr + i * 8L);
            }
        }
        var upload = new ModelTextureUpload(fluid.modelId, new MemoryBuffer((2L*3*computeSizeWithMips(MODEL_TEXTURE_SIZE))*4));
        //A fluid bake records no colours per mip level
        MipGen.putTextures(fluid.darkened, fluid.textureData, null, fluid.tintBitInjectionMask, MipGen.AlphaTestedFaces.NONE,
                upload.texture);
        this.uploadResults.add(upload);
    }

    private static final class ModelTextureUpload implements ResultUploader {
        private final int modelId;
        private final MemoryBuffer texture;

        private ModelTextureUpload(int modelId, MemoryBuffer texture) {
            this.modelId = modelId;
            this.texture = texture;
        }

        @Override
        public boolean canStage(IModelStore store) {
            return store.canStageModel(false, 0);
        }

        @Override
        public void upload(IModelStore store) {
            store.uploadModelTexture(this.modelId, this.texture);
        }

        @Override
        public void free() {
            this.texture.free();
        }
    }

    private static int getBlockLightEmission(BlockState state) {
        boolean isEmissive = state.emissiveRendering();
        if (isEmissive) {
            return 15;//full bright
        }
        return Math.clamp(state.getLightEmission(),0,15);
    }

    private static final class BiomeUploadResult implements ResultUploader {
        private final MemoryBuffer biomeColourBuffer;
        private final MemoryBuffer modelBiomeIndexPairs;
        private BiomeUploadResult(int biomes, int models) {
            this.biomeColourBuffer = new MemoryBuffer(biomes*models*4);
            this.modelBiomeIndexPairs = new MemoryBuffer(models*8);
        }

        public boolean canStage(IModelStore store) {
            return store.canStageBiome(this.biomeColourBuffer.size, Math.toIntExact(this.modelBiomeIndexPairs.size / 8));
        }

        public void upload(IModelStore store) {
            store.uploadBiomeData(this.biomeColourBuffer, this.modelBiomeIndexPairs);
        }

        public void free() {
            if (!this.biomeColourBuffer.isFreed()) {
                this.biomeColourBuffer.free();
                this.modelBiomeIndexPairs.free();
            }
        }
    }

    private BiomeUploadResult addBiome0(int id, Biome biome) {
        if (biome == null) {
            throw new IllegalStateException("Null biome");
        }
        for (int i = this.biomes.size(); i <= id; i++) {
            this.biomes.add(null);
        }
        var oldBiome = this.biomes.set(id, biome);

        if (oldBiome != null && oldBiome != biome) {
            throw new IllegalStateException("Biome was put in an id that was not null");
        }
        if (oldBiome == biome) {
            Logger.error("Biome added was a duplicate: " + id);
            return null;
        }

        if (this.modelsRequiringBiomeColours.isEmpty()) return null;

        IModelStore.checkColourCapacity(this.modelsRequiringBiomeColours.size(), this.biomes.size());
        var result = new BiomeUploadResult(this.biomes.size(), this.modelsRequiringBiomeColours.size());

        int i = 0;
        long modelUpPtr = result.modelBiomeIndexPairs.address;
        for (var entry : this.modelsRequiringBiomeColours) {
            var colourProvider = getTintSources(entry.right());
            if (colourProvider == null) {
                throw new IllegalStateException();
            }
            //Populate the list of biomes for the model state
            int biomeIndex = (i++) * this.biomes.size();
            MemoryUtil.memPutLong(modelUpPtr, Integer.toUnsignedLong(entry.left())|(Integer.toUnsignedLong(biomeIndex)<<32));modelUpPtr+=8;
            long clrUploadPtr = result.biomeColourBuffer.address + biomeIndex * 4L;
            this.writeBiomeColours(clrUploadPtr, entry.left(), colourProvider, entry.right());
            if (DEBUG_BIOME_TINT && entry.right().getBlock() instanceof LiquidBlock) {
                long ptr = result.biomeColourBuffer.address + biomeIndex * 4L;
                var parts = new StringBuilder();
                var registry = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME);
                for (int b = 0; b < this.biomes.size(); b++) {
                    var biomeE = this.biomes.get(b);
                    int c = MemoryUtil.memGetInt(ptr + 4L * b);
                    var key = biomeE == null ? null : registry.getKey(biomeE);
                    parts.append(' ').append(b).append('=')
                            .append(key == null ? "<unset>" : key.getPath())
                            .append(":0x").append(Integer.toHexString(c));
                }
                Logger.info("Voxy biome tint:" + entry.right() + parts);
            }
        }

        this.storage.stageBiomeData(result.biomeColourBuffer, result.modelBiomeIndexPairs);
        return result;
    }

    /** Mesh workers read immutable rows so a biome upload cannot change a blend halfway through a face. */
    public int[] getWaterTints(int modelId) {
        return this.waterTints.get(modelId);
    }

    private void writeBiomeColours(long address, int modelId, List<BlockTintSource> sources, BlockState state) {
        boolean water = this.waterBlendRadius > 0 && state.getBlock() instanceof LiquidBlock
                && state.getFluidState().is(WATER_TAG);
        int[] row = water ? new int[this.biomes.size()] : null;
        for (int i = 0; i < this.biomes.size(); i++) {
            int colour = this.biomeTintColour(sources, state, this.biomes.get(i));
            MemoryUtil.memPutInt(address + i * 4L, colour);
            if (water) row[i] = colour;
        }
        if (water) this.waterTints.set(modelId, row);
    }

    //The colour table is indexed by biome id, so one id is one slot. A biome id the
    //client has not seen yet leaves a null in this.biomes: give it the default biome's
    //colour, and give a tint source that answers -1 (no colour) the default too, rather
    //than letting the slot become black or white.
    private int biomeTintColour(List<BlockTintSource> tintSources, BlockState state, @Nullable Biome biome) {
        int colour = captureColourConstant(tintSources, state, biome == null ? this.DEFAULT_BIOME : biome);
        if (colour == -1) {
            colour = captureColourConstant(tintSources, state, this.DEFAULT_BIOME);
        }
        return colour | 0xFF000000;
    }

    private static List<BlockTintSource> getTintSources(BlockState block) {
        if (block.getBlock() instanceof LiquidBlock) {//If is pure fluid
            var tintSource = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(block.getFluidState()).tintSource();
            if (tintSource == null) return null;
            return List.of(tintSource);
        } else {
            var tints = Minecraft.getInstance().getBlockColors().getTintSources(block);
            if (tints.isEmpty()) return null;
            //TODO: check if all the elements inside the tint are null, if so return null
            return tints;
        }
    }

    //TODO: add a method to detect biome dependent colours (can do by detecting if getColor is ever called)
    // if it is, need to add it to a list and mark it as biome colour dependent or something then the shader
    // will either use the uint as an index or a direct colour multiplier
    private static int captureColourConstant(List<BlockTintSource> tintSources, BlockState state, Biome biome) {
        var getter = new BlockAndTintGetter() {

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return LevelLightEngine.EMPTY;
            }

            @Override
            public CardinalLighting cardinalLighting() {
                return CardinalLighting.DEFAULT;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                return colorResolver.getColor(biome, 0, 0);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinY() {
                return 0;
            }
        };
        for (var source : tintSources) {
            if (source != null) {
                //Multiple layer bs to do with flower beds
                int c = source.colorInWorld(state, getter, BlockPos.ZERO);
                if (c!=-1) return c;
            }
        }
        return -1;
    }

    private static boolean isBiomeDependentColour(List<BlockTintSource> tintSources, BlockState state) {
        boolean[] biomeDependent = new boolean[1];
        var getter = new BlockAndTintGetter() {

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return LevelLightEngine.EMPTY;
            }

            @Override
            public CardinalLighting cardinalLighting() {
                return CardinalLighting.DEFAULT;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                biomeDependent[0] = true;
                return 0;
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinY() {
                return 0;
            }
        };
        for (var source : tintSources) {
            if (source != null) {
                source.colorInWorld(state, getter, BlockPos.ZERO);
            }
        }
        return biomeDependent[0];
    }

    //A face whose written pixels reach deeper than this into the block, in blocks, has deep pixels (see processModelResult)
    private static final float DEEP_PIXEL_DEPTH = 1f/16;
    //Pixels closer to the face than this, in blocks (half a texel), lie on the face. The edges of panes lie on it and
    // those of iron bars 0.001 texels inside; the inner cube of honey lies one texel inside and stays out
    private static final float ON_FACE_DEPTH = 0.5f/16;

    private static ColourDepthTextureData readBakedFace(long bakeBuffer, int face) {
        final int FACE_SIZE = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
        long faceDataPtr = bakeBuffer + (FACE_SIZE * 4L) * face * 2;
        int[] colour = new int[FACE_SIZE];
        int[] depth = new int[FACE_SIZE];
        for (int i = 0; i < FACE_SIZE; i++) {
            long value = MemoryUtil.memGetLong(faceDataPtr+i*8L);
            colour[i] = (int)value;
            depth[i] = (int) (value>>>32);
        }
        return new ColourDepthTextureData(colour, depth, MODEL_TEXTURE_SIZE, MODEL_TEXTURE_SIZE);
    }

    //TODO: Could also move this into the RenderDataFactory and do it on the actual blockstates instead of a guestimation
    //Guestimation test for if the block culls itself. A block that culls itself on only some sides counts as not
    // culling itself
    private static boolean cullsItselfOnAllSides(BlockState blockState) {
        for (var dir : Direction.values()) {
            if (!blockState.skipRendering(blockState, dir)) {
                return false;
            }
        }
        return true;
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode) {
        return computeModelDepth(textures, checkMode, TextureUtils.DEPTH_MODE_AVG);
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode, int computeMode) {
        float[] res = new float[6];
        for (var dir : Direction.values()) {
            var data = textures[dir.get3DDataValue()];
            float fd = TextureUtils.computeDepth(data, computeMode, checkMode);//Compute the min float depth, smaller means closer to the camera, range 0-1
            //int depth = Math.round(fd * MODEL_TEXTURE_SIZE);
            //If fd is -1, it means that there was nothing rendered on that face and it should be discarded
            if (fd < -0.1) {
                res[dir.ordinal()] = -1;
            } else {
                res[dir.ordinal()] = fd;//((float) depth)/MODEL_TEXTURE_SIZE;
            }
        }
        return res;
    }

    public int[] _unsafeRawAccess() {
        return this.idMappings;
    }

    public int getModelId(int blockId) {
        int map = this.idMappings[blockId];
        if (map == -1) {
            throw new IdNotYetComputedException(blockId, true);
        }
        return map;
    }

    public boolean hasModelForBlockId(int blockId) {
        return this.idMappings[blockId] != -1;
    }

    public int getFluidClientStateId(int clientBlockStateId) {
        int map = this.fluidStateLUT[clientBlockStateId];
        if (map == -1) {
            throw new IdNotYetComputedException(clientBlockStateId, false);
        }
        return map;
    }

    public final long getModelMetadataFromClientId(int clientId) {
        return this.metadataCache[clientId];
    }

    //How far the face plane lies inside the block from the face's own side, in 64ths of a block (0 to 62)
    public final int getFaceDepth(int clientId, int face) {
        return this.faceDepthCache[clientId*6+face];
    }


    public void free() {
        this.bakery2.free();
        MemoryUtil.nmemFree(this.bakeScratchBuffer);
        while (!this.uploadResults.isEmpty()) {
            this.uploadResults.poll().free();
        }
    }

    public int getBakedCount() {
        return this.modelTexture2id.size();
    }

    private int pendingBakes() {
        this.blockStatesInFlightLock.lock();
        try {
            return this.blockStatesInFlight.size();
        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    public int getInflightCount() {
        int size = this.pendingBakes();
        size += this.uploadResults.size();
        size += this.biomeQueue.size();
        size += this.bakeQueue.size();
        return size;
    }


    private static int computeSizeWithMips(int size) {
        int total = 0;
        for (;size!=0;size>>=1) total += size*size;
        return total;
    }
}
