package me.cortex.voxy.common.world;

public final class SaveRaceTest {
    public static void main(String[] args) {
        var queue = new SaveQueue();
        var tracker = new ActiveSectionTracker(0, section -> 0, 1, null, queue);
        var section = tracker.acquire(0L, false);
        section.markDirty();

        // Pause the first release after it drops the last reference, before tryUnload.
        section.release(false, 0);
        tracker.acquire(section.key, false).release();
        queue.checkPending(section, 1);

        // Resume that release between the worker clearing the queue and dirty flags.
        check(section.exchangeIsInSaveQueue(false), "First save was missing from the queue");
        tracker.tryUnload(section, 0);
        check(queue.count == 1, "A delayed release queued a second save during the first");
        check(section.getRefCount() == 1, "The worker must own the only reference");
        check(section.setNotDirty(), "The delayed release cleared the dirty flag");

        // A change during the write must trigger a new save after the worker releases.
        var writer = tracker.acquire(section.key, false);
        writer.markDirty();
        writer.release();
        check(queue.count == 1, "The writes overlapped");
        section.release();
        queue.checkPending(section, 2);

        check(section.exchangeIsInSaveQueue(false), "Second save was missing from the queue");
        check(section.setNotDirty(), "The second save lost the change");
        section.release();
        check(section.isFreed() && section.getRefCount() == 0, "The last save leaked a reference");
        check(tracker.getLoadedCacheCount() == 0, "The clean section stayed loaded");
    }

    private static final class SaveQueue implements WorldEngine.ISectionSaveCallback {
        private int count;

        @Override
        public boolean save(WorldEngine engine, WorldSection section, boolean nonBlocking, boolean alreadyAcquired) {
            check(alreadyAcquired, "The tracker must transfer a reference to the queue");
            check(section.exchangeIsInSaveQueue(true), "The tracker submitted an already queued section");
            this.count++;
            return true;
        }

        void checkPending(WorldSection section, int expected) {
            check(this.count == expected, "Expected " + expected + " saves, got " + this.count);
            check(section.getRefCount() == 1 && !section.isFreed(), "The queue must own one live reference");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
