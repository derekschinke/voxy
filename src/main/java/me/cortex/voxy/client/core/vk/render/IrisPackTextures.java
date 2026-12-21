package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.image.ImageHolder;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.WorldRenderTargets;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Ask Iris for the same sampler suppliers as the OpenGL Voxy pass. Only Iris owns the views. */
final class IrisPackTextures implements SamplerHolder, ImageHolder {
    private final Map<String, String> types = new LinkedHashMap<>();
    private final Map<String, TextureBinding> textures = new LinkedHashMap<>();
    private final StringBuilder layout = new StringBuilder();
    private final int firstBinding;

    IrisPackTextures(IrisShaderPatch patch, String source, boolean translucent, boolean beforeDeferred,
                     int firstBinding, VkShaderPipeline.GfxDesc desc) {
        this.firstBinding = firstBinding;
        Map<String, String> requested = new LinkedHashMap<>();
        if (patch.getSamplerSet() != null) requested.putAll(patch.getSamplerSet());
        var declarations = PackUniforms.UNIFORM.matcher(source);
        while (declarations.find()) {
            if (declarations.group(1).contains("sampler")) {
                requested.putIfAbsent(declarations.group(2), declarations.group(1));
            }
        }
        source = declarations.replaceAll("");
        for (var entry : requested.entrySet()) {
            String name = entry.getKey();
            if (!Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(source).find()) continue;
            switch (name) {
                case "tex" -> layout.append("#define tex blockModelAtlas\n");
                case "lightmap" -> layout.append("#define lightmap lightSampler\n");
                case "vxDepthTexOpaque", "vxDepthTexTrans" -> {
                    // Never sample the writable depth attachment. During translucency the
                    // most recent completed Voxy depth is the copy taken after opaque draws.
                    layout.append("#define ").append(name).append(translucent ? " vxOpaqueSnapshot\n" : " depthTex\n");
                }
                default -> types.put(name, entry.getValue());
            }
        }
        if (types.isEmpty()) return;
        var iris = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        // Both Voxy draws run before deferred shading, while Iris still uses its opaque targets.
        iris.addGbufferOrShadowSamplers(this, this,
                beforeDeferred ? iris::getFlippedAfterPrepare : iris::getFlippedAfterTranslucent,
                false, true, true, false,
                beforeDeferred ? WorldRenderTargets.Phase.OPAQUE : WorldRenderTargets.Phase.TRANSLUCENT);
        // Voxy runs after Iris closes the opaque pass, before copyPreTranslucentDepth.
        // The opaque scene is still the current Minecraft depth. Later snapshots are stale.
        if (beforeDeferred) {
            var targets = ((IrisRenderingPipelineAccessor) iris).getRenderTargets();
            for (String name : new String[] {"depthtex1", "depthtex2"}) {
                var binding = textures.get(name);
                if (binding != null && name.equals(binding.key())) {
                    textures.put(name, new TextureBinding(name, () -> targets.getDepthTextureView(0), binding.sampler()));
                }
            }
        }
        int binding = firstBinding;
        for (String name : types.keySet()) {
            if (!textures.containsKey(name)) throw new IllegalStateException("Missing Iris sampler " + name);
            desc.bindings.add(VkShaderPipeline.sampler(binding));
            layout.append("layout(binding=").append(binding++).append(") uniform ")
                    .append(types.get(name)).append(' ').append(name).append(";\n");
        }
        bind(null, 0); // Validate before choosing the pack pipeline for the frame.
    }

    String names() {
        return types.keySet().toString();
    }

    String layout() {
        return layout.toString();
    }

    @Override
    public boolean hasSampler(String name) {
        return types.containsKey(name);
    }

    @Override
    public boolean addTextureSampler(TextureBinding texture, boolean defaultSampler, String... names) {
        boolean matched = false;
        for (String name : names) {
            if ("depthtex0".equals(name)) {
                // The gbuffer and post-processing providers expose different
                // aliases for the same scene depth. Keep custom bindings first.
                for (String alias : new String[]{"depthtex", "gdepthtex"}) {
                    if (hasSampler(alias)) {
                        textures.putIfAbsent(alias, texture);
                        matched = true;
                    }
                }
            }
            if (hasSampler(name)) {
                textures.put(name, texture);
                matched = true;
            }
        }
        return matched;
    }

    @Override public void addExternalSampler(int texture, String... names) {}
    @Override public boolean hasImage(String name) { return false; }
    @Override public void addTextureImage(Supplier<GpuTextureView> view, InternalTextureFormat format, String name) {}
    @Override public void addImage(Supplier<IrisImage> image, InternalTextureFormat format, String name) {}

    // Resolve at draw time. Iris flips color buffers and can replace images during a resize.
    void bind(VkShaderPipeline.Binder binder, long nearestSampler) {
        if (types.isEmpty()) return;
        var heap = ((VulkanRenderBackend) Iris.getRenderBackend()).activeHeap;
        int binding = firstBinding;
        for (String name : types.keySet()) {
            var texture = textures.get(name);
            long view;
            if (texture.image() != null) {
                var image = texture.image().get();
                view = image == null ? 0 : image.getView();
            } else {
                var gpu = texture.texture().get();
                view = gpu instanceof VulkanGpuTextureView vk && !vk.isClosed() ? vk.vkImageView() : 0;
            }
            if (view == 0) throw new IllegalStateException("Missing Iris image for " + name);
            GlSampler sampler = texture.sampler() == null ? null : texture.sampler().get();
            long handle = nearestSampler;
            if (sampler != null) {
                var settings = sampler.description();
                boolean comparison = types.get(name).endsWith("Shadow");
                if (settings.hardwareShadow() != comparison) {
                    settings = new GlSampler.Description(settings.linear(), settings.linearMips(),
                            settings.mipmapped(), comparison, settings.clamp());
                }
                handle = heap.sampler(settings);
            }
            if (binder != null) binder.sampler(binding, view, handle, IrisShadowMaps.LAYOUT);
            binding++;
        }
    }
}
