package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkQueue;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

//Wraps the Vulkan device Voxy renders on. Voxy never creates its own device:
// when MC 26.2 runs on its native Vulkan backend, Voxy ADOPTS the game's
// VkInstance/VkDevice/queue via IVkHost and allocates only its own command pool.
// MC owns (and destroys) the device/instance, so destroy() tears down only the
// command pool Voxy created here.
public final class VulkanContext {
    /** Minecraft's device as Voxy adopted it; VkFrameCtx takes its frame fences from here. */
    public final IVkHost host;
    public final VkInstance instance;
    public final VkPhysicalDevice physicalDevice;
    public final VkDevice device;
    public final VkQueue queue;
    public final int queueFamily;
    public final boolean hasDrawIndirectCount;
    public final int indirectBatchLimit;
    public final long maxStorageBufferRange;
    // The old global opt-in also changed traversal and caused flicker on multiple
    // platforms. Keep each experiment independent until native tests pass.
    private static final boolean ENABLE_SUBGROUP_PATHS = false;

    public final boolean subgroupArithmetic;
    // Whether the optional Hi-Z shader can use subgroup shuffles on this device.
    public final boolean deviceSupportsSubgroups;
    public final int subgroupSize;
    final VkPrefixScan supportedPrefixScan;
    public final int traversalWorkSizeBits;
    public final String deviceName;
    /**
     * Older MoltenVK versions enable SPIRV-Cross' discarded-fragment store
     * checks on every GPU.  On the non-Apple Mac GPU families those checks use
     * helper-thread state that is not reliable: covered fragments can be
     * classified as helpers, leaving depth behind without a colour store.
     *
     * The Vulkan terrain shader avoids OpKill on that hardware so MoltenVK
     * never takes the affected conversion path.  Apple GPUs and every
     * non-macOS Vulkan implementation keep the regular discard shader.
     */
    public final boolean needsSampleMaskDiscard;
    public final long commandPool;
    private VkPhysicalDeviceSubgroupProperties subgroupProps;

    public static VulkanContext adopt(IVkHost host) { return new VulkanContext(host); }

    private VulkanContext(IVkHost host) {
        this.host = host;
        this.instance = host.instance();
        this.physicalDevice = host.physicalDevice();
        this.device = host.device();
        this.queue = host.graphicsQueue();
        this.queueFamily = host.graphicsQueueFamily();
        //Enabled on the device, which is stricter than supported by the GPU: with
        //-Dvoxy.patchVulkanDevice=false the GPU supports it and the device lacks it.
        var subgroup = querySubgroupProperties(this.physicalDevice);
        this.subgroupProps = subgroup;
        this.subgroupSize = subgroup != null ? subgroup.subgroupSize() : 1;
        int ops = subgroup != null ? subgroup.supportedOperations() : 0;
        int stages = subgroup != null ? subgroup.supportedStages() : 0;
        String name;
        int vendorId;
        try (MemoryStack stack = stackPush()) {
            var props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(this.physicalDevice, props);
            name = props.deviceNameString();
            this.supportedPrefixScan = VkPrefixScan.supported(ops, stages, subgroupSize,
                    props.limits().maxComputeWorkGroupSize(0), props.limits().maxComputeWorkGroupInvocations(),
                    props.limits().maxComputeSharedMemorySize());
            this.deviceSupportsSubgroups = supportsHiZ(ops, stages, subgroupSize,
                    props.limits().maxComputeWorkGroupSize(0), props.limits().maxComputeWorkGroupInvocations(),
                    props.limits().maxComputeSharedMemorySize(), props.limits().maxPerStageDescriptorStorageImages(),
                    props.limits().maxDescriptorSetStorageImages());
            this.subgroupArithmetic = ENABLE_SUBGROUP_PATHS && this.deviceSupportsSubgroups;
            this.traversalWorkSizeBits = traversalBits(Boolean.getBoolean("voxy.vkTraversal64"), ops, stages,
                    subgroupSize, props.limits().maxComputeWorkGroupSize(0), props.limits().maxComputeWorkGroupInvocations());
            this.maxStorageBufferRange = Integer.toUnsignedLong(props.limits().maxStorageBufferRange());
            this.indirectBatchLimit = indirectBatchLimit(VulkanDevicePatcher.multiDrawIndirect,
                    props.limits().maxDrawIndirectCount());
            // The GPU count cannot be split across submissions without rewriting its buffer.
            // Fall back to zero-filled, fixed-count batches on devices with a smaller limit.
            this.hasDrawIndirectCount = VulkanDevicePatcher.drawIndirectCountEnabled()
                    && this.indirectBatchLimit >= me.cortex.voxy.client.core.vk.render.VkViewport.OPAQUE_DRAW_COUNT;
            vendorId = props.vendorID();
            var cpci = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(this.queueFamily);
            var pPool = stack.mallocLong(1);
            check(vkCreateCommandPool(this.device, cpci, null, pPool), "vkCreateCommandPool(adopted)");
            this.commandPool = pPool.get(0);
        }
        boolean macOS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");
        this.needsSampleMaskDiscard = macOS && vendorId != 0x106B;//Apple's PCI vendor id
        this.deviceName = name + " (MC host)";
        Logger.info("Voxy Vulkan context adopted Minecraft device: " + this.deviceName
                + " (drawIndirectCount=" + this.hasDrawIndirectCount
                + ", indirectBatchLimit=" + this.indirectBatchLimit
                + ", sampleMaskDiscard=" + this.needsSampleMaskDiscard
                + ", subgroupArithmetic=" + this.subgroupArithmetic
                + " (deviceCapable=" + this.deviceSupportsSubgroups + ", gate=" + ENABLE_SUBGROUP_PATHS + ")"
                + ", traversalThreads=" + (1 << this.traversalWorkSizeBits)
                + ", supportedPrefixScan=" + this.supportedPrefixScan
                + ", subgroupSize=" + this.subgroupSize + ")");
    }

