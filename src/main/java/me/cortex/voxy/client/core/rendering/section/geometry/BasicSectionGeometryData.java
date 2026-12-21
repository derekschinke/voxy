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
        this.sectionMetadataBuffer = new GlBuffer((long) maxSectionCount * SECTION_METADATA_SIZE);
        //8 Cause a quad is 8 bytes
        if ((geometryBuffer.size()%8)!=0) {
            throw new IllegalStateException();
        }
        this.geometryBuffer = geometryBuffer;
        this.isExternalGeometryBuffer = true;
    }

    public BasicSectionGeometryData(int maxSectionCount, long geometryCapacity) {
        this.isExternalGeometryBuffer = false;
        this.maxSectionCount = maxSectionCount;
        this.sectionMetadataBuffer = new GlBuffer((long) maxSectionCount * SECTION_METADATA_SIZE);
        //8 Cause a quad is 8 bytes
        if ((geometryCapacity%8)!=0) {
            throw new IllegalStateException();
        }
        long start = System.currentTimeMillis();
        String msg = "Creating and zeroing " + (geometryCapacity/(1024*1024)) + "MB geometry buffer";
        if (Capabilities.INSTANCE.canQueryGpuMemory) {
            msg += " driver states " + (Capabilities.INSTANCE.getFreeDedicatedGpuMemory()/(1024*1024)) + "MB of free memory";
        }
        Logger.info(msg);
        Logger.info("if your game crashes/exits here without any other log message, try manually decreasing the geometry capacity");
        glGetError();//Clear any errors
        GlBuffer buffer = null;
        if (!(Capabilities.INSTANCE.isNvidia&&ThreadUtils.isWindows&&Capabilities.INSTANCE.sparseBuffer)) {//This hack makes it so it doesnt crash on renderdoc
            buffer = new GlBuffer(geometryCapacity, false);//Only do this if we are not on nvidia
            //TODO: FIXME: TEST, see if the issue is that we are trying to zero the entire buffer, try only zeroing increments
            // or dont zero it at all
        } else {
            Logger.info("Running on nvidia, using workaround sparse buffer allocation");
        }
        int error = glGetError();
        if (error != GL_NO_ERROR || buffer == null) {
            if ((buffer == null || error == GL_OUT_OF_MEMORY) && Capabilities.INSTANCE.sparseBuffer) {
                if (buffer != null) {
                    Logger.error("Failed to allocate geometry buffer, attempting workaround with sparse buffers");
                    buffer.free();
                }
                buffer = new GlBuffer(geometryCapacity, GL_SPARSE_STORAGE_BIT_ARB);
                //buffer.zero();
                error = glGetError();
                if (error != GL_NO_ERROR) {
                    buffer.free();
                    throw new IllegalStateException("Unable to allocate geometry buffer using workaround, got gl error " + error);
                }
            } else {
                throw new IllegalStateException("Unable to allocate geometry buffer, got gl error " + error);
            }
        }
        this.geometryBuffer = buffer;
        long delta = System.currentTimeMillis() - start;
        Logger.info("Successfully allocated the geometry buffer in " + delta + "ms");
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
        throw new IllegalStateException("GL error state did not clear before sparse page operation");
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

        long gpuMemory = 0;
        if (Capabilities.INSTANCE.canQueryGpuMemory) {
            glFinish();
            gpuMemory = Capabilities.INSTANCE.getFreeDedicatedGpuMemory();
        }
        if (this.sparseCommitment != 0) changeCommitment(0, this.sparseCommitment, false);

        glFinish();

        if (!this.isExternalGeometryBuffer) {
            this.geometryBuffer.free();
            glFinish();
            if (Capabilities.INSTANCE.canQueryGpuMemory) {
                long releaseSize = (long) (this.geometryBuffer.size() * 0.75);//if gpu memory usage drops by 75% of the expected value assume we freed it
                if (this.geometryBuffer.isSparse()) {//If we are using sparse buffers, use the commited size instead
                    releaseSize = (long) (this.sparseCommitment * 0.75);
                }
                if (Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - gpuMemory <= releaseSize) {
                    Logger.info("Attempting to wait for gpu memory to release");
                    long start = System.currentTimeMillis();

                    long TIMEOUT = 400;

                    while (System.currentTimeMillis() - start < TIMEOUT) {//Wait up to 2.5 seconds for memory to release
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
