package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.util.ArrayList;

/**
 * Reports what the device Minecraft created really offers for rendering, and says
 * which of the features Voxy's Vulkan renderer needs are missing.
 *
 * The device is created by Minecraft once per run; no mod can add features to it
 * afterwards, so this is a pre-flight check, not something to retry.
 */
public final class VkDeviceProbe {
    private static final String DYNAMIC_RENDERING = "VK_KHR_dynamic_rendering";
    private static final String NEEDED_FEATURES =
            "vertexPipelineStoresAndAtomics, fragmentStoresAndAtomics, shaderInt64, drawIndirectFirstInstance and dynamicRendering";
    //The format of Voxy's depth-stencil image (VkViewport) and of the depth attachment
    //its terrain pipelines are built for (VkTerrainRenderer). Keep it in step with them.
    private static final int DEPTH_FORMAT = VK10.VK_FORMAT_D32_SFLOAT_S8_UINT;
    //Voxy renders depth into that image, and its shaders then sample it.
    private static final int DEPTH_FORMAT_NEEDS =
            VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;

    public static void log(VkPhysicalDevice physicalDevice, VkDevice device) {
        try (var stack = MemoryStack.stackPush()) {
            var props = VkPhysicalDeviceProperties.malloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, props);
            int api = props.apiVersion();
            Logger.info("Voxy VK probe: device api " + VK10.VK_VERSION_MAJOR(api) + "."
                    + VK10.VK_VERSION_MINOR(api) + "." + VK10.VK_VERSION_PATCH(api)
                    + ", driver " + props.driverVersion());

            boolean dynamicRendering = hasExtension(physicalDevice, stack, DYNAMIC_RENDERING);
            var features = VkPhysicalDeviceFeatures.calloc(stack);
            VK10.vkGetPhysicalDeviceFeatures(physicalDevice, features);
            Logger.info("Voxy VK probe: dynamicRenderingExtension=" + dynamicRendering
                    //capability of the GPU, not the enabled state Minecraft chose
                    + ", capableVertexPipelineStoresAndAtomics=" + features.vertexPipelineStoresAndAtomics()
                    + ", capableFragmentStoresAndAtomics=" + features.fragmentStoresAndAtomics());
            var depth = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, DEPTH_FORMAT, depth);
            Logger.info("Voxy VK probe: VK_FORMAT_D32_SFLOAT_S8_UINT optimal tiling " + describeDepthFormat(depth));

