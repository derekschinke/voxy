package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.GlBuffer;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Modifier;

import static org.lwjgl.opengl.GL45C.*;

/** Exercise the 26.3 fields both before backend selection and in a real desktop GL context. */
public final class LegacyGlSingletonTest {
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void field(Class<?> type, String name, Object expected) throws Exception {
        var field = type.getField(name);
        check(field.getType() == type && Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers())
                && expected != null && field.get(null) == expected, "Wrong legacy field " + field);
    }

    private static void rejects(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("GL operation used the wrong backend");
        } catch (IllegalStateException expected) {
            // No GL capability initialization or backend replacement.
        }
    }

    public static void main(String[] args) throws Exception {
        field(UploadStream.class, "INSTANCE", AbstractUploadStream.INSTANCE());
        field(DownloadStream.class, "INSTANCE", AbstractDownloadStream.INSTANCE());
        field(SharedIndexBuffer.class, "INSTANCE", SharedIndexBuffer.INSTANCE);
        field(SharedIndexBuffer.class, "INSTANCE_BYTE", SharedIndexBuffer.INSTANCE_BYTE());
        field(SharedIndexBuffer.class, "INSTANCE_BB_BYTE", SharedIndexBuffer.INSTANCE_BB_BYTE());
        check(SharedIndexBuffer.INSTANCE != SharedIndexBuffer.INSTANCE(), "16-bit and 32-bit layouts alias");
        check(SharedIndexBuffer.CUBE_INDEX_OFFSET == (1 << 16) * 12, "Legacy cube offset");
        var other = new AbstractDownloadStream() {
            public void download(IDeviceBuffer b, long offset, long size, DownloadResultConsumer c) {
                throw new AssertionError("Foreign download");
            }
            public void commit() {}
            public void tick() {}
            public void free() {}
            public void waitDiscard() {}
            public void flushWaitClear() {}
        };
        AbstractDownloadStream.setInstance(other);
        try {
            rejects(SharedIndexBuffer.INSTANCE::id);
            rejects(UploadStream.INSTANCE::getRawBufferId);
            rejects(() -> new DownloadStream(1024));
            check(AbstractDownloadStream.INSTANCE() == other, "Changed installed backend");
        } finally {
            AbstractDownloadStream.clearInstance();
        }
        check(DownloadStream.INSTANCE == AbstractDownloadStream.INSTANCE(), "Default stream lost");
        System.out.println("PASS five cold GL fields, separate index layouts and foreign backend rejection");
    }

    public static void verifyDesktop() {
        int baseline = GlBuffer.getCount();
        check(UploadStream.BASE_ALLOCATION_ALIGNEMENT == Math.max(glGetInteger(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT), 16),
                "Legacy alignment field");
        var buffers = new SharedIndexBuffer[]{SharedIndexBuffer.INSTANCE, SharedIndexBuffer.INSTANCE(),
                SharedIndexBuffer.INSTANCE_BYTE, SharedIndexBuffer.INSTANCE_BB_BYTE};
        int[] offsets = {SharedIndexBuffer.CUBE_INDEX_OFFSET, SharedIndexBuffer.TERRAIN_CUBE_INDEX_OFFSET,
                (1 << 8) * 6, 0};
        var cube = SharedIndexBuffer.generateCubeIndexBuffer();
        try {
            for (int turn = 0; turn < 2; turn++) {
                int[] ids = new int[4];
                int staging = UploadStream.INSTANCE.getRawBufferId();
                var target = new GlBuffer(4);
                try {
                    int payload = 0x1234abcd + turn;
                    long ptr = UploadStream.INSTANCE.uploadTo(target);
                    for (int i = 0; i < buffers.length; i++) {
                        ids[i] = buffers[i].id();
                        int id = ids[i];
                        check(glIsBuffer(id) && id == buffers[i].id(), "Unstable index buffer");
                        var block = MemoryUtil.memAlloc(36);
                        try {
                            glGetNamedBufferSubData(id, offsets[i], block);
                            for (int b = 0; b < 36; b++) {
                                check(block.get(b) == MemoryUtil.memGetByte(cube.address + b), "Incorrect cube " + i);
                            }
                            if (i == 3) continue;
                            glGetNamedBufferSubData(id, 0, block);
                            int[] pattern = {1, 2, 0, 1, 3, 2};
                            for (int j = 0; j < 6; j++) {
                                int value = i == 0 ? block.getShort(2*j) : i == 1 ? block.getInt(4*j) : block.get(j);
                                check(value == pattern[j], "Wrong index layout " + i);
                            }
                        } finally {
                            MemoryUtil.memFree(block);
                        }
                    }
                    // First use of an index buffer must leave the staging pointer valid.
                    MemoryUtil.memPutInt(ptr, payload);
                    AbstractUploadStream.INSTANCE().commit();
                    UploadStream.INSTANCE.tick();
                    int[] received = {0};
                    DownloadStream.INSTANCE.download(target, (data, bytes) -> {
                        check(bytes == 4 && MemoryUtil.memGetInt(data) == payload, "Bad transfer");
                        received[0]++;
                    });
                    AbstractDownloadStream.INSTANCE().flushWaitClear();
                    check(received[0] == 1, "Missing callback");
                } finally {
                    target.free();
                    for (var buffer : buffers) buffer.free();
                    UploadStream.INSTANCE.free();
                    DownloadStream.INSTANCE.free();
                }
                check(!glIsBuffer(staging) && GlBuffer.getCount() == baseline, "Leaked GL buffer");
                for (var id : ids) check(!glIsBuffer(id), "Index buffer still live");
                check(glGetError() == GL_NO_ERROR, "Desktop GL stream error");
            }
        } finally {
            cube.free();
        }
        System.out.println("PASS two GL stream lifetimes, four index layouts and legacy transfer callbacks");
    }
}
