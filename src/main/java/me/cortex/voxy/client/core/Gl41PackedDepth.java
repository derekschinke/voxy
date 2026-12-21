package me.cortex.voxy.client.core;

import me.cortex.voxy.client.iris.PackDepthReads;

import java.util.ArrayDeque;
import java.util.regex.Pattern;

import static org.lwjgl.opengl.GL41C.*;

/** Share one of Apple's 16 fragment samplers between direct reads of the two Voxy depths. */
public final class Gl41PackedDepth implements AutoCloseable {
    private static final String UNIFORM = "\\buniform\\s+(?:(?:lowp|mediump|highp)\\s+)?sampler2D\\s+";
    private static final Pattern DECLARATION = Pattern.compile(UNIFORM + "vxDepthTexTrans\\s*;");
    private static final Pattern BOTH = Pattern.compile(UNIFORM + "vxDepthTex(?:Trans|Opaque)\\s*;");
    private static final Pattern READ = Pattern.compile(
            "\\b(texelFetch(?:Offset)?|texture(?:2D)?(?:Proj)?(?:Lod|Grad)?(?:Offset)?)\\s*\\(\\s*vxDepthTex(Opaque|Trans)\\s*,");
    private static final Pattern CHANNEL = Pattern.compile("\\s*\\.\\s*[rxs]\\b");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*[\\s\\S]*?\\*/");
    private int framebuffer, texture, program;
    private static volatile boolean requested;

    static boolean requested() {
        return requested;
    }

    public static String adapt(String source) {
        if (!source.contains("vxDepthTexTrans") || !source.contains("vxDepthTexOpaque")) return source;
        // Preserve offsets into the original source while ignoring commented calls and parentheses.
        var code = COMMENTS.matcher(source).replaceAll(match -> " ".repeat(match.end() - match.start()));
        var declaration = DECLARATION.matcher(code);
        if (!declaration.find()) return source;
        var reads = READ.matcher(code);
        var channel = CHANNEL.matcher(code);
        boolean opaque = false;
        boolean translucent = false;
        var result = new StringBuilder();
        // Delay writing the channel until all reads nested in its coordinates
        // have been visited. Skipping them can leave an extra active sampler.
        record End(int close, int afterChannel, boolean solid) {}
        var ends = new ArrayDeque<End>();
        int copied = 0;
        reads.region(declaration.end(), code.length());
        while (reads.find()) {
            while (!ends.isEmpty() && ends.peek().close < reads.start()) {
                End end = ends.pop();
                result.append(source, copied, end.close).append(end.solid ? ").r)" : ").g)");
                copied = end.afterChannel;
            }
            int close = PackDepthReads.endOfCall(code, reads.end());
            if (close < 0 || !channel.region(close + 1, code.length()).lookingAt()) continue;
            boolean solid = reads.group(2).equals("Opaque");
            opaque |= solid;
            translucent |= !solid;
            result.append(source, copied, reads.start()).append("(1.0 - ").append(reads.group(1))
                    .append("(vxPackedTerrainDepth,");
            copied = reads.end();
            ends.push(new End(close, channel.end(), solid));
        }
        if (!opaque || !translucent) return source;
        while (!ends.isEmpty()) {
            End end = ends.pop();
            result.append(source, copied, end.close).append(end.solid ? ").r)" : ").g)");
            copied = end.afterChannel;
        }
        result.append(source, copied, source.length());
        // Indirect reads may still need both originals. Never turn a shader
        // using two depth units into one requiring three on limited hardware.
        String live = BOTH.matcher(COMMENTS.matcher(result).replaceAll(" ")).replaceAll("");
        if (live.contains("vxDepthTexOpaque") && live.contains("vxDepthTexTrans")) return source;
        requested = true;
        return result.insert(declaration.end(), "\nuniform sampler2D vxPackedTerrainDepth;").toString();
    }

    void create(int w, int h) {
        program = Gl41TerrainRenderer.linkProgram(Gl41PackLighting.DEPTH_VERTEX, FRAGMENT);
        framebuffer = glGenFramebuffers();
        texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RG32F, w, h, 0, GL_RG, GL_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        // Reflections at the edge must clamp like the two independent depth images.
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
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
