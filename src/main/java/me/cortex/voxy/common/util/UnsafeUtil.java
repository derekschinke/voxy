package me.cortex.voxy.common.util;

import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.*;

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

    public static void memcpy(short[] src, long dst) {
        MemorySegment source = MemorySegment.ofArray(src);
        nativeRange(dst, source.byteSize()).copyFrom(source);
    }

    public static void memcpy(int[] src, long dst) {
        memcpy(src, src.length, dst);
    }

    // Legacy callers pass arbitrary byte offsets. Use the native byte order even when
    // the underlying address is not aligned to the primitive's natural boundary.
    public static boolean memGetBoolean(long ptr) {
        return memGetByte(ptr) != 0;
    }

    public static byte memGetByte(long ptr) {
        return nativeRange(ptr, Byte.BYTES).get(JAVA_BYTE, 0);
    }

    public static void memPutByte(long ptr, byte value) {
        nativeRange(ptr, Byte.BYTES).set(JAVA_BYTE, 0, value);
    }

    public static short memGetShort(long ptr) {
        return nativeRange(ptr, Short.BYTES).get(JAVA_SHORT_UNALIGNED, 0);
    }

    public static void memPutShort(long ptr, short value) {
        nativeRange(ptr, Short.BYTES).set(JAVA_SHORT_UNALIGNED, 0, value);
    }

    public static int memGetInt(long ptr) {
        return nativeRange(ptr, Integer.BYTES).get(JAVA_INT_UNALIGNED, 0);
    }

    public static void memPutInt(long ptr, int value) {
        nativeRange(ptr, Integer.BYTES).set(JAVA_INT_UNALIGNED, 0, value);
    }

    public static long memGetLong(long ptr) {
        return nativeRange(ptr, Long.BYTES).get(JAVA_LONG_UNALIGNED, 0);
    }

    public static void memPutLong(long ptr, long value) {
        nativeRange(ptr, Long.BYTES).set(JAVA_LONG_UNALIGNED, 0, value);
    }

    public static float memGetFloat(long ptr) {
        return nativeRange(ptr, Float.BYTES).get(JAVA_FLOAT_UNALIGNED, 0);
    }

    public static void memPutFloat(long ptr, float value) {
        nativeRange(ptr, Float.BYTES).set(JAVA_FLOAT_UNALIGNED, 0, value);
    }

    public static double memGetDouble(long ptr) {
        return nativeRange(ptr, Double.BYTES).get(JAVA_DOUBLE_UNALIGNED, 0);
    }

    public static void memPutDouble(long ptr, double value) {
        nativeRange(ptr, Double.BYTES).set(JAVA_DOUBLE_UNALIGNED, 0, value);
    }

    private static MemorySegment nativeRange(long address, long length) {
        if (address == 0 && length != 0) {
            throw new IllegalArgumentException("A nonempty copy requires a nonzero native address");
        }
        return MemorySegment.ofAddress(address).reinterpret(length);
    }
}
