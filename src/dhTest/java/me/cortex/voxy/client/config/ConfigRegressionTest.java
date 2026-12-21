package me.cortex.voxy.client.config;

import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.common.util.cpu.CpuLayout;

public class ConfigRegressionTest {
    public static void main(String[] args) {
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
}
