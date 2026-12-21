package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.IntFunction;

/** Optional Vulkan ocean overlay. Each renderer owns only its resident geometry. */
public final class FlatWaterQuads {
    public static final int QUADS_PER_SECTION = 4;
    public static final int CELLS = 16;
    public static final int ENTRY_BYTES = 24;
    public static final float SEA_LEVEL = 63.0f;
    static final int MAX_COLUMNS = 200_000 / QUADS_PER_SECTION;
    public static final int MAX_BYTES = MAX_COLUMNS * QUADS_PER_SECTION * ENTRY_BYTES;

    // Different vertical sections in one column produce the same four sea-level quads.
    private final Long2IntOpenHashMap columns = new Long2IntOpenHashMap();
    private boolean warned;

    public static boolean enabled() {
        return Boolean.getBoolean("voxy.flatWaterPass")
                && Boolean.parseBoolean(System.getProperty("voxy.flatWater", "true"));
    }

    private static long column(long position) {
        return WorldEngine.getWorldSectionId(WorldEngine.getLevel(position),
                WorldEngine.getX(position), 0, WorldEngine.getZ(position));
    }

    /** Called once on admission to the geometry store, including geometry cache hits. */
    public synchronized boolean retain(long position) {
        if (WorldEngine.getLevel(position) == 0) return false;
        long key = column(position);
        if (columns.size() == MAX_COLUMNS && !columns.containsKey(key)) {
            if (!warned) {
                Logger.warn("Flat ocean overlay reached its " + MAX_COLUMNS
                        + " column limit. Additional columns will use ordinary fluid geometry.");
                warned = true;
            }
            return false;
        }
        columns.addTo(key, 1);
        return true;
    }

    /** Only successfully retained sections participate in removal. */
    public synchronized void release(long position) {
        long key = column(position);
        int refs = columns.get(key);
        if (refs == 0) throw new IllegalStateException("Unmatched ocean release " + WorldEngine.pprintPos(position));
        if (refs == 1) columns.remove(key);
        else columns.put(key, refs - 1);
    }

    public synchronized void clear() {
        columns.clear();
        columns.trim();
        warned = false;
    }

    public synchronized int byteSize() {
        return columns.size() * QUADS_PER_SECTION * ENTRY_BYTES;
    }

    /**
     * Reserve and fill the exact staging range in one transaction with the geometry thread.
     * No second copy of the payload is retained. Returns the instance count for this draw.
     */
    public synchronized int writeTo(int cameraX, int cameraY, int cameraZ, IntFunction<ByteBuffer> reserve) {
        int bytes = byteSize();
        if (bytes == 0) return 0;
        var target = reserve.apply(bytes).order(ByteOrder.nativeOrder());
        if (target.remaining() < bytes) throw new IllegalArgumentException("Short flat ocean staging buffer");
        var keys = columns.keySet().iterator();
        while (keys.hasNext()) {
            long position = keys.nextLong();
            int level = WorldEngine.getLevel(position);
            // The terrain MVP already contains the camera's offset within its section.
            // Subtract the whole section in integer space before converting to float.
            int originX = ((WorldEngine.getX(position) << level) - cameraX) << 5;
            int originZ = ((WorldEngine.getZ(position) << level) - cameraZ) << 5;
            for (int quad = 0; quad < QUADS_PER_SECTION; quad++) {
                target.putInt(originX).putInt(originZ).putInt(1 << level)
                        .putInt((level << 2) | quad).putFloat(SEA_LEVEL - (cameraY << 5)).putInt(0);
            }
        }
        return bytes / ENTRY_BYTES;
    }
}
