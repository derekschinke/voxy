package me.cortex.voxy.common.config.storage.other;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.LongConsumer;

public class ReadonlyCachingLayer extends StorageBackend {
    private final StorageBackend cache;
    private final StorageBackend onMiss;

    public ReadonlyCachingLayer(StorageBackend cache, StorageBackend onMiss) {
        this.cache = cache;
        this.onMiss = onMiss;
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        var result = this.cache.getSectionData(key, scratch);
        if (result != null) {
            return result;
        }
        result = this.onMiss.getSectionData(key, scratch);
        if (result != null) {
            this.cache.setSectionData(key, result);
        }
        return result;
    }

    @Override
    public void iteratePositions(int level , LongConsumer consumer) {
        var positions = new LongOpenHashSet();
        this.cache.iteratePositions(level, positions::add);
        this.onMiss.iteratePositions(level, positions::add);
        positions.forEach(consumer);
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        this.cache.setSectionData(key, data);
    }

    @Override
    public void deleteSectionData(long key) {
        this.cache.deleteSectionData(key);
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        this.cache.putIdMapping(id, data);
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        var mappings = this.onMiss.getIdMappingsData();
        for (var entry : this.cache.getIdMappingsData().int2ObjectEntrySet()) {
            var previous = mappings.put(entry.getIntKey(), entry.getValue());
            if (previous != null && !Mapper.equivalentMappings(entry.getIntKey(), previous, entry.getValue())) {
                throw new IllegalStateException("Conflicting cached mapping " + entry.getIntKey());
            }
        }
        return mappings;
    }

    @Override
    public List<StorageBackend> getChildBackends() {
        return List.of(this.cache, this.onMiss);
    }

    @Override
    public void flush() {
        this.forEachChild(StorageBackend::flush);
    }

    @Override
    public void close() {
        this.forEachChild(StorageBackend::close);
    }

    public static class Config extends StorageConfig {
        public StorageConfig cache;
        public StorageConfig onMiss;

        @Override
        public List<StorageConfig> getChildStorageConfigs() {
            return List.of(this.cache, this.onMiss);
        }

        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            var children = openChildren(2, i -> (i == 0 ? this.cache : this.onMiss).build(ctx));
            return new ReadonlyCachingLayer(children[0], children[1]);
        }

        public static String getConfigTypeName() {
            return "ReadonlyCachingLayer";
        }
    }
}
