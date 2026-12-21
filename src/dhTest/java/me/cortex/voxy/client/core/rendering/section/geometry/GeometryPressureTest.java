package me.cortex.voxy.client.core.rendering.section.geometry;

import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.Arrays;
import java.util.Random;

/** The async store is shared by desktop GL, Vulkan and MoltenVK. */
final class GeometryPressureTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static BuiltSection section(int n) {
        int[] offsets = new int[8];
        Arrays.fill(offsets, 1, 8, n);
        return new BuiltSection(0L, (byte) 0, 0, new MemoryBuffer(8L * n), offsets, null);
    }

    static void verify() {
        int before = MemoryBuffer.getCount();
        long initial = MemoryBuffer.getTotalSize();
        var store = new BasicAsyncGeometryManager(4, 3 * 1024);
        int left = store.uploadSection(section(128));
        var middle = section(128);
        int id = store.uploadSection(middle);
        int right = store.uploadSection(section(128));
        store.getUpdateIds().clear();

        // The right size must be admitted even when no spare space exists.
        // A rejected append or replacement must retain *all* pending uploads.
        for (int old : new int[]{id, -1}) {
            var tooBig = section(129);
            try {
                store.uploadReplaceSection(old, tooBig);
                throw new AssertionError("oversized geometry accepted");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Geometry OOM"), "unexpected error " + expected);
            } finally {
                tooBig.free();
            }
            check(store.getSectionCount() == 3 && store.getGeometryUsedBytes() == 3072,
                    "failed geometry request lost the resident mesh or leaked an ID");
            check(store.getUploads().get(128) == middle.geometryBuffer && store.getHeapRemovals().isEmpty()
                    && store.getUpdateIds().isEmpty(), "failed geometry request changed uploads");
        }
        id = store.uploadReplaceSection(id, section(127));
        store.removeSection(left);
        store.removeSection(right);
        // Both neighbours and the unallocated tail are required for this replacement.
        id = store.uploadReplaceSection(id, section(384));
        check(store.getUploads().size() == 1 && store.getUploads().containsKey(0), "fragment coalescing");
        store.removeSection(id);
        check(store.getSectionCount() == 0 && store.getUploads().isEmpty() && store.getGeometryUsedBytes() == 0,
                "geometry retirement");

        // At each step, compare the real asynchronous store with a slot-by-slot occupancy oracle.
        var rng = new Random(0x451a);
        boolean[] used = new boolean[31];
        int[] starts = new int[31], sizes = new int[31];
        store = new BasicAsyncGeometryManager(31, 31 * 1024);
        int denied = 0;
        for (int i = 0; i < 12000; i++) {
            int key = rng.nextInt(sizes.length);
            int oldSize = sizes[key];
            int size = 1 + rng.nextInt(8);
            if (oldSize > 0) {
                Arrays.fill(used, starts[key], starts[key] + oldSize, false);
                if (rng.nextInt(4) == 0) {
                    store.removeSection(key);
                    sizes[key] = 0;
                    continue;
                }
            }
            int longest = 0, free = 0;
            for (boolean occupied : used) {
                free = occupied ? 0 : free + 1;
                longest = Math.max(longest, free);
            }
            var next = section(size * 128 - rng.nextInt(128));
            if (longest < size) {
                try {
                    store.uploadReplaceSection(oldSize == 0 ? -1 : key, next);
                    throw new AssertionError("overlapping allocation");
                } catch (IllegalStateException expected) {
                    check(expected.getMessage().contains("Geometry OOM"), "unexpected error " + expected);
                    denied++;
                } finally {
                    next.free();
                }
                if (oldSize > 0) Arrays.fill(used, starts[key], starts[key] + oldSize, true);
            } else {
                int allocated = store.uploadReplaceSection(oldSize == 0 ? -1 : key, next);
                sizes[key] = 0;
                check(sizes[allocated] == 0, "live ID overwritten");
                sizes[allocated] = size;
                int start = -1;
                for (var entry : store.getUploads().int2ObjectEntrySet()) {
                    if (entry.getValue() == next.geometryBuffer) start = entry.getIntKey() / 128;
                }
                check(start >= 0 && start + size <= used.length, "upload missing");
                starts[allocated] = start;
                for (int j = start; j < start + size; j++) {
                    check(!used[j], "overlapping ranges");
                    used[j] = true;
                }
            }
            int count = 0, total = 0;
            for (int n : sizes) if (n > 0) { count++; total += n; }
            check(store.getSectionCount() == count && store.getGeometryUsedBytes() == total * 1024L
                    && store.getUploads().size() == count, "incorrect geometry counters");
        }
        for (int i = 0; i < sizes.length; i++) if (sizes[i] != 0) store.removeSection(i);
        check(store.getGeometryUsedBytes() == 0 && MemoryBuffer.getCount() == before
                && MemoryBuffer.getTotalSize() == initial, "pending geometry leaked");
        System.out.println("PASS 12000 geometry operations, " + denied + " expected capacity rejections, zero resident bytes");
    }
}
