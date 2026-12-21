package me.cortex.voxy.common.voxelization;

import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

public final class BiomeSamplingTest {
    public static void main(String[] args) {
        var registry = new IdMapper<Integer>();
        for (int i = 0; i < 16; i++) registry.add(i);
        var finalBiomes = Strategy.createForBiomes(registry);
        var noiseBiomes = Strategy.createForNoiseBiomes(registry);
        check(finalBiomes.entryCount() == 4096 && noiseBiomes.entryCount() == 64, "Unexpected biome strategy");
        checkPalette(new PalettedContainer<>(0, finalBiomes), 16);
        checkPalette(new PalettedContainer<>(0, noiseBiomes), 4);
    }

    private static void checkPalette(PalettedContainer<Integer> palette, int side) {
        int[] result = new int[4096];
        WorldConversionFactory.mapBiomes(palette, biome -> biome + 17, result);
        for (int id : result) check(id == 17, "Single biome");
        for (int y = 0; y < side; y++) {
            for (int z = 0; z < side; z++) {
                for (int x = 0; x < side; x++) {
                    palette.set(x, y, z, (x + 3*y + 5*z) & 15);
                }
            }
        }
        WorldConversionFactory.mapBiomes(palette, biome -> biome + 17, result);
        int differences = 0;
        for (int i = 0; i < result.length; i++) {
            int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
            int stride = 16 / side;
            int expected = palette.get(x / stride, y / stride, z / stride) + 17;
            check(expected == result[i], "Wrong biome for block " + i);
            if (expected != palette.get(x / 4, y / 4, z / 4) + 17) differences++;
        }
        check((differences == 0) == (side == 4), "Unexpected legacy difference");
        System.out.println("Palette side " + side + ", legacy mismatches " + differences + "/4096, corrected 0");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
