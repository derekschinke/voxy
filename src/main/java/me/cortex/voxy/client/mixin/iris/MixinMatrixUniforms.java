package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.VulkanVoxyFrame;
import me.cortex.voxy.client.core.Gl41VoxyFrame;
import me.cortex.voxy.client.iris.IrisDimensionFog;
import me.cortex.voxy.client.iris.VoxyUniforms;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.shaderpack.IdMap;
import net.irisshaders.iris.shaderpack.properties.PackDirectives;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.FrameUpdateNotifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = CommonUniforms.class, remap = false)
public class MixinMatrixUniforms {
    @Inject(method = "addNonDynamicUniforms", at = @At("HEAD"))
    private static void voxy$InjectMatrixUniforms(UniformHolder uniforms, IdMap idMap, PackDirectives directives, FrameUpdateNotifier updateNotifier, CallbackInfo ci) {
        uniforms.uniform3f(UniformUpdateFrequency.PER_FRAME, "voxyDimensionFog", IrisDimensionFog::range);
        if (Gl41VoxyFrame.enabled() || VulkanVoxyFrame.enabled() || (IrisUtil.supportsOpenGlShaders() && VoxyConfig.CONFIG.isRenderingEnabled())) {
            VoxyUniforms.addUniforms(uniforms);
        }
        if (IrisUtil.usesPackFragments()) {
            uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "voxyFogDistance", () -> {
                if (!VoxyConfig.CONFIG.isRenderingEnabled()) return 0;
                return VoxyConfig.CONFIG.renderSections() * 512;
            });
        }
    }
}
