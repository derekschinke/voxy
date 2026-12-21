package me.cortex.voxy.client.core.rendering.section.geometry;

import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.ThreadUtils;

import static org.lwjgl.opengl.ARBSparseBuffer.GL_SPARSE_STORAGE_BIT_ARB;
import static org.lwjgl.opengl.ARBSparseBuffer.GL_SPARSE_BUFFER_PAGE_SIZE_ARB;
import static org.lwjgl.opengl.GL15C.GL_ARRAY_BUFFER_BINDING;
import static org.lwjgl.opengl.ARBSparseBuffer.glBufferPageCommitmentARB;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL15C.GL_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15C.glBindBuffer;

public class BasicSectionGeometryData implements IBasicGeometryData {
    public static final int SECTION_METADATA_SIZE = 32;
    private final GlBuffer sectionMetadataBuffer;
    private final GlBuffer geometryBuffer;
    public final boolean isExternalGeometryBuffer;

    private final int maxSectionCount;
    private int currentSectionCount;

    public BasicSectionGeometryData(int maxSectionCount, GlBuffer geometryBuffer) {
        this.maxSectionCount = maxSectionCount;
        this.sectionMetadataBuffer = allocateMetadata(maxSectionCount, geometryBuffer.size());
        this.geometryBuffer = geometryBuffer;
        this.isExternalGeometryBuffer = true;
    }

    public BasicSectionGeometryData(int maxSectionCount, long geometryCapacity) {
        this.isExternalGeometryBuffer = false;
        this.maxSectionCount = maxSectionCount;
        this.sectionMetadataBuffer = allocateMetadata(maxSectionCount, geometryCapacity);
        try {
            this.geometryBuffer = allocateGeometry(geometryCapacity);
        } catch (RuntimeException | Error failure) {
            this.sectionMetadataBuffer.free();
            throw failure;
        }
    }

    private static GlBuffer allocateMetadata(int count, long capacity) {
        if (count <= 0 || capacity <= 0 || capacity % 8 != 0)
            throw new IllegalArgumentException("Invalid geometry extent " + count + " / " + capacity);
        long bytes = (long) count * SECTION_METADATA_SIZE;
        var metadata = new GlBuffer(bytes);
        if (org.lwjgl.opengl.GL45C.glGetNamedBufferParameteri64(metadata.id,
                org.lwjgl.opengl.GL15C.GL_BUFFER_SIZE) != bytes) {
            metadata.free();
            throw new IllegalStateException("Could not allocate " + bytes + " bytes of geometry metadata");
        }
        return metadata;
    }

    /** Shared by borrowed geometry stores and the direct constructor. */
    public static GlBuffer allocateGeometry(long capacity) {
        if (capacity <= 0 || capacity % 8 != 0)
            throw new IllegalArgumentException("Invalid geometry size " + capacity);
        var caps = Capabilities.INSTANCE;
        drainPriorErrors(org.lwjgl.opengl.GL11C::glGetError,
                error -> Logger.warn("Pre-existing GL error before geometry allocation: " + error));
        if (!(caps.isNvidia && ThreadUtils.isWindows && caps.sparseBuffer)) {
            var ordinary = new GlBuffer(capacity, false);
            int error = glGetError();
            if (error == GL_NO_ERROR) return ordinary;
            ordinary.free();
            if (error != GL_OUT_OF_MEMORY || !caps.sparseBuffer) {
                throw new IllegalStateException("Failed to allocate " + capacity + " geometry bytes, GL error " + error);
            }
            Logger.warn("Insufficient contiguous GPU memory. Trying sparse geometry storage.");
        }
        var sparse = new GlBuffer(capacity, GL_SPARSE_STORAGE_BIT_ARB);
        int error = glGetError();
        if (error == GL_NO_ERROR) return sparse;
        sparse.free();
        throw new IllegalStateException("Failed to allocate " + capacity + " sparse geometry bytes, GL error " + error);
    }

    private long sparseCommitment = 0;//Tracks the current range of the allocated sparse buffer
    // maxElementAccess is the exclusive end of the highest upload, in 8-byte quads.
    static long sparseEnd(long required, long capacity, int page) {
        if (page <= 0 || required < 0 || required > capacity) {
            throw new IllegalArgumentException("Invalid sparse geometry request " + required + " / " + capacity);
        }
        if (required == 0) return 0;
        long rounded = me.cortex.voxy.client.core.rendering.util.AbstractUploadStream.alignUp(required, page);
        long extra = me.cortex.voxy.client.core.rendering.util.AbstractUploadStream.alignUp(64L << 20, page);
        // The last commitment can end at the exact buffer size, including a partial page.
        return Math.min(capacity, Math.addExact(rounded, extra));
    }

