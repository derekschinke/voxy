package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;

import java.util.Arrays;
import java.util.function.IntUnaryOperator;

/**
 * One RGBA32UI header per model surface plus two texels for a baked quad.
 * The worker appends immutable entries. The render thread uploads the new range
 * before drawing a batch, leaving the per-instance record at five words.
 */
final class Gl41ModelTable implements AutoCloseable {
    private final Gl41LookupTexture lookup = new Gl41LookupTexture(1, true);
    private final IntArrayList words = new IntArrayList();
    private final int limit;
    private boolean exhausted;
    private int uploaded;
    private IntUnaryOperator materials = id -> 0;

    Gl41ModelTable(int deviceLimit) {
        limit = Math.min(Gl41LookupTexture.MAX_TEXELS, deviceLimit);
    }

    // Iris can replace its material map without replacing the world or its meshes.
    // Rewrite only headers. Newly queued models see the same mapping under this lock.
    synchronized void remap(IntUnaryOperator next) {
        for (int i = 0; i < words.size();) {
            words.set(i + 1, next.applyAsInt(words.getInt(i)));
            int flags = words.getInt(i + 2);
            i += (flags & 16) != 0 ? 96 : (flags & 2) != 0 ? 12 : 4;
        }
        materials = next;
        uploaded = 0;
    }

    synchronized int append(int model, boolean translucent, BakedQuad quad) {
        int slot = words.size() / 4;
        if (slot + (quad == null ? 1 : 3) > limit) {
            if (!exhausted) {
                exhausted = true;
                Logger.warn("Voxy GL 4.1 model table reached " + limit
                        + " texels. Further surfaces use their sprite without custom shape or Iris material.");
            }
            return Integer.MIN_VALUE | (translucent ? 1 << 30 : 0) | (model & 0x3fffffff);
        }
        int material = materials.applyAsInt(model);
        words.add(model);
        words.add(material);
        words.add((translucent ? 1 : 0) | (quad == null ? 0 : 2));
        words.add(0);
        if (quad != null) {
            // Baked quads walk the perimeter. A triangle strip swaps the last two vertices.
            for (int i = 0; i < 4; i++) {
                var p = quad.position(i ^ (i >> 1));
                words.add(component(p.x()) | (component(p.y()) << 10) | (component(p.z()) << 20));
            }
            for (int i = 0; i < 4; i++) {
                long uv = quad.packedUV(i ^ (i >> 1));
                words.add(uv(UVPair.unpackU(uv), UVPair.unpackV(uv)));
            }
        }
        return slot;
    }

    // Two immutable copies of the exact geometry headers followed by
    // 8x8, 4x4 and 2x2 colors. Remapping must skip the 84 color words.
    synchronized int appendPair(int a, int b, int[] mips) {
        int slot = words.size() / 4;
        if (slot + 27 > limit || a < 0 || b < 0 || mips.length != 84) return -1;
        for (int index : new int[]{a, b}) {
            if (index + 3 > slot || words.getInt(index * 4 + 2) != 2) return -1;
        }
        for (int i = 0; i < 2; i++) {
            int index = (i == 0 ? a : b) * 4;
            for (int j = 0; j < 12; j++) words.add(words.getInt(index + j));
            words.set(words.size() - 9, slot + 6);
        }
        words.set(words.size() - 10, 2 | 16);
        words.addElements(words.size(), mips);
        return slot;
    }

    static int uv(float u, float v) {
        return Math.clamp(Math.round(u * 65535f), 0, 65535) | (Math.clamp(Math.round(v * 65535f), 0, 65535) << 16);
    }

    // 1/256 of a block, covering Minecraft's extended model range [-1, 2].
    static int component(float value) {
        return Math.clamp(Math.round(value * 256f) + 256, 0, 1023);
    }

    // Upload the dirty suffix starting with the first affected row. This
    // copies at most 1023 extra texels and also handles a quad crossing rows.
    private int firstDirtyWord() {
        int stride = 4 * Gl41LookupTexture.WIDTH;
        return words.size() > lookup.capacityWords() ? 0 : uploaded / stride * stride;
    }

    synchronized int[] pendingWords() {
        if (uploaded == words.size()) return null;
        return Arrays.copyOfRange(words.elements(), firstDirtyWord(), words.size());
    }

    void bind() {
        int start;
        int[] delta;
        synchronized (this) {
            start = firstDirtyWord();
            delta = pendingWords();
        }
        // The worker can append more entries while GL consumes the snapshot.
        lookup.bind(start, delta);
        if (delta != null) uploaded = start + delta.length;
    }

    int unit() { return lookup.unit(); }
    long gpuBytes() { return (long) lookup.capacityWords() * Integer.BYTES; }
    void unbind() { lookup.unbind(); }

    @Override
    public void close() {
        lookup.close();
        uploaded = 0;
    }
}
