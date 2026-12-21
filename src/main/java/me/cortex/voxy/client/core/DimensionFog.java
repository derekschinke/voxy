package me.cortex.voxy.client.core;

import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.world.level.Level;

public final class DimensionFog {
    private DimensionFog() {}

    public static boolean usesDimensionDistance(Level level) {
        return level != null && (level.dimension() == Level.NETHER || level.dimension() == Level.END);
    }

    public static void applyDistance(Level level, FogData fog, VoxyConfig config) {
        int chunks;
        if (level.dimension() == Level.NETHER) {
            chunks = config.netherFogDistance;
        } else if (level.dimension() == Level.END) {
            chunks = config.endFogDistance;
        } else {
            return;
        }
        if (chunks == 0) return;

        // Keep the start at the same fraction of the range, including during the dragon fight.
        float end = chunks * 16f;
        fog.environmentalStart = fog.environmentalEnd > fog.environmentalStart && fog.environmentalEnd > 0
                ? fog.environmentalStart * (end / fog.environmentalEnd) : 0;
        fog.environmentalEnd = end;
    }

    /** Apply this before Sodium snapshots fog, so loaded and distant terrain share the same curve. */
    public static float stretchClearAir(FogData fog, boolean clearAir) {
        if (!clearAir || RenderingPolicy.unstretchedFog()) return 1;
        float scale = airScale(fog.environmentalEnd, VoxyRenderSystem.getVanillaRenderDistance(),
                VoxyConfig.CONFIG.renderSections() * 512);
        fog.environmentalStart *= scale;
        fog.environmentalEnd *= scale;
        return scale;
    }

    static float airScale(float fogEnd, float vanillaDistance, float terrainDistance) {
        // Preserve dense atmospheric fog (including boss fights) and never compress clear air.
        if (fogEnd <= Math.max(vanillaDistance, 20 * 16) || vanillaDistance <= 1 || terrainDistance <= vanillaDistance) {
            return 1;
        }
        return terrainDistance / vanillaDistance;
    }

    public static float maxOpacity(Level level, float inverseRange, float offset, float stretch) {
        // The Nether and End must reach full fog even beyond the usual distant terrain cap.
        if (usesDimensionDistance(level)) return 1f;
        float cap = capBaseDistance() * (float) Math.sqrt(3) * stretch;
        return Math.clamp(cap * inverseRange + offset, 0f, 1f);
    }

    public static float capBaseDistance() {
        return Math.max(VoxyRenderSystem.getVanillaRenderDistance(), 20 * 16);
    }
}
