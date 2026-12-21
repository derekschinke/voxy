package me.cortex.voxy.client.mixin.sodium;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.VoxyTerrainRendering;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.VkCapturePreparation;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = DefaultChunkRenderer.class, remap = false)
public abstract class MixinDefaultChunkRenderer extends ShaderChunkRenderer {

    @Shadow
    @Final
    private boolean[] shouldDraw;

    public MixinDefaultChunkRenderer(ChunkVertexType vertexType) {
        super(vertexType);
    }

    // The indirect buffer ring advances once per submitted image. Advancing it again
    // during capture can wait on a slot whose fence belongs to the current submission.
    @Inject(method = "rotate", at = @At("HEAD"), cancellable = true)
    private void voxy$keepCaptureCommands(CallbackInfo ci) {
        if (VkCapturePreparation.isRepeated()) ci.cancel();
    }

    @Inject(method = "render", at = @At(value = "HEAD"), cancellable = true)
    private void voxy$cancelThingie(ChunkRenderMatrices matrices, ChunkRenderListIterable renderLists, TerrainRenderPass renderPass, CameraTransform camera, FogParameters parameters, boolean indexedRenderingEnabled, RenderPass pass, GpuBufferSlice uniformData, GpuBuffer sectionTimeInfo, OitStage stage, boolean translucentSorting, CallbackInfo ci) {
        if (VoxyClient.disableSodiumChunkRender()) {
            super.begin(renderPass, stage, false);
            this.doRender(matrices, renderPass, camera, parameters);
            super.end();
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer;end()V", shift = At.Shift.BEFORE))
    private void voxy$injectRender(ChunkRenderMatrices matrices, ChunkRenderListIterable renderLists, TerrainRenderPass renderPass, CameraTransform camera, FogParameters parameters, boolean indexedRenderingEnabled, RenderPass pass, GpuBufferSlice uniformData, GpuBuffer sectionTimeInfo, OitStage stage, boolean translucentSorting, CallbackInfo ci) {
        this.doRender(matrices, renderPass, camera, parameters);
    }

    /**
     * Tries to record Voxy's frame right after Sodium's CUTOUT layer, before any translucent
     * terrain is drawn. With Sodium 0.9.4 on Minecraft 26.4 this never records anything.
     *
     * <p>Sodium's {@code ShaderChunkRenderer.end()} clears the bound pipeline and leaves
     * Minecraft's main pass open. {@link VoxyTerrainRendering#renderOpaqueFromCutout()}
     * then defers to {@code MixinTerrainRenderPasses}, which draws Voxy after the main
     * pass closes. An active Iris pack draws its final image before Voxy runs.
     */
    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer;end()V", shift = At.Shift.AFTER))
    private void voxy$renderBeforeTranslucent(ChunkRenderMatrices matrices, ChunkRenderListIterable renderLists, TerrainRenderPass renderPass, CameraTransform camera, FogParameters parameters, boolean indexedRenderingEnabled, RenderPass pass, GpuBufferSlice uniformData, GpuBuffer sectionTimeInfo, OitStage stage, boolean translucentSorting, CallbackInfo ci) {
        if (renderPass != DefaultTerrainRenderPasses.CUTOUT) return;
        //Takes the frame only if Minecraft's pass is closed here; otherwise it leaves the
        //frame to the terrain-pass hook.
        VoxyTerrainRendering.renderOpaqueFromCutout();
    }

    @Inject(method = "prepare", at = @At(value = "TAIL"))
    private void voxy$forceOpaque(ChunkRenderListIterable renderLists, CameraTransform cameraTransform, boolean indexedRenderingEnabled, CallbackInfo ci) {
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (renderer != null && !IrisUtil.irisShadowActive()) {
            this.shouldDraw[DefaultTerrainRenderPasses.getPassIndex(DefaultTerrainRenderPasses.CUTOUT)] = true;
        }
    }

    @Unique
    private void doRender(ChunkRenderMatrices matrices, TerrainRenderPass renderPass, CameraTransform camera, FogParameters fogParameters) {
        if (renderPass == DefaultTerrainRenderPasses.CUTOUT) {
            var renderer = IVoxyRenderSystemHolder.getNullable();
            if (renderer != null && !IrisUtil.irisShadowActive()) {
                if (renderer.isVulkanBackend()) {
                    VoxyTerrainRendering.capture(matrices, camera.x, camera.y, camera.z);
                    return;
                }
                if (renderer.gl41 != null) {
                    renderer.gl41.render(matrices, camera, fogParameters);
                    return;
                }
                Viewport<?> viewport = null;
                var target = renderPass.getTarget();
                if (IrisUtil.USED_IRIS_VIEWPORT) {
                    viewport = renderer.getViewport();
                    IrisUtil.USED_IRIS_VIEWPORT = false;
                } else {
                    viewport = renderer.setupViewport(matrices.projection(), matrices.modelView(), fogParameters, target.width, target.height, camera.x, camera.y, camera.z);
                }
                renderer.renderOpaque(viewport, ((GlTextureView)target.getDepthTextureView()).glId(), ((GlTextureView)target.getColorTextureView()).glId());
            }
        }
    }
}
