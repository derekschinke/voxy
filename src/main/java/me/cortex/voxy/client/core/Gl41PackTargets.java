package me.cortex.voxy.client.core;

import com.mojang.renderpearl.backend.opengl.GlTextureView;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import static org.lwjgl.opengl.GL41C.*;

/** Each pass borrows Iris color targets in fragment output order and owns its depth attachment. */
final class Gl41PackTargets implements AutoCloseable {
    final Gl41PackedDepth packed = new Gl41PackedDepth();
    private int solid, water, solidDepth, waterDepth, width, height;
    private final int[] previousViewport = new int[4];
    private final int[] previousScissor = new int[4];
    private boolean scissored;
    private int previous = -1;
    private Blend[] blends;

    void begin(IrisRenderingPipeline iris, IrisShaderPatch patch, int w, int h, boolean reversed) {
        var scale = patch.getRenderScale();
        w = Math.max(1, (int) (w * scale[0]));
        h = Math.max(1, (int) (h * scale[1]));
        int limit = glGetInteger(GL_MAX_TEXTURE_SIZE);
        if (w > limit || h > limit) throw new Unavailable("Scaled pack viewport exceeds GL_MAX_TEXTURE_SIZE");
        int count = Math.max(patch.getOpqaueTargets().length, patch.getTranslucentTargets().length);
        if (count > Math.min(glGetInteger(GL_MAX_DRAW_BUFFERS), glGetInteger(GL_MAX_COLOR_ATTACHMENTS))) {
            throw new IllegalArgumentException("Too many Voxy outputs for OpenGL 4.1: " + count);
        }
        if (w != width || h != height || solid == 0) {
            close();
            width = w;
            height = h;
            solid = glGenFramebuffers();
            water = glGenFramebuffers();
            int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            try {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                solidDepth = allocate(width, height);
                waterDepth = allocate(width, height);
                if (Gl41PackedDepth.requested()) packed.create(width, height);
            } finally {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                glBindTexture(GL_TEXTURE_2D, texture);
            }
        }
        beginLocalView(width, height, count);
        for (int i = 0; i < count; i++) {
            blends[i] = new Blend(i);
            glDisablei(GL_BLEND, i);
        }
        // Validate both sets before changing any of the pack's color buffers.
        attach(iris, water, waterDepth, patch.getTranslucentTargets());
        attach(iris, solid, solidDepth, patch.getOpqaueTargets());
        glClearBufferfv(GL_DEPTH, 0, new float[]{reversed ? 0 : 1});
        Gl41VoxyFrame.setDepth(solidDepth, solidDepth, width, height);
    }

    // A scissor enclosing the host eye may miss an origin-local framebuffer.
    // A partial scissor cannot safely clear or publish a complete depth texture.
    void beginLocalView(int w, int h, int count) {
        glGetIntegerv(GL_VIEWPORT, previousViewport);
        scissored = glIsEnabledi(GL_SCISSOR_TEST, 0);
        if (scissored) {
            glGetIntegeri_v(GL_SCISSOR_BOX, 0, previousScissor);
            for (int i = 0; i < 2; i++) {
                if (previousScissor[i] > previousViewport[i]
                        || (long) previousScissor[i] + previousScissor[i + 2]
                        < (long) previousViewport[i] + previousViewport[i + 2])
                    throw new Unavailable("Partial host scissor requires the original terrain target");
            }
        }
        blends = new Blend[count];
        previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        if (scissored) glScissorIndexed(0, 0, 0, w, h);
        glViewport(0, 0, w, h);
    }

    static int allocate(int width, int height) {
        int texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT32F, width, height, 0, GL_DEPTH_COMPONENT, GL_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return texture;
    }

    static final class Unavailable extends IllegalStateException {
        Unavailable(String reason) { super(reason); }
    }

