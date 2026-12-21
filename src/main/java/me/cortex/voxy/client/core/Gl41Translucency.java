package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.resources.model.geometry.BakedQuad;

import java.util.Arrays;

/** Stable plane order matching the shared mesh builder's Z, X, Y direction groups. */
final class Gl41Translucency {
    private static final int[] ORDER = {2, 3, 4, 5, 0, 1};
    private static final int STEPS = 8;
    private final int[] offsets = new int[6 * 32 * STEPS];
    private final IntArrayList keys = new IntArrayList();

    static int plane(BakedQuad quad) {
        if (quad == null) return -1;
        int axis = switch (quad.direction().getAxis()) {
            case X -> 0; case Y -> 1; case Z -> 2;
        };
        float sum = 0;
        for (int i = 0; i < 4; i++) sum += quad.position(i).get(axis);
        return Math.clamp((int) (sum * (STEPS / 4f)), 0, STEPS - 1);
    }

    long scratchBytes() { return (long) (offsets.length + keys.elements().length) * Integer.BYTES; }

    void clear() {
        keys.clear();
        Arrays.fill(offsets, 0);
    }

    void add(int index, int direction, int plane) {
        if (direction >= 6) direction = 3;
        int layer = (index >> Gl41SectionEdges.SHIFTS[direction / 2]) & 31;
        boolean positive = (direction & 1) != 0;
        if (plane < 0) plane = positive ? STEPS - 1 : 0;
        int step = layer * STEPS + plane;
        int key = ORDER[direction] * 32 * STEPS + (positive ? step : 32 * STEPS - 1 - step);
        keys.add(key);
        offsets[key]++;
    }

    int[] combine(IntArrayList opaque, IntArrayList translucent) {
        if (translucent.isEmpty()) return opaque.toIntArray();
        int words = Gl41TerrainMesh.WORDS;
        if (keys.size() * words != translucent.size()) throw new IllegalStateException("Incorrect translucent face count");
        int[] result = new int[Math.addExact(opaque.size(), translucent.size())];
        opaque.getElements(0, result, 0, opaque.size());
        int start = opaque.size();
        for (int key = 0; key < offsets.length; key++) {
            int count = offsets[key];
            offsets[key] = start;
            start += count * words;
        }
        for (int i = 0; i < keys.size(); i++) {
            int key = keys.getInt(i);
            translucent.getElements(i * words, result, offsets[key], words);
            offsets[key] += words;
        }
        return result;
    }
}
