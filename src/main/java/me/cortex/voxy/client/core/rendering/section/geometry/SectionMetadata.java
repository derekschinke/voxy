package me.cortex.voxy.client.core.rendering.section.geometry;

import org.lwjgl.system.MemoryUtil;

/** GPU-only packing shared by direct and asynchronous geometry uploads. See lod/section.glsl. */
final class SectionMetadata {
    private SectionMetadata() {}

    static void write(long first, long second, long position, int aabb, int geometryPtr, int[] offsets, int itemCount) {
        int translucent = offsets[1] - offsets[0];
        int doubleSided = offsets[2] - offsets[1];
        // The section position has four unused low bits. The six five-bit AABB fields
        // leave two high bits. Extend only the groups shared by multiple directions.
        MemoryUtil.memPutInt(first, (int) (position >>> 32));
        MemoryUtil.memPutInt(first + 4, ((int) position & ~15) | (translucent >>> 16));
        MemoryUtil.memPutInt(first + 8, (aabb & 0x3fff_ffff) | ((doubleSided >>> 16) << 30));
        MemoryUtil.memPutInt(first + 12, geometryPtr + offsets[0]);
        MemoryUtil.memPutInt(second, (translucent & 0xffff) | (doubleSided << 16));
        MemoryUtil.memPutInt(second + 4, (offsets[3] - offsets[2]) | ((offsets[4] - offsets[3]) << 16));
        MemoryUtil.memPutInt(second + 8, (offsets[5] - offsets[4]) | ((offsets[6] - offsets[5]) << 16));
        MemoryUtil.memPutInt(second + 12, (offsets[7] - offsets[6]) | ((itemCount - offsets[7]) << 16));
    }
}
