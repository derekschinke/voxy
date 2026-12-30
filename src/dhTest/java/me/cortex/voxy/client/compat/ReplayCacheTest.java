package me.cortex.voxy.client.compat;

import com.google.gson.JsonObject;

import java.io.File;
import java.nio.file.Files;
import java.util.Comparator;

public final class ReplayCacheTest {
    private static final class Recording implements IFlashbackMeta {
        File path;
        String id;
        String scope;
        Long seed;
        boolean dimensionPath;
        public boolean getVoxyDimensionPath() { return dimensionPath; }
        public void setVoxyDimensionPath(boolean enabled) { dimensionPath = enabled; }
        public Long getVoxyBiomeSeed() { return seed; }
        public void setVoxyBiomeSeed(Long seed) { this.seed = seed; }
        public File getVoxyPath() { return path; }
        public void setVoxyPath(File path) { this.path = path; }
        public String getVoxyWorldId() { return id; }
        public void setVoxyWorldId(String id) { this.id = id; }
        public String getVoxyReportScope() { return scope; }
        public void setVoxyReportScope(String scope) { this.scope = scope; }
    }

    public static void check() throws Exception {
        var root = Files.createTempDirectory("voxy-replay");
        var recording = new Recording();
        try {
            if (FlashbackCompat.currentReplay() != null) throw new AssertionError("No active replay");
            var unavailable = new FlashbackCompat.ReplayCache(null, null);
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(null))) throw new AssertionError("Missing metadata");
            for (File file : new File[]{null, root.resolve("missing").toFile(), root.toFile(), new File(".")}) {
                recording.path = file;
                recording.id = "wrong-cache";
                if (!unavailable.equals(FlashbackCompat.ReplayCache.from(recording)))
                    throw new AssertionError("Invalid replay selected " + file);
            }
            var config = Files.writeString(root.resolve("config.json"), "{}");
            recording.path = config.toFile();
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(recording))) throw new AssertionError("File selected");
            recording.path = root.toFile();
            recording.id = "world A";
            var data = new JsonObject();
            recording.voxy$writeCache(data);
            var replay = new Recording();
            replay.voxy$readCache(data);
            if (!new FlashbackCompat.ReplayCache(root, "world A").equals(FlashbackCompat.ReplayCache.from(replay)))
                throw new AssertionError("Lost replay world identity");
            recording.scope = "a5".repeat(32);
            recording.voxy$writeCache(data);
            replay.voxy$readCache(data);
            if (!new FlashbackCompat.ReplayCache(root, "world A", recording.scope).equals(FlashbackCompat.ReplayCache.from(replay)))
                throw new AssertionError("Lost reported cache scope");
            data.addProperty("voxy_report_scope", "../other");
            replay.voxy$readCache(data);
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(replay))) throw new AssertionError("Malformed scope reused cache");
            recording.scope = null;
            recording.id = null;
            for (long seed : new long[]{0L, 123456789L, Long.MIN_VALUE, Long.MAX_VALUE}) {
                recording.seed = seed;
                recording.voxy$writeCache(data);
                replay.voxy$readCache(com.google.gson.JsonParser.parseString(data.toString()).getAsJsonObject());
                var cache = FlashbackCompat.ReplayCache.from(replay);
                if (!root.equals(cache.path()) || cache.selectWorldId("rotated") != null
                        || cache.selectBiomeSeed(42L) != seed || cache.selectBiomeSeed(null) != seed)
                    throw new AssertionError("Replay switched to a new cache after rotation");
            }
            for (String invalid : new String[]{"", "1.5", "9223372036854775808", "bad"}) {
                data.addProperty("voxy_biome_seed", invalid);
                replay.voxy$readCache(data);
                if (!unavailable.equals(FlashbackCompat.ReplayCache.from(replay)) || replay.seed != null)
                    throw new AssertionError("Invalid replay seed retained a cache");
            }
            data.addProperty("voxy_biome_seed", "0");
            data.addProperty("voxy_world_id", "other");
            replay.voxy$readCache(data);
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(replay)))
                throw new AssertionError("Conflicting cache selectors accepted");
            recording.seed = null;
            recording.dimensionPath = true;
            recording.voxy$writeCache(data);
            replay.voxy$readCache(data);
            var upstream = FlashbackCompat.ReplayCache.from(replay);
            if (!upstream.dimensionPath() || upstream.selectWorldId("later") != null || upstream.selectBiomeSeed(42L) != null)
                throw new AssertionError("Dimension path replaced by current settings");
            data.addProperty("voxy_biome_seed", "0");
            replay.voxy$readCache(data);
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(replay))) throw new AssertionError("Mixed layouts");
            recording.dimensionPath = false;
            recording.voxy$writeCache(data);
            replay.voxy$readCache(data);
            if (!new FlashbackCompat.ReplayCache(root, null).equals(FlashbackCompat.ReplayCache.from(replay)))
                throw new AssertionError("Stale world ID");
            var legacy = FlashbackCompat.ReplayCache.from(replay);
            if (!"legacy".equals(legacy.selectWorldId("legacy")) || legacy.selectBiomeSeed(47L) != 47L)
                throw new AssertionError("Legacy recording lost its configuration fallback");
            System.out.println("PASS replay rotation for unnamed, zero and 64-bit biome identities, invalid metadata and legacy fallback");
            data.addProperty("voxy_storage_path", 42);
            replay.voxy$readCache(data);
            if (!unavailable.equals(FlashbackCompat.ReplayCache.from(replay)))
                throw new AssertionError("Malformed replay inherited old cache");
            recording.path = null;
            recording.voxy$writeCache(data);
            if (!data.isEmpty()) throw new AssertionError("Stale metadata");
            System.out.println("PASS absent Flashback, missing caches, named and legacy replay identities, malformed and reused metadata");
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
