package me.cortex.voxy.client.core;

import me.cortex.voxy.common.Logger;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL41C.*;
import static org.lwjgl.opengl.GL45C.GL_CLIP_ORIGIN;

/**
 * Optional GL 4.1 occlusion before face/model decoding. Everything stays on the GPU.
 * The source is the current view's freshly copied scene depth, never last frame's depth.
 */
final class Gl41HiZ implements AutoCloseable {
    static final boolean ENABLED = Boolean.getBoolean("voxy.gl41HiZ");
    private int width, height, last, unit, texture, staging, program, framebuffer, vao;
    private int savedTexture, savedSampler;
    private boolean active, failed, reported;

    // The ordinary terrain pass already disabled culling and blending at output zero.
    // Keep the original unculled path for non-standard raster or depth mappings.
    boolean canBuild(int[] viewport) {
        if (failed || viewport[0] < 0 || viewport[1] < 0 || glGetInteger(GL_SAMPLES) != 0
                || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == 0
                || glGetFramebufferAttachmentParameteri(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT,
                        GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) == GL_NONE
                || glIsEnabled(GL_POLYGON_OFFSET_FILL) || glIsEnabled(GL_RASTERIZER_DISCARD)
                || glIsEnabled(GL_COLOR_LOGIC_OP) || glIsEnabled(GL_STENCIL_TEST)) return false;
        int distances = glGetInteger(GL_MAX_CLIP_DISTANCES);
        for (int i = 0; i < distances; i++) if (glIsEnabled(GL_CLIP_DISTANCE0 + i)) return false;
        var caps = GL.getCapabilities();
        if ((caps.OpenGL45 || caps.GL_ARB_clip_control) && glGetInteger(GL_CLIP_ORIGIN) != GL_LOWER_LEFT) return false;
        try (var stack = MemoryStack.stackPush()) {
            var color = stack.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, color);
            var range = stack.mallocFloat(2);
            glGetFloatv(GL_DEPTH_RANGE, range);
            var mode = stack.mallocInt(2);
            glGetIntegerv(GL_POLYGON_MODE, mode);
            return color.get(0) != 0 && range.get(0) == 0f && range.get(1) == 1f && mode.get(0) == GL_FILL;
        }
    }

    private void allocate(int w, int h) {
        width = w;
        height = h;
        int tw = Math.max(1, w >> 1), th = Math.max(1, h >> 1);
        last = Integer.SIZE - 1 - Integer.numberOfLeadingZeros(Math.max(tw, th));
        if (staging != 0) glDeleteTextures(staging);
        if (texture != 0) glDeleteTextures(texture);
        staging = glGenTextures();
        texture = glGenTextures();
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glBindTexture(GL_TEXTURE_2D, staging);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, tw, th, 0, GL_RED, GL_FLOAT, 0L);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, staging, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("GL 4.1 cannot render R32F depth levels");
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, last);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            for (int level = 0; level <= last; level++) {
                int x = Math.max(1, tw >> level), y = Math.max(1, th >> level);
                glTexImage2D(GL_TEXTURE_2D, level, GL_R32F, x, y, 0, GL_RED, GL_FLOAT, 0L);
                if (glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_WIDTH) != x)
                    throw new IllegalStateException("GL 4.1 cannot allocate depth level " + level);
            }
        } finally {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    void bind(int sceneDepth, int[] viewport, boolean reversed) {
        int oldActive = glGetInteger(GL_ACTIVE_TEXTURE);
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING), oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        unit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 3;
        glActiveTexture(GL_TEXTURE0 + unit);
        savedTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        savedSampler = glGetInteger(GL_SAMPLER_BINDING);
        try {
            if (program == 0) {
                program = Gl41TerrainRenderer.linkProgram(Gl41PackLighting.DEPTH_VERTEX, REDUCE);
                framebuffer = glGenFramebuffers();
                vao = glGenVertexArrays();
            }
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            if (width != viewport[2] || height != viewport[3]) allocate(viewport[2], viewport[3]);
            glBindVertexArray(vao);
            glBindSampler(unit, 0);
            glBindTexture(GL_TEXTURE_2D, sceneDepth);
            glDisable(GL_SCISSOR_TEST);
            glUseProgram(program);
            glUniform1i(glGetUniformLocation(program, "source"), unit);
            glUniform1i(glGetUniformLocation(program, "reversed"), reversed ? 1 : 0);
            int sourceLevel = glGetUniformLocation(program, "sourceLevel");
            // Stage each reduction separately. Sampling and rendering to the same
            // texture without glTextureBarrier would be undefined on GL 4.1.
            for (int level = 0; level <= last; level++) {
                int w = Math.max(1, width >> (level + 1)), h = Math.max(1, height >> (level + 1));
                glViewport(0, 0, w, h);
                glUniform1i(sourceLevel, Math.max(0, level - 1));
                glDrawArrays(GL_TRIANGLES, 0, 3);
                if (level == 0) glBindTexture(GL_TEXTURE_2D, texture);
                glCopyTexSubImage2D(GL_TEXTURE_2D, level, 0, 0, 0, 0, w, h);
            }
            active = true;
            if (!reported && ENABLED && Boolean.getBoolean("voxy.debug")) {
                Logger.info("GL 4.1 built " + (last + 1) + " scene depth levels for " + width + "x" + height
                        + ", reversed=" + reversed);
                reported = true;
            }
        } catch (RuntimeException failure) {
            failed = true;
            Logger.warn("Disabling GL 4.1 hierarchical occlusion after setup failure", failure);
        } finally {
            if (!active) {
                glBindSampler(unit, savedSampler);
                glBindTexture(GL_TEXTURE_2D, savedTexture);
            }
            glActiveTexture(oldActive);
            glUseProgram(oldProgram);
            glBindVertexArray(oldVao);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        }
    }

    void uniforms(int program) {
        glUniform1i(glGetUniformLocation(program, "vxHiZLast"), active ? last : -1);
        if (!active) return;
        glUniform1i(glGetUniformLocation(program, "vxHiZ"), unit);
        glUniform2i(glGetUniformLocation(program, "vxHiZSize"), width, height);
    }

    void unbind() {
        if (!active) return;
        int previous = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindSampler(unit, savedSampler);
        glBindTexture(GL_TEXTURE_2D, savedTexture);
        glActiveTexture(previous);
        active = false;
    }

    @Override
    public void close() {
        unbind();
        if (program != 0) glDeleteProgram(program);
        if (texture != 0) glDeleteTextures(texture);
        if (staging != 0) glDeleteTextures(staging);
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
        if (vao != 0) glDeleteVertexArrays(vao);
        program = texture = staging = framebuffer = vao = width = height = 0;
    }

    // Ordinary mip dimensions round down. Fold the leftover row and column into
    // the final parent. Clamping the query cell to size-1 below mirrors that rule.
    private static final String REDUCE = """
            #version 410 core
            uniform sampler2D source;
            uniform int sourceLevel;
            uniform bool reversed;
            layout(location=0) out float depth;
            void main() {
                ivec2 size = textureSize(source, sourceLevel);
                ivec2 start = ivec2(gl_FragCoord.xy) * 2;
                ivec2 end = min(start + 2, size);
                if (size.x - end.x == 1) end.x++;
                if (size.y - end.y == 1) end.y++;
                float farthest = reversed ? 1. : 0.;
                for (int y = start.y; y < end.y; ++y)
                    for (int x = start.x; x < end.x; ++x) {
                        float z = texelFetch(source, ivec2(x,y), sourceLevel).r;
                        if (!(z >= 0. && z <= 1.)) z = reversed ? 0. : 1.;
                        farthest = reversed ? min(farthest, z) : max(farthest, z);
                    }
                depth = farthest;
            }
            """;

    static final String VISIBILITY = """
            uniform sampler2D vxHiZ;
            uniform ivec2 vxHiZSize;
            uniform int vxHiZLast;
            bool vxHidden(vec3 cell, vec2 shift) {
                if (vxHiZLast < 0 || vxHiZSize.x <= 0) return false;
                // All four vertices must make the same decision. Enclose the entire
                // voxel, including baked offsets [-1,3), sea alignment and fluid drop.
                vec3 center = origin.xyz + (cell + .5) * origin.w;
                float radius = 3.75 * origin.w;
                vec4 p = viewProjection * vec4(center, 1.);
                vec4 r = (abs(viewProjection[0]) + abs(viewProjection[1]) + abs(viewProjection[2])) * radius;
                float w = p.w - r.w;
                if (!(w > 1.)) return false;
                vec2 lo = min((p.xy - r.xy) / w, (p.xy - r.xy) / (p.w + r.w));
                vec2 hi = max((p.xy + r.xy) / w, (p.xy + r.xy) / (p.w + r.w));
                vec4 box = (vec4(lo,hi) + shift.xyxy) * .5 + .5;
                if (any(isnan(box)) || any(isinf(box))) return false;
                vec4 rect = floor(box * vec4(vxHiZSize.xyxy)) + vec4(-2.,-2.,2.,2.);
                ivec4 px = ivec4(clamp(rect, vec4(0.), vec4(vxHiZSize.xyxy - 1)));
                ivec2 span = px.zw - px.xy;
                int level = clamp(findMSB(max(span.x, span.y)), 0, vxHiZLast);
                ivec2 limit = textureSize(vxHiZ, level) - 1;
                ivec2 a = min(px.xy >> (level+1), limit), b = min(px.zw >> (level+1), limit);
                if (any(greaterThan(b-a, ivec2(1)))) return false;
                vec4 samples = vec4(texelFetch(vxHiZ, a, level).r, texelFetch(vxHiZ, b, level).r,
                                    texelFetch(vxHiZ, ivec2(a.x,b.y), level).r,
                                    texelFetch(vxHiZ, ivec2(b.x,a.y), level).r);
                // Bound distance from the far plane before perspective division.
                // Use the same depth clamp as terrain. The tie bias only moves away.
                float fw = (depthSign < 0. && vxZeroToOne) ? 0. : 1.;
                vec4 far = vec4(0.,0.,-depthSign,fw) * viewProjection;
                float distance = dot(far, vec4(center,1.)) + dot(abs(far.xyz), vec3(radius));
                float nearest = max(.006, distance * (vxZeroToOne ? 1. : .5)) / w;
                if (depthSign > 0.) samples = 1. - samples;
                return all(greaterThan(samples, vec4(nearest + .00001)));
            }
            """;
}
