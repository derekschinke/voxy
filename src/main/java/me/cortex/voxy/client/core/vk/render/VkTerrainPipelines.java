package me.cortex.voxy.client.core.vk.render;

import java.util.List;
import java.util.function.Consumer;

/** All graphics pipelines invalidated together by a pack, format or lighting change. */
final class VkTerrainPipelines<P> {
    // Pipeline rendering formats must match the actual attachment list, including order.
    // Never cache an Iris image or view. A resize can replace either attachment set.
    record Formats(List<Integer> solid, List<Integer> blended) {
        Formats {
            solid = List.copyOf(solid);
            blended = List.copyOf(blended);
        }
    }

    record Key(int color, int depth, String skipBound, boolean smoothLighting, Formats formats) {}

    private final Consumer<P> dispose;
    private Key key;
    P opaque, temporal, irisTranslucent, flatWater;
    // Default water order. Other translucent faces use the common other pass in front.
    P fluidDepth, otherBehindWater, fluidNearest, other, otherDepth;
    // Alternate orders with separate or combined depth writes.
    P fluid, depth, fluidWritingDepth, otherWritingDepth;

    VkTerrainPipelines(Consumer<P> dispose) {
        this.dispose = dispose;
    }

    boolean matches(Key requested) {
        return key != null && key.equals(requested);
    }

    void rebuild(Key requested, Runnable build) {
        clear();
        try {
            build.run();
            key = requested;
        } catch (RuntimeException | Error failure) {
            // A pack can fail after opaque creation but before either translucent
            // path exists. The late fallback can request identical formats.
            clear();
            throw failure;
        }
    }

    void clear() {
        key = null;
        opaque = release(opaque);
        temporal = release(temporal);
        irisTranslucent = release(irisTranslucent);
        flatWater = release(flatWater);
        fluidDepth = release(fluidDepth);
        otherBehindWater = release(otherBehindWater);
        fluidNearest = release(fluidNearest);
        other = release(other);
        otherDepth = release(otherDepth);
        fluid = release(fluid);
        depth = release(depth);
        fluidWritingDepth = release(fluidWritingDepth);
        otherWritingDepth = release(otherWritingDepth);
    }

    private P release(P pipeline) {
        if (pipeline != null) dispose.accept(pipeline);
        return null;
    }
}
