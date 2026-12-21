package me.cortex.voxy.client.core;

/** Counts geometry payload only. GL may retain deleted stores until prior draws finish. */
final class Gl41MeshBudget {
    private final long queueLimit;
    private long ready, peakReady, peakBuilder, peakResult;
    private boolean closed;

    Gl41MeshBudget(long queueLimit) {
        if (queueLimit <= 0) throw new IllegalArgumentException("Invalid mesh queue limit");
        this.queueLimit = queueLimit;
    }

    // One producer, one consumer. A single large section must still be able
    // to make progress when the queue is empty, even in synchronous capture.
    synchronized boolean reserve(long bytes, long builder) throws InterruptedException {
        peakBuilder = Math.max(peakBuilder, builder);
        peakResult = Math.max(peakResult, bytes);
        while (!closed && ready != 0 && bytes > queueLimit - ready) wait();
        if (closed) return false;
        ready += bytes;
        peakReady = Math.max(peakReady, ready);
        return true;
    }

    synchronized long largestResult() { return peakResult; }

    synchronized void release(long bytes) {
        ready -= bytes;
        if (ready < 0) throw new IllegalStateException("Mesh byte accounting underflow");
        notifyAll();
    }

    synchronized void stop() {
        closed = true;
        notifyAll();
    }

    // Render thread only. Charge a replacement before releasing its predecessor.
    private long resident, peakResident, retired, peakRetired, peakOverlap, peakReplacing;
    void uploaded(long bytes, long previous) {
        resident += bytes;
        peakResident = Math.max(peakResident, resident);
        if (previous > 0) peakReplacing = Math.max(peakReplacing, previous + bytes);
        peakOverlap = Math.max(peakOverlap, resident + retired);
    }

    void deleted(long bytes) {
        resident -= bytes;
        if (resident < 0) throw new IllegalStateException("Resident mesh accounting underflow");
        retired += bytes;
        peakRetired = Math.max(peakRetired, retired);
    }

    void nextFrame() { retired = 0; }

    synchronized String report() {
        return "mesh bytes ready=" + ready + " peakReady=" + peakReady + " peakResult=" + peakResult
                + " builderCapacity=" + peakBuilder + " resident=" + resident + " peakResident=" + peakResident
                + " peakReplacementPair=" + peakReplacing + " peakDeletedPerFrame=" + peakRetired
                + " peakResidentPlusFrameDeletes=" + peakOverlap;
    }
}
