package me.cortex.voxy.client.core.vk;

import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** One clock for the queue marker, column updates, mesh waits, traversal callbacks and final counts. */
public final class VkCaptureBudget {
    private static final long LIMIT_NS = 3_000_000_000L;
    private static final int MAX_BATCHES = 512;
    private final LongSupplier clock;
    private final long start;
    private int batches;
    private int quiet;

    public VkCaptureBudget() {
        this(System::nanoTime);
    }

    VkCaptureBudget(LongSupplier clock) {
        this.clock = clock;
        this.start = clock.getAsLong();
    }

    public long remainingNanos() {
        if (Thread.currentThread().isInterrupted()) return 0;
        return Math.max(0, LIMIT_NS - (clock.getAsLong() - start));
    }

    public boolean drainColumns(BooleanSupplier update) {
        while (remainingNanos() != 0) {
            if (!update.getAsBoolean()) return remainingNanos() != 0;
        }
        return false;
    }

    public boolean nextBatch(BooleanSupplier waitingOnMeshes) {
        if (quiet >= 2 || batches == MAX_BATCHES || remainingNanos() == 0) return false;
        // A model upload may unblock the workers. Give it a chance at least every four milliseconds.
        for (int i = 0; i < 8 && waitingOnMeshes.getAsBoolean(); i++) {
            long remaining = remainingNanos();
            if (remaining == 0) return false;
            LockSupport.parkNanos(Math.min(remaining, 500_000L));
        }
        return remainingNanos() != 0;
    }

    /** Observe pending work only after this traversal's GPU callbacks have run. */
    public void afterCallbacks(boolean pending) {
        batches++;
        quiet = pending ? 0 : quiet + 1;
    }

    public boolean settled() {
        return quiet >= 2 && remainingNanos() != 0;
    }

    public String limit() {
        if (Thread.currentThread().isInterrupted()) return "capture was interrupted";
        return remainingNanos() == 0 ? "the three-second capture deadline expired"
                : "terrain did not settle in " + batches + " traversal batches";
    }
}
