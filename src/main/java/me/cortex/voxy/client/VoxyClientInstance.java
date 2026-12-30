package me.cortex.voxy.client;

import me.cortex.voxy.client.compat.FlashbackCompat;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.RenderResourceReuse;
import me.cortex.voxy.client.mixin.sodium.AccessorSodiumWorldRenderer;
import me.cortex.voxy.common.StorageConfigUtil;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.config.section.SectionStorageConfig;
import me.cortex.voxy.commonImpl.ImportManager;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;

public class VoxyClientInstance extends VoxyInstance {
    private final Config config;
    private final Path basePath;
    private final String selectedWorldId;
    private final Long selectedBiomeSeed;
    private final String reportScope;
    private final boolean noIngestOverride;
    private final boolean upstreamWorldPaths;

    public VoxyClientInstance() {
        var replay = FlashbackCompat.currentReplay();
        this.noIngestOverride = replay != null;
        if (replay != null && replay.path() == null) {
            // The superclass checks shouldCreateInstance before creating any resources.
            // Do not open a fresh cache under the replay's temporary server identity.
            this.basePath = null;
            this.upstreamWorldPaths = false;
            this.selectedWorldId = null;
            this.selectedBiomeSeed = null;
            this.reportScope = null;
            var inactive = new Config();
            inactive.disabled = true;
            this.config = inactive;
        } else {
            var basePath = this.basePath = (replay == null ? getBasePath() : replay.path()).normalize();
            Config config = this.config = StorageConfigUtil.getCreateStorageConfig(Config.class,
                    c -> StorageConfigUtil.validateStorageConfig(c.version, c.sectionStorageConfig),
                    () -> DEFAULT_STORAGE_CONFIG, basePath);
            this.upstreamWorldPaths = replay == null ? config.upstreamWorldPaths : replay.dimensionPath();
            String selected = replay == null ? config.worldId : replay.selectWorldId(config.worldId);
            this.selectedBiomeSeed = replay == null ? config.biomeSeed : replay.selectBiomeSeed(config.biomeSeed);
            String scope = replay == null ? null : replay.reportScope();
            if (replay == null && !config.disabled && (config.worldIdsByServerName != null || config.worldIdReportKey != null)) {
                var minecraft = Minecraft.getInstance();
                if (minecraft.getSingleplayerServer() == null) {
                    var listener = minecraft.gameMode == null ? minecraft.getConnection() : minecraft.gameMode.connection;
                    var data = listener == null ? null : listener.getServerData();
                    try {
                        selected = ServerCachePath.worldId(selected, config.worldIdsByServerName,
                                data == null ? null : data.name);
                        if (config.worldIdReportKey != null) {
                            // Snapshot only the configuration delivered before login, before opening storage.
                            var reports = (ClientSessionEvents.ReportDetails) listener;
                            String value = reports == null ? null : reports.voxy$reportDetail(config.worldIdReportKey);
                            var saves = minecraft.gameDirectory.toPath().toAbsolutePath().normalize().resolve(".voxy/saves");
                            scope = ServerCachePath.reportScope(saves.relativize(basePath), selected, config.biomeSeed,
                                    config.worldIdReportKey, value);
                        }
                    } catch (IllegalArgumentException e) {
                        throw new StorageConfigUtil.InvalidStorageConfig("Check " + basePath.resolve("config.json"), e);
                    }
                }
            }
            this.selectedWorldId = selected;
            this.reportScope = scope;
        }
        super();
        this.updateDedicatedThreads();
    }

    @Override
    protected boolean shouldCreateInstance() {
        return !this.config.disabled;
    }

    @Override
    public void updateDedicatedThreads() {
        int target = VoxyConfig.CONFIG.serviceThreads;
        if (!VoxyConfig.CONFIG.dontUseSodiumBuilderThreads) {
            var swr = SodiumWorldRenderer.instanceNullable();
            if (swr != null) {
                var rsm = ((AccessorSodiumWorldRenderer) swr).getRenderSectionManager();
                if (rsm != null) {
                    this.setNumThreads(Math.max(1, target - rsm.getBuilder().getTotalThreadCount()));
                    return;
                }
            }
        }
        this.setNumThreads(target);
    }

