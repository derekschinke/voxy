package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.texture.TextureAccess;
import net.irisshaders.iris.pipeline.CustomTextureManager;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;

import java.lang.reflect.Field;

/** Borrowed handles for the current draw. A pack may omit either texture. */
public record IrisPackTextures(Texture noise, Texture water) {
    public record Texture(long view, long sampler) {}

    private static boolean warned;

    /** Read on the render thread after Iris finishes its final pass. */
    public static IrisPackTextures current() {
        if (!IrisUtil.IRIS_INSTALLED) return null;
        try {
            return Access.read();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            if (!warned) {
                warned = true;
                Logger.warn("Voxy could not read the Iris Vulkan pack textures. Check the Iris version.", failure);
            }
            return null;
        }
    }

    // Keep Iris classes out of the path used when Iris is absent.
    private static final class Access {
        private static Field textureManager;

        static IrisPackTextures read() throws ReflectiveOperationException {
            if (!IrisUtil.irisPipelineActive() || IrisUtil.irisShadowActive()
                    || !(Iris.getRenderBackend() instanceof VulkanRenderBackend backend)
                    || !(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline)
                    || backend.activeHeap == null) return null;

            // Only cache the field. Pack reloads replace the manager and its textures.
            if (textureManager == null) {
                var field = IrisRenderingPipeline.class.getDeclaredField("customTextureManager");
                field.setAccessible(true);
                textureManager = field;
            }
            var manager = (CustomTextureManager) textureManager.get(pipeline);
            var heap = backend.activeHeap;
            var noise = manager == null ? null : manager.getNoiseTexture();
            var water = manager == null ? null
                    : manager.getCustomTextureIdMap(TextureStage.GBUFFERS_AND_SHADOW).get("gaux4");
            return new IrisPackTextures(custom(heap, noise), custom(heap, water));
        }

        private static Texture custom(VulkanSamplerHeap heap, TextureAccess texture) {
            if (texture == null) return null;
            try {
                return borrow(heap, texture.getTextureView(), texture.getSampling());
            } catch (UnsupportedOperationException unavailable) {
                // TextureAccess allows implementations without a GPU texture view.
                return null;
            }
        }


        private static Texture borrow(VulkanSamplerHeap heap, GpuTextureView view, GlSampler sampler) {
            if (!(view instanceof VulkanGpuTextureView vk) || vk.vkImageView() == 0 || sampler == null) return null;
            long handle = heap.sampler(sampler);
            return handle == 0 ? null : new Texture(vk.vkImageView(), handle);
        }
    }
}
