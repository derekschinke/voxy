package me.cortex.voxy.client.core;

import com.mojang.renderpearl.backend.opengl.GlTextureView;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.texture.TextureAccess;
import net.irisshaders.iris.pipeline.CustomTextureManager;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.shadows.ShadowRenderTargets;

import java.lang.reflect.Field;

/** Borrow Iris textures only for this frame. Reloads and framebuffer swaps can change their names. */
record Gl41PackTextures(Texture noise, Texture water, Texture depth0, Texture depth1, Texture shadowColor) {
    record Texture(int id, int sampler) {}

    private static Field managerField;
    private static Field shadowsField;

    static Gl41PackTextures read(IrisRenderingPipeline pipeline) throws ReflectiveOperationException {
        if (managerField == null) managerField = field("customTextureManager");
        var manager = (CustomTextureManager) managerField.get(pipeline);
        Texture noise = manager == null ? null : texture(manager.getNoiseTexture());
        Texture water = manager == null ? null
                : texture(manager.getCustomTextureIdMap(TextureStage.GBUFFERS_AND_SHADOW).get("gaux4"));
        if (pipeline.hasShadowRenderTargets()) {
            if (shadowsField == null) shadowsField = field("shadowRenderTargets");
            var maps = (ShadowRenderTargets) shadowsField.get(pipeline);
            if (maps.getRenderTargetCount() > 0 && maps.get(0) != null) {
                var target = maps.get(0);
                boolean flipped = maps.isFlipped(0);
                var sampler = flipped ? target.getAltSampler() : target.getMainSampler();
                if (target.getTextureView(flipped, false) instanceof GlTextureView view && !view.isClosed()) {
                    var color = new Texture(view.glId(), sampler.getId());
                    return new Gl41PackTextures(noise, water, depth(maps, 0), depth(maps, 1), color);
                }
            }
        }
        return new Gl41PackTextures(noise, water, null, null, null);
    }

    boolean hasShadows() {
        return depth0 != null && depth1 != null && shadowColor != null && shadowColor.id() != 0;
    }

    // Complementary reads the End's light level from colortex5 for water reflections.
    // Resolve the current view at draw time because Iris can swap or recreate it.
    static Texture gaux2(IrisRenderingPipeline pipeline) {
        var target = ((IrisRenderingPipelineAccessor) pipeline).getRenderTargets().get(5);
        if (target == null) return null;
        var flipped = pipeline.isBeforeTranslucent ? pipeline.getFlippedAfterPrepare() : pipeline.getFlippedAfterTranslucent();
        boolean alternate = flipped.contains(5);
        if (!(target.getTextureView(alternate, false) instanceof GlTextureView view) || view.isClosed()) return null;
        var sampler = alternate ? target.getAltSampler() : target.getMainSampler();
        return new Texture(view.glId(), sampler.getId());
    }

    private static Field field(String name) throws NoSuchFieldException {
        var field = IrisRenderingPipeline.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Texture texture(TextureAccess access) {
        if (access == null) return null;
        int id = access.getTextureId().getAsInt();
        return id == 0 ? null : new Texture(id, access.getSampling().getId());
    }

    private static Texture depth(ShadowRenderTargets maps, int index) {
        if (!(maps.getDepthTextureView(index) instanceof GlTextureView view) || view.isClosed()) return null;
        // sampler2DShadow requires comparison enabled even for packs that normally compare raw depth.
        var settings = maps.getSamplerFor(index).description();
        GlSampler sampler = settings.linear()
                ? (settings.mipmapped() ? GlSampler.MIPPED_LINEAR_HW : GlSampler.LINEAR_HW)
                : (settings.mipmapped() ? GlSampler.MIPPED_NEAREST_HW : GlSampler.NEAREST_HW);
        return new Texture(view.glId(), sampler.getId());
    }
}
