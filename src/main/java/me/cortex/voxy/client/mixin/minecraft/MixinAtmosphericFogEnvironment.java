package me.cortex.voxy.client.mixin.minecraft;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(AtmosphericFogEnvironment.class)
public abstract class MixinAtmosphericFogEnvironment {
    // 26.4 interpolates rain with a weight of 0.2 * elapsed ticks. A slow
    // frame can overshoot the target, and beyond ten ticks the error grows
    // on alternate frames. Bound only this interpolation while rendering LODs.
    @ModifyExpressionValue(method = "updateRainFogState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/DeltaTracker;getGameTimeDeltaTicks()F"))
    private float voxy$boundRainStep(float elapsed) {
        return elapsed > 5f && IVoxyRenderSystemHolder.getNullable() != null ? 5f : elapsed;
    }
}
