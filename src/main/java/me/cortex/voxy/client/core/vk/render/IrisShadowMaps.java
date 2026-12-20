package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;

import java.lang.reflect.Field;

/** Iris owns these handles. Use them only for the current draw and never destroy them. */
public record IrisShadowMaps(long depth0, long depth1, long color0,
                             long depthSampler, long depthSampler1, long colorSampler) {
    public static final int LAYOUT = MinecraftVkHost.IMAGE_LAYOUT;
    private static boolean warned;

    /** Call on the render thread after Iris finishes the world pass. Returns null without a complete set. */
    public static IrisShadowMaps current() {
        if (!IrisUtil.IRIS_INSTALLED) return null;
        try {
            return Access.read();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            if (!warned) {
                warned = true;
                Logger.warn("Voxy could not read the Iris Vulkan shadow maps. Check the Iris version.", failure);
            }
            return null;
        }
    }

    // Keep optional Iris types out of the class loaded when Iris is absent.
    private static final class Access {
        private static Field shadowTargets;

        private static IrisShadowMaps read() throws ReflectiveOperationException {
            if (!IrisUtil.irisPipelineActive() || IrisUtil.irisShadowActive()
                    || !(Iris.getRenderBackend() instanceof VulkanRenderBackend backend)
                    || !(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline)
                    || !pipeline.hasShadowRenderTargets()) return null;

            var heap = backend.activeHeap;
            if (heap == null) return null;
            // Iris 1.12.4 exposes a presence check but no getter. Cache only the field across reloads.
            if (shadowTargets == null) {
                var field = IrisRenderingPipeline.class.getDeclaredField("shadowRenderTargets");
                field.setAccessible(true);
                shadowTargets = field;
            }
            var maps = (ShadowRenderTargets) shadowTargets.get(pipeline);
            if (maps == null || maps.getRenderTargetCount() == 0) return null;
            var color = maps.get(0);
            if (color == null) return null;
            boolean flipped = maps.isFlipped(0);
            var sampler = flipped ? color.getAltSampler() : color.getMainSampler();
            long color0 = view(color.getTextureView(flipped, sampler.description().mipmapped()));
            long depth0 = view(maps.getDepthTextureView(0));
            long depth1 = view(maps.getDepthTextureView(1));
            if (color0 == 0 || depth0 == 0 || depth1 == 0) return null;

            return new IrisShadowMaps(depth0, depth1, color0,
                    heap.sampler(comparison(maps.getSamplerFor(0))),
                    heap.sampler(comparison(maps.getSamplerFor(1))), heap.sampler(sampler));
        }

        private static long view(GpuTextureView view) {
            return view instanceof VulkanGpuTextureView vk ? vk.vkImageView() : 0;
        }

        private static GlSampler.Description comparison(GlSampler sampler) {
            // Voxy uses sampler2DShadow even when the pack compares raw depth in its shader.
            var settings = sampler.description();
            return new GlSampler.Description(settings.linear(), settings.linearMips(),
                    settings.mipmapped(), true, true);
        }
    }
}
