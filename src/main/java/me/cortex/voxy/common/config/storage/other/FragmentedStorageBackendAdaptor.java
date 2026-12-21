package me.cortex.voxy.common.config.storage.other;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import net.minecraft.world.level.levelgen.RandomSupport;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.LongConsumer;

//Segments the section data into multiple dbs
public class FragmentedStorageBackendAdaptor extends StorageBackend {
    private final StorageBackend[] backends;

    public FragmentedStorageBackendAdaptor(StorageBackend... backends) {
        validateCount(backends.length);
        this.backends = backends.clone();
        for (var backend : this.backends) Objects.requireNonNull(backend);
    }

    private static void validateCount(int count) {
        if (count <= 0 || Integer.bitCount(count) != 1) {
            throw new IllegalArgumentException("Backend count must be a positive power of two");
        }
    }

    private int getSegmentId(long key) {
        return (int) (RandomSupport.mixStafford13(RandomSupport.mixStafford13(key)^key)&(this.backends.length-1));
    }

    @Override
    public void iteratePositions(int level, LongConsumer consumer) {
        for (var backend : this.backends) {
            backend.iteratePositions(level, consumer);
        }
    }

    //TODO: reencode the key to be shifted one less OR
    // use like a mix64 to shuffle the key in getSegmentId so that
    // multiple layers of spliced storage backends can be stacked

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        return this.backends[this.getSegmentId(key)].getSectionData(key, scratch);
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        this.backends[this.getSegmentId(key)].setSectionData(key, data);
    }

    @Override
    public void deleteSectionData(long key) {
        this.backends[this.getSegmentId(key)].deleteSectionData(key);
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        // Isolate buffer positions when a backend consumes or rewinds the data.
        for (var backend : this.backends) {
            backend.putIdMapping(id, data.duplicate());
        }
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        var fragments = new ArrayList<Int2ObjectOpenHashMap<byte[]>>(this.backends.length);
        var mappings = new Int2ObjectOpenHashMap<byte[]>();
        var conflicts = new IntOpenHashSet();
        for (var backend : this.backends) {
            var fragment = backend.getIdMappingsData();
            fragments.add(fragment);
            for (var entry : fragment.int2ObjectEntrySet()) {
                byte[] previous = mappings.putIfAbsent(entry.getIntKey(), entry.getValue());
                if (previous != null && !Arrays.equals(previous, entry.getValue())) conflicts.add(entry.getIntKey());
            }
        }
        // A partially replicated mapping must not disappear because another fragment lacks it.
        // Resolve conflicting IDs individually. Never let hash iteration order break a tie.
        for (int key : conflicts) {
            var votes = new Object2IntOpenHashMap<ByteBuffer>();
            int count = 0;
            for (var fragment : fragments) {
                byte[] value = fragment.get(key);
                if (value == null) continue;
                votes.addTo(ByteBuffer.wrap(value), 1);
                count++;
            }
            byte[] winner = null;
            for (var entry : votes.object2IntEntrySet()) {
                if (entry.getIntValue() > count / 2) winner = entry.getKey().array();
            }
            if (winner == null) {
                winner = mappings.get(key);
                for (var value : votes.keySet()) {
                    if (!Mapper.equivalentMappings(key, winner, value.array())) {
                        throw new IllegalStateException("Conflicting fragmented mapping " + key);
                    }
                }
            }
            mappings.put(key, winner);
        }
        return mappings;
    }

    @Override
    public void flush() {
        this.forEachChild(StorageBackend::flush);
    }

    @Override
    public void close() {
        this.forEachChild(StorageBackend::close);
    }

    @Override
    public List<StorageBackend> getChildBackends() {
        return List.of(this.backends);
    }

    public static class Config extends StorageConfig {
        public List<StorageConfig> backends = new ArrayList<>();

        @Override
        public List<StorageConfig> getChildStorageConfigs() {
            return new ArrayList<>(this.backends);
        }

        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            validateCount(this.backends.size());
            return new FragmentedStorageBackendAdaptor(openChildren(this.backends.size(),
                    i -> this.backends.get(i).build(ctx)));
        }

        public static String getConfigTypeName() {
            return "FragmentationAdaptor";
        }
    }

    public static class Config2 extends StorageConfig {
        public StorageConfig delegate;
        public String basePath;
        public int count;


        @Override
        public List<StorageConfig> getChildStorageConfigs() {
            return new ArrayList<>(Collections.singleton(this.delegate));
        }

        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            validateCount(this.count);
            Objects.requireNonNull(this.basePath, "Missing fragmentation base path");
            return new FragmentedStorageBackendAdaptor(openChildren(this.count, i -> {
                ctx.pushPath(this.basePath + "_" + i);
                try {
                    return this.delegate.build(ctx);
                } finally {
                    ctx.popPath();
                }
            }));
        }

        public static String getConfigTypeName() {
            return "AutoFragmentationAdaptor";
        }
    }
}
