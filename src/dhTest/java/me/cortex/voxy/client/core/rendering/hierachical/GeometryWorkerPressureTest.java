package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.section.geometry.IBasicGeometryData;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryUtil;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/** Real node thread, CPU staging and render-thread handoff. No graphics context or world. */
final class GeometryWorkerPressureTest {
    private static final class Device implements IBasicGeometryData, INodeGpuOps, INodeCleaner {
        final int slots;
        int sections;
        int roots;
        int copied;

        Device(int slots) { this.slots = slots; }

        public long getGeometryCapacityBytes() { return 128L << 20; }
        public long getMaxCapacity() { return getGeometryCapacityBytes(); }
        public int getMaxSectionCount() { return slots; }
        public void setSectionCount(int count) { sections = count; }
        public int getSectionCount() { return sections; }
        public void ensureAccessable(int max) {
            if (max * 8L > getGeometryCapacityBytes()) throw new AssertionError("store overrun");
        }
        public IDeviceBuffer geometryBufferHandle() { throw new AssertionError(); }
        public IDeviceBuffer metadataBufferHandle() { throw new AssertionError(); }
        public void tick(IDeviceBuffer ignored) { throw new AssertionError(); }
        public void updateIds(IntOpenHashSet ids) {}
        public void scatterWrite(long chunks, int count, IDeviceBuffer ignored, IBasicGeometryData store) {}
        public void multiMemcpy(long header, int copies, long data, int size, IBasicGeometryData store) {
            for (int i = 0; i < copies; i++) {
                long record = header + i * 16L;
                long start = MemoryUtil.memGetInt(record) * 8L;
                long bytes = MemoryUtil.memGetInt(record + 8) * 8L;
                if (start < 0 || bytes != 256 * 1024 || start + bytes > size) throw new AssertionError("copy extent");
                copied++;
            }
        }
        public void free() {}
    }

    private static final class Source extends RenderGenerationService {
        private Consumer<BuiltSection> output;
        private final AtomicInteger generated = new AtomicInteger();

        Source(ServiceManager services) { super(null, null, services, false); }

        @Override public boolean blendsWater() { return false; }
        @Override public void setResultConsumer(Consumer<BuiltSection> sink) { output = sink; }
        @Override public void enqueueTask(long pos) {
            output.accept(new BuiltSection(pos, (byte) 1, 0, new MemoryBuffer(256 * 1024), new int[8], null));
            generated.incrementAndGet();
        }
    }

    private static void settle(AsyncNodeManager worker, Device device, Source source, int roots, int emitted) {
        long start = System.nanoTime();
        do {
            worker.tick(null, device);
            if (!worker.hasWork() && device.sections == roots && device.roots == roots && source.generated.get() == emitted)
                return;
            LockSupport.parkNanos(1_000_000L);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        throw new AssertionError("expected " + roots + " roots and " + emitted + " generations, got "
                + device.roots + " roots, " + device.sections + " sections, " + source.generated.get()
                + " generations, worker hasWork=" + worker.hasWork());
    }

    static void verify(boolean exhaustIds) {
        var services = new ServiceManager(ignored -> {});
        var source = new Source(services);
        var device = new Device(exhaustIds ? 4 : 512);
        var worker = new AsyncNodeManager(512, device, source, device);
        worker.setTLNAddRemoveCallbacks(id -> device.roots++, id -> device.roots--);
        worker.start();
        try {
            int count = exhaustIds ? 4 : 336;
            for (int i = 0; i < count; i++) {
                worker.addTopLevel(WorldEngine.getWorldSectionId(4, i, 0, 0));
                if ((i + 1) % 16 == 0) settle(worker, device, source, i + 1, i + 1);
            }
            settle(worker, device, source, count, count);
            if (device.copied != count || worker.getUsedGeometryCapacity() != count * (256L << 10))
                throw new AssertionError("incomplete CPU staging");
            if (exhaustIds) {
                // A queued result fails twice, then a different root unloads.
                worker.addTopLevel(WorldEngine.getWorldSectionId(4, count, 0, 0));
                settle(worker, device, source, count, count + 2);
                boolean sawIdPressure = worker.needsGeometryEviction();
                worker.removeTopLevel(WorldEngine.getWorldSectionId(4, 0, 0, 0));
                settle(worker, device, source, count, count + 3);
                if (!sawIdPressure) throw new AssertionError("ID pressure invisible to cleaner");
                if (worker.needsGeometryEviction()) throw new AssertionError("stale ID pressure after release");
                if (device.copied != count + 1) throw new AssertionError("missed recovered copy");
            }
            int first = exhaustIds ? 1 : 0;
            for (int i = first; i < count + first; i++) worker.removeTopLevel(WorldEngine.getWorldSectionId(4, i, 0, 0));
            settle(worker, device, source, 0, exhaustIds ? count + 3 : count);
            if (worker.getUsedGeometryCapacity() != 0) throw new AssertionError("geometry not retired");
            System.out.println(exhaustIds ? "PASS real worker recovered twice-rejected first load after section ID release"
                    : "PASS real worker published and retired 336 roots, 84 MiB in a 128 MiB store");
        } finally {
            worker.stop();
            source.shutdown();
            services.shutdown();
        }
    }
}
