package me.cortex.voxy.client.core;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import org.joml.Matrix4f;

import static org.lwjgl.opengl.GL41C.*;

/** Fragment pass for systems without compute shaders. The default skips faces with baked corner lighting. */
final class Gl41AmbientOcclusion implements AutoCloseable {
    private int program;
    private boolean failed;

    boolean available() {
        if (failed) return false;
        if (program == 0) {
            try {
                program = Gl41TerrainRenderer.createProgram(FRAGMENT);
            } catch (RuntimeException failure) {
                Logger.warn("Voxy could not compile OpenGL 4.1 ambient occlusion. Keeping corner lighting.", failure);
                failed = true;
                return false;
            }
        }
        return true;
    }

    int program() {
        return program;
    }

    // The caller has already drawn opaque terrain and copied its depth.
    void draw(float[] matrix, int depth, Runnable drawTerrain) {
        int samples = switch (VoxyConfig.CONFIG.getSSAOMode()) {
            case AUTO, BASIC -> 1;
            case BETTER -> 12;
            case BEST -> 24;
        };
        glActiveTexture(GL_TEXTURE2);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int sampler = glGetInteger(GL_SAMPLER_BINDING);
        int compare = glGetInteger(GL_DEPTH_FUNC);
        try {
            glBindTexture(GL_TEXTURE_2D, depth);
            glBindSampler(2, 0);
            glUseProgram(program);
            glUniform1i(glGetUniformLocation(program, "sceneDepth"), 2);
            glUniform1i(glGetUniformLocation(program, "sampleCount"), samples);
            float[] inverse = new Matrix4f().set(matrix).invert().get(new float[16]);
            glUniformMatrix4fv(glGetUniformLocation(program, "inverseViewProjection"), false, inverse);
            glDepthMask(false);
            glDepthFunc(GL_EQUAL);
            glEnablei(GL_BLEND, 0);
            glBlendEquationSeparatei(0, GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparatei(0, GL_DST_COLOR, GL_ZERO, GL_ZERO, GL_ONE);
            drawTerrain.run();
        } finally {
            glDisablei(GL_BLEND, 0);
            glDepthMask(true);
            glDepthFunc(compare);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindSampler(2, sampler);
            glActiveTexture(GL_TEXTURE0);
        }
    }

    @Override
    public void close() {
        if (program != 0) glDeleteProgram(program);
        program = 0;
    }

    private static final String FRAGMENT = """
            #version 410 core
            in vec3 position;
            in vec3 localPosition;
            flat in vec4 vxBase;
            flat in uint vxFace;
            uniform vec2 distanceRange;
            uniform bool vxUpstreamAO;
            uniform mat4 viewProjection;
            uniform mat4 inverseViewProjection;
            uniform sampler2D sceneDepth;
            uniform bool vxZeroToOne;
            uniform int sampleCount;
            layout(location=0) out vec4 factor;
            """ + Gl41TerrainRenderer.SURFACE + """

            float shade(vec3 probe, vec3 normal, vec3 centerPosition) {
                vec4 clip = viewProjection * vec4(probe, 1.);
                vec2 uv = clip.xy / clip.w * .5 + .5;
                if (any(lessThan(uv, vec2(0.))) || any(greaterThanEqual(uv, vec2(1.)))) return 0.;
                ivec2 size = textureSize(sceneDepth, 0);
                ivec2 pixel = ivec2(uv * vec2(size));
                float z = texelFetch(sceneDepth, pixel, 0).r;
                if (z <= 0. || z >= 1.) return 0.;
                vec2 center = (vec2(pixel) + .5) / vec2(size);
                vec4 point = inverseViewProjection * vec4(center * 2. - 1., vxZeroToOne ? z : z * 2. - 1., 1.);
                vec3 delta = point.xyz / point.w - centerPosition;
                float d = length(delta);
                if (d < .01 || d > 2.5) return 0.;
                if (vxUpstreamAO && sampleCount == 1) {
                    float cosine = dot(delta, normal) / d;
                    return cosine < .01 ? 0. : cosine;
                }
                return max(0., dot(delta, normal) / d - .02) * (1. - smoothstep(1.5, 2.5, d));
            }

            void main() {
                float distanceXZ = length(position.xz);
                vxSelectMesh(distanceXZ);
                if (vxUpstreamAO) {
                    // Unshaded or already covered by an identical solid face.
                    if ((vxSurfaceFlags & 12u) != 0u) discard;
                    // Match opaque coverage at coplanar cutouts before modulating the scene.
                    if ((vxFlags & 0xc0000000u) != 0u || ((vxFlags >> 15u) & 7u) >= 6u) vxSurfaceSample();
                } else if ((vxFlags & 0xc0000000u) != 0u) discard;
                int axis = (int(vxFace / 2u) + 1) % 3;
                vec3 n = vec3(0.);
                n[axis] = (vxFace & 1u) == 0u ? -1. : 1.;
                float ao = 0.;
                if (sampleCount == 1) {
                    vec3 center = position;
                    if (vxUpstreamAO) {
                        // Reconstruct both points from framebuffer depth. Comparing
                        // a biased neighbor against the unshifted interpolant moves
                        // the AO threshold appreciably on distant faces.
                        vec4 clip = viewProjection * vec4(position, 1.);
                        float z = vxZeroToOne ? gl_FragCoord.z : gl_FragCoord.z * 2. - 1.;
                        vec4 point = inverseViewProjection * vec4(clip.xy / clip.w, z, 1.);
                        center = point.xyz / point.w;
                    }
                    ao = pow(shade(center + n * .5, n, center), .15) / 3.;
                } else {
                    vec3 tangent = vec3(0.);
                    tangent[(axis + 1) % 3] = 1.;
                    vec3 bitangent = cross(n, tangent);
                    for (int i = 0; i < sampleCount; ++i) {
                        float a = float(i) * 2.399963;
                        float r = 1.5 * sqrt((float(i) + .5) / float(sampleCount));
                        ao += shade(position + r * (cos(a) * tangent + sin(a) * bitangent), n, position);
                    }
                    ao = min(.45, ao / float(sampleCount));
                }
                factor = vec4(vec3(1. - ao), 1.);
            }
            """;
}
