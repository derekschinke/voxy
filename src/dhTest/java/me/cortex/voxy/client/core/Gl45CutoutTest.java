package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.shader.ShaderLoader;

import static org.lwjgl.opengl.GL45C.*;

/** Exercise the desktop quad metadata and opaque fragment alpha policies on a live GL context. */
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
        verifyAmbientOcclusion();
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

    private static String include(String resource) {
        return ShaderLoader.parse("voxy:lod/" + resource + ".glsl").replace("#version 460 core", "");
    }

    // Run the actual metadata packer on every shading, smooth-lighting and translucency
    // combination at every face and LOD. No scene buffers or textures are needed.
    private static void verifyAmbientOcclusion() {
        String source = include("quad_format") + "\n" + include("block_model") + """

                #define NO_SHADE_FACE_TINT 1.0
                #define DOWN_FACE_TINT 0.5
                #define UP_FACE_TINT 1.0
                #define X_AXIS_FACE_TINT 0.6
                #define Z_AXIS_FACE_TINT 0.8
                BlockModel modelData[1];
                uint colourData[1];
                mat4 MVP;
                ivec3 baseSectionPos;
                vec4 getLighting(uint index) { return vec4(1.0); }
                """ + include("quad_util") + """

                layout(local_size_x = 1) in;
                layout(std430, binding=0) writeonly buffer TestOutput { uint result[]; };
                void main() {
                    uint i = gl_GlobalInvocationID.x;
                    BlockModel model;
                    model.flagsA = ((i & 1u) << 3u) | ((i & 2u) << 5u) | (i & 4u);
                    model.colourTint = 0xffffffffu;
                    result[i] = makeRemainingAttributes(model, ivec2(0), i / 48u, (i / 8u) % 6u).z;
                }
                """;
        int[] words = new int[8 * 6 * 5];
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        int bound = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int slot = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        int result = glCreateBuffers();
        try {
            glNamedBufferStorage(result, (long) words.length * Integer.BYTES, 0);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, result);
            for (boolean upstream : new boolean[]{false, true}) {
                String defines = upstream ? "#define VOXY_UPSTREAM_AO\n" : "";
                int program = glCreateShaderProgramv(GL_COMPUTE_SHADER, "#version 450 core\n" + defines + source);
                try {
                    checkLink(program);
                    glUseProgram(program);
                    glDispatchCompute(words.length, 1, 1);
                    glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                    glGetNamedBufferSubData(result, 0, words);
                    for (int i = 0; i < words.length; i++) {
                        boolean shaded = (i & 1) != 0, smooth = (i & 2) != 0, translucent = (i & 4) != 0;
                        int face = (i / 8) % 6, level = i / 48;
                        int ao = shaded && (upstream || smooth) ? 64 : 0;
                        int expected = (face << 8) | (translucent ? 0 : face | (level << 3) | ao);
                        if (words[i] != expected) {
                            throw new AssertionError("upstream AO=" + upstream + ", case=" + i +
                                    ", expected metadata=" + expected + ", actual=" + words[i]);
                        }
                    }
                    if (glGetError() != GL_NO_ERROR) throw new AssertionError("AO metadata readback");
                } finally {
                    glUseProgram(previous);
                    glDeleteProgram(program);
                }
            }
        } finally {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, slot);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, bound);
            glDeleteBuffers(result);
        }
        System.out.println("PASS desktop AO flags, 480 combinations across both shading policies");
    }

    private static void checkLink(int program) {
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) throw new AssertionError(glGetProgramInfoLog(program));
    }
}
