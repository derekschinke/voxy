package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/** Feed identical face images to the real bakery's deduplication key. */
public final class ModelIdentityTest {
    private static ModelFactory.ModelEntry key(int material, int emission, int flags, int sides, int colour) {
        var faces = new ColourDepthTextureData[6];
        for (int i = 0; i < 6; i++) {
            faces[i] = new ColourDepthTextureData(new int[]{0xff000000 | i}, new int[]{1}, 1, 1);
        }
        var traits = new ModelFactory.Material(material, emission,
                (flags & 1) == 0 ? ChunkSectionLayer.SOLID : ChunkSectionLayer.TRANSLUCENT,
                (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0, (flags & 16) != 0,
                (flags & 32) != 0, (flags & 64) != 0, (flags & 128) != 0, (flags & 256) != 0,
                (flags & 512) != 0, sides, (flags & 1024) != 0, null, null,
                (flags & 2048) != 0 ? 0.1f : 0.5f, (flags & 4096) != 0 ? 0.25f : 0f);
        return new ModelFactory.ModelEntry(faces, -1, colour, traits);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) {
        var map = new Object2IntOpenHashMap<ModelFactory.ModelEntry>();
        for (int flags = 0; flags < 8192; flags++) {
            map.put(key(0, 0, flags, 0, -1), flags);
        }
        check(map.size() == 8192);
        for (int flags = 0; flags < 8192; flags++) {
            check(map.containsKey(key(0, 0, flags, 0, -1)));
            check(map.getInt(key(0, 0, flags, 0, -1)) == flags);
        }
        check(!map.containsKey(key(42, 0, 0, 0, -1)));
        check(!map.containsKey(key(0, 15, 0, 0, -1)));
        check(!map.containsKey(key(0, 0, 0, 1, -1)));
        check(!map.containsKey(key(0, 0, 0, 0, 42)));
        IModelStore.checkColourCapacity(2048, 512);
        for (int n : new int[]{2049, Integer.MAX_VALUE}) {
            try {
                IModelStore.checkColourCapacity(n, 512);
                throw new AssertionError("Accepted oversized biome table");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Model colour table"));
            }
        }
        System.out.println("PASS 8192 material variants, equal projections, distinct pack IDs, light, tint and culling, biome table bounds");
    }
}
