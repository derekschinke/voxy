package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;

import static org.lwjgl.vulkan.VK10.*;

/** Exercise the setup shader against a real depth/stencil attachment without a swapchain. */
public final class VkFaceMaskRegression {
    public static void run(VkFrameCtx ctx, VkUploadStream upload, VkDownloadStream down) {
        int before = VkBuffer.getCount();
        for (boolean reverse : new boolean[]{false, true}) {
            var props = new RenderProperties(true, reverse, false);
            var viewport = new VkViewport(ctx, props, 32) {
                @Override protected VkImage2D createTarget(int format, int usage, int aspect) {
                    return super.createTarget(format, usage | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, aspect);
                }
            };
            var compositor = new VkCompositor(ctx, upload, props, NormalRenderPipeline.FogMode.OFF);
            try {
                for (int w : new int[]{8, 17, 12}) {
                    int h = w == 17 ? 11 : 8;
                    viewport.setScreenSize(w, h);
                    viewport.ensureTargets();
                    if (viewport.depthSampleView == 0 || viewport.depthSampleView == viewport.depthStencil.view)
                        throw new AssertionError("Missing dedicated sampled depth view");
                    runCases(ctx, down, viewport, compositor, reverse, w, h);
                    if (w == 17) {
                        // Keep the same Voxy viewport as the host target changes.
                        runCases(ctx, down, viewport, compositor, reverse, 31, h);
                        runCases(ctx, down, viewport, compositor, reverse, 31, 19);
                        runCases(ctx, down, viewport, compositor, reverse, w, 19);
                    }
                }
            } finally {
                compositor.free();
                viewport.delete();
                ctx.finishCaptureBatch();
            }
        }
        if (VkBuffer.getCount() != before) throw new AssertionError("Leaked face mask buffers");
        System.out.println("PASS Vulkan face masks: 72 depth and stencil readbacks, both directions, external and owned faces, resize and counter reuse");
    }

    private static void runCases(VkFrameCtx ctx, VkDownloadStream down, VkViewport view, VkCompositor compositor,
                                 boolean reverse, int hostWidth, int hostHeight) {
        int w = view.width, h = view.height;
        var current = new Depth(ctx, hostWidth, hostHeight, w, reverse, 0);
        var a = new Depth(ctx, hostWidth, hostHeight, w, reverse, 1);
        var b = new Depth(ctx, hostWidth, hostHeight, w, reverse, 2);
        var rt = new VkCompositor.VkViewportRT(view, null, current.view, hostWidth, hostHeight);
        try {
            check(ctx, down, compositor, rt, VkFaceMask.NONE, reverse, 0);
            check(ctx, down, compositor, rt, new VkFaceMask(3, a.view, b.view), reverse, 3);
            // A fresh or resized depth history contains only far-plane samples.
            check(ctx, down, compositor, rt, new VkFaceMask(1, null, null), reverse, 0);
            compositor.captureFaceDepth(new VkCompositor.VkViewportRT(view, null, a.view, hostWidth, hostHeight));
            check(ctx, down, compositor, rt, new VkFaceMask(2, null, null), reverse, 1);
            compositor.captureFaceDepth(new VkCompositor.VkViewportRT(view, null, b.view, hostWidth, hostHeight));
            check(ctx, down, compositor, rt, new VkFaceMask(3, null, null), reverse, 3);
            // Reuse the counter before the previous face's readback can retire.
            compositor.setupDepthStencil(rt, new VkFaceMask(3, null, null));
            int[] earlier = {-1};
            compositor.readFaceMaskCount(down, value -> earlier[0] = value);
            view.colour.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            compositor.offscreenToSampled(view);
            check(ctx, down, compositor, rt, VkFaceMask.NONE, reverse, 0);
            int count = 0;
            for (int i = 0; i < w * h; i++) if (earlierHidden(i, w, h, w, 3)) count++;
            if (earlier[0] != count) throw new AssertionError("Lost prior face counter before reset");
        } finally {
            current.image.free();
            a.image.free();
            b.image.free();
            ctx.finishCaptureBatch();
        }
    }

    private static boolean earlierHidden(int i, int width, int height, int stride, int history) {
        if (history == 0) return false;
        int offset = Boolean.getBoolean("voxy.debugFaceMask") ? Math.max(0, Integer.getInteger("voxy.debugFaceMaskOffset", 48)) : 0;
        int x = Math.min(width - 1, i % stride + offset);
        int y = Math.min(height - 1, i / stride + offset);
        int earlier = (x + y * stride) % 5;
        if (earlier == 0) return false;
        return i % 5 == 0 || (history & 1) != 0 && earlier == 1 || (history & 2) != 0 && earlier == 2;
    }

