package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.VoxyTerrainRendering;
import me.cortex.voxy.client.core.vk.render.VkIrisTerrain;
import me.cortex.voxy.client.iris.VulkanVoxyFrame;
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
import me.cortex.voxy.client.core.Gl41VoxyFrame;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.Arrays;
import java.util.function.IntFunction;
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
    @Unique private boolean voxy$failedTargets;
    @Unique private boolean voxy$invalidScale;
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

    // The pipeline builds its Vulkan sampler heap before beginLevelRendering.
    // Wait until Iris has assigned the render targets and the patch data is available.
    @Inject(method = "<init>", at = @At(value = "FIELD", opcode = org.objectweb.asm.Opcodes.PUTFIELD,
            target = "Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;renderTargets:Lnet/irisshaders/iris/targets/RenderTargets;",
            shift = At.Shift.AFTER))
    private void voxy$prepareVulkanDepth(ProgramSet programSet, CallbackInfo ci) {
        if (!VulkanVoxyFrame.enabled()) return;
        var targets = ((IrisRenderingPipelineAccessor) (Object) this).getRenderTargets();
        int width = targets.getCurrentWidth(), height = targets.getCurrentHeight();
        VulkanVoxyFrame.prepareDepth(width, height, this.voxy$validatedScale(width, height));
    }

    // Iris can ask for previous matrices before its first composite pass.
    @Inject(method = "beginLevelRendering", at = @At("HEAD"))
    private void voxy$beginGl41View(CallbackInfo ci) {
        if (Gl41VoxyFrame.enabled()) Gl41VoxyFrame.beginView();
    }

    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/CompositeRenderer;renderAll()V", ordinal = 0))
    private void voxy$beginVulkanFrame(CallbackInfo ci) {
        // After Iris resizes the world targets, refresh the 26.3 view even when terrain is idle.
        if (this.pipeline != null) this.pipeline.refreshDrawTargets();
        if (!Gl41VoxyFrame.enabled() && !VulkanVoxyFrame.enabled()) return;
        var targets = ((IrisRenderingPipelineAccessor) (Object) this).getRenderTargets();
        int width = targets.getCurrentWidth(), height = targets.getCurrentHeight();
        var patch = this.voxy$validatedScale(width, height);
        if (Gl41VoxyFrame.enabled()) {
            Gl41VoxyFrame.beginFrame(width, height, this.patchData);
            return;
        }
        VulkanVoxyFrame.beginFrame(width, height, patch);
    }

    @Unique
    private IrisShaderPatch voxy$validatedScale(int width, int height) {
        int limit = com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize();
        boolean oversized = this.patchData != null && !this.patchData.fitsViewport(width, height, limit);
        if (oversized && !this.voxy$invalidScale) {
            me.cortex.voxy.common.Logger.warn("Scaled Voxy depth exceeds device limits. Using unscaled clear depth.");
        }
        this.voxy$invalidScale = oversized;
        return oversized ? null : this.patchData;
    }

    // Iris has closed the world pass. Use its opaque targets before it flips
    // them or runs fog, clouds and lighting on the scene.
    @Inject(method = "beginTranslucents", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;removePhaseIfNeeded()V",
            shift = At.Shift.AFTER))
    private void voxy$beforeDeferred(CallbackInfo ci) {
        if (this.voxy$invalidScale || this.patchData == null || !VulkanVoxyFrame.enabled()) return;
        if (Boolean.getBoolean("voxy.disablePackLighting")) return;
        VkIrisTerrain.Targets frame;
        try {
            var pipeline = (IrisRenderingPipeline) (Object) this;
            var targets = ((IrisRenderingPipelineAccessor) pipeline).getRenderTargets();
            var flipped = pipeline.getFlippedAfterPrepare();
            var backend = (net.irisshaders.iris.vulkan.VulkanRenderBackend) net.irisshaders.iris.Iris.getRenderBackend();
            IntFunction<GpuTextureView> view = id -> {
                var output = targets.getOrCreate(id).getTextureView(flipped.contains(id), false);
                backend.textures.beforeAccess(output.texture());
                return output;
            };
            frame = new VkIrisTerrain.Targets(
                    Arrays.stream(this.patchData.getOpqaueTargets()).mapToObj(view).toArray(GpuTextureView[]::new),
                    Arrays.stream(this.patchData.getTranslucentTargets()).mapToObj(view).toArray(GpuTextureView[]::new),
                    this.patchData);
        } catch (RuntimeException | LinkageError failure) {
            if (!this.voxy$failedTargets) {
                me.cortex.voxy.common.Logger.warn("Unable to access the pack's terrain targets. Retrying next frame.", failure);
            }
            this.voxy$failedTargets = true;
            return;
        }
        this.voxy$failedTargets = false;
        VoxyTerrainRendering.beforeDeferred(frame);
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void voxy$releaseVulkanDepth(CallbackInfo ci) {
        if (this.pipeline != null) this.pipeline.clearDrawTargets();
        if (me.cortex.voxy.client.VoxyClient.usesGl41()) Gl41VoxyFrame.clear();
        VulkanVoxyFrame.clear();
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
            // The desktop pipeline captures writers before Iris prunes unused uniforms.
            // Keep their pack-only dependencies alive for subsequent frame updates.
            PackUniforms.retain(this.customUniforms, this.patchData);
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
