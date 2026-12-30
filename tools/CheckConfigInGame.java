package vktest;

import me.cortex.voxy.client.DebugEntries;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.client.config.structure.StatefulOption;
import net.minecraft.resources.Identifier;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;

/** Optional test-driver extension. Compile only inside a disposable 26.4 client. */
final class CheckConfigInGame {
    private static final boolean upstream = Boolean.parseBoolean(System.getProperty("voxy.upstreamConfig", "true"));
    private static final Map<String,Object> defaults = new LinkedHashMap<>();
    static {
        var base = new VoxyConfig();
        defaults.put("enabled", true);
        defaults.put("thread_count", base.serviceThreads);
        defaults.put("use_sodium_threads", true);
        defaults.put("ingest_enabled", true);
        defaults.put("rendering", true);
        defaults.put("subdivsize", 37);
        defaults.put("render_distance", 256);
        defaults.put("nether_fog_distance", 0);
        defaults.put("end_fog_distance", 0);
        defaults.put("eviromental_fog", NormalRenderPipeline.FogMode.FOG_AND_FADE);
        defaults.put("ssao_mode", SSAO.SSAOMode.AUTO);
    }

    @SuppressWarnings("unchecked")
    static StatefulOption<Object> option(String name) {
        var id = Identifier.parse("voxy:" + name);
        return (StatefulOption<Object>)Objects.requireNonNull(ConfigManager.CONFIG.getOption(id), name);
    }

    static void expect(boolean ok, String reason) {
        if (!ok) throw new AssertionError("Voxy settings " + reason);
    }

    static boolean check(String command, int tick) {
        var config = ConfigManager.CONFIG;
        var current = VoxyConfig.CONFIG;
        if (tick == 1) {
            switch (command) {
                case "config-cancel" -> {
                    if (upstream) defaults.replaceAll((key, ignored) -> option(key).getBinding().load());
                    if (!VoxyClient.usesGl41()) {
                        var stream = AbstractUploadStream.INSTANCE();
                        int alignment = stream.baseAlignment();
                        for (int size : new int[]{0, 1, alignment - 1, alignment, alignment + 1}) {
                            int expected = ((size + alignment - 1) / alignment) * alignment;
                            expect(UploadStream.alignUpAlloc(size) == expected && stream.alignUpAlloc(size) == expected,
                                    "GL allocation alignment " + size);
                        }
                        System.out.println("[VoxyConfigCheck] PASS static and instance GL alignment " + alignment);
                    }
                    DebugEntries.onRebuild(Map.of(), List.of());
                    DebugEntries.onRegistryRebuild(Map.of());
                    expect(DebugEntries.GPU_DEBUG.equals(DebugEntries.GPU_DEBUG_KEY.identifier()), "debug identifiers");
                    expect(current.enabled && current.enableRendering && !current.ingestEnabled, "initial settings");
                    boolean pack = IrisUtil.irisShadersEnabledInConfig();
                    for (String key : List.of("eviromental_fog", "ssao_mode"))
                        expect(option(key).isEnabled() != pack, "shader availability " + key);
                    option("enabled").modifyValue(false);
                    for (String key : defaults.keySet()) {
                        expect(option(key).isEnabled() == key.equals("enabled"), "master dependency " + key);
                    }
                    config.resetAllOptionsFromBindings();
                    option("rendering").modifyValue(false);
                    for (String key : List.of("subdivsize", "render_distance", "nether_fog_distance", "end_fog_distance",
                            "eviromental_fog", "ssao_mode")) {
                        expect(!option(key).isEnabled(), "render dependency " + key);
                    }
                    option("ingest_enabled").modifyValue(true);
                    config.resetAllOptionsFromBindings();
                    for (String key : defaults.keySet()) expect(!option(key).hasChanged(), "cancel " + key);
                    expect(current.enabled && current.enableRendering && !current.ingestEnabled, "cancel changed binding");
                }
                case "config-workers" -> {
                    expect(current.dontUseSodiumBuilderThreads && current.serviceThreads == 1, "initial worker binding");
                    option("thread_count").modifyValue(2);
                    config.applyOption(Identifier.parse("voxy:thread_count"));
                }
                case "config-reset" -> {
                    defaults.forEach((key, expected) -> {
                        var item = option(key);
                        item.resetToDefault();
                        expect(item.getValidatedValue().equals(expected), "reset " + key + " got " + item.getValidatedValue());
                    });
                    config.applyAllOptions();
                }
                case "config-stop", "config-start" -> {
                    option("enabled").modifyValue(command.equals("config-start"));
                    config.applyOption(Identifier.parse("voxy:enabled"));
                }
                default -> throw new IllegalArgumentException(command);
            }
        }
        if (tick < 10) return false;
        if (command.equals("config-workers")) {
            var workers = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.isAlive() && t.getName().startsWith("Dedicated Voxy Worker #")).count();
            expect(current.serviceThreads == 2 && workers == 2, "actual worker count " + workers);
        }
        if (command.equals("config-reset")) {
            defaults.forEach((key, expected) -> {
                var item = option(key);
                expect(item.getAppliedValue().equals(expected) && item.getBinding().load().equals(expected), "apply " + key);
            });
            if (!upstream) expect(current.subDivisionSize == 64f && !current.dontUseSodiumBuilderThreads, "factory values");
        }
        var active = !command.equals("config-stop");
        expect(current.enabled == active && (VoxyCommon.getInstance() != null) == active
                && (IVoxyRenderSystemHolder.getNullable() != null) == active, "instance or renderer " + command);
        System.out.println("[VoxyConfigCheck] PASS " + command);
        return true;
    }
}
