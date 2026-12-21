package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.List;

public final class EmptyNodeTest {
    public static void main(String[] args) {
        GeometryAdmissionTest.verify();
        long root = WorldEngine.getWorldSectionId(3, 0, 0, 0);
        long branch = WorldEngine.getWorldSectionId(2, 0, 0, 0);
        long first = WorldEngine.getWorldSectionId(1, 0, 0, 0);
        long second = WorldEngine.getWorldSectionId(1, 1, 0, 0);
        var requests = new ArrayList<Long>();
        var router = new SectionUpdateRouter();
        router.setCallbacks(requests::add, pos -> {}, section -> {});
        var geometry = new BasicAsyncGeometryManager(16, 4096);
        var nodes = new NodeManager(16, geometry, router);

        nodes.insertTopLevelNode(root);
        nodes.processGeometryResult(BuiltSection.emptyWithChildren(root, (byte) 1));
        nodes.processRequest(root);
        nodes.processGeometryResult(new BuiltSection(branch, (byte) 1, 0, new MemoryBuffer(8), new int[8], null));
        nodes.processRequest(branch);
        nodes.processGeometryResult(BuiltSection.emptyWithChildren(first, (byte) 1));
        nodes.verifyIntegrity();

        // Remove a loaded child and a pending child after the cleaner has evicted the branch mesh.
        nodes.removeNodeGeometry(branch);
        requests.clear();
        nodes.processChildChange(branch, (byte) 3);
        nodes.processChildChange(branch, (byte) 0);
        nodes.verifyIntegrity();
        if (!requests.equals(List.of(second, branch)) || router.get(first) != 0 || router.get(second) != 0) {
            throw new AssertionError("Expected both children to be unwatched and the branch mesh to be requested");
        }

        // The branch can expand again before its replacement mesh arrives.
        nodes.processChildChange(branch, (byte) 2);
        nodes.processRequest(branch);
        if (router.get(second) != WorldEngine.DEFAULT_UPDATE_FLAGS) {
            throw new AssertionError("Expected the new child to receive updates");
        }
        nodes.processGeometryResult(BuiltSection.emptyWithChildren(second, (byte) 1));
        nodes.verifyIntegrity();
        nodes.processGeometryResult(BuiltSection.emptyWithChildren(branch, (byte) 2));
        nodes.verifyIntegrity();

        // Distance-based cleanup must also refresh the grandparent's child flags.
        nodes.removeNodeGeometry(second);
        nodes.verifyIntegrity();
        nodes.processChildChange(root, (byte) 0);
        nodes.verifyIntegrity();
        nodes.removeTopLevelNode(root);
        nodes.verifyIntegrity();
        if (geometry.getSectionCount() != 0 || router.get(root) != 0 || router.get(branch) != 0 || router.get(second) != 0) {
            throw new AssertionError("Removing the tree left geometry or watches behind");
        }
    }
}
