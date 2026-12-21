package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.common.Logger;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkBaseOutStructure;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VK14;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeatures;

import static org.lwjgl.system.MemoryStack.stackPush;

/**
 * Adds the Vulkan features Voxy's renderer needs to Minecraft's device creation.
 *
 * Minecraft builds its VkDeviceCreateInfo from a RenderPearl FeatureSet and calls
 * vkCreateDevice once, before any mod is loaded. Device features cannot be turned
 * on afterwards, so the last moment to ask for them is that call: this class
 * rewrites the extension list and the feature chain just before vkCreateDevice
 * runs.
 *
 * Every request is gated on what the GPU supports, and the whole patch is off with
 * -Dvoxy.patchVulkanDevice=false, which leaves Minecraft's device exactly as it
 * would be without Voxy.
 *
 * The patch asks for: vertexPipelineStoresAndAtomics and fragmentStoresAndAtomics
 * (visibility buffer writes), shaderInt64 (the 64-bit quad format in the shaders),
 * drawIndirectCount (vkCmdDrawIndexedIndirectCount), VK_KHR_dynamic_rendering and
 * VK_EXT_memory_budget.
 */
public final class VulkanDevicePatcher {
    private static final String PROPERTY = "voxy.patchVulkanDevice";
    //LWJGL parses the create info again after vkCreateDevice returns (to build the
    //VkDevice capability table), so everything this patch points at must outlive
    //the call. These native blocks live for the process lifetime: a few hundred
    //bytes, allocated once per device creation.
    private static final java.util.List<Object> KEEP_ALIVE = new java.util.ArrayList<>();
    private static final String DYNAMIC_RENDERING = "VK_KHR_dynamic_rendering";

    //What the created device has enabled, read back from the create info after
    //vkCreateDevice succeeded. The GPU supporting a feature is not enough: a
    //renderer may only use a feature that the device was created with.
    private static volatile boolean vertexPipelineStoresAndAtomicsEnabled;
    private static volatile boolean fragmentStoresAndAtomicsEnabled;
    private static volatile boolean shaderInt64Enabled;
    private static volatile boolean drawIndirectCountEnabled;
    static volatile boolean multiDrawIndirect;
    static volatile boolean drawIndirectFirstInstance;
    private static volatile boolean dynamicRenderingFeatureEnabled;
    private static volatile boolean dynamicRenderingExtensionEnabled;
    //Written last, so a reader that sees it true also sees the values above.
    private static volatile boolean deviceCreationRecorded;

    /**
     * Patches {@code info}, runs vkCreateDevice and returns its result.
     */
    public static int createDevice(VkPhysicalDevice physicalDevice, VkDeviceCreateInfo info,
                                   VkAllocationCallbacks allocator, PointerBuffer pDevice) {
        try (MemoryStack stack = stackPush()) {
            if (Boolean.parseBoolean(System.getProperty(PROPERTY, "true"))) {
                try {
                    patch(physicalDevice, info, stack);
                } catch (RuntimeException e) {
                    Logger.error("Voxy could not extend Minecraft's Vulkan device features, the device stays as Minecraft created it", e);
                }
            } else {
                Logger.info("Voxy VK device patch is off (-D" + PROPERTY + "=false): the device stays as Minecraft creates it");
            }
            int result = VK12.vkCreateDevice(physicalDevice, info, allocator, pDevice);
            if (result == VK10.VK_SUCCESS) {
                recordEnabledFeatures(physicalDevice, info, stack);
            }
            return result;
        }
    }

    /**
     * True once Voxy has read back what Minecraft's device was created with. While it
     * is false, every other getter here returns false because nothing was recorded,
     * not because the device lacks the feature.
     */
    public static boolean deviceCreationRecorded() {
        return deviceCreationRecorded;
    }

    /**
     * True when the device was created with vertexPipelineStoresAndAtomics, which
     * stores and atomics on storage buffers and images in the vertex stage require.
     */
    public static boolean vertexPipelineStoresAndAtomicsEnabled() {
        return vertexPipelineStoresAndAtomicsEnabled;
    }

    /**
     * True when the device was created with fragmentStoresAndAtomics, which stores
     * and atomics on storage buffers and images in the fragment stage require.
     */
    public static boolean fragmentStoresAndAtomicsEnabled() {
        return fragmentStoresAndAtomicsEnabled;
    }

