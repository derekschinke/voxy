package me.cortex.voxy.client.core;

import me.cortex.voxy.client.iris.IrisShaderPatch;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.Configuration;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static java.lang.foreign.ValueLayout.*;
import static org.lwjgl.opengl.GL41C.*;

/** Optional standalone OSMesa test. Pass the absolute library path and optionally --desktop for GL 4.5. */
public final class Gl41OffscreenTest {
    private static final int SIZE = 64;

    public static void main(String[] args) throws Throwable {
        Configuration.OPENGL_EXPLICIT_INIT.set(true);
        try (var arena = Arena.ofConfined()) {
            var library = SymbolLookup.libraryLookup(Path.of(args[0]), arena);
            var linker = Linker.nativeLinker();
            var create = linker.downcallHandle(library.findOrThrow("OSMesaCreateContextAttribs"),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
            var makeCurrent = linker.downcallHandle(library.findOrThrow("OSMesaMakeCurrent"),
                    FunctionDescriptor.of(JAVA_BYTE, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
            var destroy = linker.downcallHandle(library.findOrThrow("OSMesaDestroyContext"),
                    FunctionDescriptor.ofVoid(ADDRESS));
            var get = linker.downcallHandle(library.findOrThrow("OSMesaGetProcAddress"),
                    FunctionDescriptor.of(ADDRESS, ADDRESS));
            // OSMESA_PROFILE, OSMESA_CORE_PROFILE, OSMESA_CONTEXT_MAJOR_VERSION, OSMESA_CONTEXT_MINOR_VERSION
            boolean desktop = args.length == 2 && "--desktop".equals(args[1]);
            var attributes = arena.allocateFrom(JAVA_INT, 0x33, 0x34, 0x36, 4, 0x37, desktop ? 5 : 1, 0);
            var pixels = arena.allocate(SIZE * SIZE * 4, 16);
            var ctx = (MemorySegment) create.invokeExact(attributes, MemorySegment.NULL);
            if (ctx.address() == 0) throw new IllegalStateException("OSMesa could not create the requested context");
            try {
                if ((byte) makeCurrent.invokeExact(ctx, pixels, GL_UNSIGNED_BYTE, SIZE, SIZE) == 0) {
                    throw new IllegalStateException("OSMesaMakeCurrent failed");
                }
                GL.create(name -> {
                    try {
                        return ((MemorySegment) get.invokeExact(MemorySegment.ofBuffer(name))).address();
                    } catch (Throwable failure) {
                        throw new IllegalStateException(failure);
                    }
                });
                GL.createCapabilities();
                int surface = glGetInteger(GL_FRAMEBUFFER_BINDING);
                // The synthetic pack declares a single std140 mat4. Even an unused
                // block can remain active and must have storage before the first draw.
                int fixtureBlock = glGenBuffers();
                glBindBuffer(GL_UNIFORM_BUFFER, fixtureBlock);
                glBufferData(GL_UNIFORM_BUFFER, new Matrix4f().get(new float[16]), GL_STATIC_DRAW);
                glBindBufferBase(GL_UNIFORM_BUFFER, 0, fixtureBlock);
                glBindBuffer(GL_UNIFORM_BUFFER, 0);
                if (desktop) {
                    Gl45TerrainStateTest.verify();
                    Gl45CutoutTest.verify();
                    me.cortex.voxy.client.core.rendering.util.LegacyGlSingletonTest.verifyDesktop();
                }
                me.cortex.voxy.client.core.model.ModelIdentityTest.checkTextureUnpack();
                checkMeshUpload();
                checkDiagnostics();
                checkBlendRules();
                checkPackDepth();
                checkDepthViews();
                checkStereoViews();
                checkScissoredView();
                Gl41HiZTest.check();
                System.out.println(glGetString(GL_VERSION) + ", " + glGetString(GL_RENDERER));
                // An offscreen core context may provide an FBO instead of framebuffer zero.
                glBindFramebuffer(GL_FRAMEBUFFER, surface);
                for (int i = 0; i < 3; i++) checkFrame();
                glDeleteBuffers(fixtureBlock);
                GL.setCapabilities(null);
                GL.destroy();
            } finally {
                destroy.invokeExact(ctx);
            }
        }
    }

    private static void useFixtureProgram(int program) {
        glUseProgram(program);
        int block = glGetUniformBlockIndex(program, "PackUniforms");
        if (block != GL_INVALID_INDEX) {
            check(glGetActiveUniformBlocki(program, block, GL_UNIFORM_BLOCK_DATA_SIZE) == 64
                    && glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, 0) != 0, "missing synthetic pack matrix");
            glUniformBlockBinding(program, block, 0);
        }
    }

    private static void checkMeshUpload() {
        int saved = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int[] faces = new int[Gl41TerrainMesh.WORDS * 128];
        int[] read = new int[faces.length];
        try {
            check(Gl41TerrainRenderer.uploadFaces(new int[0]) == 0, "empty buffer allocation");
            checkOuterRetirement();
            for (int run = 0; run < 128; run++) {
                for (int i = 0; i < faces.length; i++) faces[i] = run * 0x1037 ^ i;
                int id = Gl41TerrainRenderer.uploadFaces(faces);
                check(id != 0, "missing GL 4.1 mesh store");
                try {
                    glGetBufferSubData(GL_ARRAY_BUFFER, 0, read);
                    check(Arrays.equals(faces, read), "GL 4.1 mesh payload mismatch");
                } finally {
                    glDeleteBuffers(id);
                }
                check(!glIsBuffer(id), "GL 4.1 mesh was not retired");
            }
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, saved);
        }
        System.out.println("PASS 128 GL 4.1 terrain buffer uploads, readbacks and retirements");
    }

    private static void checkOuterRetirement() {
        long key = me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(4, 18, 0, 0);
        var cells = new java.util.ArrayList<Long>();
        cells.add(key);
        int[] faces = new int[Gl41TerrainMesh.WORDS * 52428];
        long bytes = faces.length * 4L;
        var ring = new Gl41OuterRing(bytes, k -> 0, k -> { throw new AssertionError("eviction"); });
        ring.select(new Gl41TerrainRenderer.Selection(32, 32, 32768, 128, 2, -64, 319), cells);
        try {
            for (int i = 0; i < 33; i++) {
                check(ring.admit(key, bytes, false), "premature throttle");
                int buffer = Gl41TerrainRenderer.uploadFaces(faces);
                check(buffer != 0, "outer buffer");
                ring.uploaded(bytes, 0);
                glDeleteBuffers(buffer);
                ring.deleted(bytes);
            }
            check(!ring.admit(key, bytes, false) && ring.waiting() && ring.work().isEmpty(), "missing retirement throttle");
            ring.nextFrame(false);
            glFinish();
            ring.nextFrame(false);
            check(!ring.waiting() && ring.retired() == 0 && ring.admit(key, bytes, false), "fence recovery");
            check(glGetError() == GL_NO_ERROR, "GL error in retirement");
            System.out.println("PASS 33 GL 4.1 outer buffer allocations, retirement throttle and fence recovery");
        } finally {
            ring.close();
        }
    }

    // Run the real pack adapter on a fullscreen input. The shader discards if any
    // alias, gather, offset or gradient reads the wrong depth or changes a color.
    private static void checkPackDepth() throws Exception {
        var raw = me.cortex.voxy.client.iris.IrisShaderPatchRegression.depthProbe(true);
        var shader = Gl41PackShader.fragment(raw, "{ mat4 vxModelView; }", true, false,
                Map.of("gdepthtex", "sampler2D", "depthtex2", "sampler2D", "vxDepthTexOpaque", "sampler2D",
                        "vxDepthTexTrans", "sampler2D", "colortex0", "sampler2D"));
        int program = Gl41TerrainRenderer.linkProgram(Gl41PackLighting.DEPTH_VERTEX,
                shader.substring(0, shader.lastIndexOf("void main()")) + """
                    void main() { VoxyFragmentParameters p; voxy_emitFragment(p); }
                    """);
        int vao = glGenVertexArrays();
        int framebuffer = glGenFramebuffers();
        int depth = Gl41PackTargets.allocate(3, 1);
        glActiveTexture(GL_TEXTURE0);
        int input = Gl41PackTargets.allocate(2, 2);
        try {
            glBindVertexArray(vao);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
            glDrawBuffer(GL_NONE);
            glReadBuffer(GL_NONE);
            glViewport(0, 0, 3, 1);
            useFixtureProgram(program);
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(GL_ALWAYS);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 2, 2, GL_DEPTH_COMPONENT, GL_FLOAT,
                    new float[]{.25f, .25f, .25f, .25f});
            for (boolean reversed : new boolean[]{false, true}) {
                glUniform1i(glGetUniformLocation(program, "vxReversed"), reversed ? 1 : 0);
                glClearBufferfv(GL_DEPTH, 0, new float[]{1});
                glDrawArrays(GL_TRIANGLES, 0, 3);
                float[] actual = new float[3];
                glReadPixels(0, 0, 3, 1, GL_DEPTH_COMPONENT, GL_FLOAT, actual);
                float[] expected = reversed ? new float[]{.5f, .625f, .5f} : new float[]{.5f, .125f, .25f};
                check(Arrays.equals(actual, expected), "pack depth " + reversed + " " + Arrays.toString(actual));
            }
            // The two exported channels always hold reversed depth, independently
            // of the native depth direction. Distinguish the two source images.
            int second = Gl41PackTargets.allocate(2, 2);
            try (var packed = new Gl41PackedDepth()) {
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 2, 2, GL_DEPTH_COMPONENT, GL_FLOAT,
                        new float[]{.75f, .75f, .75f, .75f});
                glViewport(0, 0, 2, 2);
                packed.create(2, 2);
                for (boolean reversed : new boolean[]{false, true}) {
                    packed.draw(input, second, reversed);
                    glBindTexture(GL_TEXTURE_2D, (int) Gl41VoxyFrame.packedDepthView());
                    float[] actual = new float[8];
                    glGetTexImage(GL_TEXTURE_2D, 0, GL_RG, GL_FLOAT, actual);
                    for (int i = 0; i < actual.length; i++) {
                        check(actual[i] == (((i & 1) == 0) == reversed ? .25f : .75f), "packed depth channel " + i);
                    }
                    check(glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S) == GL_CLAMP_TO_EDGE
                            && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T) == GL_CLAMP_TO_EDGE, "reflection UV clamp");
                }
            } finally {
                Gl41VoxyFrame.resetDepth();
                glDeleteTextures(second);
            }
            System.out.println("PASS depth aliases, offsets, gradients, gather, early exits and packed water depths");
        } finally {
            glDisable(GL_DEPTH_TEST);
            glDepthFunc(GL_LESS);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteFramebuffers(framebuffer);
            glDeleteTextures(depth);
            glDeleteTextures(input);
            glDeleteVertexArrays(vao);
            glViewport(0, 0, SIZE, SIZE);
        }
    }

    private static void checkScissoredView() {
        int[] box = new int[4];
        glViewport(31, 19, 21, 15);
        glEnablei(GL_SCISSOR_TEST, 0);
        glScissorIndexed(0, 31, 19, 21, 15);
        try (var targets = new Gl41PackTargets()) {
            targets.beginLocalView(13, 9, 0);
            glGetIntegeri_v(GL_SCISSOR_BOX, 0, box);
            check(Arrays.equals(box, new int[]{0,0,13,9}), "clipped local depth");
            targets.end();
            glGetIntegeri_v(GL_SCISSOR_BOX, 0, box);
            check(Arrays.equals(box, new int[]{31,19,21,15}), "host scissor lost");
            glScissorIndexed(0, 31, 19, 20, 15);
            try {
                targets.beginLocalView(13, 9, 0);
                throw new AssertionError("partial scissor accepted");
            } catch (Gl41PackTargets.Unavailable expected) {
                glGetIntegerv(GL_VIEWPORT, box);
                check(Arrays.equals(box, new int[]{31,19,21,15}), "partial scissor changed host viewport");
            }
            check(glGetError() == GL_NO_ERROR, "GL scissor error");
            System.out.println("PASS scaled eye scissor, host restoration and partial fallback");
        } finally {
            glDisablei(GL_SCISSOR_TEST, 0);
            glScissorIndexed(0, 0, 0, SIZE, SIZE);
            glViewport(0, 0, SIZE, SIZE);
        }
    }

    private static void checkStereoViews() {
        var left = new Object();
        var right = new Object();
        int solid = Gl41PackTargets.allocate(19, 11);
        int water = Gl41PackTargets.allocate(19, 11);
        int packed = glGenTextures();
        int firstBlank, secondBlank;
        try {
            Gl41VoxyFrame.selectView(left);
            Gl41VoxyFrame.beginDepth(19, 11, 0);
            firstBlank = (int) Gl41VoxyFrame.depthView(false, 19, 11);
            Gl41VoxyFrame.setDepth(solid, water, 19, 11);
            Gl41VoxyFrame.setPackedDepth(packed);
            Gl41VoxyFrame.selectView(right);
            check(Gl41VoxyFrame.packedDepthView() == 0, "right inherited left packed attachment");
            Gl41VoxyFrame.beginDepth(19, 11, 1);
            secondBlank = (int) Gl41VoxyFrame.depthView(false, 19, 11);
            check(firstBlank != secondBlank && glIsTexture(firstBlank), "right invalidated left blank");
            Gl41VoxyFrame.beginDepth(9, 17, 1);
            // Drivers can immediately reuse a deleted texture name. Verify both images.
            int resized = (int) Gl41VoxyFrame.depthView(false, 9, 17);
            check(resized != firstBlank && glIsTexture(resized) && glIsTexture(firstBlank)
                    && (resized == secondBlank || !glIsTexture(secondBlank)), "resize affected both views");
            int oldBinding = glGetInteger(GL_TEXTURE_BINDING_2D);
            try {
                glBindTexture(GL_TEXTURE_2D, resized);
                check(glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) == 9
                        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) == 17, "right not resized");
                glBindTexture(GL_TEXTURE_2D, firstBlank);
                check(glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) == 19
                        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) == 11, "left changed");
            } finally {
                glBindTexture(GL_TEXTURE_2D, oldBinding);
            }
            Gl41VoxyFrame.selectView(left);
            check(Gl41VoxyFrame.depthView(false, 19, 11) == solid && Gl41VoxyFrame.depthView(true, 19, 11) == water
                    && Gl41VoxyFrame.packedDepthView() == packed, "left attachments overwritten");
            Gl41VoxyFrame.selectView(right);
            Gl41VoxyFrame.releaseDepth(solid);
            check(Gl41VoxyFrame.width(0) == 9 && Gl41VoxyFrame.height(0) == 17, "unrelated depth reset");
            Gl41VoxyFrame.selectView(left);
            check(Gl41VoxyFrame.packedDepthView() == firstBlank, "dangling retired packed attachment");
            Gl41VoxyFrame.clear();
            check(!glIsTexture(firstBlank) && glGetError() == GL_NO_ERROR, "unreleased blank depth");
            System.out.println("PASS independent stereo depth, blank allocation, asymmetric resize and retirement");
        } finally {
            Gl41VoxyFrame.clear();
            glDeleteTextures(solid);
            glDeleteTextures(water);
            glDeleteTextures(packed);
        }
    }

    private static void checkDiagnostics() {
        Gl41Diagnostics.startup();
        int program = glCreateProgram();
        try {
            String text = "Voxy GL 4.1 label fixture";
            Gl41Diagnostics.name(program, text);
            var caps = GL.getCapabilities();
            if (caps.OpenGL43 || caps.GL_KHR_debug) {
                String label = org.lwjgl.opengl.KHRDebug.glGetObjectLabel(org.lwjgl.opengl.KHRDebug.GL_PROGRAM, program, 128);
                check(label.equals(TerrainDiagnostics.LABELS ? text : ""), "KHR label");
            } else if (caps.GL_EXT_debug_label) {
                String label = org.lwjgl.opengl.EXTDebugLabel.glGetObjectLabelEXT(
                        org.lwjgl.opengl.EXTDebugLabel.GL_PROGRAM_OBJECT_EXT, program, 128);
                check(label.equals(TerrainDiagnostics.LABELS ? text : ""), "EXT label");
            }
            check(glGetError() == GL_NO_ERROR, "debug labels left a GL error");
            Gl41Diagnostics.hierarchy(java.util.List.of(0L, 1L << 60), java.util.List.of(1L << 60), 1, 2, 3);
            System.out.println("PASS GL diagnostics labels=" + TerrainDiagnostics.LABELS + " KHR=" + caps.GL_KHR_debug
                    + " EXT=" + caps.GL_EXT_debug_label);
        } finally {
            glDeleteProgram(program);
        }
    }

    private static void checkDepthViews() throws Exception {
        int vao = glGenVertexArrays();
        int framebuffer = glGenFramebuffers();
        int destination = Gl41PackTargets.allocate(SIZE, SIZE);
        int program = Gl41TerrainRenderer.linkProgram(Gl41PackLighting.DEPTH_VERTEX,
                Gl41TerrainTest.source(Gl41PackLighting.class, "DEPTH_FRAGMENT"));
        try {
            glBindVertexArray(vao);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, destination, 0);
            glDrawBuffer(GL_NONE);
            glReadBuffer(GL_NONE);
            glEnable(GL_DEPTH_TEST);
            for (boolean reversed : new boolean[]{false, true}) {
                float clear = reversed ? 0 : 1;
                glDepthFunc(reversed ? GL_GREATER : GL_LESS);
                glClearBufferfv(GL_DEPTH, 0, new float[]{clear});
                float[] expected = new float[SIZE * SIZE];
                Arrays.fill(expected, clear);
                // A blank frame followed by a differently sized terrain pass must not
                // reuse the old blank when the next frame requests the terrain size.
                int w = 17, h = 23;
                for (int i = 0; i < 4; i++) {
                    Gl41VoxyFrame.beginDepth(w, h, clear);
                    int blank = (int) Gl41VoxyFrame.depthView(true, w, h);
                    int packed = (int) Gl41VoxyFrame.packedDepthView();
                    check(blank != 0 && packed != 0, "missing blank depth");
                    if (!reversed) {
                        glBindTexture(GL_TEXTURE_2D, packed);
                        check(packed != blank && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) == GL_ZERO
                                && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) == GL_ZERO, "packed far depth");
                    } else check(blank == packed, "reverse depth should reuse blank");
                    glBindTexture(GL_TEXTURE_2D, blank);
                    check(glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) == w
                            && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) == h, "blank resize");
                    float[] pixels = new float[w * h];
                    glGetTexImage(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT, GL_FLOAT, pixels);
                    for (float value : pixels) check(value == clear, "blank depth clear");
                    w = w == 17 ? 21 : 17;
                    h = h == 23 ? 13 : 23;
                    Gl41VoxyFrame.setDepth(destination, destination, w, h);
                }
                Gl41VoxyFrame.resetDepth();
                check(Gl41VoxyFrame.width(0) == 21 && Gl41VoxyFrame.height(0) == 13
                        && Gl41VoxyFrame.depthView(false, 17, 23) == 0, "reset published stale dimensions");

                // Destination x, y, width, height followed by local depth texture dimensions.
                for (int[] view : new int[][]{{5, 3, 17, 23, 17, 23}, {33, 21, 21, 13, 21, 13}, {39, 41, 19, 17, 7, 5}}) {
                    int x = view[0], y = view[1], width = view[2], height = view[3];
                    int sw = view[4], sh = view[5];
                    int source = Gl41PackTargets.allocate(sw, sh);
                    float[] data = new float[sw * sh];
                    for (int i = 0; i < data.length; i++) data[i] = i / (float) (data.length - 1);
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, sw, sh, GL_DEPTH_COMPONENT, GL_FLOAT, data);
                    glViewport(x, y, width, height);
                    Gl41PackLighting.writeDepth(program, source, new Matrix4f(), reversed);
                    glDeleteTextures(source);
                    for (int j = 0; j < height; j++) for (int i = 0; i < width; i++) {
                        float z = data[(int) ((j + .5) * sh / height) * sw + (int) ((i + .5) * sw / width)];
                        if (z > 0 && z < 1) expected[(y + j) * SIZE + x + i] = z;
                    }
                    float[] actual = new float[expected.length];
                    glReadPixels(0, 0, SIZE, SIZE, GL_DEPTH_COMPONENT, GL_FLOAT, actual);
                    for (int i = 0; i < expected.length; i++) {
                        if (Math.abs(actual[i] - expected[i]) > 1e-6f) throw new AssertionError("depth pixel " + i);
                    }
                    int[] current = new int[4];
                    glGetIntegerv(GL_VIEWPORT, current);
                    check(Arrays.equals(view, 0, 4, current, 0, 4) && glGetError() == GL_NO_ERROR, "depth viewport state");
                }
            }
            System.out.println("PASS offset and scaled depth writeback, blank resize and both depth conventions");
        } finally {
            Gl41VoxyFrame.clear();
            glDisable(GL_DEPTH_TEST);
            glDepthFunc(GL_LESS);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteFramebuffers(framebuffer);
            glDeleteTextures(destination);
            glDeleteVertexArrays(vao);
            glViewport(0, 0, SIZE, SIZE);
        }
    }

    private static void checkBlendRules() {
        glDisable(GL_BLEND);
        Gl41PackTargets.applyWaterBlend(1, null, false);
        check(!glIsEnabledi(GL_BLEND, 0) && glIsEnabledi(GL_BLEND, 1), "default on secondary attachment");
        check(glGetIntegeri(GL_BLEND_SRC_RGB, 1) == GL_SRC_ALPHA
                && glGetIntegeri(GL_BLEND_DST_RGB, 1) == GL_ONE_MINUS_SRC_ALPHA
                && glGetIntegeri(GL_BLEND_SRC_ALPHA, 1) == GL_ONE, "default alpha factors");
        var rule = new IrisShaderPatch.BlendState(0, false, GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);
        Gl41PackTargets.applyWaterBlend(0, rule, false);
        Gl41PackTargets.applyWaterBlend(1, IrisShaderPatch.BlendState.ALL_OFF, false);
        check(glIsEnabledi(GL_BLEND, 0) && !glIsEnabledi(GL_BLEND, 1)
                && glGetIntegeri(GL_BLEND_DST_RGB, 0) == GL_ZERO, "per-location override");
        Gl41PackTargets.applyWaterBlend(0, rule, true);
        check(!glIsEnabledi(GL_BLEND, 0) && glGetError() == GL_NO_ERROR, "opaque override");
        glBlendFunc(GL_ONE, GL_ZERO);
        System.out.println("PASS secondary attachment alpha, per-output overrides and opaque blend state");
    }

    private static int texture(int unit, int value) {
        int id = glGenTextures();
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, id);
        int[] pixels = new int[256];
        Arrays.fill(pixels, value);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 16, 16, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, pixels);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        return id;
    }

    // Mimic a host with linear filtering and non-default unpack state. A leaked
    // sampler makes an integer texture incomplete even with correct texture filters.
    private static final class Host implements AutoCloseable {
        final int models = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 1;
        final int coverage = models - 1;
        final int modelTexture = texture(models, 0);
        final int coverageTexture = texture(coverage, 0);
        final int sampler = glGenSamplers();
        final int pbo = glGenBuffers();

        Host() {
            glSamplerParameteri(sampler, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glSamplerParameteri(sampler, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glBindSampler(models, sampler);
            glBindSampler(coverage, sampler);
            glActiveTexture(GL_TEXTURE2);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 1089);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 1);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 5);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 8);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_TRUE);
        }

        void checkState() {
            check(glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE2, "active texture leaked");
            check(glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING) == pbo, "unpack PBO leaked");
            check(glGetInteger(GL_UNPACK_ROW_LENGTH) == 1089 && glGetInteger(GL_UNPACK_SKIP_ROWS) == 1
                    && glGetInteger(GL_UNPACK_SKIP_PIXELS) == 5 && glGetInteger(GL_UNPACK_ALIGNMENT) == 8
                    && glGetInteger(GL_UNPACK_SWAP_BYTES) == GL_TRUE, "unpack parameters leaked");
            check(glGetError() == GL_NO_ERROR, "integer texture GL error");
        }

        void restored(int unit) {
            checkState();
            glActiveTexture(GL_TEXTURE0 + unit);
            check(glGetInteger(GL_TEXTURE_BINDING_2D) == (unit == models ? modelTexture : coverageTexture),
                    "host 2D texture not restored");
            check(glGetInteger(GL_SAMPLER_BINDING) == sampler, "host sampler not restored");
            glActiveTexture(GL_TEXTURE2);
        }

        int[] read(int unit, int format) {
            checkState();
            glActiveTexture(GL_TEXTURE0 + unit);
            try {
                check(glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT) == format, "integer format");
                int width = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
                int height = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
                check(width == 1024 && height > 0, "integer texture dimensions");
                int boundSampler = glGetInteger(GL_SAMPLER_BINDING);
                for (int param : new int[]{GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) {
                    int filter = boundSampler == 0 ? glGetTexParameteri(GL_TEXTURE_2D, param)
                            : glGetSamplerParameteri(boundSampler, param);
                    check(filter == GL_NEAREST, "integer texture must use nearest filtering");
                }
                int[] words = new int[width * height * (format == GL_R32UI ? 1 : 4)];
                glGetTexImage(GL_TEXTURE_2D, 0, format == GL_R32UI ? GL_RED_INTEGER : GL_RGBA_INTEGER,
                        GL_UNSIGNED_INT, words);
                check(glGetError() == GL_NO_ERROR, "integer readback");
                return words;
            } finally {
                glActiveTexture(GL_TEXTURE2);
            }
        }

        public void close() {
            glDeleteBuffers(pbo);
            glDeleteTextures(modelTexture);
            glDeleteTextures(coverageTexture);
            glDeleteSamplers(sampler);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_FALSE);
        }
    }

    private static int checkModelUploads(Gl41ModelTable table, Host host) {
        table.append(773, false, null);
        table.bind();
        check(table.unit() == host.models && host.read(host.models, GL_RGBA32UI)[0] == 773, "first model");
        long initial = table.gpuBytes();
        table.unbind();
        host.restored(host.models);

        // Fill three rows minus one texel. Growth must retain the first model.
        for (int i = 1; i < 3071; i++) table.append(i, false, null);
        table.bind();
        long grown = table.gpuBytes();
        var before = host.read(host.models, GL_RGBA32UI);
        check(grown > initial && before[0] == 773 && before[3070 * 4] == 3070, "growth lost model prefix");
        table.unbind();
        host.restored(host.models);

        // The append starts on the last texel of row 2. Both shape and UVs
        // must land on row 3 without reallocating or replacing the prefix.
        int slot = table.append(351, true, Gl41TerrainTest.slab());
        int base = slot * 4;
        int[] delta = table.pendingWords();
        check(slot == 3071 && delta.length == (1023 + 3) * 4, "expected row-aligned dirty suffix");
        table.bind();
        var words = host.read(host.models, GL_RGBA32UI);
        check(table.gpuBytes() == grown && Arrays.equals(before, 0, base, words, 0, base), "delta altered prefix");
        check(Arrays.equals(delta, delta.length - 12, delta.length, words, base, base + 12), "append spanning texture rows");
        table.unbind();
        host.restored(host.models);

        table.remap(id -> id + 7);
        table.bind();
        var remapped = host.read(host.models, GL_RGBA32UI);
        check(table.gpuBytes() == grown && remapped[1] == 780 && remapped[base + 1] == 358,
                "material remap across rows");
        check(Arrays.equals(words, base + 4, base + 12, remapped, base + 4, base + 12), "remap corrupted shape");
        return slot;
    }

    // A resource-pack animation updates the atlas in place. Reuse the exact
    // slab geometry and descriptor while changing its live sprite and filtering.
    private static void checkAnimatedAtlas(Host host) {
        int[] fields = {GL_UNPACK_ROW_LENGTH, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SWAP_BYTES};
        int[] saved = Arrays.stream(fields).map(org.lwjgl.opengl.GL41C::glGetInteger).toArray();
        int oldUnit = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE1);
        int oldAtlas = glGetInteger(GL_TEXTURE_BINDING_2D);
        int temporary = glGenTextures();
        try {
            glBindTexture(GL_TEXTURE_2D, temporary);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            for (int field : fields) glPixelStorei(field, 0);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            for (int size : new int[]{16, 64, 256}) {
                int[] pixels = new int[size * size];
                Arrays.fill(pixels, 0x0000ffff); // Unused half of the sprite.
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, size, size, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, pixels);
                for (int filter : new int[]{GL_NEAREST, GL_NEAREST_MIPMAP_LINEAR}) {
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
                    for (int frame = 0; frame < 8; frame++) {
                        int red = 32 + frame * 29;
                        int alpha = frame == 4 ? 0 : (frame & 1) == 0 ? 128 : 255;
                        Arrays.fill(pixels, 0, pixels.length / 2, (red << 24) | alpha);
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, size / 2, size, size / 2,
                                GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, pixels);
                        if (filter == GL_NEAREST_MIPMAP_LINEAR) glGenerateMipmap(GL_TEXTURE_2D);
                        draw();
                        int expected = Math.round(.86f * red * alpha / 255);
                        check(Math.abs(pixel(16) - expected) <= 1 && pixel(48) == 0,
                                "animated slab UV, tint or alpha mismatch at " + size + ", " + filter + ", " + frame);
                    }
                }
            }
        } finally {
            glBindTexture(GL_TEXTURE_2D, oldAtlas);
            glDeleteTextures(temporary);
            glActiveTexture(oldUnit);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, host.pbo);
            for (int i = 0; i < fields.length; i++) glPixelStorei(fields[i], saved[i]);
        }
        host.checkState();
        System.out.println("PASS 48 animated atlas updates, 16/64/256 pixels, nearest and mip filtering, slab UV and alpha");
    }

    // Give the base level and mip opposite coverage and colors. At this scale
    // the sampled mip is green. The red texel can only determine coverage.
    private static void checkUpstreamSurface(int buffer, int atlas) throws Exception {
        int testAtlas = texture(1, 0);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 1);
        int[] base = new int[256];
        int[] mip = new int[64];
        int bare = Gl41TerrainRenderer.createProgram(Gl41TerrainTest.source(Gl41TerrainRenderer.class, "FRAGMENT"));
        int pack = Gl41TerrainRenderer.createProgram(Gl41PackShader.fragment("""
                layout(location = 0) out vec4 testOutput;
                void voxy_emitFragment(VoxyFragmentParameters p) {
                    testOutput = vec4(p.sampledColour.rgb, 1.);
                }
                """, "{ mat4 vxModelView; }", false, false, Map.of()));
        int ambient = Gl41TerrainRenderer.createProgram(Gl41TerrainTest.source(Gl41AmbientOcclusion.class, "FRAGMENT"));
        glDisable(GL_BLEND);
        try (var table = new Gl41ModelTable(31)) {
            int cube = table.append(42, false, null);
            int slab = table.append(43, false, Gl41TerrainTest.slab());
            int[] levels = new int[84];
            Arrays.fill(levels, 0xffff0000);
            int pair = table.appendPair(slab, slab, levels);
            check(pair == 4 && table.appendPair(slab, slab, levels) < 0, "bounded layer table");
            int direct = 0xc0ffffff;
            check(Gl41TerrainMesh.faceSlot(direct, 5, false) == direct, "direct model ID touched");
            check(Gl41LookupTexture.MAX_TEXELS <= 1 << 20, "sky overlaps table index");
            table.bind();
            glBindBuffer(GL_ARRAY_BUFFER, buffer);
            int[] face = {0, 0xffffffff, cube, 0x80008000, 0xffffffff};
            int flags = (5 << 15) | (16 << 19);
            int cases = 0;
            for (int program : new int[]{bare, pack, ambient}) {
                uniforms(program, table);
                glUniform1i(glGetUniformLocation(program, "vxLoadedDepth"), 0);
                glUniform1i(glGetUniformLocation(program, "sceneDepth"), 3);
                glUniform1i(glGetUniformLocation(program, "sampleCount"), 1);
                glUniform1i(glGetUniformLocation(program, "vxUpstreamAO"), program == ambient ? 1 : 0);
                glUniform2f(glGetUniformLocation(program, "vxDepthExtent"), SIZE, SIZE);
                var projection = new Matrix4f().scaling(.25f, .25f, -.1f);
                glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false, projection.get(new float[16]));
                glUniformMatrix4fv(glGetUniformLocation(program, "inverseViewProjection"), false,
                        projection.invert().get(new float[16]));
                for (int level0 : new int[]{25, 26}) for (int filtered : new int[]{127, 128}) {
                    Arrays.fill(base, 0xff000000 | level0);
                    Arrays.fill(mip, 0x00ff0000 | filtered);
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 16, 16, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, base);
                    glTexImage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 8, 8, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, mip);
                    for (boolean upstream : new boolean[]{false, true}) {
                        glUniform1i(glGetUniformLocation(program, "vxUpstreamCutout"), upstream ? 1 : 0);
                        for (int kind = 0; kind < 3; kind++) {
                            boolean leaf = kind == 2;
                            face[0] = flags | (leaf ? 0xc0000000 : 0x40000000);
                            face[2] = Gl41TerrainMesh.faceSlot(kind == 0 ? slab : cube, 15, true);
                            // Leaf sky stores four 0-15 samples per corner, so full sky is 60.
                            face[4] = leaf ? 0x7c7c7c7c : 0xffffffff;
                            glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
                            draw();
                            int rgba = readColor(30);
                            boolean expected = upstream ? leaf || level0 == 26 : filtered == 128;
                            check((((rgba >> 16) & 255) > 0) == expected && (program == ambient || (rgba >>> 24) == 0),
                                    "cutout " + kind + " levels " + level0 + "/" + filtered + " upstream=" + upstream
                                            + " program=" + program + " got " + Integer.toHexString(rgba));
                            cases++;
                        }
                    }
                }
            }
            // A blue overlay mip should replace the green live sprite on
            // the bare pass. The pack still owns its original atlas samples.
            check(Gl41LayerAtlas.read(testAtlas, 2048, 2049) == null, "oversized layer snapshot");
            int hostPbo = glGenBuffers();
            glBindBuffer(GL_PIXEL_PACK_BUFFER, hostPbo);
            glPixelStorei(GL_PACK_ROW_LENGTH, 29);
            glPixelStorei(GL_PACK_SKIP_ROWS, 2);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 3);
            glPixelStorei(GL_PACK_ALIGNMENT, 8);
            try {
                check(Gl41LayerAtlas.read(testAtlas, 16, 16) != null, "snapshot failed");
                check(Gl41LayerAtlas.read(testAtlas, 16, 32) == null, "wrong dimensions accepted");
                check(glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING) == hostPbo && glGetInteger(GL_PACK_ROW_LENGTH) == 29
                        && glGetInteger(GL_PACK_SKIP_ROWS) == 2 && glGetInteger(GL_PACK_SKIP_PIXELS) == 3
                        && glGetInteger(GL_PACK_ALIGNMENT) == 8 && glGetInteger(GL_TEXTURE_BINDING_2D) == testAtlas,
                        "host pack state lost");
            } finally {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
                glDeleteBuffers(hostPbo);
                glPixelStorei(GL_PACK_ROW_LENGTH, 0);
                glPixelStorei(GL_PACK_SKIP_ROWS, 0);
                glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
                glPixelStorei(GL_PACK_ALIGNMENT, 4);
            }
            for (int program : new int[]{bare, pack}) {
                uniforms(program, table);
                glUniform1i(glGetUniformLocation(program, "vxUpstreamAO"), 1);
                glUniform4f(glGetUniformLocation(program, "vxCardinalLight"), 1, 1, 1, 1);
                glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false,
                        new Matrix4f().scaling(.25f, .25f, -.1f).get(new float[16]));
                for (int slot : new int[]{slab, pair, pair + 3}) {
                    face[0] = flags;
                    face[2] = Gl41TerrainMesh.faceSlot(slot, 15, true);
                    face[4] = 0xffffffff;
                    glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
                    draw();
                    int sample = readColor(30);
                    boolean composed = slot != slab && program == bare;
                    check(((sample >>> 8) & 255) == (composed ? 255 : 0)
                            && ((sample >>> 16) & 255) == (composed ? 0 : 255),
                            "layered mip sample " + Integer.toHexString(sample));
                }
            }
            System.out.println("PASS bounded layered mips, bare and pack samples, pack state and snapshot fallbacks");
            // An opaque base with the same shape owns AO for its overlay.
            // The overlay must still reach the bare color and pack programs.
            for (int program : new int[]{bare, pack, ambient}) {
                uniforms(program, table);
                glUniform1i(glGetUniformLocation(program, "vxUpstreamAO"), 1);
                glUniform4f(glGetUniformLocation(program, "vxCardinalLight"), 1, 1, 1, 1);
                face[0] = flags | 0x40000000;
                for (boolean duplicate : new boolean[]{false, true}) {
                    int slot = duplicate ? slab | Gl41TerrainMesh.COVERED_AO : slab;
                    face[2] = Gl41TerrainMesh.faceSlot(slot, 15, true);
                    face[4] = 0xffffffff;
                    glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
                    draw();
                    boolean drawn = (readColor(16) & 0xffffff00) != 0;
                    check(drawn == (!duplicate || program != ambient), "coplanar AO coverage " + duplicate);
                }
            }
            // The ambient pass is active only on shaded 26.3 models. A
            // non-default dimension tint also catches baked corner shading
            // applied a second time on the bare path.
            for (boolean shaded : new boolean[]{false, true}) {
                face[0] = flags;
                face[2] = Gl41TerrainMesh.faceSlot(cube, 15, shaded);
                face[4] = 0x0f0f0f0f;
                glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
                uniforms(ambient, table);
                draw();
                check((pixel(16) > 0) == shaded, "26.3 model AO=" + shaded);
                uniforms(bare, table);
                glUniform1i(glGetUniformLocation(bare, "vxUpstreamAO"), 1);
                glUniform4f(glGetUniformLocation(bare, "vxCardinalLight"), .25f, .5f, .75f, 1);
                draw();
                check(Math.abs(((readColor(16) >> 16) & 255) - (shaded ? 128 : 191)) <= 1, "dimension shading=" + shaded);
            }
            table.unbind();
            System.out.println("PASS GL 4.1 " + cases + " bare, pack and AO cutouts, dimension shading and AO flags");
        } finally {
            glUseProgram(0);
            glDeleteProgram(ambient);
            glDeleteProgram(pack);
            glDeleteProgram(bare);
            glBindTexture(GL_TEXTURE_2D, atlas);
            glDeleteTextures(testAtlas);
            glActiveTexture(GL_TEXTURE2);
        }
    }

    private static void checkFrame() throws Exception {
        int vao = glGenVertexArrays();
        int buffer = glGenBuffers();
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, buffer);
        int stride = Gl41TerrainMesh.WORDS * 4;
        glEnableVertexAttribArray(0);
        glVertexAttribDivisor(0, 1);
        glEnableVertexAttribArray(1);
        glVertexAttribDivisor(1, 1);
        glVertexAttribIPointer(0, 4, GL_UNSIGNED_INT, stride, 0);
        glVertexAttribIPointer(1, 1, GL_UNSIGNED_INT, stride, 16);
        int light = texture(0, 0xffffffff);
        int atlas = texture(1, 0xff000080);
        int depth = texture(2, 0x7f0000ff);
        int reversedClear = texture(3, 0x000000ff);
        glActiveTexture(GL_TEXTURE2);
        glViewport(0, 0, SIZE, SIZE);
        glClearColor(0, 0, 0, 0);
        checkUpstreamSurface(buffer, atlas);
        try (var host = new Host(); var table = new Gl41ModelTable(1 << 20)) {
            int slot = checkModelUploads(table, host);
            int[] face = {(5 << 15) | (16 << 19), 0xffffffff, slot, 0x80008000, 0xffffffff};
            glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
            int program = Gl41TerrainRenderer.createProgram(Gl41TerrainTest.source(Gl41TerrainRenderer.class, "FRAGMENT"));
            uniforms(program, table);
            glUniform1i(glGetUniformLocation(program, "vxLoadedDepth"), 2);
            glUniform2f(glGetUniformLocation(program, "vxDepthExtent"), SIZE, SIZE);
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            try (var timer = new Gl41Timer()) {
                check(timer.begin(), "start timer");
                draw();
                timer.end();
                glFinish();
                check(timer.begin() && timer.status().endsWith(" ms"), "timer readback");
                timer.end();
            }
            int red = pixel(16);
            check(Math.abs(red - 110) <= 1 && pixel(48) == 0, "blended slab silhouette, red=" + red);
            checkAnimatedAtlas(host);
            // Each L4 voxel spans sixteen blocks. Enlarge the projection to isolate
            // one face sixteen blocks inside the outer limit. The adjacent slider
            // setting must exclude it using the production fragment distance test.
            glUniform4f(glGetUniformLocation(program, "origin"), -8, -8, -32768, 16);
            glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false,
                    new Matrix4f().scaling(.125f, .125f, -.00001f).get(new float[16]));
            for (int distance : new int[] {32768, 32736, 8192, 32768}) {
                glUniform2f(glGetUniformLocation(program, "distanceRange"), 0, distance);
                draw();
                check((pixel(16) > 0) == (distance == 32768), "far root clipping at " + distance);
            }
            System.out.println("PASS GL 4.1 L4 terrain at 32752 blocks, 2048/2046/512/2048 chunks");
            uniforms(program, table);
            glUniform1i(glGetUniformLocation(program, "vxMaskLoaded"), 1);
            draw();
            check(pixel(16) == 0, "loaded terrain mask");
            glDisable(GL_BLEND);
            glUniform1i(glGetUniformLocation(program, "vxMaskLoaded"), 0);
            try (var coverage = new Gl41Coverage()) {
                coverage.put(SectionPos.asLong(-1, -2, 3));
                coverage.bind(-15.5, -31.5, 51, true);
                check(host.read(host.coverage, GL_R32UI)[0] == 1, "initial coverage");
                coverage.unbind();
                host.restored(host.coverage);

                // Keep the grid extents fixed when removing the owning column.
                // A 33 x 32 x 32 grid puts its last bit on the second texture row.
                coverage.put(SectionPos.asLong(-33, -33, -28));
                coverage.put(SectionPos.asLong(-1, -3, -28));
                coverage.put(SectionPos.asLong(-33, -2, 3));
                for (boolean visible : new boolean[]{true, false, true}) {
                    if (visible) coverage.put(SectionPos.asLong(-1, -2, 3));
                    else coverage.removeColumn(-1, 3);
                    coverage.bind(-15.5, -31.5, 51, true);
                    int[] bits = host.read(host.coverage, GL_R32UI);
                    check(bits[0] == 1 && (bits[1055] < 0) == visible, "coverage bit on second row");
                    coverage.uniforms(program);
                    draw();
                    check(visible ? pixel(16) == 0 : pixel(16) > 200, "owning section visible=" + visible);
                    coverage.unbind();
                    host.restored(host.coverage);
                }
            }
            glDeleteProgram(program);
            String probe = """
                    layout(location = 0) out vec4 testOutput;
                    ivec2 pixel = ivec2(gl_FragCoord.xy);
                    void voxy_emitFragment(VoxyFragmentParameters p) {
                        // The test quad uses side 5, mapped to face 3 in the pack.
                        if ((p.face & 1) == 0) discard;
                        vec4 pos = gl_FragCoord;
                        if (ivec2(pos.xy) != pixel || pos.z != gl_FragCoord.b ||
                                pos.z != gl_FragCoord.zyx.x || pos.z != gl_FragCoord[2]) discard;
                        testOutput = vec4(vec2(p.modelId, p.customId) / 512., gl_FragCoord.z, p.uv.x);
                    }
                    """;
            for (boolean water : new boolean[]{false, true}) {
                int pack = Gl41TerrainRenderer.createProgram(Gl41PackShader.fragment(
                        probe, "{ mat4 vxModelView; }", water, false, Map.of()));
                uniforms(pack, table);
                glUniform1i(glGetUniformLocation(pack, "vxLoadedDepth"), 0);
                glUniform2f(glGetUniformLocation(pack, "vxDepthExtent"), SIZE, SIZE);
                draw();
                int rgba = readColor(16);
                check(Math.abs((rgba >>> 24) - 175) <= 1 && pixel(48) == 0, "model ID or pack silhouette");
                check(Math.abs(((rgba >>> 16) & 255) - 178) <= 1, "remapped Iris material ID");
                glUniform1i(glGetUniformLocation(pack, "vxLoadedDepth"), 3);
                glUniform1i(glGetUniformLocation(pack, "vxReversed"), 1);
                draw();
                int forward = (rgba >>> 8) & 255;
                int reversed = (readColor(16) >>> 8) & 255;
                check(forward > 128 && reversed > 0 && Math.abs(forward + reversed - 255) <= 1,
                        "pack fragment depth " + forward + "/" + reversed);
                glDeleteProgram(pack);
            }
            checkSeaSurface(buffer, table);
            table.unbind();
            host.restored(host.models);
            glUseProgram(0);
            System.out.println("PASS integer 2D growth, row crossing, remap, host state, slab alpha " + red + "/255, loaded mask, section coverage/unload, opaque and translucent Iris model IDs");
        } finally {
            glDeleteTextures(light);
            glDeleteTextures(atlas);
            glDeleteTextures(depth);
            glDeleteTextures(reversedClear);
            glDeleteBuffers(buffer);
            glDeleteVertexArrays(vao);
        }
        check(glGetError() == GL_NO_ERROR, "GL cleanup error");
    }

    private static void checkSeaSurface(int buffer, Gl41ModelTable table) {
        int program = Gl41TerrainRenderer.createProgram("""
                #version 410 core
                in vec3 position;
                uniform float expectedHeight;
                layout(location=0) out vec4 outputColor;
                void main() { outputColor = vec4(abs(position.y - expectedHeight) < 0.0001 ? 1. : 0.); }
                """);
        try {
            uniforms(program, table);
            glUniform1f(glGetUniformLocation(program, "vxSeaLevel"), -2);
            glUniform2f(glGetUniformLocation(program, "distanceRange"), 0, 100);
            glBindBuffer(GL_ARRAY_BUFFER, buffer);
            for (int sea : new int[]{63, 64, 65, -63}) for (int step = 1; step <= 16; step *= 2) {
                // Direct water descriptor, top face, level 7/8. The camera is two blocks above sea level.
                int[] face = {(3 << 15) | (1 << 18) | (16 << 19), 0xffffffff, 0xc0000001, 0x80008000, 0x7f7f7f7f};
                glBufferData(GL_ARRAY_BUFFER, face, GL_STATIC_DRAW);
                float bottom = Math.floorDiv(sea - 1, step) * step - sea - 2;
                glUniform4f(glGetUniformLocation(program, "origin"), -step * .5f, bottom, -step * .5f, step);
                glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false,
                        new Matrix4f().zero().m00(2f/step).m21(2f/step).m33(1).get(new float[16]));
                for (boolean bare : new boolean[]{false, true}) {
                    glUniform1i(glGetUniformLocation(program, "vxAlignSea"), bare ? 1 : 0);
                    glUniform1f(glGetUniformLocation(program, "expectedHeight"), bare ? -2 : -2.125f);
                    draw();
                    check(pixel(16) == 255, "sea " + sea + ", mesh scale " + step + ", bare " + bare);
                }
                // Keep a lake outside the coastal cell at its own height.
                glUniform1i(glGetUniformLocation(program, "vxAlignSea"), 0);
                glUniform4f(glGetUniformLocation(program, "origin"), -step * .5f, 3, -step * .5f, step);
                glUniform1f(glGetUniformLocation(program, "expectedHeight"), 3 + step - (step == 1 ? .125f : 1.125f));
                draw();
                check(pixel(16) == 255, "lake away from sea level");
            }
            System.out.println("PASS four sea levels, five mesh scales, bare and pack alignment, separate lake");
        } finally {
            glDeleteProgram(program);
        }
    }

    private static void uniforms(int program, Gl41ModelTable table) {
        useFixtureProgram(program);
        glUniform1i(glGetUniformLocation(program, "vxModelTable"), table.unit());
        glUniform1i(glGetUniformLocation(program, "vxCoverage"), table.unit());
        glUniform1i(glGetUniformLocation(program, "vxAtlas"), 1);
        glUniform1i(glGetUniformLocation(program, "lightmap"), 0);
        glUniform1f(glGetUniformLocation(program, "depthSign"), 1);
        glUniform4f(glGetUniformLocation(program, "origin"), -.5f, -.5f, -3, 1);
        glUniform2f(glGetUniformLocation(program, "distanceRange"), 0, 12);
        glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false,
                new Matrix4f().scaling(2, 2, -.1f).get(new float[16]));
    }

    private static void draw() {
        glClear(GL_COLOR_BUFFER_BIT);
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, 1);
        int error = glGetError();
        check(error == GL_NO_ERROR, "GL error 0x" + Integer.toHexString(error));
    }

    private static int pixel(int y) {
        return readColor(y) >>> 24;
    }

    private static int readColor(int y) {
        int[] rgba = new int[1];
        glReadPixels(SIZE / 2, y, 1, 1, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, rgba);
        return rgba[0];
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
