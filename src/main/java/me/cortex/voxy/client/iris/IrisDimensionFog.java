package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.loading.ProgramArrayId;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import org.joml.Vector3f;

public final class IrisDimensionFog {
    private IrisDimensionFog() {}

    // Check the active dimension's deferred pass once when Iris builds its pipeline.
    // A pack can use Voxy lighting without using Complementary's fog function.
    public static boolean usesDimensionFog(ProgramSet programs) {
        for (var pass : programs.getComposite(ProgramArrayId.Deferred)) {
            if (pass != null && pass.getFragmentSource().orElse("").contains("uniform vec3 voxyDimensionFog;")) {
                return true;
            }
        }
        return false;
    }

    // Iris has removed disabled lighting options before it builds these programs.
    public static boolean usesEndBeams(ProgramSet programs) {
        for (var pass : programs.getComposite(ProgramArrayId.Composite)) {
            if (pass != null && pass.getFragmentSource().orElse("").contains("DrawEnderBeams(vlFactor")) {
                return true;
            }
        }
        return false;
    }

    public static boolean endBeamsActive() {
        return Iris.getPipelineManager().getPipelineNullable() instanceof IGetIrisVoxyPipelineData pipeline
                && pipeline.voxy$usesEndBeams();
    }

    public static boolean active() {
        return Iris.getPipelineManager().getPipelineNullable() instanceof IGetIrisVoxyPipelineData pipeline
                && pipeline.voxy$usesDimensionFog();
    }

    public static Vector3f range() {
        var level = Minecraft.getInstance().level;
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (level == null || renderer == null || renderer.dimensionFog == null || !VoxyConfig.CONFIG.isRenderingEnabled()) {
            return new Vector3f();
        }
        var fog = renderer.dimensionFog;
        return new Vector3f(fog.environmentalStart, fog.environmentalEnd, level.dimension() == Level.NETHER ? 1f : 2f);
    }

    // With VOXY defined, Complementary scales its End rays by the entire
    // cache radius. Keep its normal End beam distribution for both near and
    // distant blocks. The pack still traces each ray against both depth maps.
    public static String preserveEndBeamRange(String source) {
        if (!source.contains("DrawEnderBeams(vlFactor") || !source.contains("vxDepthTexOpaque")
                || !source.contains("float fog = lViewPos0 / renderDistance;")
                || !source.contains("float maxDistance = max(1536.0, renderDistance * 0.5);")) return source;
        return source.replace("float fog = lViewPos0 / renderDistance;", "float fog = lViewPos0 / far;")
                .replace("float maxDistance = max(1536.0, renderDistance * 0.5);", "float maxDistance = 1536.0;");
    }

    // Iris has already expanded the pack's includes and conditional options here.
    // Replace only the air part of Complementary's fog, even with border fog disabled.
    public static String applyToPack(String source) {
        int function = source.indexOf("void DoFog(inout vec4 color, inout float skyFade, float lViewPos,");
        if (function < 0 || source.contains("voxyDimensionFog")
                || !source.contains("vec3 netherColor =") || !source.contains("vec3 endSkyColor =")) return source;
        int body = source.indexOf('{', function);
        int water = source.indexOf("if (isEyeInWater == 1) DoWaterFog(color, lViewPos);", body);
        if (body < 0 || water < 0 || source.indexOf('}', body) < water) return source;

        String tint = source.contains("atmColorMult = GetAtmColorMult();") ? "sky *= atmColorMult;" : "";
        return source.substring(0, function) + "uniform vec3 voxyDimensionFog;\n"
                + source.substring(function, body + 1) + AIR_FOG.formatted(tint)
                + source.substring(body + 1, water) + "}\n" + source.substring(water);
    }

    private static final String AIR_FOG = """

            if (voxyDimensionFog.z > 0.0) {
                float span = max(voxyDimensionFog.y - voxyDimensionFog.x, 0.001);
                float opacity = clamp((lViewPos - voxyDimensionFog.x) / span, 0.0, 1.0);
                vec3 sky = voxyDimensionFog.z < 1.5 ? netherColor : endSkyColor;
                %s
                color = mix(color, vec4(sky, 0.0), opacity);
                skyFade = opacity;
            } else {
            """;
}
