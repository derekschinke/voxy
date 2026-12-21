package me.cortex.voxy.common;

import me.cortex.voxy.common.config.Serialization;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.section.SectionStorageConfig;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.config.storage.other.BasicPathInsertionConfig;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.other.ConditionalStorageBackendConfig;
import me.cortex.voxy.common.config.storage.other.DelegateStorageConfig;
import me.cortex.voxy.common.config.storage.other.FragmentedStorageBackendAdaptor;
import me.cortex.voxy.common.config.storage.other.ReadonlyCachingLayer;
import me.cortex.voxy.common.config.storage.redis.RedisStorageBackend;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class StorageConfigUtil {

    public static final class InvalidStorageConfig extends RuntimeException {
        public InvalidStorageConfig(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static <T> T getCreateStorageConfig(Class<T> clz, Predicate<T> verifier, Supplier<T> defaultConfig, Path path) {
        var json = path.resolve("config.json");
        try {
            Files.createDirectories(path);
            // Never replace an existing config on a parse failure. Falling back can open the
            // wrong cache, particularly for a proxy, a legacy seed or a custom backend.
            if (Files.notExists(json)) {
                T initial = defaultConfig.get();
                if (initial == null || !verifier.test(initial)) throw new IllegalStateException("Invalid default storage");
                Files.writeString(json, Serialization.GSON.toJson(initial), java.nio.file.StandardOpenOption.CREATE_NEW);
                return initial;
            }
            T config = Serialization.GSON.fromJson(Files.readString(json), clz);
            if (config == null || !verifier.test(config)) throw new IllegalArgumentException("Invalid storage settings");
            return config;
        } catch (java.io.IOException | RuntimeException failure) {
            throw new InvalidStorageConfig("Cannot use Voxy storage configuration " + json, failure);
        }
    }

    /** Validate known storage trees before building a backend or opening a database. */
    public static boolean validateStorageConfig(int version, SectionStorageConfig config) {
        if (version != 1) throw new IllegalArgumentException("Unsupported storage version " + version);
        if (config == null) throw new IllegalArgumentException("Missing sectionStorageConfig");
        if (config instanceof SectionSerializationStorage.Config serializer) {
            validateBackend(serializer.storage, "sectionStorageConfig.storage");
        }
        return true;
    }

    private static void validateBackend(StorageConfig backend, String field) {
        if (backend == null) throw new IllegalArgumentException("Missing " + field);
        if (backend instanceof DelegateStorageConfig wrapper) {
            if (wrapper instanceof CompressionStorageAdaptor.Config compression && compression.compressor == null) {
                throw new IllegalArgumentException("Missing " + field + ".compressor");
            }
            if (wrapper instanceof BasicPathInsertionConfig path) {
                validatePath(path.path, field + ".path");
            }
            validateBackend(wrapper.delegate, field + ".delegate");
        } else if (backend instanceof ReadonlyCachingLayer.Config layer) {
            validateBackend(layer.cache, field + ".cache");
            validateBackend(layer.onMiss, field + ".onMiss");
        } else if (backend instanceof FragmentedStorageBackendAdaptor.Config fragments) {
            if (fragments.backends == null) throw new IllegalArgumentException("Missing " + field + ".backends");
            validateCount(fragments.backends.size(), field + ".backends size");
            for (int i = 0; i < fragments.backends.size(); i++) {
                validateBackend(fragments.backends.get(i), field + ".backends[" + i + "]");
            }
        } else if (backend instanceof FragmentedStorageBackendAdaptor.Config2 fragments) {
            validateCount(fragments.count, field + ".count");
            validatePath(fragments.basePath, field + ".basePath");
            validateBackend(fragments.delegate, field + ".delegate");
        } else if (backend instanceof RedisStorageBackend.Config redis) {
            if (redis.host == null || redis.host.isBlank()) throw new IllegalArgumentException("Missing " + field + ".host");
            if (redis.port < 1 || redis.port > 65535) throw new IllegalArgumentException(field + ".port must be 1 to 65535");
            if (redis.prefix == null) throw new IllegalArgumentException("Missing " + field + ".prefix");
        } else if (backend instanceof ConditionalStorageBackendConfig) {
            throw new IllegalArgumentException(field + " uses ConditionalConfig, which is not implemented");
        }
    }

    private static void validateCount(int count, String field) {
        if (count < 1 || Integer.bitCount(count) != 1) {
            throw new IllegalArgumentException(field + " must be a positive power of two");
        }
    }

    private static void validatePath(String value, String field) {
        if (value == null) throw new IllegalArgumentException("Missing " + field);
        // Match ConfigBuildCtx.concatPath, without evaluating any world-dependent tokens.
        if (value.contains("..")) throw new IllegalArgumentException(field + " cannot contain '..'");
    }

    public static SectionSerializationStorage.Config createDefaultSerializer() {
        //Create the default config
        var baseDB = new RocksDBStorageBackend.Config();

        var compressor = new ZSTDCompressor.Config();
        compressor.compressionLevel = 1;

        var compression = new CompressionStorageAdaptor.Config();
        compression.delegate = baseDB;
        compression.compressor = compressor;

        var serializer = new SectionSerializationStorage.Config();
        serializer.storage = compression;

        return serializer;
    }
}
