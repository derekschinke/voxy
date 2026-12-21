package me.cortex.voxy.client.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.VkImage2D;
import net.caffeinemc.mods.sodium.client.util.GameRendererStorage;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/** Render-thread state shared between Voxy's terrain passes and Iris. */
public final class VulkanVoxyFrame {
    private static VkImage2D opaque;
    private static VkImage2D translucent;
    private static VulkanGpuTextureView blankDepth;
    private static Matrix4fc capturedProjection;
    private static Matrices matrices;
    private static float farPlane = 48000;

    private VulkanVoxyFrame() {}

    public static boolean enabled() {
        return IrisUtil.IRIS_INSTALLED && VoxyGraphicsBackend.usesNativeVulkanRenderer()
                && VoxyConfig.CONFIG.isRenderingEnabled() && !Boolean.getBoolean("voxy.disableIrisIntegration");
    }

    /** Publish both borrowed images each frame. Iris samples them in VK_IMAGE_LAYOUT_GENERAL. */
    public static void setDepth(VkImage2D opaqueDepth, VkImage2D translucentDepth) {
        opaque = opaqueDepth;
        translucent = translucentDepth;
    }

    /** Supply the projection in shader pack coordinates (forward depth, clip Z from -1 to 1). */
    public static void setMatrices(Matrix4fc projection, Matrix4fc modelView, float near, float far) {
        capturedProjection = CapturedRenderingState.INSTANCE.getGbufferProjection();
        matrices = new Matrices(new Matrix4f(projection), new Matrix4f(modelView), near, far);
    }

    record Matrices(Matrix4f projection, Matrix4f modelView, float near, float far) {}

    static Matrices matrices() {
        // Iris copies the projection once per frame. Uniforms can run before the terrain pass.
        var state = CapturedRenderingState.INSTANCE;
        var projection = state.getGbufferProjection();
        if (matrices == null || projection != capturedProjection) {
            var renderer = (GameRendererStorage) Minecraft.getInstance().gameRenderer;
            var base = renderer.sodium$getProjectionMatrix();
            var view = state.getGbufferModelView();
            if (base == null || view == null || projection == null) {
                return new Matrices(new Matrix4f(), new Matrix4f(), 16, 48000);
            }
            var forward = VoxyRenderSystem.computeProjectionMat(new RenderProperties(false, false, false), base, VoxyRenderSystem.getNearPlane(), farPlane);
            setMatrices(forward, view, VoxyRenderSystem.getNearPlane(), farPlane);
        }
        return matrices;
    }

    // Called after Iris resizes its targets, outside any open graphics pass.
    // Discard last frame's views even when this frame never reaches CUTOUT.
    public static float farPlane() {
        return farPlane;
    }

    public static void beginFrame(int width, int height, IrisShaderPatch patch) {
        farPlane = patch != null && patch.useDynamicFarPlane()
                ? (VoxyConfig.CONFIG.sectionRenderDistance * 32 + 2) * (float) Math.sqrt(3) * 16 : 48000;
        setDepth(null, null);
        if (width <= 0 || height <= 0) {
            closeBlankDepth();
            return;
        }
        if (patch != null) {
            float[] scale = patch.getRenderScale();
            width = Math.max(1, (int) (width * scale[0]));
            height = Math.max(1, (int) (height * scale[1]));
        }
        // Complementary uses texelFetch at screen coordinates, so a single texel is insufficient.
        if (blankDepth == null || blankDepth.texture().getWidth(0) != width || blankDepth.texture().getHeight(0) != height) {
            closeBlankDepth();
            var device = RenderSystem.getDevice();
            var texture = device.createTexture("Voxy blank depth", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, width, height, 1, 1);
            try {
                device.createCommandEncoder().clearDepthTexture(texture, 0.0);
                blankDepth = (VulkanGpuTextureView) device.createTextureView(texture);
            } catch (RuntimeException | Error failure) {
                texture.close();
                throw failure;
            }
        }
    }

    // Iris can query size before deferred rendering, or later when the corresponding
    // terrain image replaces the clear texture. Always report the selected view.
    static int width(boolean includeTranslucent, int fallback) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.width;
        return blankDepth == null ? fallback : blankDepth.texture().getWidth(0);
    }

    static int height(boolean includeTranslucent, int fallback) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.height;
        return blankDepth == null ? fallback : blankDepth.texture().getHeight(0);
    }

    static long depthView(boolean includeTranslucent) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.view;
        return blankDepth == null ? 0L : blankDepth.vkImageView();
    }

    private static void closeBlankDepth() {
        if (blankDepth == null) return;
        var texture = blankDepth.texture();
        blankDepth.close();
        texture.close();
        blankDepth = null;
    }

    public static void clear() {
        opaque = null;
        translucent = null;
        capturedProjection = null;
        matrices = null;
        farPlane = 48000;
        closeBlankDepth();
    }
}
