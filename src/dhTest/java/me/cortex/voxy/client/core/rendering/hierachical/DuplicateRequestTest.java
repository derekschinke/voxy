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
import java.util.concurrent.atomic.AtomicLong;

import static me.cortex.voxy.client.core.rendering.hierachical.NodeManager.REQUEST_STALL_NANOS;

public final class DuplicateRequestTest {
    private static final long ROOT = WorldEngine.getWorldSectionId(4, 0, 0, 0);
    private static final long CHILD_0 = WorldEngine.getWorldSectionId(3, 0, 0, 0);
    private static final long CHILD_1 = WorldEngine.getWorldSectionId(3, 1, 0, 0);
    private static final long CHILD_2 = WorldEngine.getWorldSectionId(3, 0, 0, 1);

    private final AtomicLong clock = new AtomicLong();
    private final SectionUpdateRouter router = new SectionUpdateRouter();
    private final NodeManager manager = new NodeManager(1024, new BasicAsyncGeometryManager(1024, 8192), router, clock::get);
    private final List<Long> builds = new ArrayList<>();
    private final List<LogEvent> events = new ArrayList<>();

    public static void main(String[] args) {
        var test = new DuplicateRequestTest();
        test.router.setCallbacks(test.builds::add, test.builds::add, section -> {});
        test.requestChildren(0b111);

        var logger = (Logger) LogManager.getLogger("Voxy");
        var previousLevel = logger.getLevel();
        var filter = new AbstractFilter() {
            @Override
            public Result filter(LogEvent event) {
                test.events.add(event.toImmutable());
                return Result.DENY;
            }
        };
        logger.addFilter(filter);
        logger.setLevel(Level.DEBUG);
        try {
            test.onlyNewMeshesPostponeWarnings();
            test.emptyRootCanWaitForChildren();
            test.nextWakeFollowsTheOldestPendingRequest();
            test.removalClearsPendingRequest();
            test.missingWatchWarns();
        } finally {
            logger.setLevel(previousLevel);
            logger.get().removeFilter(filter);
        }
    }

    private void onlyNewMeshesPostponeWarnings() {
        manager.processRequest(ROOT);
        expectEvent(Level.DEBUG, "Duplicate terrain request");
        checkAfter(REQUEST_STALL_NANOS - 1);
        expectQuiet();

        deliverMesh(CHILD_2);
        checkAfter(1);
        expectQuiet();
        manager.processRequest(ROOT);
        expectEvent(Level.DEBUG, "Duplicate terrain request");
        deliverMesh(CHILD_2);
        checkAfter(REQUEST_STALL_NANOS - 1);
        expectEvent(Level.WARN, "Stalled terrain request");
        checkAfter(REQUEST_STALL_NANOS);
        expectQuiet();

        deliverMesh(CHILD_1);
        checkAfter(REQUEST_STALL_NANOS);
        expectEvent(Level.WARN, "Stalled terrain request");
        deliverMesh(CHILD_0);
        manager.processRequest(ROOT);
        expectQuiet();
        manager.verifyIntegrity();
        if (!builds.equals(List.of(ROOT, CHILD_0, CHILD_1, CHILD_2))) {
            throw new AssertionError("Expected one build per section, got " + builds);
        }
        removeRoot();
    }

    private void emptyRootCanWaitForChildren() {
        requestChildren(0);
        expectDelay(0);
        clock.addAndGet(2 * REQUEST_STALL_NANOS);
        expectDelay(0);
        manager.processChildChange(ROOT, (byte) 1);
        expectDelay(REQUEST_STALL_NANOS);
        manager.processChildChange(ROOT, (byte) 0);
        expectDelay(0);
        manager.verifyIntegrity();
        expectQuiet();
        removeRoot();
    }

    private void nextWakeFollowsTheOldestPendingRequest() {
        long other = WorldEngine.getWorldSectionId(4, 1, 0, 0);
        requestChildren(3);
        clock.addAndGet(10);
        manager.insertTopLevelNode(other);
        manager.processGeometryResult(BuiltSection.emptyWithChildren(other, (byte) 1));
        manager.processRequest(other);
        expectDelay(REQUEST_STALL_NANOS - 10);

        clock.addAndGet(5);
        deliverMesh(CHILD_0);
        expectDelay(REQUEST_STALL_NANOS - 5);
        clock.addAndGet(REQUEST_STALL_NANOS - 5);
        expectDelay(5);
        expectEvent(Level.WARN, WorldEngine.pprintPos(other));
        manager.removeTopLevelNode(other);
        deliverMesh(CHILD_1);
        expectDelay(0);
        removeRoot();
    }

    private void expectDelay(long expected) {
        long actual = manager.checkStalledRequests();
        if (actual != expected) throw new AssertionError("Expected wake delay " + expected + ", got " + actual);
    }

    private void removalClearsPendingRequest() {
        requestChildren(1);
        removeRoot();
        requestChildren(1);
        checkAfter(REQUEST_STALL_NANOS - 1);
        expectQuiet();
        checkAfter(1);
        expectEvent(Level.WARN, "Stalled terrain request");
        removeRoot();
    }

    private void missingWatchWarns() {
        requestChildren(0);
        router.unwatch(ROOT, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT);
        manager.processRequest(ROOT);
        expectEvent(Level.WARN, "Inconsistent terrain request");
        router.watch(ROOT, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT);
        removeRoot();

        requestChildren(1);
        router.unwatch(CHILD_0, WorldEngine.DEFAULT_UPDATE_FLAGS);
        manager.processRequest(ROOT);
        expectEvent(Level.WARN, "Inconsistent terrain request");
        router.watch(CHILD_0, WorldEngine.DEFAULT_UPDATE_FLAGS);
        removeRoot();
    }

    private void requestChildren(int mask) {
        manager.insertTopLevelNode(ROOT);
        manager.processGeometryResult(BuiltSection.emptyWithChildren(ROOT, (byte) mask));
        manager.processRequest(ROOT);
    }

    private void deliverMesh(long child) {
        manager.processGeometryResult(BuiltSection.emptyWithChildren(child, (byte) 1));
    }

    private void removeRoot() {
        manager.removeTopLevelNode(ROOT);
        manager.verifyIntegrity();
        for (long pos : builds) {
            if (router.get(pos) != 0) throw new AssertionError("Still watching " + WorldEngine.pprintPos(pos));
        }
        builds.clear();
        checkAfter(REQUEST_STALL_NANOS);
        expectQuiet();
    }

    private void checkAfter(long nanos) {
        clock.addAndGet(nanos);
        manager.checkStalledRequests();
    }

    private void expectEvent(Level level, String text) {
        if (events.size() != 1 || events.getFirst().getLevel() != level
                || !events.getFirst().getMessage().getFormattedMessage().contains(text)) {
            throw new AssertionError("Expected one " + level + " containing " + text + ", got " + events);
        }
        events.clear();
    }

    private void expectQuiet() {
        if (!events.isEmpty()) throw new AssertionError("Unexpected log events: " + events);
    }
}
