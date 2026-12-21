package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.rendering.building.FlatWaterQuads;
import me.cortex.voxy.client.core.rendering.section.geometry.IBasicGeometryData;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.common.Logger;

//Pure-VK geometry store: the quad geometry buffer + per-section metadata as
// plain device-local VkBuffers (no sparse tricks — Vulkan allocation succeeds
// or fails up front; on failure we halve the capacity and retry).
public class VkSectionGeometryData implements IBasicGeometryData {
    private final VkBuffer sectionMetadataBuffer;
    private final VkBuffer geometryBuffer;
    private final int maxSectionCount;
    private int currentSectionCount;
    private long revision;

    long revision() {
        return this.revision;
    }
    private final FlatWaterQuads flatWater = FlatWaterQuads.enabled() ? new FlatWaterQuads() : null;

    @Override
    public FlatWaterQuads flatWater() {
        return this.flatWater;
    }

    public VkSectionGeometryData(VkFrameCtx ctx, int maxSectionCount, long geometryCapacity) {
        this.maxSectionCount = maxSectionCount;
        if ((geometryCapacity % 8) != 0) throw new IllegalStateException();
        this.sectionMetadataBuffer = new VkBuffer(ctx, (long) maxSectionCount * SECTION_METADATA_SIZE);
        VkBuffer buffer = null;
        long capacity = geometryCapacity;
        try {
            while (buffer == null) {
                try {
                    Logger.info("Allocating " + (capacity / (1024 * 1024)) + "MB VK geometry buffer");
                    buffer = new VkBuffer(ctx, capacity);
                } catch (RuntimeException e) {
                    if (capacity <= (256L << 20)) throw e;
                    capacity = Math.max(256L << 20, capacity / 2);
                    Logger.warn("VK geometry allocation failed, retrying with " + (capacity / (1024 * 1024)) + "MB", e);
                }
            }
            this.geometryBuffer = buffer;
            //Match the GL path's zeroed geometry buffer
            this.geometryBuffer.zero();
            this.sectionMetadataBuffer.zero();
            ctx.flushImmediate();
        } catch (RuntimeException | Error failure) {
            if (buffer != null) buffer.free();
            this.sectionMetadataBuffer.free();
            throw failure;
        }
    }

    @Override
    public IDeviceBuffer geometryBufferHandle() {
        return this.geometryBuffer;
    }

    @Override
    public IDeviceBuffer metadataBufferHandle() {
        return this.sectionMetadataBuffer;
    }

    public VkBuffer geometryBuffer() {
        return this.geometryBuffer;
    }

    public VkBuffer metadataBuffer() {
        return this.sectionMetadataBuffer;
    }

    @Override
    public void ensureAccessable(int maxElementAccess) {
        // AsyncNodeManager calls this immediately before every geometry upload.
        // A replacement can reuse the same quad offset without changing section count.
        this.revision++;
    }

    @Override
    public int getSectionCount() {
        return this.currentSectionCount;
    }

    @Override
    public void setSectionCount(int count) {
        if (this.currentSectionCount != count) this.revision++;
        this.currentSectionCount = count;
    }

    @Override
    public int getMaxSectionCount() {
        return this.maxSectionCount;
    }

    @Override
    public long getGeometryCapacityBytes() {
        return this.geometryBuffer.size();
    }

    @Override
    public long getMaxCapacity() {
        return this.geometryBuffer.size();
    }

    @Override
    public void free() {
        if (this.flatWater != null) this.flatWater.clear();
        this.sectionMetadataBuffer.free();
        this.geometryBuffer.free();
    }
}
