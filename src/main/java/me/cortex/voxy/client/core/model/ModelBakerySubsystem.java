package me.cortex.voxy.client.core.model;


import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

public class ModelBakerySubsystem implements ModelStoreSource {
    //Redo to just make it request the block faces with the async texture download stream which
    // basicly solves all the render stutter due to the baking

    private final IModelStore storage;
    public final ModelFactory factory;
    private final Mapper mapper;

    // A bake can leave the input queue before its upload is published. The
    // processor is the only writer of these two counters. Sample completion
    // first and start last so that crossing a whole batch also counts as busy.
    static final class BakeActivity {
        private volatile long started, finished;
        private volatile boolean animationRequested;

        void requestAnimation() { animationRequested = true; }
        void begin() { started++; animationRequested = false; }
        void end() { finished++; }

        boolean pending(java.util.function.BooleanSupplier queued) {
            long done = finished;
            return queued.getAsBoolean() || animationRequested || started != done;
        }
    }

    private final BakeActivity activity = new BakeActivity();
    private final Thread processingThread;
    private volatile boolean isRunning = true;
    private volatile Throwable processingThreadException;
    public ModelBakerySubsystem(Mapper mapper) {
        this(mapper, new ModelStore());
    }

    public ModelBakerySubsystem(Mapper mapper, IModelStore store) {
        this.storage = store;
        this.mapper = mapper;
        this.factory = new ModelFactory(mapper, this.storage);
        this.processingThread = new Thread(()->{//TODO replace this with something good/integrate it into the async processor so that we just have less threads overall
            while (this.isRunning) {
                this.activity.begin();
                while (this.factory.processAllThings());
                this.activity.end();
                LockSupport.park();
            }
        }, "Model factory processor");
        this.processingThread.setUncaughtExceptionHandler((t,e)->{
            this.isRunning = false;
            if (e == null) {
                e = new RuntimeException("unhandled excpetion not added");
            }
            this.processingThreadException = e;
        });
        this.processingThread.start();
    }

    public void tick() {
        this.tick(null);
    }

    public void tick(java.util.function.BooleanSupplier allowUpload) {
        if (this.processingThreadException != null) {
            throw new RuntimeException(this.processingThreadException);
        }
        //The water and lava of the LOD follow the client tick, so a frame that
        //changes needs the bake thread awake to re-bake that fluid's texture.
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level != null && this.factory.setClientTick(level.getGameTime())) {
            this.activity.requestAnimation();
            LockSupport.unpark(this.processingThread);
        }
        this.factory.processUploads(allowUpload);
    }

    public void shutdown() {
        this.isRunning = false;
        LockSupport.unpark(this.processingThread);
        try {
            this.processingThread.join();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        this.factory.free();
        this.storage.free();
    }

    //This is on this side only and done like this as only worker threads call this code
    private final ReentrantLock seenIdsLock = new ReentrantLock();
    private final ReentrantLock enqueueLock = new ReentrantLock();
    private final IntOpenHashSet seenIds = new IntOpenHashSet(6000);//TODO: move to a lock free concurrent hashmap
    public void requestBlockBake(int blockId) {
        if (this.mapper.getBlockStateCount() <= blockId) {
            Logger.error("Error, got bakeing request for out of range state id. StateId: " + blockId + " max id: " + this.mapper.getBlockStateCount(), new Exception());
            return;
        }
        this.seenIdsLock.lock();
        if (!this.seenIds.add(blockId)) {
            this.seenIdsLock.unlock();
            return;
        }
        this.seenIdsLock.unlock();
        this.enqueueLock.lock();
        this.factory.addEntry(blockId);
        this.enqueueLock.unlock();
        LockSupport.unpark(this.processingThread);
    }

    public void addBiome(Mapper.BiomeEntry biomeEntry) {
        this.factory.addBiome(biomeEntry);
        LockSupport.unpark(this.processingThread);
    }

    public void addDebugData(List<String> debug) {
        debug.add(String.format("IF/MC: %03d, %04d", this.factory.getInflightCount(),  this.factory.getBakedCount()));//Model bake queue/in flight/model baked count
    }

    public IModelStore getDeviceStore() {
        return this.storage;
    }

    /** Original OpenGL accessor. Portable consumers should call getDeviceStore(). */
    @Override
    public ModelStore getStore() {
        if (this.storage instanceof ModelStore gl) return gl;
        throw new UnsupportedOperationException("This bakery has no OpenGL model store. Use getDeviceStore().");
    }

    public boolean hasDeferredUploads() {
        return this.factory.hasDeferredUploads();
    }

    public boolean areQueuesEmpty() {
        return this.factory.getInflightCount() == 0;
    }

    public boolean hasCaptureWork() {
        return this.activity.pending(() -> !this.areQueuesEmpty());
    }

    public int getProcessingCount() {
        return this.factory.getInflightCount();
    }
}

// Retain the port's wider JVM return descriptor as a covariant bridge.
interface ModelStoreSource {
    IModelStore getStore();
}