    /**
     * True when the device was created with shaderInt64. Voxy's Vulkan shaders read
     * the quad format as 64-bit integers, so they are only valid with it.
     */
    public static boolean shaderInt64Enabled() {
        return shaderInt64Enabled;
    }

    /**
     * True when the device was created with drawIndirectCount, which
     * vkCmdDrawIndexedIndirectCount requires.
     */
    public static boolean drawIndirectCountEnabled() {
        return drawIndirectCountEnabled;
    }

    /**
     * True when the device was created with the dynamicRendering feature, which
     * vkCmdBeginRendering and vkCmdBeginRenderingKHR require.
     */
    public static boolean dynamicRenderingFeatureEnabled() {
        return dynamicRenderingFeatureEnabled;
    }

    /**
     * True when VK_KHR_dynamic_rendering is among the device's enabled extensions.
     * Below Vulkan 1.3 the dynamic rendering commands exist only through it.
     */
    public static boolean dynamicRenderingExtensionEnabled() {
        return dynamicRenderingExtensionEnabled;
    }

    public static volatile boolean independentBlend;
    public static volatile int maxColorAttachments = 1;
    // Zero means that the created device cannot use any SRC1 blend factor.
    public static volatile int maxDualSourceAttachments;

    private static void patch(VkPhysicalDevice physicalDevice, VkDeviceCreateInfo info, MemoryStack stack) {
        var supported = VkPhysicalDeviceFeatures.calloc(stack);
        VK10.vkGetPhysicalDeviceFeatures(physicalDevice, supported);
        boolean dynamicRendering = supportsExtension(physicalDevice, stack, DYNAMIC_RENDERING);

        //Core feature bits: only ask for what the GPU supports. Minecraft passes its
        //core features as pEnabledFeatures; its VkPhysicalDeviceFeatures2 is not in the
        //pNext chain, only the structs linked after it are. So one write to the struct
        //enabledCoreFeatures returns is enough.
        var features = enabledCoreFeatures(info);
        boolean vertexStores = false;
        boolean fragmentStores = false;
        boolean shaderInt64 = false;
        var properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceProperties(physicalDevice, properties);
        boolean coreRendering = physicalDevice.getCapabilities().apiVersion >= VK13.VK_API_VERSION_1_3
                && properties.apiVersion() >= VK13.VK_API_VERSION_1_3;
        if (features != null) {
            if (supported.independentBlend()) features.independentBlend(true);
            if (supported.dualSrcBlend()) features.dualSrcBlend(true);
            if (supported.multiDrawIndirect()) features.multiDrawIndirect(true);
            if (supported.drawIndirectFirstInstance()) features.drawIndirectFirstInstance(true);
            if (supported.vertexPipelineStoresAndAtomics()) {
                features.vertexPipelineStoresAndAtomics(true);
                vertexStores = true;
            }
            if (supported.fragmentStoresAndAtomics()) {
                features.fragmentStoresAndAtomics(true);
                fragmentStores = true;
            }
            if (supported.shaderInt64()) {
                features.shaderInt64(true);
                shaderInt64 = true;
            }
        }

        boolean drawIndirectCount = supportsDrawIndirectCount(physicalDevice, stack)
                && enableDrawIndirectCount(info);

        //Only used by the periodic statistics line; harmless when unused.
        if (supportsExtension(physicalDevice, stack, "VK_EXT_memory_budget")) {
            addExtension(info, "VK_EXT_memory_budget", stack);
        }

        boolean dynamicRenderingFeature = false;
        if ((coreRendering || dynamicRendering) && supportsDynamicRendering(physicalDevice, stack)) {
            dynamicRenderingFeature = enableDynamicRenderingFeature(info);
            if (!coreRendering) addExtension(info, DYNAMIC_RENDERING, stack);
        }

        Logger.info("Voxy VK device patch: vertexPipelineStoresAndAtomics=" + vertexStores
                + ", fragmentStoresAndAtomics=" + fragmentStores
                + ", shaderInt64=" + shaderInt64
                + ", drawIndirectCount=" + drawIndirectCount
                + ", dynamicRenderingExtension=" + dynamicRendering
                + ", dynamicRenderingFeature=" + dynamicRenderingFeature);
    }

