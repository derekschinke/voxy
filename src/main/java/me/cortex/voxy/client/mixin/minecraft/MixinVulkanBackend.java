package me.cortex.voxy.client.mixin.minecraft;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import me.cortex.voxy.client.core.vk.VulkanDevicePatcher;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Redirects Minecraft's only vkCreateDevice call so Voxy can ask for the features
 * its renderer needs (storage access in the vertex/fragment stages, shaderInt64,
 * drawIndirectCount and VK_KHR_dynamic_rendering) before the device exists.
 *
 * Minecraft keeps creating the device: the patch only edits the create info, and
 * the original call still runs with the original arguments otherwise.
 */
@Mixin(VulkanBackend.class)
public class MixinVulkanBackend {
    @Redirect(method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCreateDevice(Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I"))
    private static int voxy$patchDeviceCreateInfo(VkPhysicalDevice physicalDevice, VkDeviceCreateInfo createInfo,
                                                  VkAllocationCallbacks allocator, PointerBuffer pDevice) {
        return VulkanDevicePatcher.createDevice(physicalDevice, createInfo, allocator, pDevice);
    }
}
