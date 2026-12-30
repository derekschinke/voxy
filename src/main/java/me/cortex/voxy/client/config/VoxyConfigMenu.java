package me.cortex.voxy.client.config;

import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.config.SodiumConfigBuilder.*;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.ConfigState;
import net.caffeinemc.mods.sodium.api.config.option.OptionFlag;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.option.Range;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.Locale;

public class VoxyConfigMenu implements ConfigEntryPoint {
    static VoxyConfig resetValues(VoxyConfig opening) {
        return VoxyConfig.upstreamConfig() ? opening : new VoxyConfig();
    }

    @Override
    public void registerConfigLate(ConfigBuilder B) {
        if (!VoxyCommon.isAvailable()) return;//Dont even register the config if its not avalible

        var CFG = VoxyConfig.CONFIG;
        // Sodium snapshots these values when it builds each option. 26.3 used the
        // current bindings as the reset targets, even after custom settings were saved.
        var defaults = resetValues(CFG);

        var cc = B.registerModOptions("voxy", "Voxy", VoxyCommon.MOD_VERSION)
                .setIcon(Identifier.parse("voxy:icon.png"));

        final var RENDER_RELOAD = OptionFlag.REQUIRES_RENDERER_RELOAD.getId().toString();

        SodiumConfigBuilder.buildToSodium(B, cc, CFG::save, postOp->{
                    postOp.register("voxy:update_threads", ()->{
                        var instance = VoxyCommon.getInstance();
                        if (instance != null) {
                            instance.updateDedicatedThreads();
                        }
                    }, "voxy:enabled").register("voxy:iris_reload", IrisUtil::reload);
                },
                new Page(Component.translatable("voxy.config.general"),
                        new Group(
                                new BoolOption(
                                        "voxy:enabled",
                                        Component.translatable("voxy.config.general.enabled"),
                                        ()->CFG.enabled, v->{
                                            CFG.enabled=v;
                                            //we need to special case enabled, since the render reload flag runs befor us and its quite important we get it right
                                            if (v && ClientSessionEvents.inSession) {//We should only load when we are in session
                                                VoxyCommon.createInstance();
                                            }
                                        })
                                        .setDefaultValue(defaults.enabled)
                                        .setPostChangeRunner(c->{
                                            if (!c) {
                                                var vrsh = IVoxyRenderSystemHolder.getNullableHolder();
                                                if (vrsh != null) {
                                                    vrsh.voxy$shutdownRenderer();
                                                }
                                                VoxyCommon.shutdownInstance();
                                            }
                                        }).setPostChangeFlags(RENDER_RELOAD, "voxy:iris_reload").setEnabler(null)
                        ), new Group(
                                new IntOption(
                                        "voxy:thread_count",
                                        Component.translatable("voxy.config.general.serviceThreads"),
                                        ()->CFG.serviceThreads, v->CFG.serviceThreads=v,
                                        new Range(1, CpuLayout.getCoreCount(), 1))
                                        .setDefaultValue(defaults.serviceThreads)
                                        .setPostChangeFlags("voxy:update_threads"),
                                new BoolOption(
                                        "voxy:use_sodium_threads",
                                        Component.translatable("voxy.config.general.useSodiumBuilder"),
                                        ()->!CFG.dontUseSodiumBuilderThreads, v->CFG.dontUseSodiumBuilderThreads=!v)
                                        .setDefaultValue(!defaults.dontUseSodiumBuilderThreads)
                                        .setPostChangeFlags("voxy:update_threads", RENDER_RELOAD)
                        ), new Group(
                                new BoolOption(
                                        "voxy:ingest_enabled",
                                        Component.translatable("voxy.config.general.ingest"),
                                        ()->CFG.ingestEnabled, v->CFG.ingestEnabled=v)
                                        .setDefaultValue(defaults.ingestEnabled)
                        )
                ).setEnabler("voxy:enabled"),
                new Page(Component.translatable("voxy.config.rendering"),
                        new Group(
                                new BoolOption(
                                        "voxy:rendering",
                                        Component.translatable("voxy.config.general.rendering"),
                                        ()->CFG.enableRendering, v->CFG.enableRendering=v)
                                        .setDefaultValue(defaults.enableRendering)
                                        .setPostChangeRunner(c->{
                                            var vrsh = IVoxyRenderSystemHolder.getNullableHolder();
                                            if (vrsh != null) {
                                                if (c) {
                                                    vrsh.voxy$createRenderer();
                                                } else {
                                                    vrsh.voxy$shutdownRenderer();
                                                }
                                            }
                                        },"voxy:enabled", RENDER_RELOAD)
                                        .setPostChangeFlags("voxy:iris_reload")
                                        .setEnabler("voxy:enabled")
                        ), new Group(
                                new IntOption(
                                        "voxy:subdivsize",
                                        Component.translatable("voxy.config.general.subDivisionSize"),
                                        ()->subDiv2ln(CFG.subDivisionSize), v->CFG.subDivisionSize=ln2subDiv(v),
                                        new Range(0, SUBDIV_IN_MAX, 1))
                                        .setDefaultValue(subDiv2ln(defaults.subDivisionSize))
                                        .setFormatter(v->Component.literal(Integer.toString(Math.round(ln2subDiv(v)))))
                                        .setImpact(OptionImpact.HIGH),
                                new IntOption(
                                        "voxy:render_distance",
                                        Component.translatable("voxy.config.general.renderDistance"),
                                        ()->Math.round(CFG.renderSections()*16), v->CFG.sectionRenderDistance=((float)v)/16,
                                        new Range(10, CFG.maxRenderSections()*16, 1))
                                        //The value is stored as a float with respect to the size of top level lods, it its increment is a fraction with respect to the size of the bottom level lod
                                        // the value is displayed as a chunk render distance
                                        .setDefaultValue(Math.round(defaults.renderSections() * 16))
                                        .setFormatter(v->Component.literal(Integer.toString(v*2)))
                                        .setPostChangeRunner(c->{
                                            var vrs = IVoxyRenderSystemHolder.getNullable();
                                            if (vrs != null) {
                                                //CFG.sectionRenderDistance == c/16
                                                vrs.setRenderDistance(CFG.sectionRenderDistance);
                                            }
                                        }, "voxy:rendering", RENDER_RELOAD)
                                        .setImpact(OptionImpact.MEDIUM)
                        ), new Group(
                                new IntOption(
                                        "voxy:nether_fog_distance",
                                        Component.translatable("voxy.config.general.netherFogDistance"),
                                        () -> CFG.netherFogDistance, v -> CFG.netherFogDistance = v,
                                        new Range(0, VoxyConfig.MAX_FOG_DISTANCE, 1))
                                        .setDefaultValue(defaults.netherFogDistance)
                                        .setFormatter(VoxyConfigMenu::formatFogDistance),
                                new IntOption(
                                        "voxy:end_fog_distance",
                                        Component.translatable("voxy.config.general.endFogDistance"),
                                        () -> CFG.endFogDistance, v -> CFG.endFogDistance = v,
                                        new Range(0, VoxyConfig.MAX_FOG_DISTANCE, 1))
                                        .setDefaultValue(defaults.endFogDistance)
                                        .setFormatter(VoxyConfigMenu::formatFogDistance)
                        ), new Group(
                                new EnumOption<>(
                                        "voxy:eviromental_fog",
                                        NormalRenderPipeline.FogMode.class,
                                        Component.translatable("voxy.config.general.environmental_fog"),
                                        CFG::getFogMode, CFG::setFogMode)
                                        .setDefaultValue(defaults.getFogMode())
                                        .setNameProvider(c->Component.translatable("voxy.config.general.environmental_fog."+c.name().toLowerCase(Locale.ROOT)))
                                        .setPostChangeFlags(RENDER_RELOAD),
                                new EnumOption<>("voxy:ssao_mode",
                                        SSAO.SSAOMode.class,
                                        Component.translatable("voxy.config.general.ssao_mode"),
                                        CFG::getSSAOMode, CFG::setSSAOMode)
                                        .setDefaultValue(defaults.getSSAOMode())
                                        .setNameProvider(c->Component.translatable("voxy.config.general.ssao_mode."+c.name().toLowerCase(Locale.ROOT)))
                                        .setImpact(OptionImpact.MEDIUM)//TODO make it on igpus this is high
                                        .setPostChangeFlags(RENDER_RELOAD)
                        ).setEnablerInherit(s -> compositorOptionsEnabled(IrisUtil.irisShadersEnabledInConfig(),
                                VoxyGraphicsBackend.usesNativeVulkanRenderer(), terrainUsesPackTargets()), ConfigState.UPDATE_ON_REBUILD)
                ).setEnablerAND("voxy:enabled", "voxy:rendering"));

    }


