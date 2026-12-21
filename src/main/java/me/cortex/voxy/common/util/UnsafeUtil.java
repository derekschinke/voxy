package me.cortex.voxy.common.util;

import java.lang.foreign.MemorySegment;

/**
 * Copies raw bytes in native order. Callers must keep each native allocation
 * alive and ensure it covers the requested range for the entire copy.
 */
public class UnsafeUtil {
    public static void memcpy(long src, long dst, long length) {
        MemorySegment.copy(nativeRange(src, length), 0, nativeRange(dst, length), 0, length);
    }

    public static void memcpy(long src, byte[] dst) {
        memcpy(src, dst.length, dst, 0);
    }

    public static void memcpy(long src, int length, byte[] dst) {
        memcpy(src, length, dst, 0);
    }

    public static void memcpy(long src, int length, byte[] dst, int offset) {
        MemorySegment.copy(nativeRange(src, length), 0, MemorySegment.ofArray(dst), offset, length);
    }

    public static void memcpy(byte[] src, long dst) {
        memcpy(src, src.length, dst);
    }

    public static void memcpy(byte[] src, int length, long dst) {
        MemorySegment.copy(MemorySegment.ofArray(src), 0, nativeRange(dst, length), 0, length);
    }

    public static void memcpy(long[] src, long dst) {
        MemorySegment source = MemorySegment.ofArray(src);
        nativeRange(dst, source.byteSize()).copyFrom(source);
    }

    public static void memcpy(int[] src, int count, long dst) {
        long length = (long) count * Integer.BYTES;
        MemorySegment.copy(MemorySegment.ofArray(src), 0, nativeRange(dst, length), 0, length);
    }

    private static MemorySegment nativeRange(long address, long length) {
        if (address == 0 && length != 0) {
            throw new IllegalArgumentException("A nonempty copy requires a nonzero native address");
        }
        return MemorySegment.ofAddress(address).reinterpret(length);
    }
}
