package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.PackUniforms;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.IrisDimensionFog;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = IrisRenderingPipeline.class, remap = false)
public class MixinIrisRenderingPipeline implements IGetVoxyPatchData, IGetIrisVoxyPipelineData {
    @Shadow @Final private CustomUniforms customUniforms;
    @Shadow private ShaderStorageBufferHolder shaderStorageBufferHolder;
    @Unique IrisShaderPatch patchData;
    @Unique private boolean voxy$dimensionFog;
    @Unique private boolean voxy$endBeams;
    @Unique
    IrisVoxyRenderPipelineData pipeline;

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/pipeline/transform/ShaderPrinter;resetPrintState()V", shift = At.Shift.AFTER))
    private void voxy$injectPatchDataStore(ProgramSet programSet, CallbackInfo ci) {
        this.patchData = ((IGetVoxyPatchData) programSet).voxy$getPatchData();
        this.voxy$dimensionFog = IrisDimensionFog.usesDimensionFog(programSet);
        this.voxy$endBeams = this.voxy$dimensionFog && IrisDimensionFog.usesEndBeams(programSet);
        if (this.voxy$dimensionFog && Boolean.getBoolean("voxy.debug")) {
            me.cortex.voxy.common.Logger.info("Iris is using Voxy fog in the deferred pass, End beams=" + this.voxy$endBeams);
        }
    }

    @Override
    public boolean voxy$usesDimensionFog() {
        return this.voxy$dimensionFog;
    }

    @Override
    public boolean voxy$usesEndBeams() {
        return this.voxy$endBeams;
    }

    @Override
    public CustomUniforms voxy$getCustomUniforms() {
        return this.customUniforms;
    }

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;optimise()V"))
    private void voxy$retainTerrainUniforms(ProgramSet programSet, CallbackInfo ci) {
        if (this.patchData != null && IrisUtil.usesPackFragments()) {
            String shader = this.patchData.getPatchOpaqueSource();
            if (!shader.contains("gbufferData0") || !shader.contains("gbufferData6")) {
                this.patchData = null;
                return;
            }
            try {
                PackUniforms.retain(this.customUniforms, this.patchData);
            } catch (RuntimeException | LinkageError failure) {
                this.patchData = null;
                me.cortex.voxy.common.Logger.warn("Unable to register terrain uniforms", failure);
            }
        }
    }

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;createSetupComputes([Lnet/irisshaders/iris/shaderpack/programs/ComputeSource;Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;Lnet/irisshaders/iris/shaderpack/texture/TextureStage;)[Lnet/irisshaders/iris/pipeline/programs/ComputeProgram;"))
    private void voxy$injectPipeline(ProgramSet programSet, CallbackInfo ci) {
        if (IrisUtil.supportsOpenGlShaders() && this.patchData != null) {
            this.pipeline = IrisVoxyRenderPipelineData.buildPipeline((IrisRenderingPipeline)(Object)this, this.patchData, this.customUniforms, this.shaderStorageBufferHolder);
        }
    }

    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/pbr/texture/PBRTextureManager;onNewFrame()V", shift = At.Shift.BEFORE), remap = false)
    private void voxy$injectViewportSetup(CallbackInfo ci) {
        if (IrisUtil.supportsOpenGlShaders() && IrisUtil.CAPTURED_VIEWPORT_PARAMETERS != null) {
            var renderer = IVoxyRenderSystemHolder.getNullable();
            if (renderer != null) {
                IrisUtil.CAPTURED_VIEWPORT_PARAMETERS.apply(renderer);
                IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = null;
                IrisUtil.USED_IRIS_VIEWPORT = true;
            }
        }
    }

    @Override
    public IrisShaderPatch voxy$getPatchData() {
        return this.patchData;
    }

    @Override
    public IrisVoxyRenderPipelineData voxy$getPipelineData() {
        return this.pipeline;
    }
}
