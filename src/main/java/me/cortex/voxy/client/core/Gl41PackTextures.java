package me.cortex.voxy.client.core;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.image.ImageHolder;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.WorldRenderTargets;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.lwjgl.opengl.GL41C.*;

/** Ask Iris to resolve pack aliases, custom textures and flipped targets as it does for terrain. */
final class Gl41PackTextures implements SamplerHolder, ImageHolder {
    record Texture(int id, int sampler, int target, int binding) {
        Texture(int id, int sampler) {
            this(id, sampler, GL_TEXTURE_2D, GL_TEXTURE_BINDING_2D);
        }
    }

    private final Set<String> names;
    private final Map<String, TextureBinding> bindings = new HashMap<>();

    Gl41PackTextures(IrisRenderingPipeline iris, Set<String> names) {
        this.names = names;
        iris.addGbufferOrShadowSamplers(this, this, iris::getFlippedAfterPrepare,
                false, true, true, false, WorldRenderTargets.Phase.OPAQUE);
    }

    @Override
    public boolean hasSampler(String name) {
        return names.contains(name);
    }

    @Override
    public boolean addTextureSampler(TextureBinding binding, boolean defaultSampler, String... names) {
        boolean used = false;
        for (String name : names) {
            if (hasSampler(name)) {
                bindings.put(name, binding);
                used = true;
            }
        }
        return used;
    }

    @Override
    public void addExternalSampler(int texture, String... names) {
        // The renderer already binds the lightmap and block atlas.
    }

    @Override
    public boolean hasImage(String name) { return false; }

    @Override
    public void addTextureImage(Supplier<GpuTextureView> texture, InternalTextureFormat format, String name) {}

    @Override
    public void addImage(Supplier<IrisImage> image, InternalTextureFormat format, String name) {}

    // A pack can read raw shadow depth while the terrain shadow code uses
    // a comparison sampler for the same image. Select the sampler per use.
    static GlSampler samplerFor(GlSampler sampler, String type) {
        boolean compare = type.endsWith("Shadow");
        if (sampler == null) return compare ? GlSampler.NEAREST_HW : null;
        var settings = sampler.description();
        if (settings.hardwareShadow() == compare) return sampler;
        if (compare) {
            return settings.linear()
                    ? (settings.mipmapped() ? GlSampler.MIPPED_LINEAR_HW : GlSampler.LINEAR_HW)
                    : (settings.mipmapped() ? GlSampler.MIPPED_NEAREST_HW : GlSampler.NEAREST_HW);
        }
        return settings.linear()
                ? (settings.mipmapped() ? GlSampler.MIPPED_LINEAR : GlSampler.LINEAR)
                : (settings.mipmapped() ? GlSampler.MIPPED_NEAREST : GlSampler.NEAREST);
    }

    Texture resolve(String name, String type) {
        var binding = bindings.get(name);
        if (binding == null) return null;
        int id;
        if (binding.image() != null) {
            var image = binding.image().get();
            if (image == null) return null;
            id = Math.toIntExact(image.getView());
        } else {
            if (!(binding.texture().get() instanceof GlTextureView view) || view.isClosed()) return null;
            id = view.glId();
        }
        var sampler = samplerFor(binding.sampler() == null ? null : binding.sampler().get(), type);
        if (id == 0) return null;
        int filter = sampler == null ? 0 : sampler.getId();
        // Unlike desktop glBindTextureUnit, GL 4.1 needs the target for both binding and restoration.
        if (type.endsWith("Shadow")) type = type.substring(0, type.length() - 6);
        return switch (type.substring(type.indexOf("sampler") + 7)) {
            case "1D" -> new Texture(id, filter, GL_TEXTURE_1D, GL_TEXTURE_BINDING_1D);
            case "2D" -> new Texture(id, filter);
            case "3D" -> new Texture(id, filter, GL_TEXTURE_3D, GL_TEXTURE_BINDING_3D);
            case "1DArray" -> new Texture(id, filter, GL_TEXTURE_1D_ARRAY, GL_TEXTURE_BINDING_1D_ARRAY);
            case "2DArray" -> new Texture(id, filter, GL_TEXTURE_2D_ARRAY, GL_TEXTURE_BINDING_2D_ARRAY);
            case "Cube" -> new Texture(id, filter, GL_TEXTURE_CUBE_MAP, GL_TEXTURE_BINDING_CUBE_MAP);
            case "CubeArray" -> new Texture(id, filter, GL_TEXTURE_CUBE_MAP_ARRAY, GL_TEXTURE_BINDING_CUBE_MAP_ARRAY);
            case "Buffer" -> new Texture(id, filter, GL_TEXTURE_BUFFER, GL_TEXTURE_BINDING_BUFFER);
            case "2DRect" -> new Texture(id, filter, GL_TEXTURE_RECTANGLE, GL_TEXTURE_BINDING_RECTANGLE);
            default -> throw new IllegalArgumentException("Unsupported OpenGL 4.1 sampler " + type);
        };
    }
}
