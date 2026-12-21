package me.cortex.voxy.client.core.rendering.bounding;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import net.minecraft.core.SectionPos;

import java.util.Arrays;
import java.util.function.LongFunction;

/** Supplies the same visible Sodium sections to the depth mask and the visibility test. */
public final class StreamedBoundStore implements IBoundStore, VisibleSectionSink {
    public static final boolean CULL_COVERED = Boolean.parseBoolean(System.getProperty("voxy.sodiumCoverage", "true"));
    private final LongOpenHashSet removedColumns = new LongOpenHashSet();
    private static final int INIT_MAX_CHUNK_COUNT = 1<<12;
    private final LongFunction<IDeviceBuffer> allocator;
    private IDeviceBuffer chunkPosBuffer;//Stored as ivec2
    private int count;//NOTE: count here is in INTS, not LONGS (i.e. 1 pos is 2 ints)
    private boolean didChange = false;
    private int[] visibleSections = new int[INIT_MAX_CHUNK_COUNT*2];
    public StreamedBoundStore() {
        this(GlBuffer::new);
    }

    public StreamedBoundStore(LongFunction<IDeviceBuffer> allocator) {
        this.allocator = allocator;
        this.chunkPosBuffer = allocator.apply(INIT_MAX_CHUNK_COUNT*8);
    }

    //Bind and render, changing as little gl state as possible so that the caller may configure how it wants to render
    @Override
    public void preRender(Viewport<?> viewport) {
        if (!this.removedColumns.isEmpty()) this.removeUnloadedSections();
        if (this.count == 0 || !this.didChange) return;
        if (this.count*4L>this.chunkPosBuffer.sizeBytes()) {
            this.chunkPosBuffer.free();
            this.chunkPosBuffer = this.allocator.apply(((long) Math.ceil(this.count*1.25))*4);
        }
        long addr = AbstractUploadStream.INSTANCE().upload(this.chunkPosBuffer, 0, this.count*4);
        UnsafeUtil.memcpy(this.visibleSections, this.count, addr);
        AbstractUploadStream.INSTANCE().commit();
        this.didChange = false;
    }

    public void reset() {
        this.removedColumns.clear();
        this.count = 0;
        this.didChange = true;
    }

    // Sodium can reuse a visibility list. Batch unloads until submission or a same-column reload.
    public void removeColumn(int x, int z) {
        if (CULL_COVERED && this.count != 0) {
            removedColumns.add(IBoundStore.transformBeforeStore(SectionPos.asLong(x, 0, z)) >>> 20);
        }
    }

    private void removeUnloadedSections() {
        int kept = 0;
        for (int i = 0; i < count; i += 2) {
            long position = ((long) visibleSections[i + 1] << 32) | Integer.toUnsignedLong(visibleSections[i]);
            if (removedColumns.contains(position >>> 20)) continue;
            visibleSections[kept++] = visibleSections[i];
            visibleSections[kept++] = visibleSections[i + 1];
        }
        removedColumns.clear();
        didChange |= count != kept;
        count = kept;
    }

    public void put(long pos) {
        this.didChange = true;
        pos = IBoundStore.transformBeforeStore(pos);
        if (removedColumns.contains(pos >>> 20)) removeUnloadedSections();
        this.visibleSections[this.count++] = (int)(pos&0xFFFFFFFFL);
        this.visibleSections[this.count++] = (int)((pos>>>32)&0xFFFFFFFFL);
        if (this.count >= this.visibleSections.length-2) {
            this.visibleSections = Arrays.copyOf(this.visibleSections, (int) (this.visibleSections.length*1.25));
        }
    }

    public void free() {
        this.chunkPosBuffer.free();
    }

    @Override
    public IDeviceBuffer getDeviceBuffer() {
        return this.chunkPosBuffer;
    }

    @Override
    public GlBuffer getBuffer() {
        return BoundBufferSource.asGlBuffer(this.chunkPosBuffer);
    }

    @Override
    public int getCount() {
        return this.count>>1;
    }
}
