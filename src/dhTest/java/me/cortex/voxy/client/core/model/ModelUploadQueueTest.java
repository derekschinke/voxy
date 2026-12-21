package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.concurrent.ConcurrentLinkedDeque;

/** Exercise the production queue without the game, texture bakery or a graphics context. */
public final class ModelUploadQueueTest {
    private static final class Store implements IModelStore {
        int available, next, batches, finished;
        boolean open;

        @Override public boolean canStageModel(boolean metadata, long colours) {
            return available > 0;
        }
        @Override public void beginTextureUploads() {
            if (open) throw new AssertionError("Overlapping batches");
            open = true;
            batches++;
        }
        @Override public void endTextureUploads() {
            if (!open) throw new AssertionError("Closed batch twice");
            open = false;
        }
        @Override public void finishUploads() {
            if (open) throw new AssertionError("Committed a live batch");
            finished++;
        }
        @Override public void uploadModelTexture(int id, MemoryBuffer pixels) {
            if (!open || available-- <= 0 || id != next++) throw new AssertionError("Out of order or over budget");
        }
        @Override public IDeviceBuffer modelBufferHandle() { throw new AssertionError(); }
        @Override public IDeviceBuffer colourBufferHandle() { throw new AssertionError(); }
        @Override public void free() {}
    }

    public static void main(String[] args) {
        int total = 8192;
        var queue = new ConcurrentLinkedDeque<ModelFactory.ResultUploader>();
        var store = new Store();
        boolean[] freed = new boolean[total];
        for (int i = 0; i < total; i++) {
            int id = i;
            queue.add(new ModelFactory.ResultUploader() {
                public boolean canStage(IModelStore target) { return target.canStageModel(false, 0); }
                public void upload(IModelStore target) { target.uploadModelTexture(id, null); }
                public void free() {
                    if (freed[id]) throw new AssertionError("Double free");
                    freed[id] = true;
                }
            });
        }
        if (!ModelFactory.drainUploads(queue, store, null) || store.batches != 0 || freed[0])
            throw new AssertionError("Consumed the head of a blocked queue");
        store.available = 7;
        if (!ModelFactory.drainUploads(queue, store, () -> store.next < 3) || store.next != 3 || freed[3])
            throw new AssertionError("Ignored capture deadline");
        while (!queue.isEmpty()) {
            store.available = 7;
            int before = store.next;
            boolean pending = ModelFactory.drainUploads(queue, store, null);
            if (pending != !queue.isEmpty() || store.next != Math.min(total, before + 7) || store.open)
                throw new AssertionError("Did not resume a blocked batch");
        }
        if (store.next != total || store.batches != store.finished) throw new AssertionError("Unfinished uploads");
        for (boolean released : freed) if (!released) throw new AssertionError("Leaked queue item");
        System.out.println("PASS 8192 queued models, initial pressure, capture cutoff, " + store.finished
                + " ordered batches and exactly one release per item");
    }
}
