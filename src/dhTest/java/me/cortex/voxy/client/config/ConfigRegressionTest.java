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

public class ConfigRegressionTest {
    public static void main(String[] args) throws Exception {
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
            // Expected failures must leave the original file untouched, even after a save callback.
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
            var edited = "{\"service_threads\":-3,\"extra\":42}";
            Files.writeString(file, edited);
            var repaired = VoxyConfig.loadOrCreate(file);
            if (!edited.equals(Files.readString(file)) || repaired.serviceThreads != 1)
                throw new AssertionError("Repaired file lost on read");
            repaired.save(file);
            if (!Files.readString(file).contains("\"service_threads\": 1")) throw new AssertionError("Still read-only");
            System.out.println("PASS global settings " + combinations + " round trips, " + broken.size() + " malformed files and repair");
        } finally {
            Logger.SHUTUP = quiet;
            try (var paths = Files.walk(folder)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
