package me.cortex.voxy.client.mixin.iris;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.util.GameRendererStorage;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static org.lwjgl.opengl.GL11C.glViewport;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {

    @Shadow
    @Final
    private GameRenderer gameRenderer;

    @Inject(method = "render", at = @At("HEAD"), order = 100)
    private void voxy$injectIrisCompat(GraphicsResourceAllocator resourceAllocator, boolean renderOutline, CameraRenderState cameraState, GpuBufferSlice terrainFog, boolean consistentDepthRequired, CallbackInfo ci) {
        if (!IrisUtil.supportsOpenGlShaders()) return;
        IrisUtil.USED_IRIS_VIEWPORT = false;
        IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = null;
        if (!IrisUtil.irisPipelineActive() || IVoxyRenderSystemHolder.getNullable() == null) return;

        var target = this.gameRenderer.mainRenderTarget();
        glViewport(0, 0, target.width, target.height);
        var pos = cameraState.pos;
        IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = new IrisUtil.CapturedViewportParameters(
                new ChunkRenderMatrices(cameraState.projectionMatrix, cameraState.viewRotationMatrix),
                ((GameRendererStorage) this.gameRenderer).sodium$getFogParameters(),
                target.width, target.height, pos.x, pos.y, pos.z);
    }
}
