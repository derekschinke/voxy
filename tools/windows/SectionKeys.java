import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.SaveLoadSystem3;

/** Compare the packaged implementation with arithmetic extracted from both Git references. */
public final class SectionKeys {
    public static void main(String[] args) {
        int old = 0, modern = 0;
        int[] points = {-8388608, -8388607, -32767, -1, 0, 1, 32767, 8388606, 8388607};
        for (int level = 0; level <= 4; level++) {
            for (int y = -2048; y <= 2047; y++) {
                for (int x : points) for (int z : points) {
                    long key = WorldEngine.getWorldSectionId(level, x, y, z);
                    if (New.getWorldSectionId(level, x, y, z) != key ||
                            WorldEngine.getX(key) != New.getX(key) || WorldEngine.getY(key) != New.getY(key) ||
                            WorldEngine.getZ(key) != New.getZ(key) || WorldEngine.getLevel(key) != New.getLevel(key))
                        throw new AssertionError("New layout " + key);
                    modern++;
                    long legacy = SaveLoadSystem3.legacyKey(key);
                    if (SaveLoadSystem3.fromLegacyKey(legacy) != key) throw new AssertionError("Lost bits");
                    if ((byte)y == y) {
                        if (Old.getWorldSectionId(level, x, y, z) != legacy || Old.getY(legacy) != y ||
                                Old.getX(legacy) != x || Old.getZ(legacy) != z || Old.getLevel(legacy) != level)
                            throw new AssertionError("Legacy layout " + legacy);
                        old++;
                    }
                }
            }
        }
        System.out.println("PASS " + modern + " 26.4 keys and " + old + " 26.3 storage keys");
    }
}
