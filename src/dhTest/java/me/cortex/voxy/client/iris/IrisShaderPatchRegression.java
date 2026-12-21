package me.cortex.voxy.client.iris;

import com.google.gson.JsonParseException;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;

import me.cortex.voxy.client.core.Gl41PackedDepth;
import me.cortex.voxy.client.core.RenderProperties;
import net.irisshaders.iris.gl.uniform.UniformType;
import org.joml.Matrix4f;

import java.util.Arrays;
import java.util.List;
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
        IrisCompatibilityTest.verify();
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
        check(patch.fitsViewport(4096, 2048, 2048) && !patch.fitsViewport(4096, 4096, 2048), "device size limits");
        check(parse(",blending:'ONE ZERO SRC1_ALPHA ONE'").getBlendState(1).usesSecondarySource(), "dual source");
        check(!patch.getBlendState(0).usesSecondarySource(), "single source");
        testDesktopSamplerTargets();
        testUniforms();
        testDepth();
        System.out.println("Iris shader patch parsing, external sources, 19 blend factors and invalid pack checks passed");
    }

    private static void testDesktopSamplerTargets() {
        // The desktop renderer shares a 2D texture binding cache with Iris.
        // Other targets can coexist on the same unit and must use their own binding.
        for (String type : List.of("sampler2D", "sampler2DShadow", "isampler2D", "usampler2D")) {
            check(IrisVoxyRenderPipelineData.usesTrackedTexture2D(type), "untracked 2D sampler " + type);
        }
        for (String type : List.of("sampler1D", "sampler3D", "samplerCube", "sampler2DMS",
                "sampler2DRect", "samplerCubeShadow", "isampler2DArray", "sampler2DArrayShadow",
                "usamplerBuffer", "usampler2DMSArray")) {
            check(!IrisVoxyRenderPipelineData.usesTrackedTexture2D(type), "wrong 2D target for " + type);
        }
    }

    private static void testUniforms() {
        var forward = new Matrix4f().perspective(1f, 1.5f, 8f, 48000f, false);
        for (boolean reversed : new boolean[]{false, true}) {
            for (boolean zeroToOne : new boolean[]{false, true}) {
                var nativeClip = new Matrix4f().perspective(1f, 1.5f, reversed ? 48000f : 8f,
                        reversed ? 8f : 48000f, zeroToOne);
                var properties = new RenderProperties(zeroToOne, reversed, false);
                check(VoxyUniforms.toPackProjection(properties, nativeClip).equals(forward, 0.00001f),
                        "clip conversion " + properties);
            }
        }
        var camera = new Matrix4f().translation(8, 9, 10);
        var history = new VoxyUniforms.PreviousMat(() -> camera);
        check(history.get().equals(camera), "first frame motion");
        camera.translation(18, 19, 20);
        check(history.get().equals(new Matrix4f().translation(8, 9, 10)), "previous frame motion");
        check(history.get().equals(camera), "camera history copy");

        var left = new Object();
        var right = new Object();
        camera.translation(-1, 0, 0);
        check(history.get(left).equals(camera), "left first frame");
        camera.translation(1, 0, 0);
        check(history.get(right).equals(camera), "right first frame");
        camera.translation(-1, 0, 1);
        check(history.get(left).equals(new Matrix4f().translation(-1, 0, 0)), "left previous frame");
        camera.translation(1, 0, 1);
        check(history.get(right).equals(new Matrix4f().translation(1, 0, 0)), "right previous frame");
        check(history.get().equals(new Matrix4f().translation(18, 19, 20)), "main history after stereo");

        long[] offsets = new long[3];
        var block = IrisVoxyRenderPipelineData.createUniformLayoutStructAndUpdater(List.of(
                new IrisVoxyRenderPipelineData.UniformWritingHolder("projection", UniformType.MAT3, n -> ptr -> offsets[0] = n),
                new IrisVoxyRenderPipelineData.UniformWritingHolder("viewSize", UniformType.VEC2, n -> ptr -> offsets[1] = n),
                new IrisVoxyRenderPipelineData.UniformWritingHolder("time", UniformType.FLOAT, n -> ptr -> offsets[2] = n)));
        block.updater().accept(0);
        check(block.size() == 64 && Arrays.equals(offsets, new long[]{0, 48, 56}), "std140 layout and trailing alignment");
        String declarations = "uniform highp float viewWidth, viewHeight; uniform sampler2D a,b;";
        check(PackUniforms.splitDeclarations(declarations).equals("uniform highp float viewWidth;uniform highp float viewHeight;"
                + " uniform sampler2D a;uniform sampler2D b;"), "grouped uniforms and samplers");
        var requested = new java.util.LinkedHashMap<>(Map.of("packOverride", "sampler2DShadow"));
        var code = PackUniforms.discoverSamplers(requested, PackUniforms.splitDeclarations("""
                // uniform sampler2DShadow shadowtex0;
                /* uniform samplerCube invalid;
                   vec3 old = texture(invalid, dir).rgb; */
                uniform sampler2D shadowtex0, packOverride;
                uniform highp sampler3D other;
                """));
        check(requested.equals(Map.of("packOverride", "sampler2DShadow", "shadowtex0", "sampler2D",
                "other", "sampler3D")) && !code.contains("invalid"), "sampler declarations, comments and overrides");
    }

    // A water patch shares a helper with a color input and has two depth exits.
    public static String depthProbe(boolean gl41) {
        return IrisShaderPatch.adaptDepthWrites("""
                #define Z_SCENE gdepthtex
                #define Z_REFLECTION Z_SCENE
                vec4 sampleTap(sampler2D data, vec2 uv) { return textureOffset(data, uv, ivec2(0, 0)); }
                vec4 sampleAlias(sampler2D image, vec2 uv) { return sampleTap(image, uv); }
                void setZ(float z) { gl_FragDepth = z; }
                void voxy_emitFragment(VoxyFragmentParameters p) {
                    vec2 uv = vec2(0.5);
                    float d = sampleAlias(Z_REFLECTION, uv).r;
                    float c = sampleAlias(colortex0, uv).r;
                    vec4 taps = textureGather(vxDepthTexOpaque, uv);
                    float z = texelFetchOffset(vxDepthTexTrans, ivec2(0), 0, ivec2(1, 0)).r;
                    float t = textureGrad(depthtex2, uv, vec2(0), vec2(0)).r;
                    if (d != t || d != z || any(notEqual(taps, vec4(d))) || c != 0.25) discard;
                    if (gl_FragCoord.x < 1.0) return;
                    setZ(d * 0.5);
                    if (gl_FragCoord.x < 2.0) return;
                    gl_FragDepth += 0.125;
                }
                """, gl41);
    }

    private static void testDepth() {
        for (var gl41 : new boolean[]{false, true}) {
            var source = PackDepthReads.adapt(depthProbe(gl41));
            check(source.contains("vxForwardDepth(textureOffset(data,") && source.contains("return textureOffset(data,")
                    && source.contains("sampleAlias(colortex0,") && source.contains("vxDepthAlias_"),
                    "separate depth and color helper calls");
            check(source.contains("vxForwardDepth(textureGrad(depthtex2,")
                    && source.contains("vxForwardDepth(texelFetchOffset(vxDepthTexTrans,")
                    && source.contains("vxForwardGather(textureGather(vxDepthTexOpaque,"), "depth sampling variants");
            check(source.contains("vxPackOutputDepth += 0.125") && source.contains("vxPackOutputFragment(p);"),
                    "depth exits");
        }
        String condition = "#ifdef SPECIAL\nfloat z = texture(depthtex1, p).r;\n#endif";
        check(PackDepthReads.adapt(condition).equals(condition.replace("texture(depthtex1, p)",
                "vxForwardDepth(texture(depthtex1, p))")), "unexpanded compiler directives");
        String nested = "#ifdef Z\ntextureOffset(depthtex1, vec2(texture(depthtex2, p).r), ivec2(0)).r\n#endif";
        check(PackDepthReads.adapt(nested).equals("#ifdef Z\nvxForwardDepth(textureOffset(depthtex1, "
                + "vec2(vxForwardDepth(texture(depthtex2, p)).r), ivec2(0))).r\n#endif"), "nested compiler directives");

        String forward = "void assignZ() { gl_FragDepth = 0.2; } void voxy_emitFragment(VoxyFragmentParameters p) { assignZ(); }";
        String wrapped = IrisShaderPatch.adaptDepthWrites(forward, false);
        check(wrapped.contains("vxPackOutputDepth = 0.2;") && wrapped.contains("gl_FragDepth = 1.0 - vxPackOutputDepth;"),
                "helper depth writes");
        check(IrisShaderPatch.adaptDepthWrites(forward, true).contains("gl_FragDepth = vxDepth(vxPackOutputDepth);"),
                "Apple depth writes");
        String comment = "// gl_FragDepth = 0.2;";
        check(IrisShaderPatch.adaptDepthWrites(comment, true).equals(comment), "commented depth writes");

        String prefix = """
                uniform sampler2D vxDepthTexOpaque;
                uniform sampler2D vxDepthTexTrans;
                vec3 relative = texture(vxDepthTexOpaque, uv).rgb * texture(extra, uv).r;
                // texture(vxDepthTexOpaque, uv).r
                float water = texelFetch(vxDepthTexTrans, ivec2(uv * vec2(size)), 0).x;
                """;
        check(Gl41PackedDepth.adapt(prefix).equals(prefix), "unmatched depth reads");
        String packed = Gl41PackedDepth.adapt(prefix + "float solid = textureLod(vxDepthTexOpaque, vec2(uv), 0.0).r;");
        check(packed.contains("vec3 relative = texture(vxDepthTexOpaque, uv).rgb * texture(extra, uv).r;")
                && packed.contains("texelFetch(vxPackedTerrainDepth, ivec2(uv * vec2(size)), 0).g")
                && packed.contains("textureLod(vxPackedTerrainDepth, vec2(uv), 0.0).r"), "balanced packed depth reads");
        String offsets = Gl41PackedDepth.adapt(prefix
                + "float solid = textureGrad(vxDepthTexOpaque, uv, dx, dy).r;"
                + "float tap = textureOffset(vxDepthTexTrans, uv, ivec2(-1, 2)).r;"
                + "float texel = texelFetchOffset(vxDepthTexOpaque, p, 0, ivec2(0)).x;");
        check(offsets.contains("textureGrad(vxPackedTerrainDepth, uv, dx, dy).r")
                && offsets.contains("textureOffset(vxPackedTerrainDepth, uv, ivec2(-1, 2)).g")
                && offsets.contains("texelFetchOffset(vxPackedTerrainDepth, p, 0, ivec2(0)).r"), "packed depth offsets");
        String paired = """
                uniform sampler2D vxDepthTexOpaque;
                uniform highp sampler2D vxDepthTexTrans;
                float z = texture(vxDepthTexOpaque, vec2(texture(vxDepthTexTrans, p).s)).r;
                """;
        check(Gl41PackedDepth.adapt(paired).contains("(1.0 - texture(vxPackedTerrainDepth, "
                + "vec2((1.0 - texture(vxPackedTerrainDepth, p).g))).r)"), "nested packed water reads");
        String indirect = paired + "float d = readBoth(vxDepthTexOpaque, vxDepthTexTrans);";
        check(Gl41PackedDepth.adapt(indirect).equals(indirect), "avoid third active depth sampler");
        VulkanVoxyFrame.clear();
        check(VulkanVoxyFrame.width(false, 700) == 700 && VulkanVoxyFrame.height(true, 512) == 512
                && VulkanVoxyFrame.depthView(true) == 0, "Vulkan frame teardown");
        System.out.println("Iris depth writes, packed reads, camera history and std140 layout passed");
    }
}
