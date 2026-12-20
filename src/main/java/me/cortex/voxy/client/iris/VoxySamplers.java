package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.core.gl.GlTexture;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import java.nio.ByteBuffer;
import java.util.function.Supplier;

public class VoxySamplers {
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

    //Iris 1.12 only takes sampler textures as a GpuTextureView or an IrisImage.
    //Voxy depth textures are raw OpenGL textures, so this wraps one as an IrisImage.
    //The Iris OpenGL backend binds an IrisImage by the GL texture name that getView returns.
    private record VoxyDepthImage(Supplier<GlTexture> texture) implements IrisImage {
        @Override
        public TextureType getType() {
            return TextureType.TEXTURE_2D;
        }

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
        public int getDepth() {
            return 1;
        }

        @Override
        public long getView() {
            var tex = this.texture.get();
            return tex == null ? 0 : tex.id;
        }

        @Override
        public void upload(ByteBuffer data) {
            throw new UnsupportedOperationException("Voxy depth textures are written by voxy only");
        }

        @Override
        public void clear() {
            throw new UnsupportedOperationException("Voxy depth textures are cleared by voxy only");
        }

        @Override
        public void close() {
            //Voxy owns the texture, so there is nothing to free here
        }
    }
}
