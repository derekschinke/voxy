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

import java.util.IdentityHashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL41C.*;
import static org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE;
import static org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;

/** Render thread only. The terrain renderer owns the published depth textures. */
public final class Gl41VoxyFrame {
    private static final class View {
        final Matrix4f projection = new Matrix4f();
        final Matrix4f modelView = new Matrix4f();
        Matrix4fc captured;
        int opaque, translucent, width, height;
        int blankDepth, blankWidth, blankHeight, packedDepth, blankPacked;
        float blankClear;
        float farPlane = 48000;

        void clear() {
            if (blankDepth != 0) glDeleteTextures(blankDepth);
            if (blankPacked != 0) glDeleteTextures(blankPacked);
            opaque = translucent = blankDepth = packedDepth = blankPacked = 0;
            width = height = blankWidth = blankHeight = 0;
            captured = null;
        }
    }

    // The optional VR API returns a bounded enum. GL framebuffer IDs are not stable
    // view identities because one eye may switch render targets several times per frame.
    private static final Map<Object, View> views = new IdentityHashMap<>();
    private static Object eye;
    private static View frame = views.computeIfAbsent(null, ignored -> new View());

    static void selectView(Object pass) {
        eye = pass;
        frame = views.computeIfAbsent(pass, ignored -> new View());
    }

    public static Object currentEye() {
        return eye;
    }

    public static void beginView() {
        selectView(me.cortex.voxy.client.core.rendering.ViewportSelector.currentEye());
        frame.captured = null;
        resetDepth();
    }

    static void setPackedDepth(int texture) {
        frame.packedDepth = texture;
    }

    public static long packedDepthView() {
        if (frame.packedDepth != 0) return frame.packedDepth;
        if (frame.blankDepth == 0 || frame.blankClear == 0) return frame.blankDepth;
        // The packed sampler always decodes 1 - rg, even in a forward-Z world.
        // Keep both sampled components zero without changing the native blank depth.
        if (frame.blankPacked == 0) {
            int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            try {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                frame.blankPacked = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, frame.blankPacked);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, frame.blankWidth, frame.blankHeight, 0, GL_RED, GL_UNSIGNED_BYTE, 0L);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, GL_ZERO);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G, GL_ZERO);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
            } finally {
                glBindTexture(GL_TEXTURE_2D, texture);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            }
        }
        return frame.blankPacked;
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
        frame.farPlane = VoxyRenderSystem.getFarPlane(patch != null && patch.useDynamicFarPlane());
        if (patch == null || w <= 0 || h <= 0) {
            frame.clear();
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
        if (frame.blankDepth != 0 && frame.blankWidth == w && frame.blankHeight == h && frame.blankClear == clearDepth) return;

        // Iris may sample depth before CUTOUT, or in a frame with no visible LODs.
        // Use a full viewport because texelFetch does not clamp out-of-range coordinates.
        frame.clear();
        frame.width = frame.blankWidth = w;
        frame.height = frame.blankHeight = h;
        frame.blankClear = clearDepth;
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        boolean mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        int framebuffer = glGenFramebuffers();
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            frame.blankDepth = Gl41PackTargets.allocate(w, h);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glDrawBuffer(GL_NONE);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, frame.blankDepth, 0);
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
        views.values().forEach(View::clear);
        views.clear();
        selectView(null);
    }

    static void releaseDepth(int texture) {
        for (var view : views.values()) {
            if (view.opaque == texture) {
                view.opaque = view.translucent = view.packedDepth = 0;
                view.width = view.blankWidth;
                view.height = view.blankHeight;
            }
        }
    }

    static void resetDepth() {
        frame.opaque = frame.translucent = frame.packedDepth = 0;
        // The terrain pass may have published a smaller viewport than Iris requested.
        frame.width = frame.blankWidth;
        frame.height = frame.blankHeight;
    }

    static void setMatrices(Matrix4fc clip, Matrix4fc view) {
        frame.captured = CapturedRenderingState.INSTANCE.getGbufferProjection();
        frame.projection.set(clip);
        frame.modelView.set(view);
    }

    static void setDepth(int solid, int water, int w, int h) {
        frame.opaque = solid;
        frame.translucent = water;
        frame.width = w;
        frame.height = h;
    }

    public static int width(int fallback) { return frame.width == 0 ? fallback : frame.width; }
    public static int height(int fallback) { return frame.height == 0 ? fallback : frame.height; }

    public static long depthView(boolean includeWater, int w, int h) {
        if (w != frame.width || h != frame.height) return 0;
        if (frame.opaque == 0) return frame.blankDepth;
        return includeWater ? frame.translucent : frame.opaque;
    }

    // Iris can evaluate frame uniforms before Sodium reaches the terrain pass.
    private static void updateMatrices() {
        var state = CapturedRenderingState.INSTANCE;
        var current = state.getGbufferProjection();
        if (current == null || current == frame.captured || state.getGbufferModelView() == null) return;
        var base = ((GameRendererStorage) Minecraft.getInstance().gameRenderer).sodium$getProjectionMatrix();
        if (base != null) setMatrices(VoxyRenderSystem.computeProjectionMat(
                new RenderProperties(false, false, false), base, nearPlane(), frame.farPlane), state.getGbufferModelView());
    }

    public static Matrix4fc projection() {
        updateMatrices();
        return frame.projection;
    }
    public static Matrix4fc modelView() {
        updateMatrices();
        return frame.modelView;
    }

    public static float nearPlane() { return VoxyRenderSystem.getNearPlane(); }
    public static float farPlane() { return frame.farPlane; }
}