    private static boolean terrainUsesPackTargets() {
        var pipeline = IrisUtil.terrainPatchPipeline();
        if (pipeline == null) return false;
        var renderer = IVoxyRenderSystemHolder.getNullable();
        return renderer == null || renderer.vkCore == null || renderer.vkCore.usesPackTargets(pipeline);
    }

    static boolean compositorOptionsEnabled(boolean shaders, boolean nativeVulkan, boolean terrainPatch) {
        // Late Vulkan composition still applies Voxy fog and SSAO, including after pack rejection.
        return !shaders || (nativeVulkan && !terrainPatch);
    }

    private static Component formatFogDistance(int chunks) {
        return switch (chunks) {
            case 0 -> Component.translatable("voxy.config.general.fogDistance.vanilla");
            case 1 -> Component.translatable("voxy.config.general.fogDistance.chunk");
            default -> Component.translatable("voxy.config.general.fogDistance.chunks", chunks);
        };
    }

    private static final int SUBDIV_IN_MAX = 100;
    private static final double SUBDIV_MIN = 28;
    private static final double SUBDIV_MAX = 256;
    private static final double SUBDIV_CONST = Math.log(SUBDIV_MAX/SUBDIV_MIN)/Math.log(2);

    //Input range is 0 to 100
    //Out range is 28->256
    static float ln2subDiv(int in) {
        // The logarithmic slider's nearest step would otherwise apply 63.49775 on reset.
        if (in == subDiv2ln(VoxyConfig.DEFAULT_SUBDIVISION_SIZE)) return VoxyConfig.DEFAULT_SUBDIVISION_SIZE;
        return (float) (SUBDIV_MIN*Math.pow(2, SUBDIV_CONST*((double)in/SUBDIV_IN_MAX)));
    }

    //In range is ... any?
    //Output range is 0 to 100
    static int subDiv2ln(float in) {
        double position = Math.log(in / SUBDIV_MIN) / Math.log(2) / SUBDIV_CONST;
        return Math.clamp(Math.round(position * SUBDIV_IN_MAX), 0, SUBDIV_IN_MAX);
    }
}