    private static void recordEnabledFeatures(VkPhysicalDevice physicalDevice, VkDeviceCreateInfo info, MemoryStack stack) {
        var features = enabledCoreFeatures(info);
        // Read the successful create info even when the device patch is disabled.
        var properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceProperties(physicalDevice, properties);
        maxColorAttachments = properties.limits().maxColorAttachments();
        independentBlend = features != null && features.independentBlend();
        multiDrawIndirect = features != null && features.multiDrawIndirect();
        drawIndirectFirstInstance = features != null && features.drawIndirectFirstInstance();
        maxDualSourceAttachments = features != null && features.dualSrcBlend()
                ? properties.limits().maxFragmentDualSrcAttachments() : 0;
        vertexPipelineStoresAndAtomicsEnabled = features != null && features.vertexPipelineStoresAndAtomics();
        fragmentStoresAndAtomicsEnabled = features != null && features.fragmentStoresAndAtomics();
        shaderInt64Enabled = features != null && features.shaderInt64();
        var vulkan12 = findVulkan12Features(info);
        drawIndirectCountEnabled = vulkan12 != null && vulkan12.drawIndirectCount();
        dynamicRenderingFeatureEnabled = hasDynamicRenderingFeature(info);
        dynamicRenderingExtensionEnabled = extensionEnabled(info, DYNAMIC_RENDERING);
        deviceCreationRecorded = true;
        Logger.info("Voxy VK device created with vertexPipelineStoresAndAtomics=" + vertexPipelineStoresAndAtomicsEnabled
                + ", fragmentStoresAndAtomics=" + fragmentStoresAndAtomicsEnabled
                + ", shaderInt64=" + shaderInt64Enabled
                + ", drawIndirectCount=" + drawIndirectCountEnabled
                + ", independentBlend=" + independentBlend
                + ", multiDrawIndirect=" + multiDrawIndirect
                + ", drawIndirectFirstInstance=" + drawIndirectFirstInstance
                + ", maxDualSourceAttachments=" + maxDualSourceAttachments
                + ", dynamicRenderingFeature=" + dynamicRenderingFeatureEnabled
                + ", dynamicRenderingExtension=" + dynamicRenderingExtensionEnabled);
    }

    /**
     * The core feature struct the device is created with, or null when there is none.
     * Vulkan accepts it in two places: as pEnabledFeatures, which Minecraft uses, or as
     * a VkPhysicalDeviceFeatures2 in the pNext chain with pEnabledFeatures left null.
     * Reading both keeps the patch and the record right for either form.
     */
    private static VkPhysicalDeviceFeatures enabledCoreFeatures(VkDeviceCreateInfo info) {
        var features = info.pEnabledFeatures();
        if (features != null) {
            return features;
        }
        long features2 = findInChain(info, VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        return features2 == 0 ? null : VkPhysicalDeviceFeatures2.createSafe(features2).features();
    }

    /**
     * True when the pNext chain turns on dynamicRendering, through either of the two
     * structs that carry it. Vulkan allows only one of them in a chain.
     */
    private static boolean hasDynamicRenderingFeature(VkDeviceCreateInfo info) {
        long vulkan13 = findInChain(info, VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES);
        if (vulkan13 != 0 && VkPhysicalDeviceVulkan13Features.createSafe(vulkan13).dynamicRendering()) {
            return true;
        }
        long dynamicRendering = findInChain(info, VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES);
        return dynamicRendering != 0
                && VkPhysicalDeviceDynamicRenderingFeatures.createSafe(dynamicRendering).dynamicRendering();
    }

    private static boolean extensionEnabled(VkDeviceCreateInfo info, String name) {
        var names = info.ppEnabledExtensionNames();
        int count = names == null ? 0 : names.remaining();
        for (int i = 0; i < count; i++) {
            if (MemoryUtil.memUTF8(names.get(i)).equals(name)) return true;
        }
        return false;
    }

    static boolean supportsDynamicRendering(VkPhysicalDevice physicalDevice, MemoryStack stack) {
        var rendering = VkPhysicalDeviceDynamicRenderingFeatures.calloc(stack).sType$Default();
        var features = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(rendering.address());
        VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, features);
        return rendering.dynamicRendering();
    }

