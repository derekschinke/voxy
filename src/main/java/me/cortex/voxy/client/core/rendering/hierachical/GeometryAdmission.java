package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.concurrent.TimeUnit;

/** Node worker only, except for the volatile cleaner signal. Never retain failed native uploads. */
final class GeometryAdmission {
    private static final int MAX_IN_FLIGHT = 64;
    static final long MAX_WAIT = TimeUnit.MILLISECONDS.toNanos(250);
    // One key per blocked watch. Bound active generation, not the number of recoverable watches.
    private final LongLinkedOpenHashSet deferred = new LongLinkedOpenHashSet();
    private final LongLinkedOpenHashSet awaitingRelease = new LongLinkedOpenHashSet();
    private final LongOpenHashSet retried = new LongOpenHashSet();
    private long firstFailure;
    private volatile boolean timedWork;
    private volatile boolean blocked;
    private boolean warned;

    // Keep the cleaner active for an exhausted section ID pool, even with plenty
    // of heap space. A passive wait for capacity must not spin the capture loop.
    boolean needsEviction() { return timedWork || blocked; }
    boolean hasTimedWork() { return timedWork; }

    void cancel(long pos) {
        retried.remove(pos);
        if (awaitingRelease.remove(pos)) blocked = !awaitingRelease.isEmpty();
        if (deferred.remove(pos)) timedWork = !deferred.isEmpty();
    }

    void process(NodeManager nodes, BuiltSection job, long now) {
        long pos = job.position;
        try {
            nodes.processGeometryResult(job);
            cancel(pos);
        } catch (BasicAsyncGeometryManager.CapacityExceeded full) {
            // Restoring a missing parent may require the space held by its leaves.
            if (full.canRetry && nodes.tryRestoreParent(job)) {
                cancel(pos);
                return;
            }
            // The store rejected this result before taking ownership. Keep the
            // old mesh. Retry the current world state, never an obsolete snapshot.
            job.free();
            if (!full.canRetry) {
                cancel(pos);
                if (!warned) {
                    Logger.warn("Terrain upload exceeds store capacity at " + WorldEngine.pprintPos(pos)
                            + ". Waiting for a section update. " + full.getMessage());
                    warned = true;
                }
            } else if (retried.remove(pos)) {
                // A second failure must not strand an unfinished root, child or parent
                // request. Only a release can rearm it, so idle scenes do not spin.
                awaitingRelease.add(pos);
                blocked = true;
            } else if (!awaitingRelease.contains(pos)) {
                if (deferred.isEmpty()) firstFailure = now;
                deferred.add(pos);
                timedWork = true;
            }
        }
    }

    void retry(SectionUpdateRouter router, boolean released, long now) {
        if (released) {
            deferred.addAll(awaitingRelease);
            awaitingRelease.clear();
            blocked = false;
            firstFailure = now - MAX_WAIT;
        }
        if (deferred.isEmpty() || now - firstFailure < MAX_WAIT) return;
        while (!deferred.isEmpty() && retried.size() < MAX_IN_FLIGHT) {
            long pos = deferred.removeFirstLong();
            if ((router.get(pos) & WorldEngine.UPDATE_TYPE_BLOCK_BIT) == 0) continue;
            retried.add(pos);
            router.triggerRemesh(pos);
        }
        timedWork = !deferred.isEmpty();
    }

    long wakeAfter(long other, long now) {
        if (deferred.isEmpty() || retried.size() >= MAX_IN_FLIGHT) return other;
        long left = Math.max(1, MAX_WAIT - (now - firstFailure));
        return other == 0 ? left : Math.min(left, other);
    }
}
