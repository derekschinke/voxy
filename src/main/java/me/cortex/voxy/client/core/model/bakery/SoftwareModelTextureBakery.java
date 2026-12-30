package me.cortex.voxy.client.core.model.bakery;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.GpuFormat;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.model.FluidAnimation;
import me.cortex.voxy.client.core.model.MipGen;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.common.util.UnsafeUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;


public class SoftwareModelTextureBakery {
    //Note: the first bit of metadata is if alpha discard is enabled
    private static final Matrix4f[] VIEWS = new Matrix4f[6];

    private final ReuseVertexConsumer opaqueVC = new ReuseVertexConsumer();
    private final ReuseVertexConsumer translucentVC = new ReuseVertexConsumer(1/*has discard*/);
    private final SoftwareRasterizer rasterizer = new SoftwareRasterizer(ModelFactory.MODEL_TEXTURE_SIZE);

    //CPU copy of the block atlas, kept so an animated fluid frame can be written
    //into it before that model is baked again (see FluidAnimation).
    private int[] atlasTexels;
    private int atlasWidth;
    private int atlasHeight;

    //The block atlas at mip levels 1 and up: index 0 holds mip level 1
    private int[][] atlasMipLevels = new int[0][];
    private int[] atlasMipWidths = new int[0];
    private int[] atlasMipHeights = new int[0];
    //Per face, the colour that each pixel of the face shows at mip levels 1 and up, see rasterSpriteMipColours. Null for
    // a face that has none
    private final int[][] spriteMipColours = new int[6][];
    //Vanilla's mip rules for the cutout sprites of the last renderToOutput call (see MipGen.AlphaTestedFaces)
    private float alphaCoverageCutoff = MipGen.ALPHA_CUTOFF;
    private float alphaCutoffBias;

    private final FluidRenderer fr;
    public SoftwareModelTextureBakery() {
        this.fr = new FluidRenderer(Minecraft.getInstance().getModelManager().getFluidStateModelSet());
    }

    public void setupTexture() {
        setupTexture(false);
    }

