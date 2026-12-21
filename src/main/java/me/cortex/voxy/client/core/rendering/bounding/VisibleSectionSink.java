package me.cortex.voxy.client.core.rendering.bounding;

/** Render-thread events shared by the streamed GPU bounds and 4.1 CPU coverage map. */
public interface VisibleSectionSink {
    void reset();
    void put(long section);
    void removeColumn(int x, int z);
}
