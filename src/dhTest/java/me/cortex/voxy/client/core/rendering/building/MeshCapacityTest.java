package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.vk.VkCmd;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;

public final class MeshCapacityTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) {
        long initial = MemoryBuffer.getTotalSize();
        int limit = SharedIndexBuffer.MAX_QUADS_PER_DRAW;
        var indices = SharedIndexBuffer.generateQuadIndicesInt(limit);
        var old = SharedIndexBuffer.generateQuadIndicesShort(16_380);
        var cube = SharedIndexBuffer.generateCubeIndexBuffer();
        var vk = new MemoryBuffer(SharedIndexBuffer.CUBE_INDEX_OFFSET + 36 * 2L);
        try {
            check(indices.size == SharedIndexBuffer.CUBE_INDEX_OFFSET);
            indices.cpyTo(vk.address);
            VkCmd.writeCubeIndicesU16(vk.address + SharedIndexBuffer.CUBE_INDEX_OFFSET);
            int[] pattern = {1, 2, 0, 1, 3, 2};
            for (int i = 0; i < limit * 6; i++) {
                int actual = MemoryUtil.memGetInt(vk.address + 4L * i);
                check(actual == i / 6 * 4 + pattern[i % 6]);
                if (i * 2L < old.size) check(actual == Short.toUnsignedInt(MemoryUtil.memGetShort(old.address + i * 2L)));
            }
            for (int i = 0; i < 36; i++) {
                check(MemoryUtil.memGetShort(vk.address + SharedIndexBuffer.CUBE_INDEX_OFFSET + i * 2L)
                        == MemoryUtil.memGetByte(cube.address + i));
            }
        } finally {
            indices.free();
            old.free();
            cube.free();
            vk.free();
        }

        var geometry = new BasicAsyncGeometryManager(8, 1 << 24);
        var metadata = new MemoryBuffer(32);
        try {
            int[] offsets = new int[8];
            for (int i = 0; i < 8; i++) offsets[i] = 3 + i * 65_535;
            int id = geometry.uploadSection(new BuiltSection(0, (byte) 0, 0,
                    new MemoryBuffer((3 + 8 * 65_535) * 8L), offsets, null));
            geometry.writeMetadata(id, metadata.address);
            check(MemoryUtil.memGetInt(metadata.address + 12) == 3);
            for (int i = 0; i < 8; i++) check(MemoryUtil.memGetShort(metadata.address + 16 + i * 2) == -1);
            geometry.removeSection(id);
        } finally {
            metadata.free();
        }
        check(initial == MemoryBuffer.getTotalSize());
        System.out.println("Checked " + (6 * limit) + " terrain indices, 36 cube indices, 8 full count fields and mesh prefix.");
    }
}
