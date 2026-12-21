package me.cortex.voxy.client.iris;

import com.google.gson.JsonParseException;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;

import java.util.Arrays;
import java.util.Map;

import static org.lwjgl.opengl.GL33C.*;

/** Parse actual shader-patch input without a graphics context or an Iris installation in a running game. */
public final class IrisShaderPatchRegression {
    private static final String BASE = """
            {"version":1, "uniforms":["vxProj","vxRenderDistance"], "opaquePatchData":"opaque",
             "opaqueDrawBuffers":[0,6], "translucentDrawBuffers":[16,1]
            """;

    private static IrisShaderPatch parse(String options) {
        return IrisShaderPatch.parse(null, BASE + options + "}", ignored -> null);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void reject(String input) {
        try {
            IrisShaderPatch.parse(null, input, ignored -> null);
            throw new AssertionError("Accepted invalid patch " + input);
        } catch (JsonParseException expected) {
            check(!expected.getMessage().isBlank(), "Missing invalid-patch diagnostic");
        }
    }

    public static void main(String[] args) {
        var directory = AbsolutePackPath.fromAbsolutePath("/world0");
        check(IrisShaderPatch.makePatch(null, directory, path -> null) == null, "absent JSON");
        check(IrisShaderPatch.makePatch(null, directory, path -> " \n") == null, "blank JSON");
        var defaults = parse("");
        check(defaults.getPatchTranslucentSource() == null && defaults.getTAAShift() == null, "opaque-only");
        check(defaults.emitToVanillaDepth() && !defaults.skipShaderDepthHackFix() && !defaults.useViewportDims()
                && !defaults.useDynamicFarPlane(), "depth defaults");
        check(Arrays.equals(defaults.getRenderScale(), new float[]{1, 1}), "unscaled defaults");
        check(defaults.getBlendState(0) == null && defaults.getSSBOs().isEmpty(), "empty bindings");
        var external = Map.of("voxy_taa.glsl", "{return vec2(0.5);}", "voxy_opaque.glsl", "replacement",
                "voxy_translucent.glsl", "water");
        var patch = IrisShaderPatch.parse(null, BASE + """
                , "taaOffset":"inline", "translucentPatchData":"unused", "excludeLodsFromVanillaDepth":true,
                "skipShaderDepthHackFix":true, "useViewportDims":true, "useDynamicFarPlane":true,
                "renderScale":[0.5,0.75], "samplers":{"shadowtex0":"sampler2DShadow","colortex0":null},
                "ssbos":{-1:"struct Element {int item;};", 3:"{Element elements[];}"},
                "blending":{-1:"off", 0:["src_alpha","GL_ONE_MINUS_SRC_ALPHA","ONE","GL_ONE_MINUS_SRC_ALPHA"]}}
                """, external::get);
        check(patch.getPatchOpaqueSource().equals("replacement") && patch.getPatchTranslucentSource().equals("water")
                && patch.getTAAShift().equals(external.get("voxy_taa.glsl")), "external overrides");
        check(Arrays.equals(patch.getOpqaueTargets(), new int[]{0, 6})
                && Arrays.equals(patch.getTranslucentTargets(), new int[]{16, 1}), "output mapping");
        check(!patch.emitToVanillaDepth() && patch.skipShaderDepthHackFix() && patch.useViewportDims()
                && patch.useDynamicFarPlane(), "depth switches");
        check(Arrays.equals(patch.getRenderScale(), new float[]{.5f, .75f}), "unequal scales");
        check(Arrays.equals(parse(",renderScale:[0.75]").getRenderScale(), new float[]{.75f, .75f}), "single scale");
        check(patch.getSamplerSet().get("shadowtex0").equals("sampler2DShadow")
                && patch.getSamplerSet().get("colortex0").equals("sampler2D"), "typed samplers");
        check(parse(",samplers:[shadowtex,noisetex]").getSamplerSet().get("shadowtex").equals("sampler2DShadow"), "sampler list");
        check(patch.getSSBOs().remove(-1) != null && patch.getSSBOs().size() == 2, "per-renderer SSBO snapshots");
        check(patch.getBlendState(1).off() && patch.getBlendState(0).sRGB() == GL_SRC_ALPHA
                && patch.getBlendState(0).dA() == GL_ONE_MINUS_SRC_ALPHA, "blend by location");
        var factors = "ZERO ONE SRC_COLOR ONE_MINUS_SRC_COLOR SRC_ALPHA ONE_MINUS_SRC_ALPHA DST_ALPHA ONE_MINUS_DST_ALPHA DST_COLOR ONE_MINUS_DST_COLOR SRC_ALPHA_SATURATE CONSTANT_COLOR ONE_MINUS_CONSTANT_COLOR CONSTANT_ALPHA ONE_MINUS_CONSTANT_ALPHA SRC1_COLOR ONE_MINUS_SRC1_COLOR SRC1_ALPHA ONE_MINUS_SRC1_ALPHA".split(" ");
        var values = new int[]{GL_ZERO, GL_ONE, GL_SRC_COLOR, GL_ONE_MINUS_SRC_COLOR, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                GL_DST_ALPHA, GL_ONE_MINUS_DST_ALPHA, GL_DST_COLOR, GL_ONE_MINUS_DST_COLOR, GL_SRC_ALPHA_SATURATE,
                GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR, GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA,
                GL_SRC1_COLOR, GL_ONE_MINUS_SRC1_COLOR, GL_SRC1_ALPHA, GL_ONE_MINUS_SRC1_ALPHA};
        for (int i = 0; i < factors.length; i++) {
            check(parse(",blending:\"" + factors[i] + " ZERO ONE ZERO\"").getBlendState(1).sRGB() == values[i], factors[i]);
        }
        check(parse(",taaOffset:\"{\\nreturn vec2(0.0);}\"").getTAAShift().contains("\n"), "escaped newline");
        check(parse(",taaOffset:\"{\n// quote \"in comments\"\nreturn vec2(0.0);}\"").getTAAShift()
                .contains("\"in comments\""), "legacy inline shader");
        for (String invalid : new String[]{"version:2", "opaquePatchData:'   '", "opaqueDrawBuffers:null",
                "translucentDrawBuffers:null", "translucentDrawBuffers:[2,-1]", "opaqueDrawBuffers:[3,3]",
                "uniforms:[null]", "samplers:[null]", "samplers:{tex:3}", "ssbos:{-2:'bad'}",
                "renderScale:[0]", "renderScale:[1,-1]", "renderScale:[1,2,3]", "renderScale:[NaN]",
                "blending:{-1:'off',0:null}", "blending:{0:'ONE ZERO'}", "blending:{1:[ONE]}",
                "blending:{-1:'off',0:'ONE ZERO BAD ZERO'}", "blending:{2:'off'}", "blending:{-2:'off'}"}) {
            reject(BASE + "," + invalid + "}");
        }
        System.out.println("Iris shader patch parsing, external sources, 19 blend factors and invalid pack checks passed");
    }
}