    @Override
    protected ImportManager createImportManager() {
        return new ClientImportManager();
    }

    @Override
    protected SectionStorage createStorage(WorldIdentifier identifier) {
        var ctx = new ConfigBuildCtx();
        ctx.setProperty(ConfigBuildCtx.BASE_SAVE_PATH, this.basePath.toString());
        ServerCachePath.configureWorld(ctx, identifier, this.upstreamWorldPaths,
                this.selectedWorldId, this.selectedBiomeSeed, this.reportScope);
        ctx.setProperty(ConfigBuildCtx.PLAYER_UUID, Minecraft.getInstance().getUser().getProfileId().toString().replace(':','-'));
        ctx.pushPath(ConfigBuildCtx.DEFAULT_STORAGE_PATH);
        return this.config.sectionStorageConfig.build(ctx);
    }

    public String getSelectedWorldId() {
        return this.selectedWorldId;
    }

    public boolean usesDimensionPath() {
        return this.upstreamWorldPaths && this.selectedBiomeSeed == null && this.reportScope == null
                && (this.selectedWorldId == null || this.selectedWorldId.isBlank());
    }

    /** The legacy cache selector uses the obfuscated biome value, never the world generation seed. */
    public Long getRecordingBiomeSeed() {
        if (usesDimensionPath()) return null;
        if (this.reportScope != null || (this.selectedWorldId != null && !this.selectedWorldId.isBlank())) return null;
        if (this.selectedBiomeSeed != null) return this.selectedBiomeSeed;
        var id = WorldIdentifier.of(Minecraft.getInstance().level);
        return id == null ? null : id.biomeSeed;
    }

    public String getReportScope() {
        return this.reportScope;
    }

    public Path getStorageBasePath() {
        return this.basePath;
    }

    @Override
    public boolean isIngestEnabled(WorldIdentifier worldId) {
        return (!this.noIngestOverride) && VoxyConfig.CONFIG.ingestEnabled;
    }

    @Override
    public void shutdown() {
        super.shutdown();
        //Free the render resources cache since the entire instance is freed
        RenderResourceReuse.clearResources();
    }

    private static class Config {
        public int version = 1;
        public boolean disabled = false;
        public boolean upstreamWorldPaths = false;
        // Optional overrides for worlds behind one proxy and caches made before 26.4.
        public String worldId;
        public String worldIdReportKey;
        public Long biomeSeed;
        public java.util.Map<String, String> worldIdsByServerName;
        public SectionStorageConfig sectionStorageConfig;
    }

    private static final Config DEFAULT_STORAGE_CONFIG;
    static {
        var config = new Config();
        config.sectionStorageConfig = StorageConfigUtil.createDefaultSerializer();
        DEFAULT_STORAGE_CONFIG = config;
    }

    private static Path getBasePath() {
        Path basePath = Minecraft.getInstance().gameDirectory.toPath().resolve(".voxy").resolve("saves");
        var iserver = Minecraft.getInstance().getSingleplayerServer();
        if (iserver != null) {
            basePath = iserver.getWorldPath(LevelResource.ROOT).resolve("voxy");
        } else {
            var minecraft = Minecraft.getInstance();
            var listener = minecraft.gameMode == null ? minecraft.getConnection() : minecraft.gameMode.connection;
            var info = listener == null ? null : listener.getServerData();
            var endpoint = listener == null ? null : listener.getConnection().getRemoteAddress();
            basePath = basePath.resolve(ServerCachePath.resolve(ClientSessionEvents.realmPath(info),
                    info != null && info.isRealm(), info == null ? null : info.ip, endpoint));
        }
        return basePath.toAbsolutePath();
    }
}