    static int traversalBits(boolean requested, int ops, int stages, int width, int maxX, int maxInvocations) {
        // Try one 64-lane or two 32-lane subgroups independently of the Hi-Z and scan options.
        return requested && (ops & VK_SUBGROUP_FEATURE_BASIC_BIT) != 0 && (stages & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                && (width == 32 || width == 64) && maxX >= 64 && maxInvocations >= 64 ? 6 : 5;
    }

    static boolean supportsHiZ(int ops, int stages, int width, int maxX, int maxInvocations,
                               int sharedBytes, int stageImages, int setImages) {
        int required = VK_SUBGROUP_FEATURE_BASIC_BIT | VK_SUBGROUP_FEATURE_SHUFFLE_BIT;
        return (ops & required) == required && (stages & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                && width >= 4 && width <= 128 && 256 % width == 0
                && maxX >= 256 && maxInvocations >= 256 && sharedBytes >= 256 * Float.BYTES
                && stageImages >= 6 && setImages >= 6;
    }

    public static int indirectBatchLimit(boolean multiDraw, int unsignedLimit) {
        return multiDraw ? Math.clamp(Integer.toUnsignedLong(unsignedLimit), 1, Integer.MAX_VALUE) : 1;
    }

    private static VkPhysicalDeviceSubgroupProperties querySubgroupProperties(VkPhysicalDevice pd) {
        try (MemoryStack stack = stackPush()) {
            //VkPhysicalDeviceSubgroupProperties is a PROPERTIES struct: it extends
            // VkPhysicalDeviceProperties2, not VkPhysicalDeviceFeatures2. Chaining it
            // into vkGetPhysicalDeviceFeatures2 is invalid usage (VUID-VkPhysicalDeviceFeatures2-pNext-pNext)
            // and leaves the struct at its calloc'd zeroes, so supportedOperations
            // read back 0 and subgroup support was reported absent on EVERY device.
            var sg = VkPhysicalDeviceSubgroupProperties.calloc(stack).sType$Default();
            var p2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(sg.address());
            VK11.vkGetPhysicalDeviceProperties2(pd, p2);
            // Return a malloc'd copy so the caller can read it past the stack frame.
            var copy = VkPhysicalDeviceSubgroupProperties.malloc();
            copy.set(sg);
            return copy;
        }
    }

    private long storageAlign = -1;
    /** minStorageBufferOffsetAlignment of the physical device. */
    public long storageBufferOffsetAlignment() {
        if (this.storageAlign == -1) {
            try (MemoryStack stack = stackPush()) {
                var props = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(this.physicalDevice, props);
                this.storageAlign = props.limits().minStorageBufferOffsetAlignment();
            }
        }
        return this.storageAlign;
    }

    private long uniformAlign = -1;
    /** minUniformBufferOffsetAlignment of the physical device. */
    public long uniformBufferOffsetAlignment() {
        if (this.uniformAlign == -1) {
            try (MemoryStack stack = stackPush()) {
                var props = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(this.physicalDevice, props);
                this.uniformAlign = props.limits().minUniformBufferOffsetAlignment();
            }
        }
        return this.uniformAlign;
    }

    //Device memory properties are immutable for the device lifetime; cache them
    // instead of re-querying the driver per allocation. Freed in destroy().
    private VkPhysicalDeviceMemoryProperties memoryProperties;
    public int findMemoryType(int typeBits, int required) {
        if (this.memoryProperties == null) {
            this.memoryProperties = VkPhysicalDeviceMemoryProperties.malloc();
            vkGetPhysicalDeviceMemoryProperties(this.physicalDevice, this.memoryProperties);
        }
        var mem = this.memoryProperties;
        for (int i = 0; i < mem.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0 && (mem.memoryTypes(i).propertyFlags() & required) == required) return i;
        }
        throw new IllegalStateException("No suitable VK memory type");
    }

    public void destroy() {
        vkDeviceWaitIdle(this.device);
        vkDestroyCommandPool(this.device, this.commandPool, null);
        if (this.subgroupProps != null) {
            this.subgroupProps.free();
            this.subgroupProps = null;
        }
        if (this.memoryProperties != null) {
            this.memoryProperties.free();
            this.memoryProperties = null;
        }
        //Host mode: MC owns the device/instance — only the command pool above was ours.
    }
}
