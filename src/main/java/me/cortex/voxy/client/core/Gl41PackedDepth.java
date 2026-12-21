package me.cortex.voxy.client.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.lwjgl.opengl.GL41C.*;

/** Share one of Apple's 16 fragment samplers between direct reads of the two Voxy depths. */
public final class Gl41PackedDepth implements AutoCloseable {
    private static final Pattern DECLARATION = Pattern.compile("\\buniform\\s+sampler2D\\s+vxDepthTexTrans\\s*;");
    private static final Pattern READ = Pattern.compile(
            "\\b(texelFetch|texture|texture2D|textureLod|texture2DLod)\\s*\\(\\s*vxDepthTex(Opaque|Trans)\\s*,([^;{}]+?)\\)\\s*\\.[rx]\\b");
    private int framebuffer, texture, program;
    private static volatile boolean requested;

    static boolean requested() {
        return requested;
    }

    public static String adapt(String source) {
        if (!source.contains("vxDepthTexTrans") || !source.contains("vxDepthTexOpaque")) return source;
        if (!DECLARATION.matcher(source).find()) return source;
        var reads = READ.matcher(source);
        boolean opaque = false;
        boolean translucent = false;
        var result = new StringBuilder();
        while (reads.find()) {
            boolean solid = reads.group(2).equals("Opaque");
            opaque |= solid;
            translucent |= !solid;
            // The combined texture is a color target. Iris inverts only its known depth samplers.
            String read = "(1.0 - " + reads.group(1) + "(vxPackedTerrainDepth," + reads.group(3)
                    + (solid ? ").r)" : ").g)");
            reads.appendReplacement(result, Matcher.quoteReplacement(read));
        }
        if (!opaque || !translucent) return source;
        reads.appendTail(result);
        requested = true;
        return DECLARATION.matcher(result).replaceFirst("$0\nuniform sampler2D vxPackedTerrainDepth;");
    }

    void create(int w, int h) {
        program = Gl41TerrainRenderer.linkProgram(Gl41PackLighting.DEPTH_VERTEX, FRAGMENT);
        framebuffer = glGenFramebuffers();
        texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RG32F, w, h, 0, GL_RG, GL_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("OpenGL cannot render both Voxy depths to RG32F");
            }
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
        }
    }

    // Called after both terrain passes. The outer renderer restores program, textures and blend state.
    void draw(int opaque, int water, boolean reversed) {
        if (program == 0) return;
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
        glDisablei(GL_BLEND, 0);
        glDisable(GL_DEPTH_TEST);
        try {
            glUseProgram(program);
            glActiveTexture(GL_TEXTURE1);
            glBindSampler(1, 0);
            glBindTexture(GL_TEXTURE_2D, water);
            glActiveTexture(GL_TEXTURE0);
            glBindSampler(0, 0);
            glBindTexture(GL_TEXTURE_2D, opaque);
            glUniform1i(glGetUniformLocation(program, "solidDepth"), 0);
            glUniform1i(glGetUniformLocation(program, "waterDepth"), 1);
            glUniform1i(glGetUniformLocation(program, "reversed"), reversed ? 1 : 0);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            Gl41VoxyFrame.setPackedDepth(texture);
        } finally {
            glEnable(GL_DEPTH_TEST);
        }
    }

    @Override
    public void close() {
        if (program != 0) glDeleteProgram(program);
        if (texture != 0) glDeleteTextures(texture);
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
        program = texture = framebuffer = 0;
    }

    private static final String FRAGMENT = """
            #version 410 core
            uniform sampler2D solidDepth;
            uniform sampler2D waterDepth;
            uniform bool reversed;
            layout(location = 0) out vec2 depths;
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                vec2 z = vec2(texelFetch(solidDepth, p, 0).r, texelFetch(waterDepth, p, 0).r);
                depths = reversed ? z : 1.0 - z;
            }
            """;
}
