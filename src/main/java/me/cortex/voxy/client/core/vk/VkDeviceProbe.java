package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

/**
 * Reports what the device Minecraft created really offers for rendering, and says
 * which of the features Voxy's Vulkan renderer needs are missing.
 *
 * The device is created by Minecraft once per run; no mod can add features to it
 * afterwards, so this is a pre-flight check, not something to retry.
 */
public final class VkDeviceProbe {
    public static void log(VkPhysicalDevice physicalDevice, VkDevice device) {
        try (var stack = MemoryStack.stackPush()) {
            var props = VkPhysicalDeviceProperties.malloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, props);
            int api = props.apiVersion();
            Logger.info("Voxy VK probe: device api " + VK10.VK_VERSION_MAJOR(api) + "."
                    + VK10.VK_VERSION_MINOR(api) + "." + VK10.VK_VERSION_PATCH(api)
                    + ", driver " + props.driverVersion());

            boolean dynamicRendering = hasExtension(physicalDevice, stack, "VK_KHR_dynamic_rendering");
            var features = VkPhysicalDeviceFeatures.calloc(stack);
            VK10.vkGetPhysicalDeviceFeatures(physicalDevice, features);
            Logger.info("Voxy VK probe: dynamicRenderingExtension=" + dynamicRendering
                    //capability of the GPU, not the enabled state Minecraft chose
                    + ", capableVertexPipelineStoresAndAtomics=" + features.vertexPipelineStoresAndAtomics()
                    + ", capableFragmentStoresAndAtomics=" + features.fragmentStoresAndAtomics());

            for (String name : new String[]{"vkCmdBeginRenderingKHR", "vkCmdEndRenderingKHR",
                    "vkCmdPushDescriptorSetKHR", "vkCmdBeginRenderPass2"}) {
                long address = VK10.vkGetDeviceProcAddr(device, name);
                Logger.info("Voxy VK probe: " + name + " -> " + (address == 0 ? "null" : "0x" + Long.toHexString(address)));
            }
        }
    }

    /**
     * Why Voxy's pure-Vulkan renderer cannot run on this device, or null when it can.
     */
    public static String missingCapabilities(VkPhysicalDevice physicalDevice, VkDevice device) {
        try (var stack = MemoryStack.stackPush()) {
            var features = VkPhysicalDeviceFeatures.calloc(stack);
            VK10.vkGetPhysicalDeviceFeatures(physicalDevice, features);
            if (!features.vertexPipelineStoresAndAtomics() || !features.fragmentStoresAndAtomics()) {
                return "Minecraft's Vulkan device does not enable vertexPipelineStoresAndAtomics/fragmentStoresAndAtomics, "
                        + "which Voxy's cull-raster and terrain shaders need to write the visibility buffer";
            }
            if (!VulkanDevicePatcher.shaderInt64Enabled()) {
                return "Minecraft's Vulkan device does not enable shaderInt64, "
                        + "which Voxy's Vulkan shaders need to read the 64-bit quad format";
            }
            if (VK10.vkGetDeviceProcAddr(device, "vkCmdBeginRenderingKHR") == 0
                    && VK10.vkGetDeviceProcAddr(device, "vkCmdBeginRendering") == 0) {
                return "Minecraft's Vulkan device does not enable VK_KHR_dynamic_rendering";
            }
            return null;
        }
    }

    private static boolean hasExtension(VkPhysicalDevice physicalDevice, MemoryStack stack, String wanted) {
        var count = stack.mallocInt(1);
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, count, null);
        if (count.get(0) <= 0) return false;
        long address = org.lwjgl.system.MemoryUtil.nmemAllocChecked((long) count.get(0) * VkExtensionProperties.SIZEOF);
        try {
            var list = VkExtensionProperties.create(address, count.get(0));
            if (VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, count, list) != VK10.VK_SUCCESS) {
                return false;
            }
            for (int i = 0; i < count.get(0); i++) {
                if (list.get(i).extensionNameString().equals(wanted)) return true;
            }
            return false;
        } finally {
            org.lwjgl.system.MemoryUtil.nmemFree(address);
        }
    }

    private VkDeviceProbe() {
    }
}
