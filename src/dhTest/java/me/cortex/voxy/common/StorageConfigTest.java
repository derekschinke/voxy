package me.cortex.voxy.common;

import com.google.gson.Gson;
import me.cortex.voxy.common.config.Serialization;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.config.storage.other.BasicPathInsertionConfig;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.other.ConditionalStorageBackendConfig;
import me.cortex.voxy.common.config.storage.other.FragmentedStorageBackendAdaptor;
import me.cortex.voxy.common.config.storage.other.ReadonlyCachingLayer;
import me.cortex.voxy.common.config.storage.redis.RedisStorageBackend;

import java.nio.file.Files;
import java.nio.file.Path;

public class StorageConfigTest {
    private record Config(int version, String worldId) {}

    private static Config read(Path root) {
        return StorageConfigUtil.getCreateStorageConfig(Config.class, c -> c.version == 1,
                () -> new Config(1, "initial"), root);
    }

    private record Storage(int version, SectionSerializationStorage.Config sectionStorageConfig) {}

    private static void reject(StorageConfig backend, String expected) {
        var serializer = new SectionSerializationStorage.Config();
        serializer.storage = backend;
        try {
            StorageConfigUtil.validateStorageConfig(1, serializer);
            throw new AssertionError("Accepted invalid " + expected);
        } catch (IllegalArgumentException failure) {
            if (!failure.getMessage().contains(expected)) throw new AssertionError(failure);
        }
    }

    private static void checkStructure(Path dir, Path path) throws Exception {
        // This parses as a serializer but cannot open a world because its storage is missing.
        String invalid = """
                {"version":1,"sectionStorageConfig":{"TYPE":"Serializer"}}
                """;
        Files.writeString(path, invalid);
        try {
            StorageConfigUtil.getCreateStorageConfig(Storage.class,
                    c -> StorageConfigUtil.validateStorageConfig(c.version, c.sectionStorageConfig),
                    () -> new Storage(1, StorageConfigUtil.createDefaultSerializer()), dir);
            throw new AssertionError("Accepted incomplete serializer");
        } catch (StorageConfigUtil.InvalidStorageConfig failure) {
            if (!failure.getMessage().contains(path.toString())
                    || !failure.getCause().getMessage().contains("sectionStorageConfig.storage")) {
                throw new AssertionError(failure);
            }
            if (!Files.readString(path).equals(invalid)) throw new AssertionError("Changed incomplete config");
        }

        var serializer = StorageConfigUtil.createDefaultSerializer();
        StorageConfigUtil.validateStorageConfig(1, serializer);
        var memory = new MemoryStorageBackend.Config();
        var cache = new ReadonlyCachingLayer.Config();
        reject(cache, ".cache");
        cache.cache = memory;
        reject(cache, ".onMiss");
        var compressed = new CompressionStorageAdaptor.Config();
        cache.onMiss = compressed;
        reject(cache, ".onMiss.compressor");
        compressed.compressor = new ZSTDCompressor.Config();
        reject(cache, ".onMiss.delegate");
        var pathConfig = new BasicPathInsertionConfig();
        compressed.delegate = pathConfig;
        pathConfig.path = "../test";
        reject(cache, ".onMiss.delegate.path");
        pathConfig.path = "db";
        pathConfig.delegate = memory;

        var fragments = new FragmentedStorageBackendAdaptor.Config();
        reject(fragments, ".backends size");
        fragments.backends.add(cache);
        fragments.backends.add(null);
        reject(fragments, ".backends[1]");
        fragments.backends.set(1, memory);
        fragments.backends.add(memory);
        reject(fragments, ".backends size");
        fragments.backends.removeLast();

        var automatic = new FragmentedStorageBackendAdaptor.Config2();
        for (int n : new int[]{-1, 0, 3}) {
            automatic.count = n;
            reject(automatic, ".count");
        }
        automatic.count = 4;
        reject(automatic, ".basePath");
        automatic.basePath = "part";
        reject(automatic, ".delegate");
        automatic.delegate = fragments;
        serializer.storage = automatic;
        StorageConfigUtil.validateStorageConfig(1, serializer);

        var redis = new RedisStorageBackend.Config();
        reject(redis, ".host");
        redis.host = "localhost";
        reject(redis, ".port");
        redis.port = 6379;
        reject(redis, ".prefix");
        redis.prefix = "";
        serializer.storage = redis;
        StorageConfigUtil.validateStorageConfig(1, serializer);
        reject(new ConditionalStorageBackendConfig(), "ConditionalConfig");
    }

    public static void main(String[] args) throws Exception {
        var previous = Serialization.GSON;
        Path dir = Files.createTempDirectory("voxy-config-");
        Path path = dir.resolve("config.json");
        try {
            Serialization.GSON = new Gson();
            if (!read(dir).equals(read(dir))) throw new AssertionError("Config did not persist");
            String original = "{ \"version\": 1, \"worldId\": \"legacy\", \"custom\": true }";
            Files.writeString(path, original);
            if (!read(dir).worldId.equals("legacy") || !Files.readString(path).equals(original))
                throw new AssertionError("Existing identity or unknown fields lost");
            checkStructure(dir, path);
            for (String invalid : new String[]{"null", "{}", "{", "{\"version\":2}"}) {
                Files.writeString(path, invalid);
                try {
                    read(dir);
                    throw new AssertionError("Used the wrong storage config");
                } catch (StorageConfigUtil.InvalidStorageConfig expected) {
                    if (!Files.readString(path).equals(invalid)) throw new AssertionError("Overwrote config");
                }
            }
            System.out.println("PASS storage config preservation and nested serializer, cache, paths, fragments, compression and Redis validation");
        } finally {
            Serialization.GSON = previous;
            Files.deleteIfExists(path);
            Files.delete(dir);
        }
    }
}
