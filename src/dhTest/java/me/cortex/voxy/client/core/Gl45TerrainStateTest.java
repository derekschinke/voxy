package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;

import static org.lwjgl.opengl.GL45C.*;

/** Optional real GL context tests for the desktop geometry data path. */
final class Gl45TerrainStateTest {
    static void verify() {
        System.out.println(glGetString(GL_VERSION) + ", " + glGetString(GL_RENDERER));
        long bytes = GlBuffer.getTotalSize();
        int count = GlBuffer.getCount();
        GlBuffer external = new GlBuffer(257, false);
        boolean retained, restored;
        try {
            try {
                new BasicSectionGeometryData(8, external);
                throw new AssertionError("misaligned external geometry accepted");
            } catch (IllegalStateException | IllegalArgumentException expected) {
                retained = glIsBuffer(external.id) && GlBuffer.getCount() == count + 1
                        && GlBuffer.getTotalSize() == bytes + external.size();
            }
            try {
                new BasicSectionGeometryData(8, 257L);
                throw new AssertionError("misaligned owned geometry accepted");
            } catch (IllegalStateException | IllegalArgumentException expected) {
                retained &= GlBuffer.getCount() == count + 1;
            }
        } finally {
            external.free();
        }
        var work = new GlBuffer(128);
        try {
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 2);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 3);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_TRUE);
            work.fill(0x12345678);
            restored = glGetInteger(GL_UNPACK_SKIP_ROWS) == 2 && glGetInteger(GL_UNPACK_SKIP_PIXELS) == 3
                    && glGetInteger(GL_UNPACK_SWAP_BYTES) == GL_TRUE;
            int[] contents = new int[32];
            glGetNamedBufferSubData(work.id, 0, contents);
            for (int v : contents) restored &= v == 0x12345678;
        } finally {
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_FALSE);
            work.free();
        }
        if (!retained || !restored) throw new AssertionError("metadata rollback=" + retained + ", fill isolation=" + restored);
        for (int cycle = 0; cycle < 16; cycle++) {
            int size = 1024 + (cycle << 10);
            var owner = new BasicSectionGeometryData(16, size);
            var borrowed = new BasicSectionGeometryData(16, owner.getGeometryBuffer());
            int id = owner.getGeometryBuffer().id;
            borrowed.free();
            if (!glIsBuffer(id) || glGetNamedBufferParameteri64(id, GL_BUFFER_SIZE) != size)
                throw new AssertionError("borrowed storage retired");
            owner.free();
            if (glIsBuffer(id) || GlBuffer.getCount() != count || GlBuffer.getTotalSize() != bytes)
                throw new AssertionError("desktop terrain allocation leaked on cycle " + cycle);
            int error = glGetError();
            if (error != GL_NO_ERROR) throw new AssertionError("GL error " + error);
        }
        System.out.println("PASS desktop geometry rollback, host unpack state, 16 owned/borrowed cycles, zero live buffer delta");
    }
}
