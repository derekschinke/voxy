package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.client.core.TerrainDiagnostics;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDebugUtilsObjectNameInfoEXT;

import static org.lwjgl.vulkan.EXTDebugUtils.vkSetDebugUtilsObjectNameEXT;
import static org.lwjgl.vulkan.VK10.VK_OBJECT_TYPE_PIPELINE;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;

final class VkDiagnostics {
    // VkInstance belongs to Minecraft. Use only enabled extensions, never install a messenger.
    static void pipeline(VulkanContext ctx, long pipeline, String label) {
        if (!TerrainDiagnostics.LABELS) return;
        var caps = ctx.instance.getCapabilities();
        if (caps.VK_EXT_debug_utils && caps.vkSetDebugUtilsObjectNameEXT != 0) {
            try (var stack = MemoryStack.stackPush()) {
                var info = VkDebugUtilsObjectNameInfoEXT.calloc(stack).sType$Default()
                        .objectType(VK_OBJECT_TYPE_PIPELINE).objectHandle(pipeline)
                        .pObjectName(stack.UTF8("Voxy " + label));
                int result = vkSetDebugUtilsObjectNameEXT(ctx.device, info);
                if (result == VK_SUCCESS) {
                    Logger.info("Vulkan pipeline label set for " + label);
                    return;
                }
                Logger.warn("Vulkan object label returned " + result);
            }
        }
        Logger.info("Vulkan object labels unavailable, pipeline " + pipeline + " = " + label);
    }

    private VkDiagnostics() {}
}
