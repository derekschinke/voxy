package me.cortex.voxy.client.config;

import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.common.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Comparator;
import java.util.HashSet;

public class ConfigRegressionTest {
    private static void checkReplacement() throws Exception {
        int[] calls = {0};
        VoxyConfig.retryReplacement(() -> {
            if (++calls[0] < 3) throw new java.nio.file.AccessDeniedException("temporary");
        });
        if (calls[0] != 3) throw new AssertionError("Transient replacement failure");
        calls[0] = 0;
        try {
            VoxyConfig.retryReplacement(() -> {
                calls[0]++;
                throw new java.nio.file.AccessDeniedException("persistent");
            });
            throw new AssertionError("Persistent failure swallowed");
        } catch (java.nio.file.AccessDeniedException expected) {
            if (calls[0] != 5) throw new AssertionError("Incorrect retry limit");
        }
        calls[0] = 0;
        try {
            VoxyConfig.retryReplacement(() -> {
                calls[0]++;
                throw new java.io.IOException("unrelated");
            });
            throw new AssertionError("Unrelated failure swallowed");
        } catch (java.io.IOException expected) {
            if (calls[0] != 1) throw new AssertionError("Unexpected retry");
        }
    }

    public static void main(String[] args) throws Exception {
        checkReplacement();
        checkSettingsFile();
        if (!VoxyConfigMenu.compositorOptionsEnabled(false, false, false)
                || VoxyConfigMenu.compositorOptionsEnabled(true, false, false)
                || !VoxyConfigMenu.compositorOptionsEnabled(true, true, false)
                || VoxyConfigMenu.compositorOptionsEnabled(true, true, true))
            throw new AssertionError("Unexpected fog and SSAO control availability");
        var c = new VoxyConfig();
        if (!c.enabled || !c.ingestEnabled || !c.enableRendering || c.dontUseSodiumBuilderThreads
                || c.serviceThreads != Math.max(1, (int) (CpuLayout.getCoreCount() / 1.5))
                || c.renderSections() != 16f || c.subDivisionSize != 64f || c.endFogDistance != 0
                || c.netherFogDistance != 0 || c.getFogMode() != NormalRenderPipeline.FogMode.FOG_AND_FADE
                || c.getSSAOMode() != SSAO.SSAOMode.AUTO) throw new AssertionError("Default settings");
        for (var mode : NormalRenderPipeline.FogMode.values()) {
            c.setFogMode(mode);
            if (c.getFogMode() != mode) throw new AssertionError(mode);
        }
        for (var mode : SSAO.SSAOMode.values()) {
            c.setSSAOMode(mode);
            if (c.getSSAOMode() != mode) throw new AssertionError(mode);
        }
        if (VoxyConfigMenu.ln2subDiv(VoxyConfigMenu.subDiv2ln(c.subDivisionSize)) != 64f)
            throw new AssertionError("Reset changed the default subdivision size");
        for (int i = 0; i <= 100; i++) {
            if (VoxyConfigMenu.subDiv2ln(VoxyConfigMenu.ln2subDiv(i)) != i) throw new AssertionError("Slider drift " + i);
        }
        c.sectionRenderDistance = 64;
        if (c.maxRenderSections() != 64 || c.renderSections() * 32 != 2048)
            throw new AssertionError("Missing upstream maximum distance");
        var limited = new VoxyConfig() {
            @Override public int maxRenderSections() { return 16; }
        };
        limited.sectionRenderDistance = 64;
        if (limited.renderSections() * 512 != 8192 || limited.sectionRenderDistance != 64)
            throw new AssertionError("Runtime limit must preserve the saved cross-backend distance");
        c.subDivisionSize = Float.NaN;
        c.sectionRenderDistance = Float.POSITIVE_INFINITY;
        c.serviceThreads = -1;
        c.netherFogDistance = -10;
        c.endFogDistance = Integer.MAX_VALUE;
        c.sanitize();
        if (c.subDivisionSize != 64 || c.sectionRenderDistance != 16 || c.serviceThreads != 1
                || c.netherFogDistance != 0 || c.endFogDistance != 128) throw new AssertionError("Invalid inputs");
    }

