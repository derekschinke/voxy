package me.cortex.voxy.common.voxelization;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;

import java.util.WeakHashMap;
import java.util.function.ToIntFunction;

public class WorldConversionFactory {
    private static final class Cache {
        private final int[] biomeCache = new int[16*16*16];
        private final WeakHashMap<Mapper, Reference2IntOpenHashMap<BlockState>> localMapping = new WeakHashMap<>();
        private int[] paletteCache = new int[1024];
        private Reference2IntOpenHashMap<BlockState> getLocalMapping(Mapper mapper) {
            return this.localMapping.computeIfAbsent(mapper, (a_)->new Reference2IntOpenHashMap<>());
        }
        private int[] getPaletteCache(int size) {
            if (this.paletteCache.length < size) {
                this.paletteCache = new int[size];
            }
            return this.paletteCache;
        }
    }

    //TODO: create a mapping for world/mapper -> local mapping
    private static final ThreadLocal<Cache> THREAD_LOCAL = ThreadLocal.withInitial(Cache::new);

    // All local palettes, including Lithium, expose the same index-to-state contract.
    private static void setupLocalPalette(Palette<BlockState> palette, Reference2IntOpenHashMap<BlockState> blockCache,
                                          Mapper mapper, int[] mapped) {
        for (int i = 0; i < palette.getSize(); i++) {
            var state = palette.valueFor(i);
            if (state == null) throw new IllegalArgumentException("Missing block state for palette index " + i);
            int id = blockCache.getOrDefault(state, -1);
            if (id == -1) {
                id = mapper.getIdForBlockState(state);
                blockCache.put(state, id);
            }
            mapped[i] = id;
        }
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier) {
        return convert(section, stateMapper, blockContainer, biomeContainer, lightSupplier, false, 0);
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier,
                                           boolean shouldZoom,
                                           long zoomSeed) {
        //Cheat by creating a local pallet then read the data directly
        var cache = THREAD_LOCAL.get();
        var blockCache = cache.getLocalMapping(stateMapper);

        var biomes = cache.biomeCache;
        var data = section.section;

        var snapshot = blockContainer.data;
        var palette = snapshot.palette;
        int size = palette.getSize();
        int[] local = null;
        if (!(palette instanceof GlobalPalette<?>)) {
            local = cache.getPaletteCache(size);
            setupLocalPalette(palette, blockCache, stateMapper, local);
        }

        // The 26.4 chunk already contains the final, zoomed biome at each block.
        // The legacy zoom parameters remain part of the public entry point.
        if (!(snapshot.storage instanceof ZeroBitStorage) || local == null || local[0] != 0) {
            mapBiomes(biomeContainer, stateMapper::getIdForBiome, biomes);
        }

        int nonZeroCnt = 0;
        if (snapshot.storage instanceof SimpleBitStorage bStor) {
            var bDat = bStor.getRaw();
            int iterPerLong = (64 / bStor.getBits()) - 1;

            int MSK = (1 << bStor.getBits()) - 1;
            int eBits = bStor.getBits();

            long sample = 0;
            int c = 0;
            int dec = 0;
            for (int i = 0; i <= 0xFFF; i++) {
                if (dec-- == 0) {
                    sample = bDat[c++];
                    dec = iterPerLong;
                }
                int index = (int) (sample & MSK);
                if (index >= size) throw new IllegalArgumentException("Invalid block palette index " + index);
                int bId = local == null ? stateMapper.getIdForBlockState(palette.valueFor(index)) : local[index];
                sample >>>= eBits;

                byte light = lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF);
                nonZeroCnt += (bId != 0)?1:0;
                data[i] = Mapper.composeMappingId(light, bId, biomes[i]);
            }
        } else {
            if (!(snapshot.storage instanceof ZeroBitStorage) || local == null || size != 1) {
                throw new IllegalStateException();
            }
            int bId = local[0];
            if (bId == 0) {//Its air
                for (int i = 0; i <= 0xFFF; i++) {
                    data[i] = Mapper.airWithLight(lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF));
                }
            } else {
                nonZeroCnt = 4096;
                for (int i = 0; i <= 0xFFF; i++) {
                    byte light = lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF);
                    data[i] = Mapper.composeMappingId(light, bId, biomes[i]);
                }
            }
        }
        section.lvl0NonAirCount = nonZeroCnt;
        return section;
    }


    static <T> void mapBiomes(PalettedContainerRO<T> container, ToIntFunction<T> id, int[] destination) {
        if (container.bitsPerEntry() == 0) {
            java.util.Arrays.fill(destination, id.applyAsInt(container.get(0, 0, 0)));
            return;
        }
        // Keep accepting the 4³ noise palette passed by older integrations.
        boolean noise = container instanceof PalettedContainer<T> palette && palette.data.storage.getSize() == 64;
        int shift = noise ? 2 : 0;
        T previous = null;
        int mapped = 0;
        for (int i = 0; i < 4096; i++) {
            T biome = container.get((i & 15) >> shift, (i >> 8) >> shift, ((i >> 4) & 15) >> shift);
            if (biome != previous) {
                mapped = id.applyAsInt(biome);
                previous = biome;
            }
            destination[i] = mapped;
        }
    }

    //Support for other mods etc that use this entry point
    @Deprecated(forRemoval = true)
    public static void mipSection(VoxelizedSection section, Mapper mapper) {
        WorldVoxilizedSectionMipper.mipSection(section, mapper);
    }
}
