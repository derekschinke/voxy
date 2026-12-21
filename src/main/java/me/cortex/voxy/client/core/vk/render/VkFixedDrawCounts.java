package me.cortex.voxy.client.core.vk.render;

/**
 * Command bounds for devices without drawIndirectCount. Each viewport owns its command
 * buffer and readbacks. Until the exact counts for this buffer arrive, include every
 * possible command from cmdgen.comp. The unused slots are zero-filled by buildDrawCalls.
 */
final class VkFixedDrawCounts {
    private long generation;
    private int opaque, translucent, temporal;

    long begin(int sections, boolean waterInOpaque) {
        if (sections < 0) throw new IllegalArgumentException("Negative section count");
        // cmdgen emits at most six directions, one double-sided command and an
        // optional opaque copy of water. That copy has no temporal command.
        opaque = bounded((waterInOpaque ? 8L : 7L) * sections, VkViewport.OPAQUE_DRAW_COUNT);
        translucent = bounded(sections, VkViewport.TRANSLUCENT_DRAW_COUNT);
        temporal = bounded(7L * sections, VkViewport.TEMPORAL_DRAW_COUNT);
        return ++generation;
    }

    void accept(long recordedGeneration, int opaque, int translucent, int temporal) {
        if (recordedGeneration != generation) return;
        // Commands are unsigned. An out-of-range value must not wrap to an empty draw.
        this.opaque = bounded(Integer.toUnsignedLong(opaque), VkViewport.OPAQUE_DRAW_COUNT);
        this.translucent = bounded(Integer.toUnsignedLong(translucent), VkViewport.TRANSLUCENT_DRAW_COUNT);
        this.temporal = bounded(Integer.toUnsignedLong(temporal), VkViewport.TEMPORAL_DRAW_COUNT);
    }

    private static int bounded(long count, int capacity) {
        return (int) Math.min(count, capacity);
    }

    int opaque() { return opaque; }
    int translucent() { return translucent; }
    int temporal() { return temporal; }
}
