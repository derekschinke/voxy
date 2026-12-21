package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.Gl41VoxyFrame;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;

import java.nio.ByteBuffer;
import java.util.function.Supplier;

public class VoxySamplers {
    public static void addFrameSamplers(RenderTargets targets, SamplerHolder samplers) {
        addFrameDepth(samplers, "vxDepthTexOpaque", new FrameDepthImage(targets, false, false));
        addFrameDepth(samplers, "vxDepthTexTrans", new FrameDepthImage(targets, true, false));
        if (Gl41VoxyFrame.enabled()) {
            addFrameDepth(samplers, "vxPackedTerrainDepth", new FrameDepthImage(targets, true, true));
        }
    }

    private static void addFrameDepth(SamplerHolder samplers, String name, IrisImage image) {
        var binding = new SamplerHolder.TextureBinding("voxy/" + name, null, () -> GlSampler.NEAREST, null, () -> image);
        samplers.addTextureSampler(binding, false, name);
    }

    public static void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        var patchData = ((IGetVoxyPatchData)pipeline).voxy$getPatchData();
        if (patchData != null) {
            String[] opaqueNames = new String[]{"vxDepthTexOpaque"};
            String[] translucentNames = new String[]{"vxDepthTexTrans"};
            /*
            if (IrisShaderPatch.IMPERSONATE_DISTANT_HORIZONS) {
                opaqueNames = new String[]{"vxDepthTexOpaque", "dhDepthTex1"};
                translucentNames = new String[]{"vxDepthTexTrans", "dhDepthTex", "dhDepthTex0"};
            }*/

            var opaqueImage = new VoxyDepthImage(() -> {
                var pipeData = ((IGetIrisVoxyPipelineData)pipeline).voxy$getPipelineData();
                if (pipeData == null) {
                    return null;
                }
                if (pipeData.thePipeline == null) {
                    return null;
                }

                //In theory the first frame could be null
                return pipeData.thePipeline.fb.getDepthTex();
            });
            samplers.addTextureSampler(new SamplerHolder.TextureBinding("voxy/vxDepthTexOpaque", null, ()->GlSampler.MIPPED_NEAREST_NEAREST, null, ()->opaqueImage), false, opaqueNames);

            var translucentImage = new VoxyDepthImage(() -> {
                var pipeData = ((IGetIrisVoxyPipelineData)pipeline).voxy$getPipelineData();
                if (pipeData == null) {
                    return null;
                }
                if (pipeData.thePipeline == null) {
                    return null;
                }
                //In theory the first frame could be null
                return pipeData.thePipeline.fbTranslucent.getDepthTex();
            });
            samplers.addTextureSampler(new SamplerHolder.TextureBinding("voxy/vxDepthTexTrans", null, ()->GlSampler.MIPPED_NEAREST_NEAREST, null, ()->translucentImage), false, translucentNames);
        }
    }

    private record FrameDepthImage(RenderTargets targets, boolean includeTranslucent, boolean packed) implements DepthImage {
        @Override
        public int getWidth() {
            return Gl41VoxyFrame.enabled() ? Gl41VoxyFrame.width(targets.getCurrentWidth())
                    : VulkanVoxyFrame.width(includeTranslucent, targets.getCurrentWidth());
        }

        @Override
        public int getHeight() {
            return Gl41VoxyFrame.enabled() ? Gl41VoxyFrame.height(targets.getCurrentHeight())
                    : VulkanVoxyFrame.height(includeTranslucent, targets.getCurrentHeight());
        }

        @Override
        public long getView() {
            if (packed) return Gl41VoxyFrame.packedDepthView();
            if (Gl41VoxyFrame.enabled()) return Gl41VoxyFrame.depthView(includeTranslucent, getWidth(), getHeight());
            return VulkanVoxyFrame.depthView(includeTranslucent);
        }
    }

    private record VoxyDepthImage(Supplier<GlTexture> texture) implements DepthImage {
        @Override
        public int getWidth() {
            var tex = this.texture.get();
            return tex == null ? 0 : tex.getWidth();
        }

        @Override
        public int getHeight() {
            var tex = this.texture.get();
            return tex == null ? 0 : tex.getHeight();
        }

        @Override
        public long getView() {
            var tex = this.texture.get();
            return tex == null ? 0 : tex.id;
        }
    }

    // Iris expects a GL texture name or a Vulkan image view, depending on its active backend.
    private interface DepthImage extends IrisImage {
        @Override
        default TextureType getType() {
            return TextureType.TEXTURE_2D;
        }

        @Override
        default int getDepth() {
            return 1;
        }

        @Override
        default void upload(ByteBuffer data) {
            throw new UnsupportedOperationException("Voxy depth textures are written by voxy only");
        }

        @Override
        default void clear() {
            throw new UnsupportedOperationException("Voxy depth textures are cleared by voxy only");
        }

        @Override
        default void close() {
            //Voxy owns the texture, so there is nothing to free here
        }
    }
}