    private static void checkSettingsFile() throws Exception {
        String previousMode = System.getProperty("voxy.upstreamConfig");
        var folder = Files.createTempDirectory("voxy-global-settings");
        var file = folder.resolve("voxy-config.json");
        boolean quiet = Logger.SHUTUP;
        try {
            var config = VoxyConfig.loadOrCreate(file);
            if (!Files.isRegularFile(file)) throw new AssertionError("No new config");
            int combinations = 0;
            for (var fog : NormalRenderPipeline.FogMode.values()) {
                for (var ssao : SSAO.SSAOMode.values()) {
                    for (int bits = 0; bits < 16; ++bits) {
                        config.enabled = (bits & 1) != 0;
                        config.enableRendering = (bits & 2) != 0;
                        config.dontUseSodiumBuilderThreads = (bits & 4) != 0;
                        config.ingestEnabled = (bits & 8) != 0;
                        config.setFogMode(fog);
                        config.setSSAOMode(ssao);
                        config.subDivisionSize = VoxyConfigMenu.ln2subDiv((bits * 7) % 101);
                        config.sectionRenderDistance = 64f - bits / 16f;
                        config.serviceThreads = Math.min(bits + 1, Math.max(1, CpuLayout.getCoreCount()));
                        config.netherFogDistance = bits;
                        config.endFogDistance = 128 - bits;
                        config.save(file);
                        var saved = VoxyConfig.loadOrCreate(file);
                        if (saved.enabled != config.enabled || saved.enableRendering != config.enableRendering
                                || saved.dontUseSodiumBuilderThreads != config.dontUseSodiumBuilderThreads
                                || saved.ingestEnabled != config.ingestEnabled
                                || saved.getFogMode() != fog || saved.getSSAOMode() != ssao
                                || saved.subDivisionSize != config.subDivisionSize
                                || saved.sectionRenderDistance != config.sectionRenderDistance
                                || saved.serviceThreads != config.serviceThreads
                                || saved.netherFogDistance != bits || saved.endFogDistance != 128 - bits)
                            throw new AssertionError("Changed settings after reopen " + Files.readString(file));
                        combinations++;
                    }
                }
            }
            // Explicitly opting out preserves the broken file and uses factory reset values.
            System.setProperty("voxy.upstreamConfig", "false");
            if (VoxyConfigMenu.resetValues(config).sectionRenderDistance != 16)
                throw new AssertionError("Missing factory reset opt-out");
            Logger.SHUTUP = true;
            var broken = List.of("".getBytes(), "null".getBytes(), "{".getBytes(), "[]".getBytes(),
                    "{\"service_threads\":{}}".getBytes(), new byte[]{(byte)0xC3, 0x28});
            for (var bytes : broken) {
                Files.write(file, bytes);
                var fallback = VoxyConfig.loadOrCreate(file);
                fallback.enabled = false;
                fallback.save(file);
                if (!Arrays.equals(bytes, Files.readAllBytes(file))) throw new AssertionError("Overwrote invalid file");
            }
            String oldMode = System.getProperty("voxy.upstreamConfig");
            try {
                System.clearProperty("voxy.upstreamConfig");
                if (VoxyConfigMenu.resetValues(config) != config)
                    throw new AssertionError("Menu lost its opening settings");
                var previous = new HashSet<Path>();
                for (var bytes : broken) {
                    Files.write(file, bytes);
                    var fallback = VoxyConfig.loadOrCreate(file);
                    if (!fallback.enabled || fallback.sectionRenderDistance != 16)
                        throw new AssertionError("Reset omitted defaults");
                    try (var files = Files.list(folder)) {
                        var saved = files.filter(f -> f.toString().endsWith(".bak") && !previous.contains(f)).toList();
                        if (saved.size() != 1 || !Arrays.equals(bytes, Files.readAllBytes(saved.getFirst())))
                            throw new AssertionError("Missing byte-exact malformed file backup");
                        previous.add(saved.getFirst());
                    }
                    if (!Files.readString(file).contains("\"enabled\": true")) throw new AssertionError("No replacement");
                    fallback.enabled = false;
                    fallback.save(file);
                    if (VoxyConfig.loadOrCreate(file).enabled) throw new AssertionError("Reset config read-only");
                }
                if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Path linked = folder.resolve("linked-config");
                    Files.writeString(file, "{");
                    Files.createSymbolicLink(linked, file.getFileName());
                    VoxyConfig.loadOrCreate(linked).save(linked);
                    if (!Files.isSymbolicLink(linked) || !Files.readString(file).equals("{"))
                        throw new AssertionError("Link target was rewritten during recovery");
                }
                System.setProperty("voxy.upstreamConfig", "true");
                if (VoxyConfigMenu.resetValues(config) != config)
                    throw new AssertionError("Explicit compatibility selector changed");
                System.out.println("PASS 26.3 settings recovery with six byte-exact backups");
            } finally {
                if (oldMode == null) System.clearProperty("voxy.upstreamConfig");
                else System.setProperty("voxy.upstreamConfig", oldMode);
            }
            var edited = "{\"service_threads\":-3,\"extra\":42}";
            Files.writeString(file, edited);
            var repaired = VoxyConfig.loadOrCreate(file);
            if (!edited.equals(Files.readString(file)) || repaired.serviceThreads != 1)
                throw new AssertionError("Repaired file lost on read");
            repaired.save(file);
            if (!Files.readString(file).contains("\"service_threads\": 1")) throw new AssertionError("Still read-only");
            System.out.println("PASS global settings " + combinations + " round trips, " + broken.size() + " malformed files and repair");
        } finally {
            if (previousMode == null) System.clearProperty("voxy.upstreamConfig");
            else System.setProperty("voxy.upstreamConfig", previousMode);
            Logger.SHUTUP = quiet;
            try (var paths = Files.walk(folder)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
