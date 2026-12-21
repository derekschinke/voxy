package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

final class GeometryAdmissionTest {
    private static BuiltSection mesh(long pos, int slots, int stamp) {
        return new BuiltSection(pos, (byte) 1, stamp, new MemoryBuffer(slots * 1024L), new int[8], null);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void publish(BasicAsyncGeometryManager store) {
        // Publication copies these uploads to the shared staging area and releases the CPU buffers.
        store.getUploads().values().forEach(MemoryBuffer::free);
        store.getUploads().clear();
        store.getHeapRemovals().clear();
        store.getUpdateIds().clear();
    }

    static void verify() {
        int count = MemoryBuffer.getCount();
        long bytes = MemoryBuffer.getTotalSize();
        var router = new SectionUpdateRouter();
        var remesh = new ArrayList<Long>();
        router.setCallbacks(pos -> {}, remesh::add, section -> {});
        var store = new BasicAsyncGeometryManager(8, 4096);
        var nodes = new NodeManager(16, store, router);
        var admission = nodes.geometryAdmission;
        long a = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        long b = WorldEngine.getWorldSectionId(4, 1, 0, 0);
        long c = WorldEngine.getWorldSectionId(4, 2, 0, 0);
        long d = WorldEngine.getWorldSectionId(4, 3, 0, 0);
        var all = List.of(a, b, c, d);
        var metadata = new MemoryBuffer(32);
        try {
            for (int frame = 1; frame <= 512; frame++) {
                for (long p : all) {
                    nodes.insertTopLevelNode(p);
                    admission.process(nodes, mesh(p, 1, frame), 0);
                }
                publish(store);
                // Two isolated free slots do not permit replacing B with a four-slot mesh.
                nodes.removeTopLevelNode(a);
                nodes.removeTopLevelNode(d);
                publish(store);
                admission.process(nodes, mesh(b, 4, frame + 1), 0);
                check(admission.needsEviction(), "missing eviction signal");
                check(admission.wakeAfter(0, 0) == GeometryAdmission.MAX_WAIT && admission.wakeAfter(1, 0) == 1,
                        "worker deadline");
                store.writeMetadata(1, metadata.address);
                check(MemoryUtil.memGetInt(metadata.address + 8) == frame && store.getGeometryUsedBytes() == 2048
                        && store.getUpdateIds().isEmpty() && store.getHeapRemovals().isEmpty(), "old mesh lost");
                nodes.verifyIntegrity();
                // A rejected job cannot block an independent position.
                admission.process(nodes, mesh(c, 1, frame + 2), 1);
                check(!store.getUploads().isEmpty(), "queue blocked");
                publish(store);
                admission.retry(router, false, GeometryAdmission.MAX_WAIT - 1);
                check(remesh.isEmpty(), "premature retry");
                if ((frame & 1) == 0) {
                    nodes.removeTopLevelNode(c);
                    admission.retry(router, true, 2);
                    check(remesh.equals(List.of(b)) && !admission.needsEviction(), "missed eviction wakeup");
                    admission.process(nodes, mesh(b, 4, frame + 3), 3);
                    check(store.getGeometryUsedBytes() == 4096, "fresh replacement rejected");
                    store.writeMetadata(0, metadata.address);
                    check(MemoryUtil.memGetInt(metadata.address + 8) == frame + 3, "stale retry");
                } else {
                    admission.retry(router, false, GeometryAdmission.MAX_WAIT);
                    check(remesh.equals(List.of(b)), "timeout did not trigger one retry");
                    admission.process(nodes, mesh(b, 4, frame + 3), GeometryAdmission.MAX_WAIT + 1);
                    admission.retry(router, false, GeometryAdmission.MAX_WAIT * 2);
                    check(remesh.equals(List.of(b)) && admission.wakeAfter(0, Long.MAX_VALUE) == 0, "unbounded retry");
                    nodes.removeTopLevelNode(c);
                    check(store.getGeometryUsedBytes() == 1024, "retry rejected but old mesh missing");
                    admission.retry(router, true, GeometryAdmission.MAX_WAIT * 3);
                    check(remesh.equals(List.of(b, b)), "release did not recover twice-rejected update");
                    admission.process(nodes, mesh(b, 4, frame + 4), GeometryAdmission.MAX_WAIT * 3 + 1);
                    check(store.getGeometryUsedBytes() == 4096, "replacement missed late release");
                }
                admission.process(nodes, mesh(b, 5, frame + 4), 0);
                check(!admission.needsEviction(), "impossible request entered retry loop");
                nodes.verifyIntegrity();
                nodes.removeTopLevelNode(b);
                publish(store);
                nodes.verifyIntegrity();
                remesh.clear();
                check(store.getSectionCount() == 0 && store.getGeometryUsedBytes() == 0, "retirement");
            }
            // In-flight child requests and immediate unloads may overlap an eviction.
            nodes.insertTopLevelNode(a);
            admission.process(nodes, mesh(a, 4, 1), 0);
            nodes.insertTopLevelNode(b);
            admission.process(nodes, mesh(b, 1, 2), 0);
            nodes.removeTopLevelNode(b);
            admission.retry(router, true, 1);
            check(remesh.isEmpty() && !admission.needsEviction(), "unwatched key resurrected");
            nodes.removeTopLevelNode(a);
            nodes.verifyIntegrity();
        } finally {
            metadata.free();
        }
        GeometryWorkerPressureTest.verify(false);
        GeometryWorkerPressureTest.verify(true);
        testLowWaterDrain();
        testFullStoreParent(false);
        testFullStoreParent(true);
        testBacklog();
        testChildRecovery();
        check(MemoryBuffer.getCount() == count && MemoryBuffer.getTotalSize() == bytes, "native mesh leak");
        System.out.println("PASS 512 multi-frame evictions, 256 immediate replacements, 256 recoveries after a second failure,"
                + " oversized rejection and unload during retry, zero native buffer delta");
    }

    private static void testLowWaterDrain() {
        long capacity = 128L << 20;
        var store = new BasicAsyncGeometryManager(1024, capacity);
        var requested = new ArrayList<Long>();
        var router = new SectionUpdateRouter();
        router.setCallbacks(requested::add, requested::add, section -> {});
        var nodes = new NodeManager(16, store, router);
        long parent = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        long child = WorldEngine.getWorldSectionId(3, 0, 0, 0);
        var queue = new ConcurrentLinkedDeque<BuiltSection>();
        var filler = new int[336];
        for (int i = 0; i < filler.length; i++) {
            filler[i] = store.uploadSection(mesh(WorldEngine.getWorldSectionId(4, 1 + i, 0, 0), 256, 0));
            publish(store);
        }
        long base = store.getGeometryUsedBytes();
        check(base == (84L << 20), "reserve fixture size");
        nodes.insertTopLevelNode(parent);
        nodes.processGeometryResult(new BuiltSection(parent, (byte) 1, 0, new MemoryBuffer(1024), new int[8], null));
        nodes.processRequest(parent);
        nodes.processGeometryResult(mesh(child, 2, 0));
        publish(store);
        nodes.removeNodeGeometry(parent);
        nodes.removeNodeGeometry(child);
        check(requested.equals(List.of(parent, child, parent)), "eviction did not request missing parent");
        check(store.getGeometryUsedBytes() == base + 2048, "lost child before replacing parent");
        publish(store);
        // Older results that are no longer watched must drain, even below the old cutoff.
        for (int i = 0; i < 16; i++) queue.add(mesh(WorldEngine.getWorldSectionId(3, 2 + i, 0, 0), 1, i));
        queue.add(new BuiltSection(parent, (byte) 1, 1, new MemoryBuffer(1024), new int[8], null));
        check(AsyncNodeManager.drainGeometry(queue, nodes, capacity - store.getGeometryUsedBytes()) == 16
                && queue.size() == 1, "low-water queue stalled or exceeded batch limit");
        check(AsyncNodeManager.drainGeometry(queue, nodes, capacity - store.getGeometryUsedBytes()) == 1
                && queue.isEmpty() && store.getGeometryUsedBytes() == base + 3072, "parent did not upload");
        nodes.removeNodeGeometry(child);
        check(router.get(child) == 0 && store.getGeometryUsedBytes() == base + 1024, "child not retired");
        nodes.verifyIntegrity();
        queue.add(BuiltSection.empty(parent));
        check(AsyncNodeManager.drainGeometry(queue, nodes, capacity - store.getGeometryUsedBytes()) == 1
                && store.getGeometryUsedBytes() == base, "empty result blocked below reserve");
        nodes.removeTopLevelNode(parent);
        nodes.verifyIntegrity();
        for (int id : filler) store.removeSection(id);
        check(store.getGeometryUsedBytes() == 0 && store.getSectionCount() == 0, "filler leak");
        System.out.println("PASS 128 MiB store, 84 MiB resident, 16 stale jobs, parent restored, child retired, empty update drained");
    }

    private static void testFullStoreParent(boolean split) {
        int slots = split ? 5 : 4;
        var store = new BasicAsyncGeometryManager(8, slots * 1024L);
        var requested = new ArrayList<Long>();
        var router = new SectionUpdateRouter();
        router.setCallbacks(requested::add, requested::add, section -> {});
        var nodes = new NodeManager(16, store, router);
        var admission = nodes.geometryAdmission;
        long parent = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        long other = WorldEngine.getWorldSectionId(4, 1, 0, 0);
        long separator = WorldEngine.getWorldSectionId(4, 2, 0, 0);
        long first = WorldEngine.getWorldSectionId(3, 0, 0, 0);
        long second = WorldEngine.getWorldSectionId(3, 1, 0, 0);
        nodes.insertTopLevelNode(parent);
        admission.process(nodes, new BuiltSection(parent, (byte) 3, 0, new MemoryBuffer(1024), new int[8], null), 0);
        nodes.processRequest(parent);
        admission.process(nodes, mesh(first, 1, 1), 0);
        if (split) {
            nodes.insertTopLevelNode(separator);
            admission.process(nodes, mesh(separator, 1, 1), 0);
        }
        admission.process(nodes, mesh(second, 2, 1), 0);
        nodes.removeNodeGeometry(parent);
        nodes.insertTopLevelNode(other);
        admission.process(nodes, mesh(other, 1, 1), 0);
        nodes.removeNodeGeometry(first);
        check(store.getGeometryUsedBytes() == slots * 1024L && requested.getLast() == parent, "store did not fill");
        // A live separator between the two leaves prevents a three-slot replacement.
        admission.process(nodes, mesh(parent, split ? 3 : 4, 2), 0);
        nodes.verifyIntegrity();
        check(store.getUploads().size() == slots - 1 && store.getGeometryUsedBytes() == slots * 1024L
                && router.get(first) != 0 && router.get(second) != 0, "failed restoration lost child");
        admission.retry(router, false, GeometryAdmission.MAX_WAIT);
        var replacement = mesh(parent, split ? 2 : 3, 3);
        admission.process(nodes, replacement, GeometryAdmission.MAX_WAIT);
        nodes.verifyIntegrity();
        check(store.getGeometryUsedBytes() == 4096 && store.getSectionCount() == slots - 2
                && store.getUploads().containsValue(replacement.geometryBuffer)
                && router.get(first) == 0 && router.get(second) == 0
                && !admission.needsEviction(), "failed to restore missing parent");
        nodes.removeTopLevelNode(parent);
        nodes.removeTopLevelNode(other);
        if (split) nodes.removeTopLevelNode(separator);
        nodes.verifyIntegrity();
        check(store.getGeometryUsedBytes() == 0 && store.getSectionCount() == 0, "full store retirement");
        System.out.println(split ? "PASS full store protected the live separator, accepted the smaller parent"
                : "PASS full store preserved both leaves on failure, then combined them for a larger parent");
    }

    private static void testBacklog() {
        var store = new BasicAsyncGeometryManager(256, 160 * 1024);
        var retry = new ArrayList<Long>();
        var router = new SectionUpdateRouter();
        router.setCallbacks(pos -> {}, retry::add, section -> {});
        var nodes = new NodeManager(256, store, router);
        var admission = nodes.geometryAdmission;
        long blocker = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        nodes.insertTopLevelNode(blocker);
        admission.process(nodes, mesh(blocker, 160, 0), 0);
        publish(store);
        var expected = new ArrayList<Long>();
        for (int i = 1; i <= 131; i++) {
            long pos = WorldEngine.getWorldSectionId(4, i, 0, 0);
            expected.add(pos);
            nodes.insertTopLevelNode(pos);
            admission.process(nodes, mesh(pos, 1, 0), 0);
        }
        long now = GeometryAdmission.MAX_WAIT;
        admission.retry(router, false, now);
        check(retry.equals(expected.subList(0, 64)), "first retry batch was not FIFO");
        admission.retry(router, false, now);
        check(retry.size() == 64 && admission.wakeAfter(0, now) == 0, "active retry limit ignored");
        nodes.removeTopLevelNode(expected.removeFirst()); // Cancel one dispatched key.
        retry.removeFirst();
        nodes.removeTopLevelNode(expected.removeLast()); // Cancel one pending key.
        admission.retry(router, false, now);
        check(retry.equals(expected.subList(0, 64)), "unload did not unblock the next key");
        for (int i = 0; i < expected.size(); i++) {
            check(retry.get(i).equals(expected.get(i)), "lost blocked key " + i);
            admission.process(nodes, mesh(expected.get(i), 1, 1), now);
            admission.retry(router, false, now);
            check(retry.size() - (i + 1) <= 64, "too many in flight");
        }
        nodes.removeTopLevelNode(expected.removeFirst()); // Cancel one waiting for release.
        retry.clear();
        admission.retry(router, false, now * 1000);
        check(retry.isEmpty() && admission.wakeAfter(0, now * 1000) == 0, "idle scene retried forever");
        // Shrink in place. No pending removal survives at this address.
        long used = store.getGeometryUsedBytes();
        int count = store.getSectionCount();
        admission.process(nodes, mesh(blocker, 32, 2), now);
        check(store.getHeapRemovals().isEmpty() && AsyncNodeManager.capacityReleased(store, used, count),
                "same-address shrink did not signal capacity release");
        admission.retry(router, true, now);
        for (int i = 0; i < expected.size(); i++) {
            check(retry.get(i).equals(expected.get(i)), "release missed initial load " + i);
            admission.process(nodes, mesh(expected.get(i), 1, 2), now);
            admission.retry(router, false, now);
        }
        check(retry.equals(expected) && nodes.getTopLevelNodeIds().size() == 129
                && store.getSectionCount() == 129 && !admission.needsEviction(), "initial load not recovered");
        nodes.verifyIntegrity();
        for (long pos : expected) nodes.removeTopLevelNode(pos);
        nodes.removeTopLevelNode(blocker);
        nodes.verifyIntegrity();
        check(store.getGeometryUsedBytes() == 0 && store.getSectionCount() == 0, "backlog leak");
        System.out.println("PASS 131 rejected roots, 3 unloads, 128 recovered on shrink, at most 64 active retries");
    }

    private static void testChildRecovery() {
        var store = new BasicAsyncGeometryManager(4, 2048);
        var retry = new ArrayList<Long>();
        var router = new SectionUpdateRouter();
        router.setCallbacks(pos -> {}, retry::add, section -> {});
        var nodes = new NodeManager(16, store, router);
        var admission = nodes.geometryAdmission;
        long parent = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        long other = WorldEngine.getWorldSectionId(4, 1, 0, 0);
        long child = WorldEngine.getWorldSectionId(3, 0, 0, 0);
        nodes.insertTopLevelNode(parent);
        admission.process(nodes, new BuiltSection(parent, (byte) 1, 0, new MemoryBuffer(1024), new int[8], null), 0);
        nodes.insertTopLevelNode(other);
        admission.process(nodes, mesh(other, 1, 0), 0);
        publish(store);
        nodes.processRequest(parent);
        admission.process(nodes, mesh(child, 1, 1), 0);
        admission.retry(router, false, GeometryAdmission.MAX_WAIT);
        admission.process(nodes, mesh(child, 1, 2), GeometryAdmission.MAX_WAIT);
        nodes.removeTopLevelNode(other);
        admission.retry(router, true, GeometryAdmission.MAX_WAIT * 2);
        check(retry.equals(List.of(child, child)), "abandoned child request");
        admission.process(nodes, mesh(child, 1, 3), GeometryAdmission.MAX_WAIT * 2);
        nodes.verifyIntegrity();
        check(store.getSectionCount() == 2, "missing child after capacity release");
        nodes.removeNodeGeometry(child);
        check(router.get(child) == 0 && store.getSectionCount() == 1, "recovered child cannot retire");
        nodes.removeTopLevelNode(parent);
        nodes.verifyIntegrity();
        System.out.println("PASS twice-rejected child remeshed on unrelated unload and retired");
    }
}
