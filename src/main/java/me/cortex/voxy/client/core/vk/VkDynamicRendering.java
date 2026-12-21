package me.cortex.voxy.client.core.vk;

import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dynamic rendering entry points, called through the driver's device-level
 * function pointers.
 *
 * Voxy asks Minecraft's device for VK_KHR_dynamic_rendering (see
 * {@link VulkanDevicePatcher}), but LWJGL only puts vkCmdBeginRenderingKHR into
 * the device capabilities of a device it created at API level 1.3 or later.
 * Calling the pointers directly keeps this independent of that table.
 */
public final class VkDynamicRendering {
    private static final Map<Long, Long> BEGIN = new ConcurrentHashMap<>();
    private static final Map<Long, Long> END = new ConcurrentHashMap<>();

    public static void begin(VkCommandBuffer cmd, long renderingInfoAddress) {
        long function = beginPointer(cmd.getDevice());
        JNI.callPPV(cmd.address(), renderingInfoAddress, function);
    }

    public static void end(VkCommandBuffer cmd) {
        long function = endPointer(cmd.getDevice());
        JNI.callPV(cmd.address(), function);
    }

    /** True when the device really exports the dynamic rendering commands. */
    public static boolean available(VkDevice device) {
        return beginPointer(device) != 0 && endPointer(device) != 0;
    }

    static void release(VkDevice device) {
        BEGIN.remove(device.address());
        END.remove(device.address());
    }

    private static long beginPointer(VkDevice device) {
        return resolve(BEGIN, device, "vkCmdBeginRenderingKHR", "vkCmdBeginRendering");
    }

    private static long endPointer(VkDevice device) {
        return resolve(END, device, "vkCmdEndRenderingKHR", "vkCmdEndRendering");
    }

    private static long resolve(Map<Long, Long> cache, VkDevice device, String khr, String core) {
        long key = device.address();
        Long cached = cache.get(key);
        if (cached != null) return cached;
        long pointer = VK10.vkGetDeviceProcAddr(device, khr);
        if (pointer == 0) pointer = VK10.vkGetDeviceProcAddr(device, core);
        if (pointer == 0) pointer = driverProcAddress(device, khr, core);
        cache.put(key, pointer);
        return pointer;
    }

    //The instance level vkGetDeviceProcAddr may still return the driver's device
    //function when the LWJGL table does not have it.
    private static long driverProcAddress(VkDevice device, String khr, String core) {
        var host = MinecraftVkHost.get();
        if (host == null) return 0;
        VkInstance instance = host.instance();
        long getDeviceProcAddr = VK10.vkGetInstanceProcAddr(instance, "vkGetDeviceProcAddr");
        if (getDeviceProcAddr == 0) return 0;
        for (String name : new String[]{khr, core}) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                long address = MemoryUtil.memAddress(stack.UTF8(name));
                long pointer = JNI.callPPP(device.address(), address, getDeviceProcAddr);
                if (pointer != 0) return pointer;
            }
        }
        return 0;
    }

    private VkDynamicRendering() {
    }
}
