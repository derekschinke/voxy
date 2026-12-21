package me.cortex.voxy.client.mixin.iris;

import org.spongepowered.asm.mixin.injection.ModifyVariable;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.Gl41PackedDepth;
import me.cortex.voxy.client.core.Gl41VoxyFrame;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.IrisDimensionFog;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.LeafLighting;
import me.cortex.voxy.client.iris.VulkanVoxyFrame;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.shaderpack.properties.ShaderProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Function;

@Mixin(value = ProgramSet.class, remap = false)
public class MixinProgramSet implements IGetVoxyPatchData {
    @Unique IrisShaderPatch patchData;

    // Iris can keep the same programs when Voxy is toggled. The per-frame
    // fog uniform disables the override until Voxy is drawing the world.
    @ModifyVariable(method = "<init>", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0)
    private static Function<AbsolutePackPath, String> voxy$adaptPackShaders(Function<AbsolutePackPath, String> provider,
            AbsolutePackPath directory) {
        boolean adaptFragments = VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.usesPackFragments()
                && voxy$hasTerrainPatch(provider, directory);
        return path -> {
            String shader = provider.apply(path);
            if (shader == null || !path.getPathString().endsWith(".fsh")) return shader;
            String fogShader = IrisDimensionFog.applyToPack(shader);
            if (fogShader != shader && Boolean.getBoolean("voxy.debug")) {
                me.cortex.voxy.common.Logger.info("Voxy enabled Iris dimension fog in " + path);
            }
            // Match both depth samplers before GL 4.1 combines them into one texture.
            if (adaptFragments && (VulkanVoxyFrame.enabled() || Gl41VoxyFrame.enabled())) {
                fogShader = IrisDimensionFog.preserveEndBeamRange(fogShader);
            }
            if (Gl41VoxyFrame.enabled()) {
                String packed = Gl41PackedDepth.adapt(fogShader);
                if (packed != fogShader && Boolean.getBoolean("voxy.debug")) {
                    me.cortex.voxy.common.Logger.info("Voxy combined depth samplers in " + path);
                }
                fogShader = packed;
            }
            if (!adaptFragments) return fogShader;
            shader = fogShader;
            if (me.cortex.voxy.client.VoxyClient.usesGl41()) {
                String adjusted = LeafLighting.stabilizeHighlights(shader);
                if (adjusted != shader && Boolean.getBoolean("voxy.debug")) {
                    me.cortex.voxy.common.Logger.info("Voxy enabled Iris leaf highlight filtering in " + path);
                }
                shader = adjusted;
            }
            // OpenGL writes terrain depth before deferred clouds. Complementary
            // otherwise treats the upper half of a distant ridge as empty sky.
            if (me.cortex.voxy.client.VoxyClient.usesGl41() && shader.contains("vec4 GetClouds(")
                    && shader.contains("float lViewPosM = lViewPos < renderDistance * 1.5")) {
                shader = shader.replace("float lViewPosM = lViewPos < renderDistance * 1.5",
                        "float lViewPosM = (skyFade < 0.999 || lViewPos < renderDistance * 1.5)");
                if (Boolean.getBoolean("voxy.debug")) {
                    me.cortex.voxy.common.Logger.info("Voxy preserved terrain depth for Iris clouds in " + path);
                }
            }
            if (!shader.contains("void DoBorderFog(") || !shader.contains("lPos / renderDistance")) return shader;
            if (Boolean.getBoolean("voxy.debug")) {
                me.cortex.voxy.common.Logger.info("Voxy extended Iris border fog for " + path);
            }
            return shader.replace("void DoBorderFog(", "uniform float voxyFogDistance;\nvoid DoBorderFog(")
                    .replace("lPos / renderDistance", "lPos / max(renderDistance, voxyFogDistance)");
        };
    }

    @Unique
    private static boolean voxy$hasTerrainPatch(Function<AbsolutePackPath, String> provider, AbsolutePackPath directory) {
        try {
            String patch = provider.apply(directory.resolve("voxy.json"));
            return patch != null && patch.contains("opaqueDrawBuffers") && patch.contains("vxRenderDistance");
        } catch (RuntimeException failure) {
            return false;
        }
    }

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;locateDirectives()V", shift = At.Shift.BEFORE))
    private void voxy$injectPatchMaker(AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider, ShaderProperties shaderProperties, ShaderPack pack, CallbackInfo ci) {
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) return;
        if (IrisUtil.usesPackFragments()) {
            try {
                this.patchData = IrisShaderPatch.makePatch(pack, directory, sourceProvider);
            } catch (Exception | LinkageError failure) {
                me.cortex.voxy.common.Logger.warn("Unable to load the terrain shader patch", failure);
            }
        } else if (IrisUtil.supportsOpenGlShaders()) {
            this.patchData = IrisShaderPatch.makePatch(pack, directory, sourceProvider);
        }
    }


    @Override
    public IrisShaderPatch voxy$getPatchData() {
        return this.patchData;
    }
}
