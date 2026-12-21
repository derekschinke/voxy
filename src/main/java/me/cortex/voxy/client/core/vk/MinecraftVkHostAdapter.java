package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;

//IVkHost backed by MC 26.2's live Blaze3D Vulkan device. The device-level
// handles (instance/physical device/device/queue+family) are pulled directly
// from MC's VulkanDevice and are stable for the device lifetime. The per-frame
// command buffer is resolved live from MC's persistent command encoder; the
// world colour/depth attachments are passed straight to the render core each
// frame from the Sodium hook's output target, so the adapter holds no per-frame
// state.
public final class MinecraftVkHostAdapter implements IVkHost {
    private final VulkanDevice device;

    public MinecraftVkHostAdapter(VulkanDevice device) {
        this.device = device;
    }

    @Override public VkInstance instance() { return this.device.instance().vkInstance(); }
    @Override public VkPhysicalDevice physicalDevice() { return this.device.vkDevice().getPhysicalDevice(); }
    @Override public VkDevice device() { return this.device.vkDevice(); }
    @Override public VkQueue graphicsQueue() { return this.device.graphicsQueue().vkQueue(); }
    @Override public int graphicsQueueFamily() { return this.device.graphicsQueue().queueFamilyIndex(); }

    //MC's encoder only exposes the command buffer it records into through a
    // private field; read it reflectively (a mixin accessor for a com.mojang
    // class is rejected by Mixin at class load time).
    private static final java.lang.reflect.Method ENCODER_COMMAND_BUFFER;
    static {
        try {
            //VulkanCommandEncoder.commandBuffer() returns the command buffer the
            //encoder is recording into, starting the recording if needed; the raw
            //field can hold a buffer that already ended.
            var method = VulkanCommandEncoder.class.getDeclaredMethod("commandBuffer");
            method.setAccessible(true);
            ENCODER_COMMAND_BUFFER = method;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    //True while Minecraft's encoder has a render pass open on its command buffer.
    //Recording our own vkCmdBeginRenderPass2 then would nest two passes.
    public boolean minecraftRenderPassOpen() {
        try {
            var encoder = (VulkanCommandEncoder) this.device.createCommandEncoder();
            var field = VulkanCommandEncoder.class.getDeclaredField("currentRenderPass");
            field.setAccessible(true);
            return field.get(encoder) != null;
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }

    /** A command buffer from Minecraft's pool that the encoder has begun recording. */
    public VkCommandBuffer allocateTransientCommandBuffer() {
        return ((VulkanCommandEncoder) this.device.createCommandEncoder()).allocateAndBeginTransientCommandBuffer();
    }

    //Minecraft 26.4: VulkanCommandEncoder.createFence keeps the index of the submit being built
    // (currentSubmitIndex). awaitCompletion(0) returns false for that submit while it is still
    // being built, and otherwise checks Minecraft's submit timeline semaphore with
    // vkWaitSemaphores and a timeout of 0. The validation layer sees that check, so it agrees
    // with Voxy on which command buffers have finished.
    @Override
    public GpuFence fenceForCurrentSubmit() {
        return this.device.createCommandEncoder().createFence();
    }

    @Override
    public void queueAfterSubmit(Runnable destroy) {
        var encoder = (VulkanCommandEncoder) this.device.createCommandEncoder();
        encoder.queueForDestroy(destroy::run);
    }

    @Override
    public VkCommandBuffer frameCommandBuffer() {
        //MC's persistent per-frame encoder; the command buffer it is currently
        // recording into (null outside a render pass)
        var encoder = (VulkanCommandEncoder) this.device.createCommandEncoder();
        try {
            return (VkCommandBuffer) ENCODER_COMMAND_BUFFER.invoke(encoder);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read MC's current Vulkan command buffer", e);
        }
    }
}
