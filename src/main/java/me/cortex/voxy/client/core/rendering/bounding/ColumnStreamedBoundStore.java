package me.cortex.voxy.client.core.rendering.bounding;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.lwjgl.system.MemoryUtil;

import java.util.function.LongFunction;

/** Capture bounds include all ready Sodium columns, even outside the previous visibility list. */
public class ColumnStreamedBoundStore implements IBoundStore {
    private final LongFunction<IDeviceBuffer> allocator;
    private IDeviceBuffer chunkPosBuffer;
    private int count;

    public ColumnStreamedBoundStore() {
        this(GlBuffer::new);
    }

    public ColumnStreamedBoundStore(LongFunction<IDeviceBuffer> allocator) {
        this.allocator = allocator;
    }

    @Override
    public void preRender(Viewport<?> viewport) {
        float distance = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16;
        count = 0;
        var tracker = ChunkTrackerHolder.get(Minecraft.getInstance().level);
        if (tracker == null) return;
        int y = (int) Math.floor(viewport.cameraY);
        float fraction = (float) (viewport.cameraY - y);
        int first = y >> 4;
        int last = first;
        while (testYPos(y, fraction, first, distance)) first--;
        while (testYPos(y, fraction, last, distance)) last++;
        // Match the desktop bounds, which exclude both partially visible end sections.
        first += 2;
        last -= 2;
        if (last < first) return;
        var columns = tracker.getReadyChunks();
        count = Math.multiplyExact(columns.size(), last - first + 1);
        if (count == 0) return;
        long bytes = 8L * count;
        if (chunkPosBuffer == null || chunkPosBuffer.sizeBytes() < bytes) {
            var replacement = allocator.apply(bytes);
            if (chunkPosBuffer != null) chunkPosBuffer.free();
            chunkPosBuffer = replacement;
        }
        var stream = AbstractUploadStream.INSTANCE();
        long address = stream.upload(chunkPosBuffer, 0, bytes);
        var iter = columns.longIterator();
        while (iter.hasNext()) {
            long column = iter.nextLong();
            for (int cy = first; cy <= last; cy++) {
                putPos(address, SectionPos.asLong(ChunkPos.getX(column), cy, ChunkPos.getZ(column)));
                address += 8;
            }
        }
        stream.commit();
    }

    private static void putPos(long ptr, long pos) {
        pos = IBoundStore.transformBeforeStore(pos);
        MemoryUtil.memPutInt(ptr, (int)(pos&0xFFFFFFFFL)); ptr += 4;
        MemoryUtil.memPutInt(ptr, (int)((pos>>>32)&0xFFFFFFFFL));
    }

    public void free() {
        if (chunkPosBuffer != null) chunkPosBuffer.free();
    }


    private static boolean testYPos(int by, float fy, int cy, float d) {
        int ry =  cy*16-by;
        float dy = (float)nearestToZero(ry - 1, ry + 17) - fy;
        return Math.abs(dy) < d;
    }

    private static int nearestToZero(int min, int max) {
        int clamped = 0;
        if (min > 0) {
            clamped = min;
        }

        if (max < 0) {
            clamped = max;
        }

        return clamped;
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
        return this.count;
    }
}
