package me.cortex.voxy.jmh;

import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.SaveLoadSystem3;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import org.openjdk.jmh.annotations.*;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
public class SaveLoadJMH {
    @State(Scope.Benchmark)
    public static class BState {
        private int i;
        private WorldSection[] sections;
        private MemoryBuffer[] buffers;
    }

    @Setup(Level.Trial)
    public void init(BState state) {
        state.sections = new WorldSection[100];
        state.buffers = new MemoryBuffer[state.sections.length];
        var R = new Random(4326987911L);
        for (int i = 0; i < state.sections.length; i++) {
            state.sections[i] = WorldSection._createRawUntrackedUnsafeSection(0, (int) (R.nextFloat() * 100 - 50), (int) (R.nextFloat() * 10 - 5), (int) (R.nextFloat() * 100 - 50));
        }
        for (var sec : state.sections) {
            var raw = sec._unsafeGetRawDataArray();
            int notAir = 0;
            for (int i = 0; i < 10000; i++) {
                int idx = R.nextInt(raw.length);
                long p = raw[idx];
                long n = raw[idx] = Mapper.composeMappingId((byte) 0, R.nextInt(1024), 0);
                if (p == 0 && n != 0) {
                    notAir++;
                }
                if (n == 0 && p != 0) {
                    notAir--;
                }
            }
            sec.addNonEmptyBlockCount(notAir);
        }
        for (int i = 0; i < state.sections.length; i++) {
            // The decoder validates the exact palette length. A maximum-sized
            // buffer would benchmark its early rejection path instead.
            var section = state.sections[i];
            var data = section._unsafeGetRawDataArray();
            var expected = data.clone();
            state.buffers[i] = SaveLoadSystem3.serialize(section).copy();
            Arrays.fill(data, 0);
            if (!deserialize(section, state.buffers[i]) || !Arrays.equals(data, expected)) {
                throw new IllegalStateException("Invalid save/load fixture at " + i);
            }
        }
    }

    @TearDown(Level.Trial)
    public void close(BState state) {
        for (var buffer : state.buffers) buffer.free();
    }

    @Setup(Level.Iteration)
    public void initIter(BState state) {
        state.i = 0;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static boolean deserialize(WorldSection sec, MemoryBuffer buffer) {
        return SaveLoadSystem3.deserialize(sec, buffer);
    }

    @Benchmark
    @Fork(1)
    @Warmup(iterations = 4, time = 3)
    @Measurement(iterations = 5, time = 5)
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public boolean benchDeserial(BState state) {
        int i = state.i;
        state.i = (i + 1) % state.buffers.length;
        return deserialize(state.sections[i], state.buffers[i]);
    }
}
