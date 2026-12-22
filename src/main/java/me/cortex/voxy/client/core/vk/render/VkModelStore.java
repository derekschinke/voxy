package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.model.IModelStore;
import me.cortex.voxy.client.core.model.MipGen;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.TextureUtils;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.common.util.MemoryBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.data.AtlasIds;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

//Pure-VK model store: block-model data + biome colour VkBuffers and the baked
// model texture atlas as a mipped RGBA8 VkImage. Texture tiles stream through
// the upload staging buffer with vkCmdCopyBufferToImage per mip; the batch is
// bracketed by TRANSFER_DST <-> SHADER_READ_ONLY transitions.
public class VkModelStore implements IModelStore {
    private final VkFrameCtx ctx;
    private final VkUploadStream uploadStream;
    final VkBuffer modelBuffer;
    final VkBuffer modelColourBuffer;
    final VkImage2D atlas;
    public final long atlasSampler;
    private final boolean useWholeLeafMip;
    private boolean inUploadBatch;
    private final java.util.BitSet writtenTiles = new java.util.BitSet();

    @Override
    public boolean supportsCutoutLeaves() {
        // The 26.3 bakery always used the solid layer for leaves, even on fancy graphics.
        return !RenderingPolicy.upstreamCutout();
    }

    public VkModelStore(VkFrameCtx ctx, VkUploadStream uploadStream) {
        this(ctx, uploadStream, Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).maxMipLevel,
                new VkImage2D(ctx,
                        ModelFactory.MODEL_TEXTURE_SIZE * 3 * 256,
                        ModelFactory.MODEL_TEXTURE_SIZE * 2 * 256,
                        ModelFactory.LAYERS,
                        VK_FORMAT_R8G8B8A8_UNORM,
                        VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                        VK_IMAGE_ASPECT_COLOR_BIT, false));
    }

    VkModelStore(VkFrameCtx ctx, VkUploadStream uploadStream, int vanillaMaxMipLevel, VkImage2D atlas) {
        this.ctx = ctx;
        this.uploadStream = uploadStream;
        this.modelBuffer = new VkBuffer(ctx, IModelStore.MODEL_SIZE * (1L << 16)).zero();
        this.modelColourBuffer = new VkBuffer(ctx, 4L * COLOUR_CAPACITY).zero();
        this.atlas = atlas;
        //Start life in shader-read so the first frame can bind it even with no uploads yet
        this.atlas.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        ctx.flushImmediate();

        //Like the GL ModelStore, sample no deeper mip level than the vanilla block atlas has, so that with the Mipmap
        // Levels option below its maximum, far textures are not blurrier than loaded chunks. The value is read once,
        // when the store is built. The image keeps all LAYERS levels; only the sampler stops at this level.
        this.useWholeLeafMip = vanillaMaxMipLevel >= ModelFactory.LAYERS;
        int maxMipLevel = Math.min(ModelFactory.LAYERS - 1, vanillaMaxMipLevel);

        try (MemoryStack stack = stackPush()) {
            //Mirror the GL sampler: nearest mag, nearest-within-mip + linear-between-mips min
            var sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_NEAREST)
                    .minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0).maxLod(maxMipLevel);
            var pSampler = stack.mallocLong(1);
            check(vkCreateSampler(ctx.vk().device, sci, null, pSampler), "vkCreateSampler(modelAtlas)");
            this.atlasSampler = pSampler.get(0);
        }
    }

    @Override
    public boolean needsWholeLeafMip() {
        return useWholeLeafMip && !IrisUtil.IRIS_INSTALLED;
    }

    @Override
    public void applyWholeLeafMip(MemoryBuffer model, int[][] spriteMips) {
        int size = ModelFactory.MODEL_TEXTURE_SIZE;
        int start = (ModelFactory.LAYERS - 1) * size * size;
        int validFaces = 0;
        for (int face = 0; face < 6; face++) {
            int[] samples = spriteMips[face];
            if (samples == null || samples.length < start + size * size) continue;
            if (!oneSpriteTexel(samples, start, size, size)) continue;
            MemoryUtil.memPutInt(model.address + 36L + face * 4L, samples[start]);
            validFaces |= 1 << face;
        }
        // Transparent black is a valid atlas sample. Zero otherwise means no mip.
        MemoryUtil.memPutInt(model.address + 60L, validFaces);
    }

    @Override
    public void prepareLeafMips(MemoryBuffer texture, int[][] spriteMips) {
        // An Iris pack can be switched without rebuilding this store. Keep the
        // pack's coverage chain for its entire lifetime if Iris is present.
        if (IrisUtil.IRIS_INSTALLED) return;
        int size = ModelFactory.MODEL_TEXTURE_SIZE;
        for (int face = 0; face < 6; face++) {
            int[] samples = spriteMips[face];
            if (samples == null) continue;
            long mip = texture.address;
            for (int level = 1; level < ModelFactory.LAYERS && level * size * size <= samples.length; level++) {
                int width = size >> level;
                mip += 6L * (2 * width) * (2 * width) * Integer.BYTES;
                for (int y = 0; y < width; y++) for (int x = 0; x < width; x++) {
                    int start = (level - 1) * size * size + ((y * size + x) << level);
                    // On a regular leaf cube all samples in this area map to
                    // the same sprite texel, including its cutout alpha. Keep
                    // the generated mip on rotated or composite UV layouts.
                    if (!oneSpriteTexel(samples, start, size, 1 << level)) continue;
                    int column = (face >> 1) * width + x;
                    int row = (face & 1) * width + y;
                    MemoryUtil.memPutInt(mip + (row * 3L * width + column) * Integer.BYTES, samples[start]);
                }
            }
        }
    }

    private static boolean oneSpriteTexel(int[] samples, int start, int stride, int span) {
        for (int y = 0; y < span; y++) for (int x = 0; x < span; x++) {
            if (samples[start + y * stride + x] != samples[start]) return false;
        }
        return true;
    }

    @Override
    public void stageModelData(int modelId, MemoryBuffer model, int biomeUploadIndex,
                               MemoryBuffer biomeUpload, MemoryBuffer texture) {
        if (!useWholeLeafMip || (MemoryUtil.memGetInt(model.address + 24) & (128 | 256)) == 0) return;
        // The six atlas faces end at 2x2. Store one more color per cutout face
        // in the unused tail of BlockModel, without changing the other materials.
        long mip = texture.address;
        for (int width = ModelFactory.MODEL_TEXTURE_SIZE; width > 2; width >>= 1) {
            mip += 6L * width * width * Integer.BYTES;
        }
        int stride = 3 * 2 * Integer.BYTES;
        for (int face = 0; face < 6; face++) {
            long p = mip + 2L * ((face >> 1) * Integer.BYTES + (face & 1) * stride);
            int a = MemoryUtil.memGetInt(p), b = MemoryUtil.memGetInt(p + 4);
            int c = MemoryUtil.memGetInt(p + stride), d = MemoryUtil.memGetInt(p + stride + 4);
            int color = MipGen.withLeafCoverage(TextureUtils.mipColours(false, a, b, c, d), a, b, c, d);
            MemoryUtil.memPutInt(model.address + 36 + (long) face * Integer.BYTES, color);
        }
    }

    @Override
    public IDeviceBuffer modelBufferHandle() {
        return this.modelBuffer;
    }

    @Override
    public IDeviceBuffer colourBufferHandle() {
        return this.modelColourBuffer;
    }

    private static int tileBytes() {
        int bytes = 0;
        for (int lvl = 0; lvl < ModelFactory.LAYERS; lvl++) {
            int side = ModelFactory.MODEL_TEXTURE_SIZE >> lvl;
            bytes += side * side * 6 * Integer.BYTES;
        }
        return bytes;
    }

    @Override
    public boolean canStageModel(boolean includeMetadata, long colourBytes) {
        int bytes = this.uploadStream.alignUpAlloc(tileBytes());
        if (includeMetadata) bytes += this.uploadStream.alignUpAlloc(IModelStore.MODEL_SIZE);
        bytes += this.uploadStream.alignUpAlloc(Math.toIntExact(colourBytes));
        return this.uploadStream.canStageModel(bytes);
    }

    @Override
    public boolean canStageBiome(long colourBytes, int modelIndexWrites) {
        int bytes = this.uploadStream.alignUpAlloc(Math.toIntExact(colourBytes));
        bytes += Math.multiplyExact(this.uploadStream.alignUpAlloc(Integer.BYTES), modelIndexWrites);
        return this.uploadStream.canStageModel(bytes);
    }

    @Override
    public void beginTextureUploads() {
        this.writtenTiles.clear();
        this.atlas.transition(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        this.inUploadBatch = true;
    }

    @Override
    public void uploadModelTexture(int modelId, MemoryBuffer texture) {
        if (!this.inUploadBatch) throw new IllegalStateException("Texture upload outside batch");
        final int TS = ModelFactory.MODEL_TEXTURE_SIZE;
        int X = (modelId & 0xFF) * TS * 3;
        int Y = ((modelId >> 8) & 0xFF) * TS * 2;

        //Stage the full mip chain in one staging allocation
        int totalBytes = tileBytes();
        long stageOff = this.uploadStream.rawUploadAddress(totalBytes);
        MemoryUtil.memCopy(texture.address, this.uploadStream.getBaseAddress() + stageOff, totalBytes);

        // A fluid's initial bake and animation can update the same tile in
        // one batch. The buffer copy uploader cannot see direct image copies.
        if (this.writtenTiles.get(modelId)) {
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            this.writtenTiles.clear();
        }
        this.writtenTiles.set(modelId);
        var cmd = this.ctx.cmd();
        try (MemoryStack stack = stackPush()) {
            var regions = VkBufferImageCopy.calloc(ModelFactory.LAYERS, stack);
            long srcOff = stageOff;
            for (int lvl = 0; lvl < ModelFactory.LAYERS; lvl++) {
                final int flvl = lvl;
                var r = regions.get(lvl);
                r.bufferOffset(srcOff).bufferRowLength(0).bufferImageHeight(0);
                r.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(lvl).baseArrayLayer(0).layerCount(1);
                r.imageOffset(o -> o.x(X >> flvl).y(Y >> flvl).z(0));
                r.imageExtent(e -> e.width((TS * 3) >> flvl).height((TS * 2) >> flvl).depth(1));
                srcOff += (TS * TS * 3 * 2 * 4) >> (lvl << 1);
            }
            vkCmdCopyBufferToImage(cmd, this.uploadStream.stagingBufferHandle(), this.atlas.image,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, regions);
        }
    }

    @Override
    public void endTextureUploads() {
        this.atlas.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        this.inUploadBatch = false;
    }

    @Override
    public void free() {
        //Deferred like the atlas image it samples: a frame in flight may still use it.
        var device = this.ctx.vk().device;
        long sampler = this.atlasSampler;
        this.ctx.deferDestroy(() -> vkDestroySampler(device, sampler, null));
        this.modelBuffer.free();
        this.modelColourBuffer.free();
        this.atlas.free();
    }
}
