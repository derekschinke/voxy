package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;

final class GeometryAdmissionTest {
    private static BuiltSection mesh(long pos, int slots, int stamp) {
        return new BuiltSection(pos, (byte) 0, stamp, new MemoryBuffer(slots * 1024L), new int[8], null);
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
        var admission = new GeometryAdmission();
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
                    nodes.removeTopLevelNode(c);
                    admission.retry(router, true, GeometryAdmission.MAX_WAIT * 2);
                    check(remesh.equals(List.of(b)) && !admission.needsEviction(), "unbounded retry");
                    check(store.getGeometryUsedBytes() == 1024, "retry rejected but old mesh missing");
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
        check(MemoryBuffer.getCount() == count && MemoryBuffer.getTotalSize() == bytes, "native mesh leak");
        System.out.println("PASS 512 multi-frame evictions, 256 fresh replacements, 256 bounded retries,"
                + " oversized rejection and unload during retry, zero native buffer delta");
    }
}
