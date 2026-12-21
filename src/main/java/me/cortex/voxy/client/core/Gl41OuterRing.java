package me.cortex.voxy.client.core;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongUnaryOperator;

import static org.lwjgl.opengl.GL41C.*;

/**
 * The original 512-chunk selection always gets first claim on rendering and work.
 * Beyond it only L4 roots are needed. Keep a contiguous prefix ordered by distance
 * to the camera cell, so a dense world can fall back without holes or requeueing
 * the first rejected root every frame. All operations run on the render thread.
 */
final class Gl41OuterRing {
    static final int BASE = 512 * 16;
    private static final long RETIREMENT_SLACK = 32L << 20;
    private final long capacity;
    private final List<Long> roots = new ArrayList<>();
    private final LongUnaryOperator bytes;
    private final LongConsumer evict;
    private Gl41TerrainRenderer.Selection selection;
    private int end;
    private long resident, retired, fenced, fence;
    private boolean waiting;

    Gl41OuterRing(long capacity, LongUnaryOperator bytes, LongConsumer evict) {
        this.capacity = capacity;
        this.bytes = bytes;
        this.evict = evict;
    }

    static long capacity(String override) {
        // No portable free-memory query on GL 4.1. Bound even an explicit override.
        if (override == null || override.isBlank()) return 256L << 20;
        try {
            long mib = Long.parseLong(override.trim());
            if (mib > 0) return Math.clamp(mib, 128L, 1024L) << 20;
        } catch (NumberFormatException ignored) {}
        return 256L << 20;
    }

    boolean outer(long key) {
        return selection != null && selection.radius() > BASE && WorldEngine.getLevel(key) == 4
                && distance(key) > (long) BASE * BASE;
    }

    private long distance(long key) {
        return selection.gapSquared(512, WorldEngine.getX(key), WorldEngine.getZ(key));
    }

    void select(Gl41TerrainRenderer.Selection next, List<Long> distant) {
        selection = next;
        roots.clear();
        resident = 0;
        if (next.radius() > BASE) {
            // A move can transfer a live buffer between the ordinary and extra rings.
            distant.removeIf(key -> {
                if (!outer(key)) return false;
                roots.add(key);
                resident += bytes.applyAsLong(key);
                return true;
            });
            roots.sort(Comparator.comparingLong(this::distance));
        }
        end = roots.size();
        while (end != 0 && resident > capacity) trimLayer();
    }

    boolean limited() { return end < roots.size(); }
    long resident() { return resident; }
    long retired() { return retired; }

    int radius() {
        if (!limited()) return selection.radius();
        return Math.max(BASE, (int) Math.ceil(Math.sqrt(distance(roots.get(end)))) - 1);
    }

    List<Long> work() {
        return waiting || end == 0 ? List.of() : roots.subList(0, end);
    }

    boolean excluded(long key) {
        return limited() && outer(key) && distance(key) >= distance(roots.get(end));
    }

    private void trimLayer() {
        // Drop every vertical section at this distance, including ties in other quadrants.
        long layer = distance(roots.get(end - 1));
        do {
            evict.accept(roots.get(--end));
        } while (end != 0 && distance(roots.get(end - 1)) == layer);
    }

    void allocationFailed(long key) {
        // A driver failure gives no estimate of available memory. Do not
        // continuously retry the failed or more distant layer at this position.
        long layer = distance(key);
        while (end != 0 && distance(roots.get(end - 1)) >= layer) trimLayer();
    }

    boolean admit(long key, long size, boolean capture) {
        if (excluded(key)) return false;
        long delta = size - bytes.applyAsLong(key);
        while (resident + delta > capacity) {
            long last = distance(roots.get(end - 1));
            trimLayer();
            if (last == distance(key)) return false;
        }
        // Upload before deleting the previous mesh. Old stores may still be in use.
        // Today's coarse voxel emits at most six fluid and six solid faces, so a
        // root is under 8 MiB. If that changes, never wait on a nonexistent fence.
        if (resident + size > capacity + RETIREMENT_SLACK) {
            allocationFailed(key);
            return false;
        }
        if (resident + retired + size > capacity + RETIREMENT_SLACK) {
            if (capture) drain();
            else {
                waiting = true;
                return false;
            }
        }
        return true;
    }

    void uploaded(long size, long previous) {
        resident += size;
        // A changed section that shrank may make room for more complete layers.
        if (size < previous) end = roots.size();
    }

    void deleted(long size) {
        resident -= size;
        retired += size;
        if (resident < 0) throw new IllegalStateException("GL 4.1 outer ring byte accounting underflow");
    }

    boolean waiting() { return waiting; }

    void nextFrame(boolean capture) {
        if (waiting && capture) {
            drain();
            return;
        }
        if (fence != 0) {
            int result = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 0);
            if (result == GL_TIMEOUT_EXPIRED) return;
            if (result == GL_WAIT_FAILED) {
                drain();
                return;
            }
            glDeleteSync(fence);
            fence = 0;
            retired -= fenced;
            waiting = false;
        }
        if (retired > 0) {
            fenced = retired;
            fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence == 0) drain();
        }
    }

    private void drain() {
        glFinish();
        close();
        retired = 0;
        waiting = false;
    }

    void close() {
        if (fence != 0) glDeleteSync(fence);
        fence = 0;
    }
}
