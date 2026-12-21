package me.cortex.voxy.common.voxelization;

import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.world.other.Mapper;
import net.caffeinemc.mods.lithium.common.world.chunk.LithiumHashPalette;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;

public final class PaletteConversionTest {
    private PaletteConversionTest() {}

    public static void run(PalettedContainerFactory factory) {
        var states = new ArrayList<BlockState>();
        states.add(Blocks.AIR.defaultBlockState());
        for (var block : BuiltInRegistries.BLOCK) {
            if (!block.defaultBlockState().isAir()) states.add(block.defaultBlockState());
            if (states.size() == 512) break;
        }
        var backend = new MemoryStorageBackend();
        try {
            var mapper = new Mapper(backend);
            var classes = new LinkedHashSet<String>();
            int lithiumCount = 0;
            int[] sizes = {1, 2, 16, 17, 32, 33, 64, 65, 128, 129, 256, 257, 512};
            for (int count : sizes) {
                var blocks = factory.createForBlockStates();
                for (int i = 0; i < 4096; i++) {
                    blocks.set(i & 15, i >> 8, i >> 4 & 15, states.get(i % count));
                }
                var original = blocks.data;
                classes.add(original.palette.getClass().getSimpleName());
                verify(blocks, factory, mapper);
                if (count >= 17 && !(original.palette instanceof GlobalPalette<?>)) {
                    var entries = new ArrayList<BlockState>();
                    for (int id = 0; id < original.palette.getSize(); id++) entries.add(original.palette.valueFor(id));
                    var lithium = new LithiumHashPalette<>(original.storage.getBits(), entries);
                    blocks.data = new PalettedContainer.Data<>(original.configuration(), original.storage, lithium);
                    verify(blocks, factory, mapper);
                    lithiumCount++;
                }
            }
            var invalid = factory.createForBlockStates();
            invalid.set(0, 0, 0, Blocks.STONE.defaultBlockState());
            invalid.data.storage.set(0, 3);
            try {
                WorldConversionFactory.convert(VoxelizedSection.createEmpty(), mapper, invalid,
                        factory.createForBiomes(), (x,y,z) -> (byte) 0);
                throw new AssertionError("Out-of-range palette index became a real block");
            } catch (IllegalArgumentException expected) {
                if (!expected.getMessage().contains("palette index")) throw expected;
            }
            if (classes.size() < 4 || lithiumCount == 0) throw new AssertionError("Missed a palette transition");
            System.out.println("PASS " + sizes.length + " vanilla palettes " + classes + " and " + lithiumCount +
                    " Lithium palettes with 4096 block and lighting checks each");
            mapper.close();
        } finally {
            backend.close();
        }
    }

    private static void verify(PalettedContainer<BlockState> blocks, PalettedContainerFactory factory, Mapper mapper) {
        var converted = WorldConversionFactory.convert(VoxelizedSection.createEmpty(), mapper, blocks,
                factory.createForBiomes(), (x,y,z) -> (byte) (x | z << 4));
        int occupied = 0;
        for (int i = 0; i < 4096; i++) {
            var state = blocks.get(i & 15, i >> 8, i >> 4 & 15);
            if (!state.isAir()) occupied++;
            long data = converted.section[i];
            if (mapper.getBlockStateFromBlockId(Mapper.getBlockId(data)) != state || Mapper.getLightId(data) != (i & 255))
                throw new AssertionError("Incorrect block or light at " + i);
        }
        if (converted.lvl0NonAirCount != occupied) throw new AssertionError("Occupancy mismatch");
    }
}
