package me.cortex.voxy.client.core;

import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import net.caffeinemc.mods.sodium.client.util.GameRendererStorage;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL41C.*;
import static org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE;
import static org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;

/** Render thread only. The terrain renderer owns the published depth textures. */
public final class Gl41VoxyFrame {
    private static final Matrix4f projection = new Matrix4f();
    private static final Matrix4f modelView = new Matrix4f();
    private static Matrix4fc captured;
    private static int opaque, translucent, width, height;
    private static int blankDepth, blankWidth, blankHeight, packedDepth;
    private static float blankClear;
    private static float farPlane = 48000;

    static void setPackedDepth(int texture) {
        packedDepth = texture;
    }

    public static long packedDepthView() {
        return packedDepth != 0 ? packedDepth : blankDepth;
    }

    private Gl41VoxyFrame() {}

    // The compatibility path may also run on a newer context using glClipControl.
    static boolean zeroToOne() {
        var caps = GL.getCapabilities();
        return (caps.OpenGL45 || caps.GL_ARB_clip_control) && glGetInteger(GL_CLIP_DEPTH_MODE) == GL_ZERO_TO_ONE;
    }

    public static boolean enabled() {
        return VoxyClient.usesGl41() && VoxyConfig.CONFIG.isRenderingEnabled()
                && !Boolean.getBoolean("voxy.disableIrisIntegration")
                && !Boolean.getBoolean("voxy.disablePackLighting");
    }

    public static void beginFrame(int w, int h, IrisShaderPatch patch) {
        farPlane = VoxyRenderSystem.getFarPlane(patch != null && patch.useDynamicFarPlane());
        if (patch == null || w <= 0 || h <= 0) {
            clear();
            return;
        }
        float[] scale = patch.getRenderScale();
        if (patch.fitsViewport(w, h, glGetInteger(GL_MAX_TEXTURE_SIZE))) {
            w = Math.max(1, (int) (w * scale[0]));
            h = Math.max(1, (int) (h * scale[1]));
        }
        beginDepth(w, h, RenderProperties.getRenderProperties().clearDepth());
    }

    static void beginDepth(int w, int h, float clearDepth) {
        resetDepth();
        if (blankDepth != 0 && blankWidth == w && blankHeight == h && blankClear == clearDepth) return;

        // Iris may sample depth before CUTOUT, or in a frame with no visible LODs.
        // Use a full viewport because texelFetch does not clamp out-of-range coordinates.
        clear();
        width = blankWidth = w;
        height = blankHeight = h;
        blankClear = clearDepth;
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        boolean mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        int framebuffer = glGenFramebuffers();
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            blankDepth = Gl41PackTargets.allocate(w, h);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glDrawBuffer(GL_NONE);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, blankDepth, 0);
            glDisable(GL_SCISSOR_TEST);
            glDepthMask(true);
            glClearBufferfv(GL_DEPTH, 0, new float[]{clearDepth});
        } finally {
            glDepthMask(mask);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            glDeleteFramebuffers(framebuffer);
        }
    }

    public static void clear() {
        resetDepth();
        if (blankDepth != 0) glDeleteTextures(blankDepth);
        blankDepth = 0;
        width = height = blankWidth = blankHeight = 0;
        captured = null;
    }

    static void resetDepth() {
        opaque = translucent = packedDepth = 0;
        // The terrain pass may have published a smaller viewport than Iris requested.
        width = blankWidth;
        height = blankHeight;
    }

    static void setMatrices(Matrix4fc clip, Matrix4fc view) {
        captured = CapturedRenderingState.INSTANCE.getGbufferProjection();
        projection.set(clip);
        modelView.set(view);
    }

    static void setDepth(int solid, int water, int w, int h) {
        opaque = solid;
        translucent = water;
        width = w;
        height = h;
    }

    public static int width(int fallback) { return width == 0 ? fallback : width; }
    public static int height(int fallback) { return height == 0 ? fallback : height; }

    public static long depthView(boolean includeWater, int w, int h) {
        if (w != width || h != height) return 0;
        if (opaque == 0) return blankDepth;
        return includeWater ? translucent : opaque;
    }

    // Iris can evaluate frame uniforms before Sodium reaches the terrain pass.
    private static void updateMatrices() {
        var state = CapturedRenderingState.INSTANCE;
        var current = state.getGbufferProjection();
        if (current == null || current == captured || state.getGbufferModelView() == null) return;
        var base = ((GameRendererStorage) Minecraft.getInstance().gameRenderer).sodium$getProjectionMatrix();
        if (base != null) setMatrices(VoxyRenderSystem.computeProjectionMat(
                new RenderProperties(false, false, false), base, nearPlane(), farPlane), state.getGbufferModelView());
    }

    public static Matrix4fc projection() {
        updateMatrices();
        return projection;
    }
    public static Matrix4fc modelView() {
        updateMatrices();
        return modelView;
    }

    public static float nearPlane() { return VoxyRenderSystem.getNearPlane(); }
    public static float farPlane() { return farPlane; }
}
