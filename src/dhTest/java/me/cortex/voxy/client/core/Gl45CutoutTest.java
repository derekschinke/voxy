package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.shader.ShaderLoader;

import static org.lwjgl.opengl.GL45C.*;

/** Draw the production opaque fragment shader with conflicting base and mip alpha values. */
final class Gl45CutoutTest {
    // One window pixel spans two atlas texels. The pixel centre lies within the first tile.
    private static final String VERTEX = """
            #version 450 core
            layout(location=0) uniform uint cutout;
            layout(location=0) flat out uvec4 interData;
            layout(location=1) out vec2 uv;
            layout(location=2) out float viewDistance;
            void main() {
                vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(corner*2.0-1.0, 0.0, 1.0);
                uv = (corner-0.5)*vec2(768,512)+0.5;
                interData = uvec4(cutout, 0xffffffffu, 0u, 0u);
                viewDistance = 64.0;
            }
            """;

    static void verify() {
        int[] viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        int atlas = glCreateTextures(GL_TEXTURE_2D), bound = glCreateTextures(GL_TEXTURE_2D);
        int vao = glCreateVertexArrays(), pipeline = glCreateProgramPipelines();
        int vertex = glCreateShaderProgramv(GL_VERTEX_SHADER, VERTEX);
        try {
            checkLink(vertex);
            glTextureStorage2D(atlas, 2, GL_RGBA8, 2, 2);
            glTextureParameteri(atlas, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
            glTextureStorage2D(bound, 1, GL_R32F, 1, 1);
            glClearTexImage(bound, 0, GL_RED, GL_FLOAT, new float[]{0});
            glBindTextureUnit(0, atlas);
            glBindTextureUnit(2, bound);
            glBindVertexArray(vao);
            glBindProgramPipeline(pipeline);
            glUseProgramStages(pipeline, GL_VERTEX_SHADER_BIT, vertex);
            glViewport(0, 0, 1, 1);
            String source = ShaderLoader.parse("voxy:lod/gl46/quads.frag");
            for (boolean upstream : new boolean[]{false, true}) {
                String version = "#version 450 core\n" + (upstream ? "#define VOXY_UPSTREAM_CUTOUT\n" : "");
                int fragment = glCreateShaderProgramv(GL_FRAGMENT_SHADER, source.replace("#version 460 core", version));
                try {
                    checkLink(fragment);
                    glUseProgramStages(pipeline, GL_FRAGMENT_SHADER_BIT, fragment);
                    for (int cutout = 0; cutout <= 1; cutout++) {
                        glProgramUniform1ui(vertex, 0, cutout);
                        for (int base : new int[]{0, 25, 26, 255}) {
                            glClearTexImage(atlas, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, new int[]{0xff000000 | base});
                            for (int mip : new int[]{0, 127, 128, 255}) {
                                glClearTexImage(atlas, 1, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, new int[]{0x00ff0000 | mip});
                                glClearBufferfv(GL_COLOR, 0, new float[4]);
                                glDrawArrays(GL_TRIANGLES, 0, 3);
                                int[] actual = new int[1];
                                glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, actual);
                                // Red would indicate a level-zero RGB leak. Surviving pixels must be green.
                                boolean keep = cutout == 0 || (upstream ? base >= 26 : mip >= 128);
                                if ((actual[0] >>> 8) != (keep ? 0x00ff00 : 0) || glGetError() != GL_NO_ERROR) {
                                    throw new AssertionError("upstream=" + upstream + ", cutout=" + cutout +
                                            ", base=" + base + ", mip=" + mip + ", rgba=" + Integer.toHexString(actual[0]));
                                }
                            }
                        }
                    }
                } finally {
                    glDeleteProgram(fragment);
                }
            }
        } finally {
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            glBindProgramPipeline(0);
            glDeleteProgramPipelines(pipeline);
            glDeleteProgram(vertex);
            glDeleteTextures(bound);
            glDeleteTextures(atlas);
            glDeleteVertexArrays(vao);
        }
        System.out.println("PASS desktop cutout coverage, 64 opaque and cutout draws across both alpha policies");
    }

    private static void checkLink(int program) {
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) throw new AssertionError(glGetProgramInfoLog(program));
    }
}
