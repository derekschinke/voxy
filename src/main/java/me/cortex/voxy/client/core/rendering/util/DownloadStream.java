package me.cortex.voxy.client.core.rendering.util;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.opengl.GLCapabilities;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.function.Consumer;

import static me.cortex.voxy.common.util.AllocationArena.SIZE_LIMIT;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL30C.GL_MAP_READ_BIT;
import static org.lwjgl.opengl.GL42.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT;
import static org.lwjgl.opengl.GL45.glCopyNamedBufferSubData;

public class DownloadStream extends AbstractDownloadStream {
    private final AllocationArena allocationArena = new AllocationArena();
    private GlPersistentMappedBuffer downloadBuffer;
    private GLCapabilities owner;
    private final long capacity;

    public static final DownloadStream INSTANCE = new DownloadStream();

    private final Deque<DownloadFrame> frames = new ArrayDeque<>();
    private final LongArrayList thisFrameAllocations = new LongArrayList();
    private final Deque<DownloadData> downloadList = new ArrayDeque<>();
    private final ArrayList<DownloadData> thisFrameDownloadList = new ArrayList<>();

    // Preserve GL descriptors for clients compiled against the pre-Vulkan interface.
    @FunctionalInterface
    public interface DownloadResultConsumer extends AbstractDownloadStream.DownloadResultConsumer {
        @Override void consume(long ptr, long size);
    }

    public void download(GlBuffer buffer, DownloadResultConsumer consumer) {
        download((IDeviceBuffer) buffer, consumer);
    }

    public void download(GlBuffer buffer, Consumer<MemoryBuffer> consumer) {
        download((IDeviceBuffer) buffer, consumer);
    }

    public void download(GlBuffer buffer, long offset, long size, Consumer<MemoryBuffer> consumer) {
        download((IDeviceBuffer) buffer, offset, size, consumer);
    }

    public void download(GlBuffer buffer, long offset, long size, DownloadResultConsumer consumer) {
        download((IDeviceBuffer) buffer, offset, size, consumer);
    }

    private DownloadStream() {
        this.capacity = 1 << 25;
    }

    public DownloadStream(long size) {
        this.capacity = size;
        allocate();
    }

    private void allocate() {
        var context = GlStreamContext.require(null);
        this.downloadBuffer = new GlPersistentMappedBuffer(this.capacity, GL_MAP_READ_BIT);
        this.owner = context;
        this.allocationArena.setLimit(this.capacity);
    }

    private void ensureBuffer() {
        if (this.downloadBuffer != null) {
            GlStreamContext.require(this.owner);
        } else if (this == INSTANCE) {
            allocate();
        } else {
            throw new IllegalStateException("Freed DownloadStream");
        }
    }

    private long caddr = -1;
    private long offset = 0;

    @Override
    public void download(IDeviceBuffer buffer, long downloadOffset, long size, AbstractDownloadStream.DownloadResultConsumer resultConsumer) {
        IDeviceBuffer.transferSize(buffer.sizeBytes(), downloadOffset, size);
        ensureBuffer();

        long addr;
        if (this.caddr == -1 || !this.allocationArena.expand(this.caddr, (int) size)) {
            this.caddr = this.allocationArena.alloc((int) size);//TODO: replace with allocFromLargest
            if (this.caddr == SIZE_LIMIT) {
                Logger.warn("Download stream full, preemptively committing, this could cause bad things to happen");
                this.commit();
                int attempts = 10;
                while (--attempts != 0 && this.caddr == SIZE_LIMIT) {
                    glFinish();
                    this.tick();
                    this.caddr = this.allocationArena.alloc((int) size);
                }
                if (this.caddr == SIZE_LIMIT) {
                    throw new IllegalStateException("Could not allocate memory segment big enough for upload even after force flush");
                }
            }
            this.thisFrameAllocations.add(this.caddr);
            this.offset = size;
            addr = this.caddr;
        } else {//Could expand the allocation so just update it
            addr = this.caddr + this.offset;
            this.offset += size;
        }

        if (addr + size > this.downloadBuffer.size()) {
            throw new IllegalStateException();
        }

        this.downloadList.add(new DownloadData((GlBuffer) buffer, addr, downloadOffset, size, resultConsumer));

        //TODO: maybe not auto-commit
        this.commit();
    }


    @Override
    public void commit() {
        if (this.downloadList.isEmpty()) {
            return;
        }
        GlStreamContext.require(this.owner);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        //Copies all the data from target buffers into the download stream
        for (var entry : this.downloadList) {
            glCopyNamedBufferSubData(entry.target.id, this.downloadBuffer.id, entry.targetOffset, entry.downloadStreamOffset, entry.size);
        }
        glMemoryBarrier(GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
        this.thisFrameDownloadList.addAll(this.downloadList);
        this.downloadList.clear();

        this.caddr = -1;
        this.offset = 0;
    }

    @Override
    public void tick() {
        if (this.downloadBuffer == null) return;
        GlStreamContext.require(this.owner);
        this.commit();
        if (!this.thisFrameAllocations.isEmpty()) {
            this.frames.add(new DownloadFrame(new GlFence(), new LongArrayList(this.thisFrameAllocations), new ArrayList<>(this.thisFrameDownloadList)));
            this.thisFrameAllocations.clear();
            this.thisFrameDownloadList.clear();
        }

        while (!this.frames.isEmpty()) {
            //Since the ordering of frames is the ordering of the gl commands if we encounter an unsignaled fence
            // all the other fences should also be unsignaled
            if (!this.frames.peek().fence.signaled()) {
                break;
            }

            //Release all the allocations from the frame
            var frame = this.frames.pop();

            //Apply all the callbacks
            for (var data : frame.data) {
                data.resultConsumer.consume(this.downloadBuffer.addr() + data.downloadStreamOffset, data.size);
            }

            frame.allocations.forEach(this.allocationArena::free);
            frame.fence.free();
        }
    }

    //Synchonize force flushes everything
    @Override
    public void waitDiscard() {
        if (this.downloadBuffer == null) return;
        GlStreamContext.require(this.owner);
        glFinish();
        var fence = new GlFence();
        glFinish();
        while (!fence.signaled())
            Thread.onSpinWait();
        fence.free();
        while (!this.frames.isEmpty()) {
            var frame = this.frames.pop();
            while (!frame.fence.signaled()) Thread.onSpinWait();
            frame.allocations.forEach(this.allocationArena::free);
            frame.fence.free();
        }
    }

    @Override
    public void flushWaitClear() {
        if (this.downloadBuffer == null) return;
        GlStreamContext.require(this.owner);
        glFinish();
        this.tick();
        var fence = new GlFence();
        glFinish();
        while (!fence.signaled()) {
            glFinish();
            Thread.onSpinWait();
        }
        fence.free();
        this.tick();
        if (!this.frames.isEmpty()) {
            throw new IllegalStateException();
        }
    }

    private record DownloadFrame(GlFence fence, LongArrayList allocations, ArrayList<DownloadData> data) {}
    private record DownloadData(GlBuffer target, long downloadStreamOffset, long targetOffset, long size, AbstractDownloadStream.DownloadResultConsumer resultConsumer) {}


    @Override
    public void free() {
        if (this.downloadBuffer == null) return;
        GlStreamContext.require(this.owner);
        while (!this.frames.isEmpty()) this.frames.pop().fence.free();
        this.thisFrameAllocations.clear();
        this.downloadList.clear();
        this.thisFrameDownloadList.clear();
        this.allocationArena.reset();
        this.caddr = -1;
        this.offset = 0;
        this.downloadBuffer.free();
        this.downloadBuffer = null;
        this.owner = null;
    }
}
