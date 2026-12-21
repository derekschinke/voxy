package me.cortex.voxy.common;

import me.cortex.voxy.common.config.Serialization;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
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
