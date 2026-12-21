package me.cortex.voxy.jmh;

import me.cortex.voxy.common.util.UnsafeUtil;
import org.openjdk.jmh.annotations.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(value = 2, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
public class MemoryCopyJMH {
    @Param({"64", "4096", "262144"})
    public int bytes;

    private Arena arena;
    private MemorySegment source;
    private MemorySegment destination;
    private byte[] input;
    private byte[] output;
    private int[] sections;
    private long[] framebuffer;

    @Benchmark
    public byte nativeToNative() {
        UnsafeUtil.memcpy(source.address(), destination.address(), bytes);
        return destination.get(JAVA_BYTE, bytes - 1);
    }

    @Benchmark
    public byte nativeToBytes() {
        UnsafeUtil.memcpy(source.address(), bytes, output, 1);
        return output[bytes];
    }

    @Benchmark
    public byte bytesToNative() {
        UnsafeUtil.memcpy(input, destination.address());
        return destination.get(JAVA_BYTE, bytes - 1);
    }

    @Benchmark
    public byte intsToNative() {
        UnsafeUtil.memcpy(sections, bytes / Integer.BYTES, destination.address());
        return destination.get(JAVA_BYTE, bytes - 1);
    }

    @Benchmark
    public byte longsToNative() {
        UnsafeUtil.memcpy(framebuffer, destination.address());
        return destination.get(JAVA_BYTE, bytes - 1);
    }

    @Setup
    public void setup() {
        if (bytes <= 0 || bytes % Long.BYTES != 0) {
            throw new IllegalArgumentException("Use a positive multiple of 8 bytes");
        }
        arena = Arena.ofConfined();
        source = arena.allocate(bytes, 64).fill((byte) 42);
        destination = arena.allocate(bytes, 64);
        input = source.toArray(JAVA_BYTE);
        output = new byte[bytes + 1];
        sections = source.toArray(java.lang.foreign.ValueLayout.JAVA_INT);
        framebuffer = source.toArray(java.lang.foreign.ValueLayout.JAVA_LONG);
    }

    @TearDown
    public void close() {
        arena.close();
    }
}
