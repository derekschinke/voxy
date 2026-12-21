package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.world.WorldEngine;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.filter.AbstractFilter;

import java.util.ArrayList;
import java.util.List;

public final class ChildUpdateTest {
    public static void main(String[] args) {
        var router = new SectionUpdateRouter();
        var requested = new ArrayList<Long>();
        router.setCallbacks(requested::add, requested::add, section -> {});
        var manager = new NodeManager(1024, new BasicAsyncGeometryManager(1024, 8192), router);
        long root = WorldEngine.getWorldSectionId(4, 0, 0, 0);
        long child = WorldEngine.getWorldSectionId(3, 1, 0, 0);

        manager.insertTopLevelNode(root);
        manager.processGeometryResult(BuiltSection.emptyWithChildren(root, (byte) 1));
        manager.removeTopLevelNode(root);
        checkLateUpdate(manager, router, root);
        manager.verifyIntegrity();
        if (router.get(root) != 0 || !requested.equals(List.of(root))) {
            throw new AssertionError("A late child update revived an inactive section");
        }

        manager.insertTopLevelNode(root);
        manager.processGeometryResult(BuiltSection.emptyWithChildren(root, (byte) 2));
        manager.processRequest(root);
        if (!requested.equals(List.of(root, root, child))) {
            throw new AssertionError("Reactivated section did not request its current child");
        }
        manager.processGeometryResult(BuiltSection.emptyWithChildren(child, (byte) 1));
        manager.verifyIntegrity();
        manager.removeTopLevelNode(root);
        manager.verifyIntegrity();
    }

    private static void checkLateUpdate(NodeManager manager, SectionUpdateRouter router, long root) {
        var warnings = new ArrayList<String>();
        var logger = (Logger) LogManager.getLogger("Voxy");
        var filter = new AbstractFilter() {
            @Override
            public Result filter(LogEvent event) {
                if (event.getLevel() != Level.WARN) return Result.NEUTRAL;
                warnings.add(event.getMessage().getFormattedMessage());
                return Result.DENY;
            }
        };
        logger.addFilter(filter);
        try {
            manager.processChildChange(root, (byte) 4);
            if (!warnings.isEmpty()) throw new AssertionError("Late update warned after removal: " + warnings);

            router.watch(root, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT);
            manager.processChildChange(root, (byte) 4);
            router.unwatch(root, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT);
            if (warnings.size() != 1 || !warnings.getFirst().contains(WorldEngine.pprintPos(root))) {
                throw new AssertionError("Expected a warning identifying the inconsistent watch: " + warnings);
            }
        } finally {
            logger.get().removeFilter(filter);
        }
    }
}
