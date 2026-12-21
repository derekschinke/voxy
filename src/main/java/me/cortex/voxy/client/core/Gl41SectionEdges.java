package me.cortex.voxy.client.core;

import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.function.LongConsumer;

/** Six one-cell border planes stored after the ordinary x-z-y section snapshot. */
final class Gl41SectionEdges {
    static final int VOLUME = WorldSection.SECTION_VOLUME;
    static final int SIZE = VOLUME + 6 * 1024;
    static final int[] SHIFTS = {0, 10, 5};
    // Mesh directions are X Y Z. WorldUpdater emits boundary flags in Y X Z order.
    private static final int[] UPDATE_BITS = {4, 8, 1, 2, 16, 32};

    private Gl41SectionEdges() {}

    static long adjacent(long key, int face) {
        int step = (face & 1) == 0 ? -1 : 1;
        return WorldEngine.getWorldSectionId(WorldEngine.getLevel(key),
                WorldEngine.getX(key) + (face < 2 ? step : 0),
                WorldEngine.getY(key) + (face / 2 == 1 ? step : 0),
                WorldEngine.getZ(key) + (face >= 4 ? step : 0));
    }

    static void changed(long key, int mask, LongConsumer dirty) {
        dirty.accept(key);
        for (int side = 0; side < 6; side++) {
            if ((mask & UPDATE_BITS[side]) != 0) dirty.accept(adjacent(key, side));
        }
    }

    static int neighbor(int center, int side) {
        int axis = side / 2;
        int shift = SHIFTS[axis];
        boolean positive = (side & 1) != 0;
        if (((center >> shift) & 31) != (positive ? 31 : 0)) {
            return center + ((positive ? 1 : -1) << shift);
        }
        int a = (center >> SHIFTS[(axis + 1) % 3]) & 31;
        int b = (center >> SHIFTS[(axis + 2) % 3]) & 31;
        return VOLUME + (side << 10) + (b << 5) + a;
    }

    static int sourceIndex(int side, int cell) {
        int axis = side / 2;
        int edge = (side & 1) == 0 ? 31 : 0;
        return (edge << SHIFTS[axis]) | ((cell & 31) << SHIFTS[(axis + 1) % 3])
                | ((cell >> 5) << SHIFTS[(axis + 2) % 3]);
    }

    // Corner lighting can walk along a copied plane, but never into a diagonal section we didn't read.
    static int offset(int index, int axis, boolean positive) {
        if (index < VOLUME) return neighbor(index, axis * 2 + (positive ? 1 : 0));
        int normal = (index - VOLUME) >> 11;
        if (axis == normal) return index;
        int shift = axis == (normal + 1) % 3 ? 0 : 5;
        if (((index >> shift) & 31) == (positive ? 31 : 0)) return index;
        return index + ((positive ? 1 : -1) << shift);
    }
}
