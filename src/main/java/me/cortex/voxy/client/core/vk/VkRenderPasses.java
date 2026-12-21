package me.cortex.voxy.client.core.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Starts and ends Voxy's rendering scopes with VK_KHR_dynamic_rendering.
 *
 * Minecraft's device only gets the extension because {@link VulkanDevicePatcher}
 * adds it to the VkDeviceCreateInfo before Minecraft creates the device; with it,
 * Voxy needs no VkRenderPass and no VkFramebuffer of its own.
 *
 * The usage names are kept from the classic render pass version: they only pick
 * the load operations now.
 */
public final class VkRenderPasses {
    /** Depth-only scope that clears the depth image. */
    public static final String DEPTH_CLEAR = "depth-clear";
    /** Clear colour + depth/stencil. */
    public static final String SETUP = "setup";
    /** Load colour + depth/stencil (Voxy's offscreen LOD passes). */
    public static final String LOAD = "load";
    /** Load Minecraft's colour + depth (final composite), in Minecraft's own image layout. */
    public static final String COMPOSITE = "composite";

    public VkRenderPasses(VkFrameCtx ctx) {
    }

    /**
     * Begins {@code usage} over the given attachment views.
     * {@code colorFormat == VK_FORMAT_UNDEFINED} means depth-only.
     */
    public void begin(VkCommandBuffer cmd, String usage,
                      long colorView, int colorFormat,
                      long depthView, int depthFormat,
                      int width, int height,
                      float red, float green, float blue, float alpha,
                      float depthClear, int stencilClear) {
        begin(cmd, usage, colorFormat == VK_FORMAT_UNDEFINED ? null : new long[]{colorView},
                depthView, depthFormat, width, height, red, green, blue, alpha, depthClear, stencilClear);
    }

    public static final String PACK = "iris";

    public void begin(VkCommandBuffer cmd, String usage, long[] colors,
                      long depthView, int depthFormat, int width, int height,
                      float red, float green, float blue, float alpha, float depthClear, int stencilClear) {
        boolean color = colors != null && colors.length != 0;
        boolean depth = depthFormat != VK_FORMAT_UNDEFINED;
        boolean stencil = depth && hasStencil(depthFormat);
        boolean clear = usage.equals(DEPTH_CLEAR) || usage.equals(SETUP);
        //Only the composite draws into Minecraft's own images. They are in Minecraft's
        //one layout and must stay there; Voxy's own images use the optimal layouts.
        boolean minecraftTargets = usage.equals(COMPOSITE);
        int colorLayout = minecraftTargets || PACK.equals(usage) ? MinecraftVkHost.IMAGE_LAYOUT : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        int depthLayout = minecraftTargets ? MinecraftVkHost.IMAGE_LAYOUT : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;

        try (MemoryStack stack = stackPush()) {
            // Dynamic rendering instances do not declare subpass dependencies.
            // Synchronize a previous STORE with this LOAD even when neither
            // attachment changed layout. Only the same framebuffer region matters.
            if (!clear && (color || depth)) {
                int stages = color ? VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT : 0;
                int writes = color ? VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT : 0;
                int reads = color ? VK_ACCESS_COLOR_ATTACHMENT_READ_BIT : 0;
                if (depth) {
                    stages |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
                    writes |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                    reads |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
                }
                var barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(writes).dstAccessMask(reads | writes);
                vkCmdPipelineBarrier(cmd, stages, stages, VK_DEPENDENCY_BY_REGION_BIT, barrier, null, null);
            }
            var info = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1);
            info.renderArea().offset().set(0, 0);
            info.renderArea().extent().set(width, height);

            if (color) {
                int count = colors.length;
                var attachments = VkRenderingAttachmentInfo.calloc(count, stack);
                for (int i = 0; i < count; i++) {
                    var attachment = attachments.get(i).sType$Default()
                            .imageView(colors[i])
                            .imageLayout(colorLayout)
                            .loadOp(clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                            .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                    attachment.clearValue().color().float32(0, red).float32(1, green)
                            .float32(2, blue).float32(3, alpha);
                }
                info.pColorAttachments(attachments);
            }

            if (depth) {
                var attachment = VkRenderingAttachmentInfo.calloc(1, stack).sType$Default()
                        .imageView(depthView)
                        .imageLayout(depthLayout)
                        .loadOp(clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                attachment.clearValue().depthStencil().depth(depthClear).stencil(stencilClear);
                info.pDepthAttachment(attachment.get(0));
                if (stencil) {
                    info.pStencilAttachment(attachment.get(0));
                }
            }

            VkDynamicRendering.begin(cmd, info.address());
        }
    }

    public void end(VkCommandBuffer cmd) {
        VkDynamicRendering.end(cmd);
    }

    private static boolean hasStencil(int depthFormat) {
        return depthFormat == VK_FORMAT_D16_UNORM_S8_UINT
                || depthFormat == VK_FORMAT_D24_UNORM_S8_UINT
                || depthFormat == VK_FORMAT_D32_SFLOAT_S8_UINT;
    }

    /** No device objects are owned any more. */
    public void free() {
    }
}
