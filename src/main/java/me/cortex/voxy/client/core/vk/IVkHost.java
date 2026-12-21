package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;

/**
 * The PURE-VK integration seam. When Minecraft 26.2+ itself runs on its
 * experimental Vulkan backend ("Prefer Vulkan" Graphics API setting), Voxy must
 * not create a second device: it adopts the game's device and records into the
 * game's frame. An adapter implements this against Blaze3D's Vulkan internals.
 *
 * This is also THE macOS path: MoltenVK has no VK_KHR_external_memory_fd, so
 * the GL-interop hybrid can never run there — on Mac, Voxy-on-Vulkan requires
 * MC-on-Vulkan (which vanilla 26.2 officially supports via MoltenVK).
 */
public interface IVkHost {
    VkInstance instance();
    VkPhysicalDevice physicalDevice();
    VkDevice device();
    VkQueue graphicsQueue();
    int graphicsQueueFamily();

    /** Command buffer currently recording for this frame's world rendering, at the LOD injection point. */
    VkCommandBuffer frameCommandBuffer();

    /**
     * A fence that completes once the GPU has finished the submit Minecraft is building now, the
     * one that will carry the commands recorded into {@link #frameCommandBuffer()}. It records
     * no command. Poll it with {@code awaitCompletion(0)}; close it when done with it.
     */
    GpuFence fenceForCurrentSubmit();

    /** Run on the render thread when the current submit has completed or been discarded. */
    default void queueAfterSubmit(Runnable destroy) {
        throw new IllegalStateException("Host does not support deferred teardown");
    }
}