    public void setupTexture(boolean readWholeLeafMip) {
        var view = Minecraft.getInstance().getTextureManager()
                .getTexture(Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png"))
                .textureView();
        var tex = view.texture();
        if (tex.getFormat() != GpuFormat.RGBA8_UNORM) {
            throw new IllegalStateException("Block atlas not rgba8: " + tex.getFormat());
        }

        int targetMipLevel = 0;// Math.min(tex.getMipLevels(), 4)-1;//todo: we want to target the mip layer that has the 16x16 sized textures

        int width = view.getWidth(targetMipLevel);
        int height = view.getHeight(targetMipLevel);

        //Read the atlas back to the CPU through the active backend (GL
        //glGetTextureImage or VK vkCmdCopyImageToBuffer). This class is shared
        //and must stay GL-free so it can load when MC is on Vulkan -- the
        //readback lives behind the IAtlasTextureReader seam.
        var reader = IAtlasTextureReader.INSTANCE();
        var texture = reader.read(tex, targetMipLevel, width, height);
        this.rasterizer.setSamplerTexture(texture, width, height);
        this.rasterizer.setLocalCutoutSampling(RenderingPolicy.upstreamCutout()
                && VoxyGraphicsBackend.usesNativeOpenGlRenderer());
        this.atlasTexels = texture;
        this.atlasWidth = width;
        this.atlasHeight = height;

        // Vulkan stores the last leaf mip in the model because the atlas ends at 2x2.
        int maxLevel = readWholeLeafMip ? ModelFactory.LAYERS : ModelFactory.LAYERS - 1;
        int mipLevelCount = Math.max(0, Math.min(tex.getMipLevels() - 1, maxLevel));
        this.atlasMipLevels = new int[mipLevelCount][];
        this.atlasMipWidths = new int[mipLevelCount];
        this.atlasMipHeights = new int[mipLevelCount];
        for (int level = 1; level <= mipLevelCount; level++) {
            int levelWidth = tex.getWidth(level);
            int levelHeight = tex.getHeight(level);
            this.atlasMipLevels[level-1] = reader.read(tex, level, levelWidth, levelHeight);
            this.atlasMipWidths[level-1] = levelWidth;
            this.atlasMipHeights[level-1] = levelHeight;
        }
    }

    /** The CPU copy of the block atlas, null before {@link #setupTexture(boolean)}. */
    public int[] atlasTexels() {
        return this.atlasTexels;
    }

    public int atlasWidth() {
        return this.atlasWidth;
    }

    public int atlasHeight() {
        return this.atlasHeight;
    }

    /** Writes one animation frame into the CPU atlas copy, so the next bake uses it. */
    public void setFluidFrame(FluidAnimation animation, int frame) {
        if (this.atlasTexels == null) throw new IllegalStateException("The block atlas was not read");
        animation.writeFrame(frame, this.atlasTexels);
    }

    //Returns whether a part of the model uses ambient occlusion
    private boolean bakeBlockModel(BlockState state) {
        return this.bakeBlockModel(state, null);
    }

    //Quads with leftOutCullface as their cullface are not baked
    private boolean bakeBlockModel(BlockState state, @Nullable Direction leftOutCullface) {
        if (state.getRenderShape() == RenderShape.INVISIBLE) {
            return false;//Dont bake if invisible
        }
        var model = Minecraft.getInstance()
                .getModelManager()
                .getBlockStateModelSet()
                .get(state);

        List<BlockStateModelPart> out = new ArrayList<>();
        model.collectParts(new SingleThreadedRandomSource(42L), out);
        boolean usesAmbientOcclusion = false;
        for (var part : out) {
            usesAmbientOcclusion |= part.useAmbientOcclusion();
            for (Direction direction : new Direction[]{Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, null}) {
                if (direction != null && direction == leftOutCullface) {
                    continue;
                }
                var quads = part.getQuads(direction);
                for (var quad : quads) {
                    var info = quad.materialInfo();
                    var consumer = info != null && info.layer() == ChunkSectionLayer.TRANSLUCENT
                            ? this.translucentVC : this.opaqueVC;
                    consumer.quad(quad, state.is(BlockTags.LEAVES));
                }
            }
        }
        return usesAmbientOcclusion;
    }


    private void bakeFluidState(BlockState state, int face) {
        this.fr.tesselate(new BlockAndTintGetter() {
            @Override
            public LevelLightEngine getLightEngine() {
                return LevelLightEngine.EMPTY;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public CardinalLighting cardinalLighting() {
                return CardinalLighting.DEFAULT;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                //This is such a stupid and bad hack, we can inject tinting state here since this is called
                // before the quad is added
                //TODO: need to make a quad once tinting thing
                translucentVC.setDefaultMeta(translucentVC.getDefaultMeta()|4);//Tinting
                opaqueVC.setDefaultMeta(opaqueVC.getDefaultMeta()|4);//Tinting
                return -1;
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                if (shouldReturnAirForFluid(pos, face)) {
                    return Blocks.AIR.defaultBlockState();
                }

                //Fixme:
                // This makes it so that the top face of water is always air, if this is commented out
                //  the up block will be a liquid state which makes the sides full
                // if this is uncommented, that issue is fixed but e.g. stacking water layers ontop of eachother
                //  doesnt fill the side of the block

                //if (pos.getY() == 1) {
                //    return Blocks.AIR.getDefaultState();
                //}
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                if (shouldReturnAirForFluid(pos, face)) {
                    return Blocks.AIR.defaultBlockState().getFluidState();
                }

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
        }, BlockPos.ZERO, (layer, x, y, z, quad, tint, brightness, light)->{
            //26.4 hands the bakery the finished quad of the fluid face instead of a vertex consumer. The tint is the
            // fluid colour (-1 here), not flags, so the quad keeps the default meta: the tint bit from getBlockTint
            // and the discard bit set below
            if (layer == ChunkSectionLayer.TRANSLUCENT) {
                this.translucentVC.fluidQuad(quad, x, y, z);
                return;
            }
            if (layer == ChunkSectionLayer.CUTOUT) {
                this.opaqueVC.setDefaultMeta(this.opaqueVC.getDefaultMeta()|1);//set discard
            } else {
                this.opaqueVC.setDefaultMeta(this.opaqueVC.getDefaultMeta()&~1);//remove discard
            }
            this.opaqueVC.fluidQuad(quad, x, y, z);
        }, state, state.getFluidState());
        this.translucentVC.setDefaultMeta(0);//Reset default meta
        this.opaqueVC.setDefaultMeta(0);//Reset default meta
    }

    private static boolean shouldReturnAirForFluid(BlockPos pos, int face) {
        var fv = Direction.from3DDataValue(face).getUnitVec3i();
        int dot = fv.getX()*pos.getX() + fv.getY()*pos.getY() + fv.getZ()*pos.getZ();
        return dot >= 1;
    }

    public void free() {
        this.opaqueVC.free();
        this.translucentVC.free();
    }

    private static final long SINGLE_FACE_OUTPUT_SIZE = (ModelFactory.MODEL_TEXTURE_SIZE * ModelFactory.MODEL_TEXTURE_SIZE)*8;
    //The outputBuffer layout is different from the non software rasterized ModelTextureBakery
    // in this version the values are simply appended (0,0),(1,0),(2,0),(0,1),(1,1),(2,1)

    public int renderToOutput(BlockState state, long outputBuffer) {
        return renderToOutput(state, outputBuffer, false);
    }

    public int renderToOutput(BlockState state, long outputBuffer, boolean rasterAsUV) {
        MemoryUtil.memSet(outputBuffer,0,16*16*8*6);


        boolean isBlock = true;
        if (state.getBlock() instanceof LiquidBlock) {
            isBlock = false;
        }

        //TODO: support block model entities
        //BakedBlockEntityModel bbem = null;
        if (state.hasBlockEntity()) {
            //bbem = BakedBlockEntityModel.bake(state);
        }

        boolean isAnyShaded = false;
        boolean isAnyDarkend = false;
        boolean anyTranslucent = false;
        boolean anyDiscard = false;
        boolean translucentLayerShows = false;
        boolean usesAmbientOcclusion = false;
        Arrays.fill(this.spriteMipColours, null);
        this.alphaCoverageCutoff = MipGen.ALPHA_CUTOFF;
        this.alphaCutoffBias = 0;
        if (isBlock) {
            this.opaqueVC.reset();
            this.translucentVC.reset();
            usesAmbientOcclusion = this.bakeBlockModel(state);
            isAnyShaded |= this.opaqueVC.anyShaded|this.translucentVC.anyShaded;
            isAnyDarkend |= this.opaqueVC.anyDarkendTex|this.translucentVC.anyDarkendTex;
            anyTranslucent |= !this.translucentVC.isEmpty();
            anyDiscard |= this.opaqueVC.anyDiscard;
            //Only the quads of the opaque consumer take the cutout test
            this.alphaCoverageCutoff = this.opaqueVC.anyStrictCutoutTex?MipGen.STRICT_COVERAGE_CUTOFF:MipGen.ALPHA_CUTOFF;
            this.alphaCutoffBias = this.opaqueVC.largestAlphaCutoffBias;
            //Translucent layers blend into each other in the face texture, which the colours per mip level do not repeat
            boolean bakeSpriteMipColours = !rasterAsUV && this.translucentVC.isEmpty() && this.atlasMipLevels.length != 0;
            int mipCount = this.atlasMipLevels.length;
            if (mipCount == ModelFactory.LAYERS && !state.is(BlockTags.LEAVES)) mipCount--;
            if (!(this.opaqueVC.isEmpty()&&this.translucentVC.isEmpty())) {//only render if there... is shit to render
                for (int i = 0; i < VIEWS.length; i++) {
                    this.rasterizer.setFaceCull(i==1||i==2||i==4);
                    this.rasterizer.clear();
                    this.rasterizer.setUVRaster(rasterAsUV);
                    this.rasterizer.setBlending(false);
                    this.rasterizer.raster(VIEWS[i], this.opaqueVC);
                    this.rasterizer.setBlending(!rasterAsUV);
                    translucentLayerShows |= this.rasterizer.rasterTranslucentLayers(VIEWS[i], this.translucentVC) != 0;
                    UnsafeUtil.memcpy(this.rasterizer.getRawFramebuffer(), outputBuffer+(SINGLE_FACE_OUTPUT_SIZE*i));
                    if (bakeSpriteMipColours) {
                        this.spriteMipColours[i] = this.rasterSpriteMipColours(VIEWS[i], mipCount, !usesAmbientOcclusion && anyDiscard);
                    }
                }
            }
        } else {//Is fluid, slow path :(

            if (!(state.getBlock() instanceof LiquidBlock)) throw new IllegalStateException();
            for (int i = 0; i < VIEWS.length; i++) {
                this.opaqueVC.reset();
                this.translucentVC.reset();
                this.bakeFluidState(state, i);
                if (this.opaqueVC.isEmpty()&&this.translucentVC.isEmpty()) continue;
                isAnyShaded |= this.opaqueVC.anyShaded|this.translucentVC.anyShaded;
                isAnyDarkend |= this.opaqueVC.anyDarkendTex|this.translucentVC.anyDarkendTex;
                anyTranslucent |= !this.translucentVC.isEmpty();
                anyDiscard |= this.opaqueVC.anyDiscard;

                this.rasterizer.setFaceCull(i==1||i==2||i==4);

                //The projection matrix
                this.rasterizer.clear();
                this.rasterizer.setUVRaster(rasterAsUV);
                this.rasterizer.setBlending(false);
                this.rasterizer.raster(VIEWS[i], this.opaqueVC);
                this.rasterizer.setBlending(!rasterAsUV);
                this.rasterizer.raster(VIEWS[i], this.translucentVC);
                UnsafeUtil.memcpy(this.rasterizer.getRawFramebuffer(), outputBuffer+(SINGLE_FACE_OUTPUT_SIZE*i));
            }
        }

        return (isAnyShaded?1:0)|(isAnyDarkend?2:0)|(anyTranslucent?4:0)|(anyDiscard?8:0)
                |(translucentLayerShows?TRANSLUCENT_LAYER_SHOWS:0)|(usesAmbientOcclusion?USES_AMBIENT_OCCLUSION:0);
    }

    //A flag of renderToOutput: a part of the block's model uses ambient occlusion (the model's "ambientocclusion",
    // true unless the model turns it off, as iron bars, panes, plants and rails do). The bit PKG-17 planned for it
    public static final int USES_AMBIENT_OCCLUSION = 16;

    //A flag of renderToOutput: some quad of Minecraft's translucent layer drew a pixel that no opaque quad of the model
    // hides. Glass and glass panes set force_translucent, so their quads are in that layer though their texels are only
    // fully opaque or fully transparent, and ModelFactory keeps such a model translucent as loaded chunks do.
    public static final int TRANSLUCENT_LAYER_SHOWS = 32;

    //Bakes one face of the model again without the quads whose cullface is that face, into the face's place in
    // outputBuffer. See ModelFactory.processModelResult for why
    public void renderFaceWithoutItsCullfaceQuads(BlockState state, int face, long outputBuffer) {
        this.opaqueVC.reset();
        this.translucentVC.reset();
        this.bakeBlockModel(state, Direction.from3DDataValue(face));
        this.rasterizer.setFaceCull(face==1||face==2||face==4);
        this.rasterizer.clear();
        this.rasterizer.setUVRaster(false);
        this.rasterizer.setBlending(false);
        this.rasterizer.raster(VIEWS[face], this.opaqueVC);
        this.rasterizer.setBlending(true);
        this.rasterizer.rasterTranslucentLayers(VIEWS[face], this.translucentVC);
        UnsafeUtil.memcpy(this.rasterizer.getRawFramebuffer(), outputBuffer+(SINGLE_FACE_OUTPUT_SIZE*face));
        //The colours per mip level belong to the face as renderToOutput baked it
        this.spriteMipColours[face] = null;
    }

    //The alpha at which the share of an alpha tested face that passes is measured, for the last renderToOutput call
    public float getAlphaCoverageCutoff() {
        return this.alphaCoverageCutoff;
    }

    //The largest alpha_cutoff_bias of the cutout sprites of the last renderToOutput call
    public float getAlphaCutoffBias() {
        return this.alphaCutoffBias;
    }

    //Per face, the colours of the last renderToOutput call at mip levels 1 and up, or null for a face that has none.
    // Each array holds 16x16 pixels per mip level, mip level 1 first. A pixel where no quad was drawn is 0
    public int[][] getSpriteMipColours() {
        return this.spriteMipColours;
    }

    //Vanilla makes the mip levels of each sprite on its own, so from far away a face shows the mean colour of each
    // sprite it uses, even of the sprite parts that the model leaves out, and the quads mix only by the share of the
    // screen they cover. Mipping the baked face as a whole instead mixes the quads in linear colour, which makes a face
    // of a bright and a dark part, such as the chorus flower's top, much brighter from far away than in loaded chunks.
    // So this records which sprite texel each pixel of the face shows at every mip level, for MipGen to mix.
    //Atlas level L matches Voxy level L only where one sprite texel covers at most one face pixel. Where a quad packs
    // more texels into a pixel, as resource packs above 16x do, the face returns null and keeps the mip of the whole
    // face
    private int[] rasterSpriteMipColours(Matrix4f view, int mipCount, boolean cutout) {
        this.rasterizer.clear();
        // Record UVs through cutout holes. The atlas at the sampled level decides
        // how much of a plant remains visible, even where level zero is transparent.
        this.rasterizer.setUVRaster(true, cutout && this.atlasMipLevels.length == ModelFactory.LAYERS);
        this.rasterizer.setBlending(false);
        this.rasterizer.raster(view, this.opaqueVC);
        this.rasterizer.setUVRaster(false);
        if (this.rasterizer.mostTexelsPerPixel() > MOST_TEXELS_PER_PIXEL_FOR_SPRITE_MIPS) {
            return null;
        }

        long[] framebuffer = this.rasterizer.getRawFramebuffer();
        int facePixels = framebuffer.length;
        int[] colours = new int[mipCount * facePixels];
        int wholeFaceTexel = -1;
        for (int pixel = 0; pixel < facePixels; pixel++) {
            if ((framebuffer[pixel]&SoftwareRasterizer.STENCIL_MASK) == 0) {
                if (mipCount == ModelFactory.LAYERS) mipCount--;
                continue;//No quad drawn here
            }
            int packedUv = (int) framebuffer[pixel];
            float u = (packedUv&0xFFFF)/(float)0xFFFF;
            float v = (packedUv>>>16)/(float)0xFFFF;
            for (int level = 0; level < mipCount; level++) {
                int width = this.atlasMipWidths[level];
                int height = this.atlasMipHeights[level];
                int pu = Math.clamp(Math.round(u*width-0.5f), 0, width-1);
                int pv = Math.clamp(Math.round(v*height-0.5f), 0, height-1);
                int texel = width * pv + pu;
                if (level == ModelFactory.LAYERS - 1) {
                    // Composite faces can sample two different sprites with the same colour.
                    if (pixel == 0) wholeFaceTexel = texel;
                    if (texel != wholeFaceTexel) {
                        mipCount--;
                        break;
                    }
                }
                colours[level*facePixels + pixel] = this.atlasMipLevels[level][texel];
            }
        }
        return colours.length == mipCount * facePixels ? colours : Arrays.copyOf(colours, mipCount * facePixels);
    }

    //One sprite texel per face pixel, as every 16x sprite on a full face has. The slack covers float rounding of the
    // atlas UVs; the densest vanilla faces that reach the rule (beacon obsidian, about 1.03) stay above it
    private static final float MOST_TEXELS_PER_PIXEL_FOR_SPRITE_MIPS = 1.001f;




    static {
        //the face/direction is the face (e.g. down is the down face)
        addView(0, -90,0, 0, 0);//Direction.DOWN
        addView(1, 90,0, 0, 0b100);//Direction.UP

        addView(2, 0,180, 0, 0b001);//Direction.NORTH
        addView(3, 0,0, 0, 0);//Direction.SOUTH

        addView(4, 0,90, 270, 0b100);//Direction.WEST
        addView(5, 0,270, 270, 0);//Direction.EAST
    }

    private static void addView(int i, float pitch, float yaw, float rotation, int flip) {
        var stack = new PoseStack();
        stack.translate(0.5f,0.5f,0.5f);
        stack.rotate((makeQuatFromAxisExact(new Vector3f(0,0,1), rotation)));
        stack.rotate(makeQuatFromAxisExact(new Vector3f(1,0,0), pitch));
        stack.rotate(makeQuatFromAxisExact(new Vector3f(0,1,0), yaw));
        stack.mulPose(new Matrix4f().scale(1-2*(flip&1), 1-(flip&2), 1-((flip>>1)&2)));
        stack.translate(-0.5f,-0.5f,-0.5f);
        var mat = new Matrix4f(stack.last().pose());

        mat = new Matrix4f().set(
                        2,0,0,0,
                        0,2,0,0,
                        0,0,-2,0,
                        -1,-1,1,1)
                .mul(mat);
        VIEWS[i] = mat;
    }

    private static Quaternionf makeQuatFromAxisExact(Vector3f vec, float angle) {
        angle = (float) Math.toRadians(angle);
        float hangle = angle / 2.0f;
        float sinAngle = (float) Math.sin(hangle);
        float invVLength = (float) (1/Math.sqrt(vec.lengthSquared()));
        return new Quaternionf(vec.x * invVLength * sinAngle,
                vec.y * invVLength * sinAngle,
                vec.z * invVLength * sinAngle,
                Math.cos(hangle));
    }
}
