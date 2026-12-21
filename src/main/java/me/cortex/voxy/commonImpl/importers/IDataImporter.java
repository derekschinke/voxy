package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.world.WorldEngine;

public interface IDataImporter {
    interface ICompletionCallback{void onCompletion(int chunks);}
    interface IUpdateCallback{void onUpdate(int finished, int outOf);}

    void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback);

    enum Outcome { COMPLETED, CANCELLED, FAILED, PARTIAL }

    /** Completion is also the cleanup notification for a cancelled or failed import. */
    default Outcome outcome() { return Outcome.COMPLETED; }

    WorldEngine getEngine();

    void shutdown();
    boolean isRunning();
}
