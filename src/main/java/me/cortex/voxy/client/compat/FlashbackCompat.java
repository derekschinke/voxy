package me.cortex.voxy.client.compat;

import com.moulberry.flashback.Flashback;
import me.cortex.voxy.common.Logger;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;

public class FlashbackCompat {
    public static final boolean FLASHBACK_INSTALLED = FabricLoader.getInstance().isModLoaded("flashback");

    /** A replay without a local cache still suppresses recording new terrain. */
    public record ReplayCache(Path path, String worldId, String reportScope, Long biomeSeed, boolean dimensionPath) {
        public ReplayCache(Path path, String worldId, String reportScope, Long biomeSeed) {
            this(path, worldId, reportScope, biomeSeed, false);
        }

        public ReplayCache(Path path, String worldId) {
            this(path, worldId, null);
        }

        public ReplayCache(Path path, String worldId, String reportScope) {
            this(path, worldId, reportScope, null);
        }

        public String selectWorldId(String configuredId) {
            // An explicit seed, even zero, selects the recording's original unnamed cache.
            if (dimensionPath || biomeSeed != null) return null;
            return worldId == null || worldId.isBlank() ? configuredId : worldId;
        }

        public Long selectBiomeSeed(Long configuredSeed) {
            if (dimensionPath) return null;
            return biomeSeed == null ? configuredSeed : biomeSeed;
        }

        static ReplayCache from(IFlashbackMeta meta) {
            if (meta != null && meta.getVoxyPath() != null) {
                var path = meta.getVoxyPath().toPath();
                if (path.isAbsolute() && Files.isDirectory(path) && Files.isRegularFile(path.resolve("config.json")))
                    return new ReplayCache(path.normalize(), meta.getVoxyWorldId(), meta.getVoxyReportScope(),
                            meta.getVoxyBiomeSeed(), meta.getVoxyDimensionPath());
            }
            return new ReplayCache(null, null);
        }
    }

    /** Null means normal play. Resolve both cache selectors from the same replay. */
    public static ReplayCache currentReplay() {
        return FLASHBACK_INSTALLED ? currentReplay0() : null;
    }

    private static ReplayCache currentReplay0() {
        var server = Flashback.getReplayServer();
        if (server == null) return null;
        var cache = ReplayCache.from((IFlashbackMeta)server.getMetadata());
        if (cache.path() == null)
            Logger.info("The replay has no local Voxy cache. Skipping terrain storage.");
        return cache;
    }

    public static Path getReplayStoragePath() {
        var cache = currentReplay();
        return cache == null ? null : cache.path();
    }

    public static String getReplayWorldId() {
        var cache = currentReplay();
        return cache == null ? null : cache.worldId();
    }
}
