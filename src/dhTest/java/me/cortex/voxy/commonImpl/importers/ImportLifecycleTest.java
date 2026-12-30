package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.ImportManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class ImportLifecycleTest {
    public static void main(String[] args) throws Exception {
        testRegions();
        testRegionBounds();
        testCancel();
        testServiceShutdown();
    }

    private static void testRegions() throws IOException {
        byte[] region = new byte[4096 * 5];
        var bytes = ByteBuffer.wrap(region);
        bytes.putInt(0, (4 << 8) | 1); // last sector, first slot
        bytes.putInt(4, (2 << 8) | 1); // external
        bytes.putInt(8, (2 << 8) | 1); // overlaps previous
        bytes.putInt(12, (5 << 8) | 1); // starts at end of file
        bytes.putInt(16, (1 << 8) | 1); // inside header
        bytes.putInt(20, (3 << 8) | 1); // truncated inline
        bytes.position(2 * 4096).putInt(1).put((byte) 0x82);
        bytes.position(3 * 4096).putInt(4096).put((byte) 2);
        bytes.position(4 * 4096).putInt(4).put((byte) 3).put(new byte[]{3, 4, 5});
        // The final chunk in an open region ends at the payload, before sector padding.
        int end = 4 * 4096 + 8;
        checkRegion(new ByteArrayInputStream(region, 0, end), end);
        for (int cut = 1; cut <= 8; ++cut) {
            var partial = new ArrayList<RegionReader.Chunk>();
            var errors = new ArrayList<String>();
            RegionReader.read(new ByteArrayInputStream(region, 0, end - cut), end - cut, -1, 2,
                    name -> new ByteArrayInputStream(new byte[]{1}), () -> true, partial::add, errors::add);
            check(partial.size() == 1 && partial.getFirst().x() == -31 && errors.size() == 5,
                    "Truncated last chunk published at cut " + cut);
        }
        System.out.println("PASS unpadded Anvil tail and eight truncated header/payload lengths");
        try (var input = new ByteArrayInputStream(region) {
            @Override
            public int read(byte[] data, int offset, int length) {
                return super.read(data, offset, Math.min(length, 2));
            }
        }) {
            checkRegion(input, region.length);
        }
        var compressed = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(compressed)) {
            zip.putNextEntry(new ZipEntry("region/r.-1.2.mca"));
            zip.write(region);
        }
        try (var input = new ZipInputStream(new ByteArrayInputStream(compressed.toByteArray()))) {
            input.getNextEntry();
            checkRegion(input, region.length);
        }
        var submitted = new AtomicInteger();
        RegionReader.read(new ByteArrayInputStream(region), region.length, 0, 0,
                name -> new ByteArrayInputStream(new byte[]{1}), () -> false,
                chunk -> submitted.incrementAndGet(), ignored -> {});
        check(submitted.get() == 0, "Work submitted after cancel");
        try {
            checkRegion(new ByteArrayInputStream(region, 0, 4096 * 4 + 6), region.length);
            throw new AssertionError("Accepted short inline payload");
        } catch (IOException expected) {
            // Unexpected EOF must never return partially initialized bytes.
        }
    }

    private static void checkRegion(java.io.InputStream input, long size) throws IOException {
        var chunks = new ArrayList<RegionReader.Chunk>();
        var rejected = new ArrayList<String>();
        RegionReader.read(input, size, -1, 2, name -> {
            check(name.equals("c.-31.64.mcc"), "External name");
            return new ByteArrayInputStream(new byte[]{1, 2});
        }, () -> true, chunks::add, rejected::add);
        check(rejected.size() == 4, "Malformed region allocations");
        check(chunks.size() == 2, "Chunk count");
        var first = chunks.getFirst();
        check(first.codec() == 2 && first.x() == -31 && first.z() == 64
                && Arrays.equals(first.bytes(), new byte[]{1, 2}), "External data");
        var last = chunks.getLast();
        check(last.codec() == 3 && last.x() == -32 && last.z() == 64
                && Arrays.equals(last.bytes(), new byte[]{3, 4, 5}), "Inline data");
    }

    private static void testRegionBounds() throws IOException {
        int limit = 1 << 24;
        for (int coordinate : new int[]{-limit - 1, -limit, limit - 1, limit}) {
            for (boolean xAxis : new boolean[]{true, false}) {
                int x = xAxis ? coordinate : 0;
                int z = xAxis ? 0 : coordinate;
                int slot = (x & 31) | ((z & 31) << 5);
                byte[] region = new byte[3 * 4096];
                ByteBuffer.wrap(region).putInt(slot * 4, (2 << 8) | 1)
                        .position(8192).putInt(2).put((byte) 3).put((byte) 7);
                var chunks = new ArrayList<RegionReader.Chunk>();
                try {
                    RegionReader.read(new ByteArrayInputStream(region), region.length, x >> 5, z >> 5,
                            name -> { throw new AssertionError(name); }, () -> true,
                            chunks::add, reason -> { throw new AssertionError(reason); });
                } catch (IOException failure) {
                    check(failure.getMessage().contains("storage range") && chunks.isEmpty()
                            && (coordinate < -limit || coordinate >= limit), "Unexpected region rejection");
                    continue;
                }
                check(chunks.size() == 1 && chunks.getFirst().x() == x && chunks.getFirst().z() == z,
                        "Boundary chunk missing");
                long packed = WorldEngine.getWorldSectionId(0, x >> 1, 0, z >> 1);
                check(WorldEngine.getX(packed) == (x >> 1) && WorldEngine.getZ(packed) == (z >> 1),
                        "Out-of-range chunk wrapped into a different section");
            }
        }
    }

    private static void testCancel() throws Exception {
        var manager = new ImportManager();
        var old = new FakeImporter();
        check(manager.tryRunImport(old), "First import rejected");
        check(!manager.tryRunImport(new FakeImporter()), "Overlap accepted");
        var cancel = Thread.ofPlatform().daemon().start(() -> manager.cancelImport(null));
        check(old.finished.await(3, TimeUnit.SECONDS), "Cancel held the manager lock");
        var replacement = new FakeImporter();
        check(manager.tryRunImport(replacement), "Replacement refused");
        old.resume.countDown();
        cancel.join(3000);
        check(!cancel.isAlive(), "Cancel stuck");
        check(!manager.tryRunImport(new FakeImporter()), "Old cancellation removed new import");
        replacement.complete.onCompletion(0);
    }

    private static final class FakeImporter implements IDataImporter {
        private final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private ICompletionCallback complete;
        public void runImport(IUpdateCallback updates, ICompletionCallback complete) { this.complete = complete; }
        public WorldEngine getEngine() { return null; }
        public boolean isRunning() { return this.complete != null; }
        public void shutdown() {
            this.complete.onCompletion(0);
            this.finished.countDown();
            try {
                if (!this.resume.await(3, TimeUnit.SECONDS)) throw new AssertionError("Cancel timed out");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static void testServiceShutdown() throws Exception {
        for (int i = 0; i < 100; i++) {
            var manager = new ServiceManager(permits -> {});
            var ran = new AtomicInteger();
            var service = manager.createServiceNoCleanup(() -> ran::incrementAndGet, 1);
            for (int j = 0; j < 128; j++) service.execute();
            var workers = new Thread[4];
            for (int j = 0; j < workers.length; j++) {
                workers[j] = Thread.ofPlatform().daemon().start(() -> {
                    while (manager.tryRunAJob() == 0) {}
                });
            }
            int remaining = service.shutdown();
            for (var worker : workers) {
                worker.join(3000);
                check(!worker.isAlive(), "Worker stuck");
            }
            check(remaining + ran.get() == 128, "Lost scheduled work");
            var shutdown = Thread.ofPlatform().daemon().start(manager::shutdown);
            shutdown.join(3000);
            check(!shutdown.isAlive(), "Manager leaked reserved work");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
