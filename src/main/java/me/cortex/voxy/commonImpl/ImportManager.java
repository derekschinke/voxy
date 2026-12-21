package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.importers.IDataImporter;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

public class ImportManager {
    //TODO:
    //Taskbar.INSTANCE.setProgress(0,10000);
    //Taskbar.INSTANCE.setIsProgression();
    //Taskbar.INSTANCE.setProgress(a, Math.max(1, b));
    //Taskbar.INSTANCE.setIsNone();

    private final Map<WorldEngine, ImportTask> activeImporters = new HashMap<>();

    protected class ImportTask {
        protected final IDataImporter importer;
        protected long startTime;
        protected long timer;
        protected long updateEvery = 50;

        protected ImportTask(IDataImporter importer) {
            this.importer = importer;
            this.timer = System.currentTimeMillis();
        }

        private void start() {
            if (this.importer.isRunning()) {
                throw new IllegalStateException();
            }
            this.startTime = System.currentTimeMillis();
            this.importer.runImport(this::onUpdate, this::onCompleted);
        }

        protected synchronized boolean onUpdate(int completed, int outOf) {
            if (System.currentTimeMillis() - this.timer < this.updateEvery)
                return false;
            this.timer = System.currentTimeMillis();

            //TODO: THING

            return true;
        }

        protected void onCompleted(int total) {
            ImportManager.this.jobFinished(this);
        }

        protected void shutdown() {
            this.importer.shutdown();
        }

        protected boolean isCompleted() {
            return !this.importer.isRunning();
        }
    }

    protected synchronized ImportTask createImportTask(IDataImporter importer) {
        return new ImportTask(importer);
    }

    public synchronized boolean tryRunImport(IDataImporter importer) {
        var engine = importer.getEngine();
        if (this.activeImporters.containsKey(engine)) return false;
        var task = this.createImportTask(importer);
        this.activeImporters.put(engine, task);
        try {
            task.start();
            return true;
        } catch (RuntimeException | Error failure) {
            this.jobFinished(task);
            throw failure;
        }
    }

    public synchronized boolean makeAndRunIfNone(WorldEngine engine, Supplier<IDataImporter> factory) {
        if (this.activeImporters.containsKey(engine)) return false;
        engine.acquireRef();
        try {
            return this.tryRunImport(factory.get());
        } finally {
            engine.releaseRef();
        }
    }

    public boolean cancelImport(WorldEngine engine) {
        ImportTask task;
        synchronized (this) {
            task = this.activeImporters.get(engine);
            if (task == null) return false;
        }
        // Joining the worker under the monitor would deadlock its completion callback.
        task.shutdown();
        this.jobFinished(task);
        return true;
    }

    private synchronized void jobFinished(ImportTask task) {
        // A delayed cancellation must never remove a new import for the same world.
        this.activeImporters.remove(task.importer.getEngine(), task);
    }
}