    private static boolean supportsDrawIndirectCount(VkPhysicalDevice physicalDevice, MemoryStack stack) {
        var vulkan12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
        var features2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(vulkan12);
        VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, features2);
        return vulkan12.drawIndirectCount();
    }

    /**
     * Sets drawIndirectCount on the Vulkan 1.2 feature struct Minecraft already has in
     * the chain, and returns true when it did.
     *
     * Minecraft always has that struct, because it requires timelineSemaphore and
     * hostQueryReset. If it is ever missing, the flag stays off and Voxy draws with a
     * fixed count: a second Vulkan 1.2 struct next to the single-feature structs it
     * replaces would be invalid.
     */
    private static boolean enableDrawIndirectCount(VkDeviceCreateInfo info) {
        var vulkan12 = findVulkan12Features(info);
        if (vulkan12 == null) {
            return false;
        }
        vulkan12.drawIndirectCount(true);
        return true;
    }

    private static VkPhysicalDeviceVulkan12Features findVulkan12Features(VkDeviceCreateInfo info) {
        long node = findInChain(info, VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES);
        return node == 0 ? null : VkPhysicalDeviceVulkan12Features.createSafe(node);
    }

    /**
     * Address of the first struct of type {@code sType} in the pNext chain of
     * {@code info}, or 0 when the chain has none.
     */
    private static long findInChain(VkDeviceCreateInfo info, int sType) {
        long node = info.pNext();
        while (node != 0) {
            var base = VkBaseOutStructure.createSafe(node);
            if (base.sType() == sType) {
                return node;
            }
            var next = base.pNext();
            long nextAddress = next == null ? 0 : next.address();
            if (nextAddress == node) break;
            node = nextAddress;
        }
        return 0;
    }

    /**
     * Sets dynamicRendering in the pNext chain: on an existing Vulkan 1.3 feature
     * struct when Minecraft already has one, otherwise on a new one added in front.
     * Returns true when the flag ends up enabled.
     */
    private static boolean enableDynamicRenderingFeature(VkDeviceCreateInfo info) {
        long head = info.pNext();
        long node = head;
        while (node != 0) {
            var base = VkBaseOutStructure.createSafe(node);
            int sType = base.sType();
            if (sType == VK14.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES
                    || sType == KHRDynamicRendering.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES_KHR) {
                VkPhysicalDeviceDynamicRenderingFeatures.createSafe(node).dynamicRendering(true);
                return true;
            }
            if (sType == VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES) {
                //Only flip the bit: the other 1.3 features in this struct are
                //Minecraft's choice (synchronization2 and friends) and must stay.
                VkPhysicalDeviceVulkan13Features.createSafe(node).dynamicRendering(true);
                return true;
            }
            var next = base.pNext();
            long nextAddress = next == null ? 0 : next.address();
            if (nextAddress == node) break;
            node = nextAddress;
        }
        //A struct that carries only the dynamic rendering flag: it cannot turn off
        //any feature Minecraft asked for.
        var dynamicRendering = VkPhysicalDeviceDynamicRenderingFeatures.calloc().sType$Default()
                .dynamicRendering(true)
                .pNext(head);
        KEEP_ALIVE.add(dynamicRendering);
        info.pNext(dynamicRendering.address());
        return true;
    }

    private static void addExtension(VkDeviceCreateInfo info, String name, MemoryStack stack) {
        var existing = info.ppEnabledExtensionNames();
        int count = existing == null ? 0 : existing.remaining();
        Logger.info("Voxy VK device patch: Minecraft asked for " + count + " device extensions");
        for (int i = 0; i < count; i++) {
            var existingName = MemoryUtil.memUTF8(existing.get(i));
            if (existingName.equals(name)) return;
        }
        var nameBuffer = MemoryUtil.memUTF8(name);
        KEEP_ALIVE.add(nameBuffer);
        long address = MemoryUtil.memAddress(nameBuffer);
        var names = MemoryUtil.memAllocPointer(count + 1);
        KEEP_ALIVE.add(names);
        for (int i = 0; i < count; i++) {
            names.put(i, existing.get(i));
        }
        names.put(count, address);
        //absolute puts do not move the position, so set it explicitly before flip
        names.position(count + 1).flip();
        info.ppEnabledExtensionNames(names);
        Logger.info("Voxy VK device patch: asked for " + info.enabledExtensionCount() + " device extensions");
    }

    private static boolean supportsExtension(VkPhysicalDevice physicalDevice, MemoryStack stack, String wanted) {
        var count = stack.mallocInt(1);
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, count, null);
        if (count.get(0) <= 0) return false;
        //Native memory: a whole extension list does not fit in a MemoryStack frame
        //when the call stack above already holds frames.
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

    private VulkanDevicePatcher() {
    }
}
