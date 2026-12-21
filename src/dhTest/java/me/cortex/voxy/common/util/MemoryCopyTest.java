package me.cortex.voxy.common.util;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

public class MemoryCopyTest {
    public static void main(String[] args) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment memory = arena.allocate(32, 8);
            checkBytes(memory);
            checkPrimitiveArrays(memory);
            checkLegacyAccess(memory);
            checkNativeCopy(memory, 1, 19, 13);
            checkNativeCopy(memory, 1, 3, 17);
            checkNativeCopy(memory, 3, 1, 17);
            checkNativeCopy(memory, 1, 1, 31);
            checkBounds(memory);
        }
    }

    private static void checkBytes(MemorySegment memory) {
        byte[] input = {1, 2, 3, 4, 5};
        long address = memory.address() + 1;
        UnsafeUtil.memcpy(input, address);
        byte[] output = new byte[input.length];
        UnsafeUtil.memcpy(address, output);
        check("whole byte array", input, output);

        UnsafeUtil.memcpy(input, 3, address + 1);
        UnsafeUtil.memcpy(address, 4, output);
        check("partial byte array", new byte[]{1, 1, 2, 3, 5}, output);
        UnsafeUtil.memcpy(address + 1, 3, output, 2);
        check("destination offset", new byte[]{1, 1, 1, 2, 3}, output);
    }

    private static void checkPrimitiveArrays(MemorySegment memory) {
        ByteBuffer expected = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder());
        memory.fill((byte) 0);
        int[] ints = {0x01234567, -2, 123};
        UnsafeUtil.memcpy(ints, 2, memory.address() + 1);
        expected.putInt(1, ints[0]).putInt(5, ints[1]);
        check("int count", expected.array(), memory.toArray(JAVA_BYTE));

        long[] longs = {0x0123456789ABCDEFL, -3};
        UnsafeUtil.memcpy(longs, memory.address() + 13);
        expected.putLong(13, longs[0]).putLong(21, longs[1]);
        check("unaligned long array", expected.array(), memory.toArray(JAVA_BYTE));
    }

    private static void checkLegacyAccess(MemorySegment memory) {
        long ptr = memory.address() + 1;
        memory.fill((byte) 0);
        ByteBuffer expected = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder());
        UnsafeUtil.memPutByte(ptr, (byte) -5);
        UnsafeUtil.memPutShort(ptr + 2, (short) -267);
        UnsafeUtil.memPutInt(ptr + 4, 0x76543210);
        UnsafeUtil.memPutLong(ptr + 8, 0x123456789ABCDEF0L);
        UnsafeUtil.memPutFloat(ptr + 16, -1.25f);
        UnsafeUtil.memPutDouble(ptr + 20, Double.NEGATIVE_INFINITY);
        expected.put(1, (byte) -5).putShort(3, (short) -267).putInt(5, 0x76543210)
                .putLong(9, 0x123456789ABCDEF0L).putFloat(17, -1.25f).putDouble(21, Double.NEGATIVE_INFINITY);
        check("unaligned primitive writes", expected.array(), memory.toArray(JAVA_BYTE));
        if (!UnsafeUtil.memGetBoolean(ptr) || UnsafeUtil.memGetBoolean(ptr + 1)
                || UnsafeUtil.memGetByte(ptr) != -5 || UnsafeUtil.memGetShort(ptr + 2) != -267
                || UnsafeUtil.memGetInt(ptr + 4) != 0x76543210
                || UnsafeUtil.memGetLong(ptr + 8) != 0x123456789ABCDEF0L
                || UnsafeUtil.memGetFloat(ptr + 16) != -1.25f
                || UnsafeUtil.memGetDouble(ptr + 20) != Double.NEGATIVE_INFINITY) {
            throw new AssertionError("unaligned primitive reads");
        }
        UnsafeUtil.memcpy(new short[]{3, -4}, ptr);
        UnsafeUtil.memcpy(new int[]{-5, 6}, ptr + 4);
        expected.putShort(1, (short) 3).putShort(3, (short) -4).putInt(5, -5).putInt(9, 6);
        check("whole primitive arrays", expected.array(), memory.toArray(JAVA_BYTE));
        UnsafeUtil.memcpy(new short[0], 0L);
        UnsafeUtil.memcpy(new int[0], 0L);
        expectInvalid(() -> UnsafeUtil.memGetByte(0));
        expectInvalid(() -> UnsafeUtil.memPutInt(0, 1));
    }

    private static void checkNativeCopy(MemorySegment memory, int src, int dst, int length) {
        byte[] expected = new byte[(int) memory.byteSize()];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
            memory.set(JAVA_BYTE, i, expected[i]);
        }
        System.arraycopy(expected, src, expected, dst, length);
        UnsafeUtil.memcpy(memory.address() + src, memory.address() + dst, length);
        check("native copy from " + src + " to " + dst, expected, memory.toArray(JAVA_BYTE));
    }

    private static void checkBounds(MemorySegment memory) {
        long address = memory.address();
        byte[] bytes = new byte[4];
        UnsafeUtil.memcpy(0L, 0L, 0L);
        UnsafeUtil.memcpy(0L, 0, bytes, bytes.length);
        UnsafeUtil.memcpy(new byte[0], 0L);
        UnsafeUtil.memcpy(new long[0], 0L);
        UnsafeUtil.memcpy(new int[0], 0, 0L);

        expectInvalid(() -> UnsafeUtil.memcpy(address, 4, bytes, 1));
        expectInvalid(() -> UnsafeUtil.memcpy(address, 1, bytes, -1));
        expectInvalid(() -> UnsafeUtil.memcpy(bytes, 5, address));
        expectInvalid(() -> UnsafeUtil.memcpy(new int[1], 2, address));
        expectInvalid(() -> UnsafeUtil.memcpy(address, address, -1L));
        expectInvalid(() -> UnsafeUtil.memcpy(0L, address, 1L));
    }

    private static void expectInvalid(Runnable copy) {
        try {
            copy.run();
        } catch (IllegalArgumentException | IndexOutOfBoundsException expected) {
            return;
        }
        throw new AssertionError("Copy accepted an invalid range");
    }

    private static void check(String name, byte[] expected, byte[] actual) {
        int mismatch = Arrays.mismatch(expected, actual);
        if (mismatch >= 0) {
            throw new AssertionError(name + " differed at byte " + mismatch);
        }
    }
}
