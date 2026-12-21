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

import static java.lang.foreign.ValueLayout.*;
import static org.lwjgl.opengl.GL41C.*;

/** Optional standalone OSMesa test. Pass the absolute library path as the only argument. */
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
            var attributes = arena.allocateFrom(JAVA_INT, 0x33, 0x34, 0x36, 4, 0x37, 1, 0);
            var pixels = arena.allocate(SIZE * SIZE * 4, 16);
            var ctx = (MemorySegment) create.invokeExact(attributes, MemorySegment.NULL);
            if (ctx.address() == 0) throw new IllegalStateException("OSMesa could not create a 4.1 context");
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
                me.cortex.voxy.client.core.model.ModelIdentityTest.checkTextureUnpack();
                checkBlendRules();
                System.out.println(glGetString(GL_VERSION) + ", " + glGetString(GL_RENDERER));
                for (int i = 0; i < 3; i++) checkFrame();
                GL.setCapabilities(null);
                GL.destroy();
            } finally {
                destroy.invokeExact(ctx);
            }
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
        glViewport(0, 0, SIZE, SIZE);
        glClearColor(0, 0, 0, 0);
        try (var table = new Gl41ModelTable(glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE))) {
            int priorBinding = glGenBuffers();
            glBindBuffer(GL_TEXTURE_BUFFER, priorBinding);
            int slot = table.append(351, true, Gl41TerrainTest.slab());
            table.bind();
            check(glGetInteger(GL_TEXTURE_BUFFER) == priorBinding, "buffer state leaked");
            table.unbind();
            for (int i = 0; i < 1500; i++) table.append(i, false, null);
            table.bind();
            check(table.gpuBytes() == 32768, "model table growth");
            table.unbind();
            table.remap(id -> id + 7);
            table.bind();
            check(table.gpuBytes() == 32768, "remap reused allocated table");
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
            glUniform1i(glGetUniformLocation(program, "vxMaskLoaded"), 1);
            draw();
            check(pixel(16) == 0, "loaded terrain mask");
            glDisable(GL_BLEND);
            glUniform1i(glGetUniformLocation(program, "vxMaskLoaded"), 0);
            try (var coverage = new Gl41Coverage()) {
                coverage.put(SectionPos.asLong(-1, -2, 3));
                coverage.bind(-15.5, -31.5, 51, true);
                coverage.uniforms(program);
                draw();
                check(pixel(16) == 0, "owning visible section");
                coverage.unbind();
                coverage.removeColumn(-1, 3);
                coverage.bind(-15.5, -31.5, 51, true);
                coverage.uniforms(program);
                draw();
                check(pixel(16) > 200, "section visible after column unload");
                coverage.unbind();
            }
            glDeleteProgram(program);
            for (boolean water : new boolean[]{false, true}) {
                int pack = Gl41TerrainRenderer.createProgram(Gl41TerrainTest.fragment(water));
                uniforms(pack, table);
                glUniform1i(glGetUniformLocation(pack, "vxLoadedDepth"), 0);
                glUniform2f(glGetUniformLocation(pack, "vxDepthExtent"), SIZE, SIZE);
                draw();
                check(Math.abs(pixel(16) - 175) <= 1 && pixel(48) == 0, "model ID or pack silhouette");
                glDeleteProgram(pack);
            }
            table.unbind();
            glDeleteBuffers(priorBinding);
            glUseProgram(0);
            System.out.println("PASS model growth, slab alpha " + red + "/255, loaded mask, section coverage/unload, opaque and translucent Iris model IDs");
        } finally {
            glDeleteTextures(light);
            glDeleteTextures(atlas);
            glDeleteTextures(depth);
            glDeleteBuffers(buffer);
            glDeleteVertexArrays(vao);
        }
        check(glGetError() == GL_NO_ERROR, "GL cleanup error");
    }

    private static void uniforms(int program, Gl41ModelTable table) {
        glUseProgram(program);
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
        int[] rgba = new int[1];
        glReadPixels(SIZE / 2, y, 1, 1, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8, rgba);
        return rgba[0] >>> 24;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
