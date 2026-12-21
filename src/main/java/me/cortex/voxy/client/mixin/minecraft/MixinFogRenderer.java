package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.DimensionFog;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import net.minecraft.client.renderer.fog.environment.FogEnvironment;
import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

//Every user of Minecraft's fog reads the FogData that setupFog returns, one object per frame: Sodium copies
// it into its chunk fog when setupFog returns (after this mixin, which runs first), Minecraft uploads it into
// the fog buffer that entities, particles and block entities read, and the Vulkan compositor reads it from
// the camera render state. The sky and clouds read only its sky and cloud distances and its colour.
@Mixin(value = FogRenderer.class, priority = 900)//We must execute before sodium
public class MixinFogRenderer {
    @Shadow @Final private static List<FogEnvironment> FOG_ENVIRONMENTS;

    @Shadow
    private FogType getFogType(Camera camera) {
        throw new AssertionError("Mixin replaces this with FogRenderer.getFogType");
    }

    @Inject(method = "setupFog", at = @At("RETURN"))
    private void voxy$modifyFog(Camera camera, int renderDistanceInChunks, DeltaTracker deltaTracker, float darkenWorldAmount, ClientLevel level, boolean thickFog, CallbackInfoReturnable<FogData> cir) {
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) return;

        var vrs = IVoxyRenderSystemHolder.getNullable();
        if (vrs == null) return;
        var data = cir.getReturnValue();
        boolean fogIsDamnClose = data.environmentalEnd<10;
        var mode = VoxyConfig.CONFIG.getFogMode();
        if (mode.removesVanillaEnvFog && !fogIsDamnClose) {
            data.environmentalStart = 99999999;
            data.environmentalEnd = 99999999;
        }

        data.renderDistanceStart = 999999999;
        data.renderDistanceEnd = 999999999;

        boolean dimensionFog = DimensionFog.usesDimensionDistance(level);
        boolean terrainFog = vrs.gl41 != null && !IrisUtil.irisPipelineActive();
        boolean clearAir = mode.hasFog && (dimensionFog || vrs.vkCore != null || terrainFog) && this.voxy$isClearAirFog(camera);
        vrs.dimensionFog = dimensionFog && clearAir ? data : null;
        if (vrs.dimensionFog != null) {
            DimensionFog.applyDistance(level, data, VoxyConfig.CONFIG);
        }

        // Reset the stretch every frame. Vanilla and custom distances in these dimensions
        // must match on loaded chunks and distant terrain, even after a dimension change.
        if (vrs.vkCore != null) {
            vrs.vkCore.stretchClearAirFog(data, clearAir && !dimensionFog);
        } else if (vrs.gl41 != null) {
            vrs.gl41.stretchClearAirFog(data, terrainFog && clearAir && !dimensionFog);
        }
    }

    /**
     * True when Minecraft chose its clear-air (atmospheric) fog this frame. Minecraft takes the first
     * fog environment that applies, in this order: lava, powder snow, blindness, darkness, water, clear
     * air. Asking the same list in the same order with the same fog type gives the same answer.
     */
    private boolean voxy$isClearAirFog(Camera camera) {
        FogType fogType = this.getFogType(camera);
        var entity = camera.entity();
        for (FogEnvironment environment : FOG_ENVIRONMENTS) {
            if (environment.isApplicable(fogType, entity)) {
                return environment instanceof AtmosphericFogEnvironment;
            }
        }
        return false;
    }
}