    private void attach(IrisRenderingPipeline iris, int framebuffer, int depth, int[] indices) {
        var targets = ((IrisRenderingPipelineAccessor) iris).getRenderTargets();
        var flipped = iris.isBeforeTranslucent ? iris.getFlippedAfterPrepare() : iris.getFlippedAfterTranslucent();
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
        int[] outputs = new int[indices.length];
        for (int i = 0; i < indices.length; i++) {
            int index = indices[i];
            var target = targets.getOrCreate(index);
            if (target == null || target.getWidth() < width || target.getHeight() < height
                    || !(target.getTextureView(flipped.contains(index), false) instanceof GlTextureView view)
                    || view.isClosed()) {
                throw new Unavailable("Missing or incompatible Voxy target colortex" + index);
            }
            // Our independent depth attachments start at (0,0). A larger shared color
            // atlas with an offset view would instead overwrite another view at (0,0).
            // Fall back to the host framebuffer until the pipeline supplies local colors.
            if ((previousViewport[0] != 0 || previousViewport[1] != 0)
                    && (target.getWidth() != width || target.getHeight() != height)) {
                throw new Unavailable("Offset viewport needs view-local Iris color targets");
            }
            outputs[i] = GL_COLOR_ATTACHMENT0 + i;
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, outputs[i], GL_TEXTURE_2D, view.glId(), 0);
        }
        glDrawBuffers(outputs);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
        int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("Incomplete Voxy framebuffer " + status);
    }

    int width() { return width; }
    int height() { return height; }

    int solidDepth() {
        return solidDepth;
    }

    void beginWater(IrisShaderPatch patch) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, water);
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, solid);
            glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_DEPTH_BUFFER_BIT, GL_NEAREST);
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        }
        Gl41VoxyFrame.setDepth(solidDepth, waterDepth, width, height);
        boolean forceOpaque = Boolean.getBoolean("voxy.opaqueWater");
        for (int i = 0; i < patch.getTranslucentTargets().length; i++) {
            applyWaterBlend(i, patch.getBlendState(i), forceOpaque);
        }
    }

    static void applyWaterBlend(int i, IrisShaderPatch.BlendState rule, boolean forceOpaque) {
        if (forceOpaque || (rule != null && rule.off())) {
            glDisablei(GL_BLEND, i);
            return;
        }
        glEnablei(GL_BLEND, i);
        glBlendEquationSeparatei(i, GL_FUNC_ADD, GL_FUNC_ADD);
        if (rule == null) {
            // Desktop GL and Vulkan enable standard alpha on every unspecified output.
            glBlendFuncSeparatei(i, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        } else {
            glBlendFuncSeparatei(i, rule.sRGB(), rule.dRGB(), rule.sA(), rule.dA());
        }
    }

    private record Blend(boolean enabled, int src, int dst, int srcAlpha, int dstAlpha, int rgb, int alpha) {
        Blend(int i) {
            this(glIsEnabledi(GL_BLEND, i), glGetIntegeri(GL_BLEND_SRC_RGB, i), glGetIntegeri(GL_BLEND_DST_RGB, i),
                    glGetIntegeri(GL_BLEND_SRC_ALPHA, i), glGetIntegeri(GL_BLEND_DST_ALPHA, i),
                    glGetIntegeri(GL_BLEND_EQUATION_RGB, i), glGetIntegeri(GL_BLEND_EQUATION_ALPHA, i));
        }

        void restore(int i) {
            if (enabled) glEnablei(GL_BLEND, i);
            else glDisablei(GL_BLEND, i);
            glBlendEquationSeparatei(i, rgb, alpha);
            glBlendFuncSeparatei(i, src, dst, srcAlpha, dstAlpha);
        }
    }

    void end() {
        if (previous < 0) return;
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
        glViewport(previousViewport[0], previousViewport[1], previousViewport[2], previousViewport[3]);
        if (scissored) glScissorIndexed(0, previousScissor[0], previousScissor[1], previousScissor[2], previousScissor[3]);
        for (int i = 0; i < blends.length; i++) blends[i].restore(i);
        previous = -1;
    }

    @Override
    public void close() {
        end();
        if (solid == 0) return;
        Gl41VoxyFrame.releaseDepth(solidDepth);
        packed.close();
        glDeleteFramebuffers(solid);
        glDeleteFramebuffers(water);
        glDeleteTextures(solidDepth);
        glDeleteTextures(waterDepth);
        solid = water = solidDepth = waterDepth = 0;
    }
}