            for (String name : new String[]{"vkCmdBeginRenderingKHR", "vkCmdEndRenderingKHR",
                    "vkCmdPushDescriptorSetKHR", "vkCmdBeginRenderPass2"}) {
                long address = VK10.vkGetDeviceProcAddr(device, name);
                Logger.info("Voxy VK probe: " + name + " -> " + (address == 0 ? "null" : "0x" + Long.toHexString(address)));
            }
        }
    }

    /**
     * Why Voxy's pure-Vulkan renderer cannot run on this device, or null when it can.
     *
     * Features are judged by what the device was created with, as
     * {@link VulkanDevicePatcher} recorded it: Vulkan forbids using a feature that the
     * GPU supports but the device was not created with.
     */
    public static String missingCapabilities(VkPhysicalDevice physicalDevice, VkDevice device) {
        if (!VulkanDevicePatcher.deviceCreationRecorded()) {
            return "Voxy did not see Minecraft create its Vulkan device, so it cannot tell whether the device enables "
                    + "the features Voxy's Vulkan renderer needs: " + NEEDED_FEATURES;
        }
        try (var stack = MemoryStack.stackPush()) {
            var gpu = VkPhysicalDeviceFeatures.calloc(stack);
            VK10.vkGetPhysicalDeviceFeatures(physicalDevice, gpu);
            boolean gpuOffersDynamicRendering = (device.getCapabilities().apiVersion >= VK13.VK_API_VERSION_1_3
                    || hasExtension(physicalDevice, stack, DYNAMIC_RENDERING))
                    && VulkanDevicePatcher.supportsDynamicRendering(physicalDevice, stack);

            var notEnabled = new ArrayList<String>();
            boolean gpuSupportsOneOfThem = false;
            if (!VulkanDevicePatcher.drawIndirectFirstInstance) {
                notEnabled.add(withGpuSupport("drawIndirectFirstInstance", gpu.drawIndirectFirstInstance()));
                gpuSupportsOneOfThem |= gpu.drawIndirectFirstInstance();
            }
            if (!VulkanDevicePatcher.vertexPipelineStoresAndAtomicsEnabled()) {
                notEnabled.add(withGpuSupport("vertexPipelineStoresAndAtomics", gpu.vertexPipelineStoresAndAtomics()));
                gpuSupportsOneOfThem |= gpu.vertexPipelineStoresAndAtomics();
            }
            if (!VulkanDevicePatcher.fragmentStoresAndAtomicsEnabled()) {
                notEnabled.add(withGpuSupport("fragmentStoresAndAtomics", gpu.fragmentStoresAndAtomics()));
                gpuSupportsOneOfThem |= gpu.fragmentStoresAndAtomics();
            }
            if (!VulkanDevicePatcher.shaderInt64Enabled()) {
                notEnabled.add(withGpuSupport("shaderInt64", gpu.shaderInt64()));
                gpuSupportsOneOfThem |= gpu.shaderInt64();
            }
            if (!VulkanDevicePatcher.dynamicRenderingFeatureEnabled()) {
                notEnabled.add(withGpuSupport("dynamicRendering", gpuOffersDynamicRendering));
                gpuSupportsOneOfThem |= gpuOffersDynamicRendering;
            } else if (!VulkanDevicePatcher.dynamicRenderingExtensionEnabled()
                    && device.getCapabilities().apiVersion < VK13.VK_API_VERSION_1_3) {
                //From Vulkan 1.3 on, dynamic rendering is part of the core API and needs
                //no extension. Minecraft 26.4 asks for Vulkan 1.2, so it needs one.
                notEnabled.add(withGpuSupport(DYNAMIC_RENDERING, gpuOffersDynamicRendering));
                gpuSupportsOneOfThem |= gpuOffersDynamicRendering;
            }
            if (!notEnabled.isEmpty()) {
                return "Minecraft's Vulkan device does not enable " + String.join(", ", notEnabled) + ". "
                        + "Voxy's cull-raster and terrain shaders need vertexPipelineStoresAndAtomics and "
                        + "fragmentStoresAndAtomics to write the visibility buffer, its Vulkan shaders need shaderInt64 "
                        + "to read the 64-bit quad format, drawIndirectFirstInstance to index each section, and "
                        + "dynamicRendering and, below Vulkan 1.3, " + DYNAMIC_RENDERING + "."
                        + (gpuSupportsOneOfThem
                                ? " Voxy's device patch should have turned on the ones the GPU supports:"
                                + " -Dvoxy.patchVulkanDevice=false turns the patch off, and the 'Voxy VK device patch'"
                                + " log lines show what it did"
                                : "");
            }
            //A second check on the same thing: the recorded flags say the device has
            //dynamic rendering, and this asks the driver for the commands themselves.
            if (!VkDynamicRendering.available(device)) {
                return "The driver did not export both Vulkan dynamic rendering commands";
            }
            var depth = VkFormatProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, DEPTH_FORMAT, depth);
            if ((depth.optimalTilingFeatures() & DEPTH_FORMAT_NEEDS) != DEPTH_FORMAT_NEEDS) {
                return "The GPU cannot use VK_FORMAT_D32_SFLOAT_S8_UINT with optimal tiling as both a depth-stencil "
                        + "attachment and a sampled image (" + describeDepthFormat(depth) + "). Voxy's Vulkan "
                        + "renderer draws its depth into an image of that format and its shaders sample it";
            }
            return null;
        }
    }

    private static String withGpuSupport(String feature, boolean gpuSupportsIt) {
        return feature + (gpuSupportsIt ? " (the GPU supports it)" : " (the GPU does not support it)");
    }

    private static String describeDepthFormat(VkFormatProperties depth) {
        int features = depth.optimalTilingFeatures();
        return "depthStencilAttachment=" + ((features & VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0)
                + ", sampledImage=" + ((features & VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) != 0);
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
