package me.cortex.voxy.client.core.util;

import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;

import java.io.IOException;

public class IrisUtil {

    public record CapturedViewportParameters(ChunkRenderMatrices matrices, FogParameters parameters, int width, int height, double x, double y, double z) {
        public Viewport<?> apply(VoxyRenderSystem vrs) {
            return vrs.setupViewport(this.matrices.projection(), this.matrices.modelView(), this.parameters, this.width, this.height, this.x, this.y, this.z);
        }
    }

    public static boolean USED_IRIS_VIEWPORT;
    public static CapturedViewportParameters CAPTURED_VIEWPORT_PARAMETERS;

    public static final boolean IRIS_INSTALLED = FabricLoader.getInstance().isModLoaded("iris");

    /**
     * This build includes the Iris adapter. The 26.3 field was an inlined build flag.
     * @deprecated For the current renderer use {@link #supportsOpenGlShaders()} or
     * {@link #usesPackFragments()}. Use {@link #irisPipelineActive()} for the active pack.
     */
    @Deprecated
    public static final boolean SHADER_SUPPORT = true;

    public static boolean usesPackFragments() {
        return IRIS_INSTALLED && (VoxyClient.usesGl41() || VoxyGraphicsBackend.usesNativeVulkanRenderer());
    }

    public static boolean supportsOpenGlShaders() {
        return IRIS_INSTALLED && VoxyGraphicsBackend.usesNativeOpenGlRenderer() && !VoxyClient.usesGl41();
    }

    public static float ambientOcclusionLevel() {
        return supportsOpenGlShaders() ? WorldRenderingSettings.INSTANCE.getAmbientOcclusionLevel() : 1.0f;
    }

    public static boolean useSeparateAmbientOcclusion() {
        return supportsOpenGlShaders() && WorldRenderingSettings.INSTANCE.shouldUseSeparateAo();
    }

    /** A selected pack can fall back to vanilla rendering if it fails to load. */
    public static boolean irisPipelineActive() {
        return IRIS_INSTALLED && IrisApi.getInstance().isShaderPackInUse();
    }

    public static boolean hasTerrainPatch() {
        return terrainPatchPipeline() != null;
    }

    /** Opaque identity avoids an Iris type in callers that can run without the mod. */
    public static Object terrainPatchPipeline() {
        if (!irisPipelineActive() || Boolean.getBoolean("voxy.disablePackLighting")
                || Boolean.getBoolean("voxy.disableIrisIntegration")) return null;
        var manager = Iris.getPipelineManager();
        return manager != null && manager.getPipelineNullable() instanceof me.cortex.voxy.client.iris.IGetVoxyPatchData data
                && data.voxy$getPatchData() != null && data.voxy$getPatchData().getPatchOpaqueSource() != null ? data : null;
    }

    public static boolean irisShadowActive() {
        return IRIS_INSTALLED && IrisApi.getInstance().isRenderingShadowPass();
    }

    public static void clearIrisSamplers() {
        if (supportsOpenGlShaders()) clearIrisSamplers0();
    }
    public static void reload() {
        // Iris must rebuild the pack's VOXY branches when rendering changes.
        // Include the transition to disabled, when Gl41VoxyFrame.enabled() is already false.
        if (supportsOpenGlShaders() || (usesPackFragments()
                && !Boolean.getBoolean("voxy.disableIrisIntegration")
                && !(VoxyClient.usesGl41() && Boolean.getBoolean("voxy.disablePackLighting")))) reload0();
    }

    private static void reload0() {
        try {
            if (IrisApi.getInstance().isShaderPackInUse()||IrisApi.getInstance().getConfig().areShadersEnabled()) {//Only reload if there is a shaderpack
                Iris.reload();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void clearIrisSamplers0() {
        for (int i = 0; i < 16; i++) {
            IrisRenderSystem.bindSamplerToUnit(i, 0);
        }
    }

    private static boolean irisShaderPackEnabled0() {
        return Iris.getCurrentPack().isPresent();
    }

    public static boolean irisShaderPackEnabled() {
        return IRIS_INSTALLED && irisShaderPackEnabled0();
    }
    private static boolean irisShadersEnabledInConfig0() {
        return !Iris.getCurrentPack().isEmpty();
    }
    public static boolean irisShadersEnabledInConfig() {
        return IRIS_INSTALLED && irisShadersEnabledInConfig0();
    }
    public static void disableIrisShaders() {
        if (IRIS_INSTALLED && (VoxyClient.usesGl41() || supportsOpenGlShaders())) disableIrisShaders0();
    }
    private static void disableIrisShaders0() {
        IrisApi.getInstance().getConfig().setShadersEnabledAndApply(false);//Disable shaders
    }
}