    @Override
    public void ensureAccessable(int maxElementAccess) {
        if (!this.geometryBuffer.isSparse()) return;
        long required = Integer.toUnsignedLong(maxElementAccess) * 8L;
        if (required <= this.sparseCommitment) return;
        long end = sparseEnd(required, this.geometryBuffer.size(), glGetInteger(GL_SPARSE_BUFFER_PAGE_SIZE_ARB));
        changeCommitment(this.sparseCommitment, end - this.sparseCommitment, true);
        this.sparseCommitment = end;
    }

    // A pending error belongs to earlier commands. Report it separately instead of
    // treating a successful page commitment as a failed geometry upload.
    static void drainPriorErrors(java.util.function.IntSupplier read, java.util.function.IntConsumer report) {
        for (int i = 0; i < 16; i++) {
            int error = read.getAsInt();
            if (error == GL_NO_ERROR) return;
            report.accept(error);
        }
        throw new IllegalStateException("GL error state did not clear before geometry operation");
    }

    private void changeCommitment(long start, long bytes, boolean commit) {
        drainPriorErrors(org.lwjgl.opengl.GL11C::glGetError,
                error -> Logger.warn("Pre-existing GL error before sparse page operation: " + error));
        int previous = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        try {
            glBindBuffer(GL_ARRAY_BUFFER, this.geometryBuffer.id);
            glBufferPageCommitmentARB(GL_ARRAY_BUFFER, start, bytes, commit);
            int error = glGetError();
            if (error != GL_NO_ERROR) {
                String reason = "GL sparse page operation failed at " + start + " for " + bytes + " bytes, GL error " + error;
                if (commit) throw new IllegalStateException(reason);
                Logger.warn(reason);
            }
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, previous);
        }
    }

    public GlBuffer getGeometryBuffer() {
        return this.geometryBuffer;
    }

    @Override
    public me.cortex.voxy.client.core.rendering.util.IDeviceBuffer geometryBufferHandle() {
        return this.geometryBuffer;
    }

    @Override
    public me.cortex.voxy.client.core.rendering.util.IDeviceBuffer metadataBufferHandle() {
        return this.sectionMetadataBuffer;
    }

    public GlBuffer getMetadataBuffer() {
        return this.sectionMetadataBuffer;
    }

    @Override
    public int getSectionCount() {
        return this.currentSectionCount;
    }

    public void setSectionCount(int count) {
        this.currentSectionCount = count;
    }

    public int getMaxSectionCount() {
        return this.maxSectionCount;
    }

    public long getGeometryCapacityBytes() {//In bytes
        return this.geometryBuffer.size();
    }

    @Override
    public void free() {
        this.sectionMetadataBuffer.free();

        // Driver memory counters cannot resolve suballocation reuse reliably.
        // Poll only when this object owns a substantial committed store.
        long committed = this.geometryBuffer.isSparse() ? this.sparseCommitment : this.geometryBuffer.size();
        boolean observeRelease = !this.isExternalGeometryBuffer && committed >= (1L << 20)
                && Capabilities.INSTANCE.canQueryGpuMemory;
        long gpuMemory = 0;
        if (observeRelease) {
            glFinish();
            gpuMemory = Capabilities.INSTANCE.getFreeDedicatedGpuMemory();
        }
        if (this.sparseCommitment != 0) changeCommitment(0, this.sparseCommitment, false);

        glFinish();

        if (!this.isExternalGeometryBuffer) {
            this.geometryBuffer.free();
            glFinish();
            if (observeRelease) {
                long releaseSize = (long) (committed * 0.75);
                if (Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - gpuMemory <= releaseSize) {
                    Logger.info("Attempting to wait for gpu memory to release");
                    long start = System.nanoTime();
                    while (System.nanoTime() - start < 400_000_000L) {
                        glFinish();
                        if (Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - gpuMemory > releaseSize) break;
                    }
                    if (Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - gpuMemory <= releaseSize) {
                        Logger.warn("Failed to wait for gpu memory to be freed, this could indicate an issue with the driver");
                    }
                }
            }
        }
    }

    @Override
    public long getMaxCapacity() {
        return this.geometryBuffer.size();
    }
}
