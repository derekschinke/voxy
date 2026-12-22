package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.model.IModelStore;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;

import static org.lwjgl.vulkan.VK10.*;

public final class VkTerrainRegression {
    public static void run(VkFrameCtx ctx, VkUploadStream up, VkDownloadStream down) {
        int before = VkBuffer.getCount();
        VkTerrainPolicyTest.run(ctx, down);
        VkFaceMaskRegression.run(ctx, up, down);
        VkCompositorRegression.run(ctx, up);
        sharedGeometry(ctx, up, down);
        modelTiles(ctx, up.baseAlignment(), down);
        if (before != VkBuffer.getCount()) throw new AssertionError("Leaked Vulkan terrain fixture buffers");
    }

    private static void sharedGeometry(VkFrameCtx ctx, VkUploadStream up, VkDownloadStream down) {
        var props = new RenderProperties(true, true, false);
        var a = new VkViewport(ctx, props, 32);
        var b = new VkViewport(ctx, props, 32);
        var heap = new VkSectionGeometryData(ctx, 32, 4096);
        var ops = new VkNodeGpuOps(ctx, up);
        heap.setSectionCount(1);
        int[] reads = {0};
        try (var stack = MemoryStack.stackPush()) {
            var header = stack.ints(0, 0, 1, 0);
            var data = stack.mallocLong(1);
            for (int pass = 0; pass < 32; pass++) {
                var eye = pass % 2 == 0 ? a : b;
                var other = pass % 2 == 0 ? b : a;
                if (eye.hasCurrentDraws(heap) || (pass > 0 && !other.hasCurrentDraws(heap)))
                    throw new AssertionError("Replayed another eye's geometry at " + pass);
                long value = 0xace00000L + pass;
                data.put(0, value);
                // Same count and same offset, but a different section now owns its bytes.
                heap.setSectionCount(1);
                heap.ensureAccessable(1);
                ops.multiMemcpy(MemoryUtil.memAddress(header), 1, MemoryUtil.memAddress(data), 8, heap);
                eye.publishDraws(heap);
                heap.setSectionCount(1);
                if (!eye.hasCurrentDraws(heap) || other.hasCurrentDraws(heap))
                    throw new AssertionError("Stale or over-invalidated draw list");
                down.download(heap.geometryBuffer(), 0, 8, (ptr, n) -> {
                    if (MemoryUtil.memGetLong(ptr) != value) throw new AssertionError("Wrong eye payload");
                    reads[0]++;
                });
                up.tick();
                down.tick();
                ctx.finishCaptureBatch();
            }
        }
        heap.setSectionCount(0);
        if (a.hasCurrentDraws(heap) || b.hasCurrentDraws(heap) || reads[0] != 32)
            throw new AssertionError("Evicted geometry still drawable");
        a.delete();
        b.delete();
        heap.free();
        ops.free();
        ctx.finishCaptureBatch();
        System.out.println("PASS two Vulkan viewports, 32 same-offset geometry replacements and eviction");
    }

    private static void modelTiles(VkFrameCtx ctx, int alignment, VkDownloadStream down) {
        int tileBytes = 8160;
        int full = AbstractUploadStream.alignUp(tileBytes, alignment)
                + AbstractUploadStream.alignUp(IModelStore.MODEL_SIZE, alignment);
        int capacity = 4 * full;
        var up = new VkUploadStream(ctx, capacity);
        var atlas = new VkImage2D(ctx, 96, 32, ModelFactory.LAYERS, VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT, false);
        var store = new VkModelStore(ctx, up, 3, atlas);
        if (store.supportsCutoutLeaves() == RenderingPolicy.upstreamCutout())
            throw new AssertionError("Incorrect Vulkan leaf layer");
        var texture = new MemoryBuffer(tileBytes);
        var model = new MemoryBuffer(IModelStore.MODEL_SIZE).zero();
        var result = new VkBuffer(ctx, tileBytes * 2L);
        int[] reads = {0};
        AbstractUploadStream.setInstance(up);
        try {
            // Fill both atlas tiles, then update the first again before ending the batch.
            // The initial fluid bake and its first animation frame can arrive together.
            for (int batch = 0; batch < 16; batch++) {
                final int start = 3 * batch;
                store.beginTextureUploads();
                for (int item = 1; item <= 3; item++) {
                    if (!store.canStageModel(true, 0)) throw new AssertionError("Model not admitted");
                    MemoryUtil.memSet(texture.address, start + item, texture.size);
                    store.uploadModelData((item - 1) % 2, model, -1, null, texture);
                }
                if (store.canStageModel(false, 0) || store.canStageBiome(128, 4))
                    throw new AssertionError("Admitted item beyond staging capacity");
                store.endTextureUploads();
                store.finishUploads();
                // Even a burst at the exact model budget must leave room for traversal.
                up.rawUploadAddress(full);
                if (up.canStage(alignment)) throw new AssertionError("Expected a full arena");
                up.tick();
                if (store.canStageModel(true, 0)) throw new AssertionError("Reused pending model staging");
                atlas.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
                try (var stack = MemoryStack.stackPush()) {
                    var regions = VkBufferImageCopy.calloc(ModelFactory.LAYERS, stack);
                    int offset = 0;
                    for (int level = 0; level < regions.capacity(); level++) {
                        var region = regions.get(level);
                        region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level).layerCount(1);
                        region.imageExtent().set(96 >> level, 32 >> level, 1);
                        region.bufferOffset(offset);
                        offset += (96 >> level) * (32 >> level) * 4;
                    }
                    vkCmdCopyImageToBuffer(ctx.cmd(), atlas.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, result.buffer, regions);
                }
                atlas.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                down.download(result, (ptr, n) -> {
                    long i = 0;
                    for (int level = 0; level < ModelFactory.LAYERS; level++) {
                        int row = (96 >> level) * 4;
                        for (int y = 0; y < (32 >> level); y++) for (int x = 0; x < row; x++) {
                            int wanted = start + (x < row / 2 ? 3 : 2);
                            if (MemoryUtil.memGetByte(ptr + i++) != wanted)
                                throw new AssertionError("Wrong model tile or mip " + level);
                        }
                    }
                    if (i != n) throw new AssertionError("Short tile upload");
                    reads[0]++;
                });
                down.tick();
                ctx.finishCaptureBatch();
                if (!store.canStageBiome(128, 4) || !store.canStageModel(true, 32))
                    throw new AssertionError("Model staging not reclaimed");
            }
        } finally {
            AbstractUploadStream.clearInstance();
            result.free();
            texture.free();
            model.free();
            store.free();
            up.free();
            ctx.finishCaptureBatch();
        }
        if (reads[0] != 16) throw new AssertionError("Lost texture readback");
        System.out.println("PASS Vulkan atlas tile rewrites, 16 bounded batches, four mip levels and 261120 bytes");
    }
}
