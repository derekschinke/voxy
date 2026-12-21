package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;

//Backend-neutral contract of the GPU node cleaner (GL NodeCleaner / VkNodeCleaner).
public interface INodeCleaner {
    // Begin before the uploader's 50 MB reserve, including on the minimum 128 MiB device.
    static boolean needsEviction(long capacity, long used) {
        return capacity - used < Math.min(256_000_000L, capacity / 2);
    }

    void tick(IDeviceBuffer nodeDataBuffer);

    void updateIds(IntOpenHashSet collection);

    void free();
}
