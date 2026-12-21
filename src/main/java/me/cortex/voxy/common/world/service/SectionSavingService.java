package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.concurrent.ConcurrentLinkedDeque;

//TODO: add an option for having synced saving, that is when call enqueueSave, that will instead, instantly
// save to the db, this can be useful for just reducing the amount of thread pools in total
// might have some issues with threading if the same section is saved from multiple threads?
public class SectionSavingService {
    private static final int SOFT_MAX_QUEUE_SIZE = 5_000;

    private final Service service;
    private boolean closing;
    private record SaveEntry(WorldEngine engine, WorldSection section) {}
    private final ConcurrentLinkedDeque<SaveEntry> saveQueue = new ConcurrentLinkedDeque<>();

    public SectionSavingService(ServiceManager sm) {
        this.service = sm.createServiceNoCleanup(() -> this::processJob, 100, "Section saving service");
    }

    private void processJob() {
        var task = this.saveQueue.pop();
        var section = task.section;
        try {
            section.assertNotFree();
            if (!section.exchangeIsInSaveQueue(false)) throw new IllegalStateException("Missing save reservation");
            section.setNotDirty();
            // A transient backend failure must not discard a dirty section. Bound retries
            // so a permanently unavailable device cannot trap the shutdown thread.
            for (int attempt = 1; ; attempt++) {
                try {
                    task.engine.storage.saveSection(section);
                    break;
                } catch (RuntimeException e) {
                    if (attempt == 3) {
                        Logger.error("Could not persist section " + WorldEngine.pprintPos(section.key)
                                + " after " + attempt + " attempts", e);
                        break;
                    }
                    Logger.warn("Retrying section save", WorldEngine.pprintPos(section.key), e);
                }
            }
        } finally {
            section.release();
        }
    }

    public boolean enqueueSave(WorldEngine in, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        //If its not enqueued for saving then enqueue it
        if (section.exchangeIsInSaveQueue(true)) {
            if (!sectionAlreadyAcquired) {
                section.acquire(); //Acquire the section for use
            }

            //Hard limit the save count to prevent OOM
            if ((!nonBlocking) && this.getTaskCount() > SOFT_MAX_QUEUE_SIZE) {
                //wait a bit
                Thread.yield();
                /*
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }*/
                //If we are still full, process entries in the queue ourselves instead of waiting for the service
                while (this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && this.service.isLive()) {
                    if (!this.service.steal()) {
                        break;
                    }
                    this.processJob();
                }
            }

            synchronized (this) {
                this.saveQueue.add(new SaveEntry(in, section));
                if (!this.closing) this.service.execute();
            }
            return true;
        }
        return false;
    }

    public void shutdown() {
        // A running write can dirty the same section again on its last release.
        // Stop dispatch first, join workers, then drain all remaining writes here.
        synchronized (this) { this.closing = true; }
        this.service.shutdown();
        while (!this.saveQueue.isEmpty()) {
            this.processJob();
        }
    }

    public int getTaskCount() {
        return this.service.numJobs();
    }
}
