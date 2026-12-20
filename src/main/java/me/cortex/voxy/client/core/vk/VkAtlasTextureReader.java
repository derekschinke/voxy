package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import me.cortex.voxy.client.core.model.bakery.IAtlasTextureReader;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

//Vulkan block-atlas readback: copies one mip level of MC's stitched atlas image
// into a host-visible staging buffer via vkCmdCopyImageToBuffer and reads it into
// an int[] in the same RGBA8 byte order (R,G,B,A) the GL path produced. The atlas
// is VK_FORMAT_R8G8B8A8_UNORM, so the raw texel bytes match GL RGBA/UNSIGNED_BYTE
// one-for-one and the software rasterizer sees identical data.
//
//Runs at model-bakery construction, once per mip level the bakery needs, outside
// any frame, through the frame ctx's immediate command buffer (submitted + waited
// synchronously). That command buffer never holds a render pass or a
// dynamic-rendering scope, where Vulkan forbids copies and pipeline barriers.
// Assumes MC creates the atlas with TRANSFER_SRC usage. MC keeps the atlas in
// GENERAL (MinecraftVkHost.IMAGE_LAYOUT), which is a legal copy source, so the
// read changes no layout.
public final class VkAtlasTextureReader extends IAtlasTextureReader {
    private final VkFrameCtx frameCtx;

    public VkAtlasTextureReader(VkFrameCtx frameCtx) {
        this.frameCtx = frameCtx;
    }

    @Override
    public int[] read(GpuTexture atlas, int mipLevel, int width, int height) {
        //A copy outside the image's levels or extent is invalid usage, which MoltenVK does not always catch
        if (mipLevel < 0 || mipLevel >= atlas.getMipLevels()) {
            throw new IllegalArgumentException("Atlas mip level " + mipLevel + " is outside the atlas' "
                    + atlas.getMipLevels() + " levels");
        }
        if (width != atlas.getWidth(mipLevel) || height != atlas.getHeight(mipLevel)) {
            throw new IllegalArgumentException("Atlas mip level " + mipLevel + " is " + atlas.getWidth(mipLevel)
                    + "x" + atlas.getHeight(mipLevel) + ", but " + width + "x" + height + " was asked for");
        }
        long image = ((VulkanGpuTexture) atlas).vkImage();
        long size = (long) width * height * 4;
        var staging = new VkBuffer(this.frameCtx, size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);
        try {
            var cmd = this.frameCtx.cmd();
            waitForAtlasWrites(cmd, image);
            try (MemoryStack stack = stackPush()) {
                var region = VkBufferImageCopy.calloc(1, stack)
                        .bufferOffset(0).bufferRowLength(0).bufferImageHeight(0);
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(mipLevel).baseArrayLayer(0).layerCount(1);
                region.imageOffset().set(0, 0, 0);
                region.imageExtent().set(width, height, 1);
                vkCmdCopyImageToBuffer(cmd, image, MinecraftVkHost.IMAGE_LAYOUT, staging.buffer, region);
            }
            //Waiting on the submit's fence does not by itself make the copy's writes visible to
            // the CPU; Vulkan asks for this transfer-to-host barrier before the host reads. The
            // staging memory is host-coherent, so no invalidate is needed after the map.
            this.frameCtx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_HOST_READ_BIT);
            this.frameCtx.flushImmediate();

            var out = new int[width * height];
            long ptr = staging.map();
            MemoryUtil.memIntBuffer(ptr, out.length).get(out);
            return out;
        } finally {
            //Deferred destroy; vkFreeMemory implicitly unmaps the staging map above.
            staging.free();
        }
    }

    //Orders the copy after every earlier write to the atlas, at every mip level. Both
    // layouts are MC's one layout, so the barrier changes none.
    private static void waitForAtlasWrites(VkCommandBuffer cmd, long image) {
        try (MemoryStack stack = stackPush()) {
            var imb = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                    .oldLayout(MinecraftVkHost.IMAGE_LAYOUT).newLayout(MinecraftVkHost.IMAGE_LAYOUT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image);
            imb.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(VK_REMAINING_MIP_LEVELS)
                    .baseArrayLayer(0).layerCount(VK_REMAINING_ARRAY_LAYERS);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    0, null, null, imb);
        }
    }
}
