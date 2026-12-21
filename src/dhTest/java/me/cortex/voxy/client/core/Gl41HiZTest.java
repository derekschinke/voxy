package me.cortex.voxy.client.core;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;

import java.util.Arrays;

import static org.lwjgl.opengl.GL41C.*;
import static org.lwjgl.opengl.ARBClipControl.GL_ZERO_TO_ONE;
import static org.lwjgl.opengl.ARBClipControl.GL_NEGATIVE_ONE_TO_ONE;
import static org.lwjgl.opengl.ARBClipControl.glClipControl;

/** Run from Gl41OffscreenTest while its real OSMesa context is current. */
final class Gl41HiZTest {
    static void check() throws Exception {
        int vao = glGenVertexArrays();
        int framebuffer = glGenFramebuffers();
        int source = glGenTextures();
        int color = glGenTextures();
        int prior = glGenTextures();
        int sampler = glGenSamplers();
        int unit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 3;
        int checked = 0, images = 0;
        glBindVertexArray(vao);
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        glBindTexture(GL_TEXTURE_2D, source);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, source, 0);
        glBindTexture(GL_TEXTURE_2D, color);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, prior);
        glBindSampler(unit, sampler);
        glActiveTexture(GL_TEXTURE0);
        glDisable(GL_BLEND);
        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(false);
        // Use the actual terrain vertex path with a single constant face per draw.
        String vertex = Gl41TerrainTest.source(Gl41TerrainRenderer.class, "VERTEX")
                .replace("#version 410 core", "#version 410 core\n#define VX_GL41_HIZ")
                .replace("vec2 vxShift() { return vec2(0.0); }", "uniform vec2 jitter; vec2 vxShift() { return jitter; }");
        int program = Gl41TerrainRenderer.linkProgram(vertex,
                "#version 410 core\nlayout(location=0) out float pixel; void main() { pixel=1.; }");
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "vxCoverage"), 1);
        glUniform1i(glGetUniformLocation(program, "vxModelTable"), 1);
        glVertexAttribI4ui(0, 5 << 15, 0, 0x80000001, 0);
        glVertexAttribI4ui(1, 0xffffffff, 0, 0, 0);
        try (var hiZ = new Gl41HiZ()) {
            for (boolean reversed : new boolean[]{false, true}) {
                glDepthFunc(reversed ? GL_GREATER : GL_LESS);
                glUniform1f(glGetUniformLocation(program, "depthSign"), reversed ? -1 : 1);
                for (int[] size : new int[][]{{1, 1}, {1, 9}, {11, 1}, {7, 5}, {38, 43}, {96, 64}, {95, 65}}) {
                    int w = size[0], h = size[1];
                    float[] data = new float[w * h];
                    for (int i = 0; i < data.length; ++i) data[i] = ((i * 107 + 3) % 257) / 256f;
                    data[data.length - 1] = reversed ? 0 : 1;
                    int[] viewport = {0, 0, w, h};
                    glViewport(0, 0, w, h);
                    glBindTexture(GL_TEXTURE_2D, color);
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, 0L);
                    glBindTexture(GL_TEXTURE_2D, source);
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT32F, w, h, 0, GL_DEPTH_COMPONENT, GL_FLOAT, data);
                    require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "source framebuffer");
                    require(hiZ.canBuild(viewport), "eligible depth pass");
                    glEnable(GL_CLIP_DISTANCE0);
                    require(!hiZ.canBuild(viewport), "clip plane must bypass occlusion");
                    glDisable(GL_CLIP_DISTANCE0);
                    glEnable(GL_POLYGON_OFFSET_FILL);
                    require(!hiZ.canBuild(viewport), "depth offset must bypass occlusion");
                    glDisable(GL_POLYGON_OFFSET_FILL);
                    hiZ.bind(source, viewport, reversed);
                    int[] restored = new int[4];
                    glGetIntegerv(GL_VIEWPORT, restored);
                    require(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == framebuffer
                            && glGetInteger(GL_READ_FRAMEBUFFER_BINDING) == framebuffer
                            && glGetInteger(GL_CURRENT_PROGRAM) == program && glGetInteger(GL_VERTEX_ARRAY_BINDING) == vao
                            && glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE0
                            && Arrays.equals(restored, viewport), "pipeline state");
                    glActiveTexture(GL_TEXTURE0 + unit);
                    require(glGetInteger(GL_TEXTURE_BINDING_2D) != prior, "missing pyramid");
                    for (int level = 0; ; ++level) {
                        int nw = Math.max(1, w >> (level + 1)), nh = Math.max(1, h >> (level + 1));
                        float[] expected = new float[nw * nh], read = new float[nw * nh];
                        Arrays.fill(expected, reversed ? 1 : 0);
                        // Independent oracle assigns every full-resolution pixel directly to its final cell.
                        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                            int slot = Math.min(nw - 1, x >> (level + 1)) + nw * Math.min(nh - 1, y >> (level + 1));
                            float z = data[x + w * y];
                            expected[slot] = reversed ? Math.min(z, expected[slot]) : Math.max(z, expected[slot]);
                        }
                        glGetTexImage(GL_TEXTURE_2D, level, GL_RED, GL_FLOAT, read);
                        require(Arrays.equals(expected, read), "depth level " + level + " at " + w + "x" + h);
                        checked += expected.length;
                        if (nw == 1 && nh == 1) break;
                    }
                    hiZ.unbind();
                    require(glGetInteger(GL_TEXTURE_BINDING_2D) == prior && glGetInteger(GL_SAMPLER_BINDING) == sampler,
                            "reserved texture/sampler not restored");
                    glActiveTexture(GL_TEXTURE0);
                    if (w < 90) continue;
                    for (int mode = 0; mode < 4; ++mode) {
                        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                            boolean clear = switch (mode) {
                                case 0 -> false;
                                case 1 -> x == w / 2 || y == h - 1;
                                case 2 -> (x + 3 * y) % 17 == 1;
                                default -> true;
                            };
                            float z = clear ? 1 : .25f;
                            data[x + y * w] = reversed ? 1 - z : z;
                        }
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_DEPTH_COMPONENT, GL_FLOAT, data);
                        hiZ.bind(source, viewport, reversed);
                        for (boolean zero : new boolean[]{false, true}) {
                            if (zero && !GL.getCapabilities().GL_ARB_clip_control) continue;
                            if (zero) glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE);
                            glUniform1i(glGetUniformLocation(program, "vxZeroToOne"), zero ? 1 : 0);
                            var clip = new Matrix4f().perspective(1.0f, (float) w / h, reversed ? 2048 : 1, reversed ? 1 : 2048, zero);
                            glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false, clip.get(new float[16]));
                            for (int shift = -1; shift <= 1; shift++) {
                                glUniform2f(glGetUniformLocation(program, "jitter"), shift * .9f / w, -shift * .8f / h);
                                var control = draw(hiZ, program, w, h, false);
                                var selected = draw(hiZ, program, w, h, true);
                                require(Arrays.equals(control, selected), "culled a visible face");
                                if (mode == 3) require(Arrays.stream(control).anyMatch(p -> p != 0), "empty visibility control");
                                if (mode == 0) {
                                    // Bypass fixed-function depth to prove the vertex test actually rejected hidden faces.
                                    glDisable(GL_DEPTH_TEST);
                                    require(Arrays.stream(draw(hiZ, program, w, h, false)).anyMatch(p -> p != 0), "empty hidden control");
                                    require(Arrays.stream(draw(hiZ, program, w, h, true)).allMatch(p -> p == 0), "no hierarchical rejection");
                                    glEnable(GL_DEPTH_TEST);
                                }
                                ++images;
                            }
                            if (zero) glClipControl(GL_LOWER_LEFT, GL_NEGATIVE_ONE_TO_ONE);
                        }
                        hiZ.unbind();
                    }
                }
            }
            require(glGetError() == GL_NO_ERROR, "hierarchy GL error");
            System.out.println("PASS GL 4.1 depth pyramid: " + checked + " texels, " + images
                    + " image comparisons, forward/reverse, odd borders, jitter, visible and hidden controls");
        } finally {
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteSamplers(sampler);
            glDeleteFramebuffers(framebuffer);
            glDeleteTextures(prior);
            glDeleteTextures(source);
            glDeleteTextures(color);
            glDeleteVertexArrays(vao);
            glDepthMask(true);
            glDisable(GL_DEPTH_TEST);
            glDepthFunc(GL_LESS);
            glViewport(0, 0, 64, 64);
        }
    }

    private static int[] draw(Gl41HiZ hiZ, int program, int width, int height, boolean cull) {
        if (cull) hiZ.uniforms(program);
        else glUniform1i(glGetUniformLocation(program, "vxHiZLast"), -1);
        glClearBufferfv(GL_COLOR, 0, new float[4]);
        int origin = glGetUniformLocation(program, "origin");
        for (int i = -10; i <= 10; i++) {
            glUniform4f(origin, i - .5f, -.5f, -21, 1);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        int[] pixels = new int[width * height];
        glReadPixels(0, 0, width, height, GL_RED, GL_INT, pixels);
        return pixels;
    }

    private static void require(boolean success, String label) {
        if (!success) throw new AssertionError(label);
    }
}
