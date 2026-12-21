package me.cortex.voxy.common;

import com.google.gson.Gson;
import me.cortex.voxy.common.config.Serialization;

import java.nio.file.Files;
import java.nio.file.Path;

public class StorageConfigTest {
    private record Config(int version, String worldId) {}

    private static Config read(Path root) {
        return StorageConfigUtil.getCreateStorageConfig(Config.class, c -> c.version == 1,
                () -> new Config(1, "initial"), root);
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
            for (String invalid : new String[]{"null", "{}", "{", "{\"version\":2}"}) {
                Files.writeString(path, invalid);
                try {
                    read(dir);
                    throw new AssertionError("Used the wrong storage config");
                } catch (StorageConfigUtil.InvalidStorageConfig expected) {
                    if (!Files.readString(path).equals(invalid)) throw new AssertionError("Overwrote config");
                }
            }
        } finally {
            Serialization.GSON = previous;
            Files.deleteIfExists(path);
            Files.delete(dir);
        }
    }
}
