package me.cortex.voxy.client.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import me.cortex.voxy.client.core.VoxyTerrainRendering;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;

/** Keep water out of the depth buffer until Voxy has drawn the terrain behind it. */
@Mixin(LevelRenderer.class)
public class MixinTerrainRenderPasses {
    @Shadow @Final private LevelTargetBundle targets;

    // Only classic transparency runs inside the main pass. Keep its arguments local to
    // this invocation so an interrupted frame cannot leave a draw queued for the next one.
    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(" +
                    "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;" +
                    "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;" +
                    "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;" +
                    "Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V"))
    private void voxy$deferClassicTransparency(LevelRenderer renderer, ChunkSectionsToRender sections,
            ChunkSectionsToRender.ImprovedFogTextures fog, FeatureRenderDispatcher.PreparedFrame features,
            RenderPass mainPass, boolean hasWaterMask, Operation<Void> original,
            @Share("classic") LocalRef<Consumer<RenderPass>> classic) {
        if (!VoxyTerrainRendering.needsSeparateTerrainPass() || Boolean.getBoolean("voxy.debugRecordAfterMainPass")) {
            original.call(renderer, sections, fog, features, mainPass, hasWaterMask);
            return;
        }
        classic.set(pass -> original.call(renderer, sections, fog, features, pass, hasWaterMask));
    }

    // Ordinal 0 is the normal close. Improved Transparency already runs after this point.
    @Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;close()V", ordinal = 0,
            shift = At.Shift.AFTER))
    private void voxy$afterTerrainPass(GpuBufferSlice fog, FeatureRenderDispatcher.PreparedFrame features,
            boolean useOit, ChunkSectionsToRender sections, boolean seeThrough, boolean alwaysOnTop,
            CallbackInfo ci, @Share("classic") LocalRef<Consumer<RenderPass>> classic) {
        VoxyTerrainRendering.finishTerrainPass();
        if (classic.get() == null) return;

        // Load both attachments without clearing them. Match the main pass's default
        // uniforms and water mask so Minecraft and Sodium can draw as usual.
        var target = this.targets.main.get();
        try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Classic transparency after Voxy", RenderPassLayouts.COLOR_DEPTH,
                target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("WaterMaskSampler", this.targets.waterMask.get().getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            classic.get().accept(pass);
        }
    }

    // Iris replaces the main colour image after the terrain pass. Wait for its final
    // pass so Voxy can use the world depth without drawing over nearby blocks.
    @Inject(method = "render", at = @At("TAIL"))
    private void voxy$afterIris(CallbackInfo ci) {
        VoxyTerrainRendering.finishIrisPass();
    }
}
