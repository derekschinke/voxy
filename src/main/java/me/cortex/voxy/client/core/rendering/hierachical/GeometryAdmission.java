package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.concurrent.TimeUnit;

/** Node worker only, except for the volatile cleaner signal. Never retain failed native uploads. */
final class GeometryAdmission {
    private static final int MAX_POSITIONS = 64;
    static final long MAX_WAIT = TimeUnit.MILLISECONDS.toNanos(250);
    private final LongOpenHashSet deferred = new LongOpenHashSet();
    private final LongOpenHashSet retried = new LongOpenHashSet();
    private long firstFailure;
    private volatile boolean needsEviction;
    private boolean warned;

    boolean needsEviction() { return needsEviction; }

    void process(NodeManager nodes, BuiltSection job, long now) {
        long pos = job.position;
        try {
            nodes.processGeometryResult(job);
            retried.remove(pos);
            deferred.remove(pos);
        } catch (BasicAsyncGeometryManager.CapacityExceeded full) {
            // The store rejected this result before taking ownership. Keep the
            // old mesh. Retry the *current* world state, never an obsolete snapshot.
            job.free();
            boolean repeat = retried.remove(pos);
            if (full.canRetry && !repeat && (deferred.contains(pos) || deferred.size() + retried.size() < MAX_POSITIONS)) {
                if (deferred.isEmpty()) firstFailure = now;
                deferred.add(pos);
            } else {
                deferred.remove(pos);
                if (!warned) {
                    Logger.warn("Terrain upload rejected at " + WorldEngine.pprintPos(pos)
                            + ". Keeping prior coverage until another section update. " + full.getMessage());
                    warned = true;
                }
            }
        }
        needsEviction = !deferred.isEmpty();
    }

    // One retry per position after a real release or a bounded wait. The
    // timeout also covers scenes with no evictable nodes or no new frames.
    void retry(SectionUpdateRouter router, boolean released, long now) {
        if (!retried.isEmpty()) retried.removeIf((long p) -> (router.get(p) & WorldEngine.UPDATE_TYPE_BLOCK_BIT) == 0);
        if (!needsEviction || (!released && now - firstFailure < MAX_WAIT)) return;
        for (var it = deferred.iterator(); it.hasNext();) {
            long pos = it.nextLong();
            if ((router.get(pos) & WorldEngine.UPDATE_TYPE_BLOCK_BIT) == 0) continue;
            retried.add(pos);
            router.triggerRemesh(pos);
        }
        deferred.clear();
        needsEviction = false;
    }

    long wakeAfter(long other, long now) {
        if (!needsEviction) return other;
        long left = Math.max(1, MAX_WAIT - (now - firstFailure));
        return other == 0 ? left : Math.min(left, other);
    }
}
