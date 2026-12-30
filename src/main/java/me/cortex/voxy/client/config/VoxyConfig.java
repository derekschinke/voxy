package me.cortex.voxy.client.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.AccessDeniedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

public class VoxyConfig {
    static final float DEFAULT_SUBDIVISION_SIZE = 64f;
    public static final int MAX_FOG_DISTANCE = 128;

    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC)
            .create();

    public static VoxyConfig CONFIG = loadOrCreate();

    public boolean enabled = true;
    public boolean enableRendering = true;
    public boolean ingestEnabled = true;
    public float sectionRenderDistance = 16;
    public int serviceThreads = (int) Math.max(CpuLayout.getCoreCount()/1.5, 1);
    public float subDivisionSize = DEFAULT_SUBDIVISION_SIZE;
    public String fogMode;
    // Distances are in chunks. Zero keeps Minecraft's fog distance.
    public int netherFogDistance = 0;
    public int endFogDistance = 0;
    public boolean dontUseSodiumBuilderThreads = false;
    public String ssaoMode;

    /** Top-level sections are 32 chunks wide. GL 4.1 budgets distant meshes separately. */
    public int maxRenderSections() {
        return 64;
    }

    public float renderSections() {
        return Math.clamp(sectionRenderDistance, 10 / 16f, maxRenderSections());
    }

    public SSAO.SSAOMode getSSAOMode() {
        var DEFAULT = SSAO.SSAOMode.AUTO;
        if (this.ssaoMode == null) return DEFAULT;
        try {
            return SSAO.SSAOMode.valueOf(this.ssaoMode.toUpperCase(Locale.ROOT));
        } catch (Exception e) { return DEFAULT; }
    }

    public void setSSAOMode(SSAO.SSAOMode mode) {
        this.ssaoMode = mode.name().toLowerCase(Locale.ROOT);
    }


    public NormalRenderPipeline.FogMode getFogMode() {
        var DEFAULT = NormalRenderPipeline.FogMode.FOG_AND_FADE;
        if (this.fogMode == null) return DEFAULT;
        try {
            return NormalRenderPipeline.FogMode.valueOf(this.fogMode.toUpperCase(Locale.ROOT));
        } catch (Exception e) { return DEFAULT;}
    }

    public void setFogMode(NormalRenderPipeline.FogMode mode) {
        this.fogMode = mode.name().toLowerCase(Locale.ROOT);
    }


    void sanitize() {
        serviceThreads = Math.clamp(serviceThreads, 1, Math.max(1, CpuLayout.getCoreCount()));
        subDivisionSize = Float.isFinite(subDivisionSize) ? Math.clamp(subDivisionSize, 28f, 256f) : DEFAULT_SUBDIVISION_SIZE;
        // Persist the requested range independently of temporary geometry pressure.
        sectionRenderDistance = Float.isFinite(sectionRenderDistance)
                ? Math.clamp(sectionRenderDistance, 10 / 16f, 64f) : 16f;
        netherFogDistance = Math.clamp(netherFogDistance, 0, MAX_FOG_DISTANCE);
        endFogDistance = Math.clamp(endFogDistance, 0, MAX_FOG_DISTANCE);
    }

    // A broken file must survive both startup and automatic Sodium storage callbacks.
    private boolean loadFailed;

    private static VoxyConfig loadOrCreate() {
        if (VoxyCommon.isAvailable()) return loadOrCreate(getConfigPath());
        var config = new VoxyConfig();
        config.enabled = false;
        config.enableRendering = false;
        return config;
    }

    static boolean upstreamConfig() {
        return Boolean.parseBoolean(System.getProperty("voxy.upstreamConfig", "true"));
    }

    static VoxyConfig loadOrCreate(Path path) {
        try {
            if (Files.notExists(path)) {
                var initial = new VoxyConfig();
                Files.writeString(path, GSON.toJson(initial), StandardOpenOption.CREATE_NEW);
                return initial;
            }
            var bytes = Files.readAllBytes(path);
            try {
                String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                var config = GSON.fromJson(json, VoxyConfig.class);
                if (config == null) throw new JsonParseException("Expected a Voxy configuration object");
                config.sanitize();
                return config;
            } catch (JsonParseException | CharacterCodingException malformed) {
                if (!upstreamConfig() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw malformed;
                // 26.3 replaces malformed settings with defaults. Preserve the exact original
                // under a unique name first. Never follow a link or replace a concurrent repair.
                var backup = path.resolveSibling("voxy-invalid-" + UUID.randomUUID() + ".bak");
                var fallback = new VoxyConfig();
                var staged = Files.createTempFile(path.toAbsolutePath().getParent(), "voxy-defaults-", ".tmp");
                try {
                    Files.writeString(staged, GSON.toJson(fallback));
                    Files.move(path, backup);
                    try {
                        if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)
                                || !Arrays.equals(bytes, Files.readAllBytes(backup))) {
                            throw new IOException("Configuration changed during recovery");
                        }
                        Files.move(staged, path);
                    } catch (IOException ex) {
                        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                            try {
                                Files.move(backup, path);
                            } catch (IOException restore) {
                                ex.addSuppressed(restore);
                            }
                        }
                        throw new IOException("Could not install defaults. Check " + path + " and " + backup, ex);
                    }
                } finally {
                    Files.deleteIfExists(staged);
                }
                Logger.warn("Reset malformed Voxy settings. Original preserved at " + backup);
                return fallback;
            }
        } catch (IOException | JsonParseException e) {
            Logger.error("Cannot load " + path + ". Using temporary defaults. Repair or move the file and restart to save settings.", e);
            var fallback = new VoxyConfig();
            fallback.loadFailed = true;
            return fallback;
        }
    }

    public void save() {
        if (!VoxyCommon.isAvailable()) return;
        save(getConfigPath());
    }

    void save(Path path) {
        if (this.loadFailed) {
            Logger.warn("Keeping the unreadable Voxy configuration at " + path + " unchanged");
            return;
        }
        try {
            // Preserve a user-supplied symbolic link and never truncate the previous file.
            var target = Files.isSymbolicLink(path) ? path.toRealPath() : path.toAbsolutePath();
            var data = GSON.toJson(this);
            var staged = Files.createTempFile(target.getParent(), "voxy-config-", ".tmp");
            try {
                Files.writeString(staged, data);
                try {
                    retryReplacement(() -> Files.move(staged, target,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException e) {
            Logger.error("Failed to write config file " + path, e);
        }
    }

    @FunctionalInterface
    interface Replacement {
        void move() throws IOException;
    }

    // A short-lived reader can deny atomic replacement on Windows. Keep the
    // staged file and the original intact between attempts. Never retry other errors.
    static void retryReplacement(Replacement operation) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                operation.move();
                return;
            } catch (AccessDeniedException denied) {
                if (attempt == 4) throw denied;
                try {
                    Thread.sleep(5L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    denied.addSuppressed(interrupted);
                    throw denied;
                }
            }
        }
    }

    private static Path getConfigPath() {
        return FabricLoader.getInstance()
                .getConfigDir()
                .resolve("voxy-config.json");
    }

    public boolean isRenderingEnabled() {
        return VoxyCommon.isAvailable() && this.enabled && this.enableRendering;
    }
}