    private static void check(VkFrameCtx ctx, VkDownloadStream down, VkCompositor compositor,
                              VkCompositor.VkViewportRT rt, VkFaceMask mask, boolean reverse, int history) {
        var viewport = rt.viewport();
        int n = viewport.width * viewport.height;
        compositor.setupDepthStencil(rt, mask);
        int[] counter = {-1};
        compositor.readFaceMaskCount(down, value -> counter[0] = value);
        var out = new VkBuffer(ctx, (5L * n + 3) & ~3L);
        var target = viewport.depthStencil;
        target.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferImageCopy.calloc(1, stack);
            region.imageExtent().set(viewport.width, viewport.height, 1);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
            vkCmdCopyImageToBuffer(ctx.cmd(), target.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buffer, region);
            region.bufferOffset(4L * n);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_STENCIL_BIT);
            vkCmdCopyImageToBuffer(ctx.cmd(), target.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buffer, region);
        }
        int[] hidden = {-1};
        down.download(out, (ptr, size) -> {
            hidden[0] = 0;
            for (int i = 0; i < n; ++i) {
                boolean covered = mask.faceIndex() == 0 ? i % 5 != 0 :
                        earlierHidden(i, mask.masksFaces() ? rt.mcWidth() : viewport.width,
                                mask.masksFaces() ? rt.mcHeight() : viewport.height, viewport.width, history);
                float expected = covered == reverse ? 1 : 0;
                float actual = MemoryUtil.memGetFloat(ptr + 4L * i);
                if (actual != expected) throw new AssertionError("Unexpected depth at " + i + " in " + viewport.width
                        + "x" + viewport.height + " of " + rt.mcWidth() + "x" + rt.mcHeight()
                        + " face " + mask.faceIndex() + ": " + actual + " expected " + expected);
                int stencil = MemoryUtil.memGetByte(ptr + 4L * n + i);
                if (stencil != (covered ? 0 : 1)) throw new AssertionError("Unexpected stencil at " + i + ": " + stencil);
                if (covered && mask.faceIndex() != 0) hidden[0]++;
            }
        });
        down.tick();
        ctx.finishCaptureBatch();
        out.free();
        if (hidden[0] < 0 || counter[0] != hidden[0]) throw new AssertionError("Vulkan face mask reported "
                + counter[0] + " hidden pixels. The depth attachment shows " + hidden[0]);
    }

    private static final class Depth {
        final VkImage2D image;
        final VulkanGpuTextureView view;

        Depth(VkFrameCtx ctx, int w, int h, int stride, boolean reverse, int face) {
            image = new VkImage2D(ctx, w, h, 1, VK_FORMAT_D32_SFLOAT,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_IMAGE_ASPECT_DEPTH_BIT, false);
            view = wrapSource(image);
            var staging = new VkBuffer(ctx, w * h * 4L, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
            long ptr = staging.map();
            for (int pixel = 0; pixel < w * h; ++pixel) {
                // Keep the active rectangle identical across differently padded images.
                int i = (pixel / w) * stride + pixel % w;
                // A nearer face, a farther face and ties. Background stays uncovered.
                float z;
                if (i % 5 == 0) z = 1;
                else if (face == 0 || i % 5 == 3) z = .5f;
                else z = i % 5 == face ? .25f : .75f;
                MemoryUtil.memPutFloat(ptr + pixel * 4L, reverse ? 1 - z : z);
            }
            vkUnmapMemory(ctx.vk().device, staging.memory);
            image.transition(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            try (var stack = MemoryStack.stackPush()) {
                var region = VkBufferImageCopy.calloc(1, stack);
                region.imageExtent().set(w, h, 1);
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
                vkCmdCopyBufferToImage(ctx.cmd(), staging.buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            }
            image.transition(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            staging.free();
        }
    }

    // Wrap the fixture's Vulkan handles without creating a second RenderPearl device.
    // Only VkFrameHost reads these wrappers. The fixture owns the actual image and view.
    private static VulkanGpuTextureView wrapSource(VkImage2D source) {
        try {
            Class<?> type = Class.forName("sun.misc.Unsafe");
            var field = type.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            var allocate = type.getMethod("allocateInstance", Class.class);
            Object allocator = field.get(null);
            var texture = (VulkanGpuTexture) allocate.invoke(allocator, VulkanGpuTexture.class);
            var view = (VulkanGpuTextureView) allocate.invoke(allocator, VulkanGpuTextureView.class);
            setField(texture, VulkanGpuTexture.class, "vkImage", source.image);
            setField(texture, BaseGpuTexture.class, "format", GpuFormat.D32_FLOAT);
            setField(view, BaseGpuTextureView.class, "texture", texture);
            setField(view, VulkanGpuTextureView.class, "vkImageView", source.view);
            return view;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void setField(Object owner, Class<?> where, String name, Object value) throws ReflectiveOperationException {
        var field = where.getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner, value);
    }
}
