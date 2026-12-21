package me.cortex.voxy.client.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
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

import java.util.function.ToLongFunction;

/** Render-thread state shared between Voxy's terrain passes and Iris. */
public final class VulkanVoxyFrame {
    private static VkImage2D opaque;
    private static VkImage2D translucent;
    private static BlankDepth blankDepth;

    private record BlankDepth(GpuTexture texture, GpuTextureView view, long handle, int width, int height) {
        void close() {
            try {
                view.close();
            } finally {
                texture.close();
            }
        }
    }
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

    public static float farPlane() {
        return farPlane;
    }

    public static void beginFrame(int width, int height, IrisShaderPatch patch) {
        farPlane = VoxyRenderSystem.getFarPlane(patch != null && patch.useDynamicFarPlane());
        prepareDepth(width, height, patch);
    }

    // Iris builds its initial descriptor heap in the pipeline constructor, before
    // the first frame. Both calls run on the render thread outside a graphics pass.
    public static void prepareDepth(int width, int height, IrisShaderPatch patch) {
        prepareDepth(width, height, patch, RenderSystem.getDevice(), view -> ((VulkanGpuTextureView) view).vkImageView());
    }

    static void prepareDepth(int width, int height, IrisShaderPatch patch, GpuDevice device,
                             ToLongFunction<GpuTextureView> imageView) {
        // A skipped terrain pass must never expose a previous frame's borrowed images.
        setDepth(null, null);
        if (width <= 0 || height <= 0) {
            width = height = 1;
        } else if (patch != null) {
            float[] scale = patch.getRenderScale();
            width = Math.max(1, (int) (width * scale[0]));
            height = Math.max(1, (int) (height * scale[1]));
        }
        // Packs can use texelFetch at screen coordinates. Match the scaled viewport.
        var previous = blankDepth;
        if (previous != null && previous.width == width && previous.height == height) return;

        var texture = device.createTexture("Voxy blank depth", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.D32_FLOAT, width, height, 1, 1);
        GpuTextureView view = null;
        try {
            device.createCommandEncoder().clearDepthTexture(texture, 0.0);
            view = device.createTextureView(texture);
            long handle = imageView.applyAsLong(view);
            if (handle == 0) throw new IllegalStateException("Missing Vulkan fallback depth image view");
            blankDepth = new BlankDepth(texture, view, handle, width, height);
        } catch (RuntimeException | Error failure) {
            try {
                if (view != null) view.close();
            } finally {
                texture.close();
            }
            throw failure;
        }
        // RenderPearl queues destruction of the old view and texture after submission.
        if (previous != null) previous.close();
    }

    // Iris can query size before deferred rendering, or later when the corresponding
    // terrain image replaces the clear texture. Always report the selected view.
    static int width(boolean includeTranslucent, int fallback) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.width;
        return blankDepth == null ? fallback : blankDepth.width;
    }

    static int height(boolean includeTranslucent, int fallback) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.height;
        return blankDepth == null ? fallback : blankDepth.height;
    }

    static long depthView(boolean includeTranslucent) {
        var depth = includeTranslucent ? translucent : opaque;
        if (depth != null) return depth.view;
        return blankDepth == null ? 0L : blankDepth.handle;
    }

    public static void clear() {
        opaque = null;
        translucent = null;
        capturedProjection = null;
        matrices = null;
        farPlane = 48000;
        var previous = blankDepth;
        blankDepth = null;
        if (previous != null) previous.close();
    }
}
