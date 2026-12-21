package me.cortex.voxy.client.iris;

import com.google.gson.*;
import com.google.gson.annotations.JsonAdapter;
import io.github.douira.glsl_transformer.ast.transform.ASTParser;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import me.cortex.voxy.client.mixin.iris.DepthTransformerAccessor;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL40C;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.IntSupplier;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL33.*;

public class IrisShaderPatch {
    public static final int VERSION = ((IntSupplier)()->1).getAsInt();
    public static final int SHADER_DEFINE_VERSION = 3;


    private static final class SSBODeserializer implements JsonDeserializer<Int2ObjectOpenHashMap<String>> {
        @Override
        public Int2ObjectOpenHashMap<String> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            Int2ObjectOpenHashMap<String> ret = new Int2ObjectOpenHashMap<>();
            if (json==null) return null;
            for (var entry : json.getAsJsonObject().entrySet()) {
                int index = Integer.parseInt(entry.getKey());
                if (index < -1 || ret.containsKey(index)) throw new JsonParseException("Invalid SSBO index " + entry.getKey());
                ret.put(index, string(entry.getValue(), "ssbos." + index));
            }
            return ret;
        }
    }
    private static final class SamplerDeserializer implements JsonDeserializer<Object2ObjectLinkedOpenHashMap<String, String>> {
        @Override
        public Object2ObjectLinkedOpenHashMap<String, String> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            Object2ObjectLinkedOpenHashMap<String, String> ret = new Object2ObjectLinkedOpenHashMap<>();
            if (json==null) return null;
            if (json.isJsonArray()) {
                for (var entry : json.getAsJsonArray()) {
                    String name = string(entry, "samplers");
                    ret.put(name, defaultType(name));
                }
            } else {
                for (var entry : json.getAsJsonObject().entrySet()) {
                    String name = entry.getKey();
                    String type = entry.getValue().isJsonNull() ? defaultType(name) : string(entry.getValue(), "samplers." + name);
                    ret.put(name, type);
                }
            }
            ret.forEach((name, type) -> {
                if (!identifier(name) || !type.matches("[iu]?sampler[a-zA-Z0-9_]+")) {
                    throw new JsonParseException("Invalid sampler " + type + " " + name);
                }
            });
            return ret;
        }
    }

    private static String defaultType(String name) {
        return "shadowtex".equals(name) ? "sampler2DShadow" : "sampler2D";
    }

    private static boolean identifier(String value) {
        return value != null && value.matches("[a-zA-Z_][a-zA-Z0-9_]*");
    }

    private static String string(JsonElement value, String field) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank()) {
            throw new JsonParseException("Expected a non-empty string for " + field);
        }
        return value.getAsString();
    }

    public record BlendState(int buffer, boolean off, int sRGB, int dRGB, int sA, int dA) {
        public static BlendState ALL_OFF = new BlendState(-1, true, 0,0,0,0);

        public boolean usesSecondarySource() {
            return !off && (secondary(sRGB) || secondary(dRGB) || secondary(sA) || secondary(dA));
        }

        private static boolean secondary(int value) {
            return value == GL_SRC1_COLOR || value == GL_ONE_MINUS_SRC1_COLOR
                    || value == GL_SRC1_ALPHA || value == GL_ONE_MINUS_SRC1_ALPHA;
        }
    }


    private static final class BlendStateDeserializer implements JsonDeserializer<Int2ObjectMap<BlendState>> {
        private static int parseType(String type) {
            type = type.trim().toUpperCase(Locale.ROOT);
            if (!type.startsWith("GL_")) {
                type = "GL_"+type;
            }
            return switch (type) {
                case "GL_ZERO" -> GL_ZERO;
                case "GL_ONE" -> GL_ONE;
                case "GL_SRC_COLOR" -> GL_SRC_COLOR;
                case "GL_ONE_MINUS_SRC_COLOR" -> GL_ONE_MINUS_SRC_COLOR;
                case "GL_SRC_ALPHA" -> GL_SRC_ALPHA;
                case "GL_ONE_MINUS_SRC_ALPHA" -> GL_ONE_MINUS_SRC_ALPHA;
                case "GL_DST_ALPHA" -> GL_DST_ALPHA;
                case "GL_ONE_MINUS_DST_ALPHA" -> GL_ONE_MINUS_DST_ALPHA;
                case "GL_DST_COLOR" -> GL_DST_COLOR;
                case "GL_ONE_MINUS_DST_COLOR" -> GL_ONE_MINUS_DST_COLOR;
                case "GL_SRC_ALPHA_SATURATE" -> GL_SRC_ALPHA_SATURATE;
                case "GL_CONSTANT_COLOR" -> GL_CONSTANT_COLOR;
                case "GL_ONE_MINUS_CONSTANT_COLOR" -> GL_ONE_MINUS_CONSTANT_COLOR;
                case "GL_CONSTANT_ALPHA" -> GL_CONSTANT_ALPHA;
                case "GL_ONE_MINUS_CONSTANT_ALPHA" -> GL_ONE_MINUS_CONSTANT_ALPHA;
                case "GL_SRC1_ALPHA" -> GL_SRC1_ALPHA;
                case "GL_SRC1_COLOR" -> GL_SRC1_COLOR;
                case "GL_ONE_MINUS_SRC1_COLOR" -> GL_ONE_MINUS_SRC1_COLOR;
                case "GL_ONE_MINUS_SRC1_ALPHA" -> GL_ONE_MINUS_SRC1_ALPHA;
                default -> throw new JsonParseException("Unknown blend factor " + type);
            };
        }

        private static BlendState rule(int buffer, JsonElement value) {
            List<String> factors;
            if (value.isJsonArray()) {
                factors = value.getAsJsonArray().asList().stream()
                        .map(element -> string(element, "blend factor")).toList();
            } else {
                String text = string(value, "blending." + buffer).trim();
                if (text.equalsIgnoreCase("off")) return new BlendState(buffer, true, 0, 0, 0, 0);
                factors = List.of(text.split("\\s+"));
            }
            if (factors.size() != 4) throw new JsonParseException("Expected four blend factors for output " + buffer);
            return new BlendState(buffer, false, parseType(factors.get(0)), parseType(factors.get(1)),
                    parseType(factors.get(2)), parseType(factors.get(3)));
        }

        @Override
        public Int2ObjectMap<BlendState> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) {
            var result = new Int2ObjectOpenHashMap<BlendState>();
            if (json.isJsonObject()) {
                for (var entry : json.getAsJsonObject().entrySet()) {
                    int buffer = Integer.parseInt(entry.getKey());
                    if (result.containsKey(buffer)) throw new JsonParseException("Duplicate blend output " + buffer);
                    result.put(buffer, rule(buffer, entry.getValue()));
                }
            } else {
                result.put(-1, rule(-1, json));
            }
            return result;
        }
    }

    private static class PatchGson {
        public int version;//TODO maybe replace with semver?
        public int[] opaqueDrawBuffers;
        public int[] translucentDrawBuffers;
        public String[] uniforms;
        @JsonAdapter(SamplerDeserializer.class)
        public Object2ObjectLinkedOpenHashMap<String, String> samplers;
        public String opaquePatchData;
        public String translucentPatchData;
        @JsonAdapter(SSBODeserializer.class)
        public Int2ObjectOpenHashMap<String> ssbos;
        @JsonAdapter(BlendStateDeserializer.class)
        public Int2ObjectOpenHashMap<BlendState> blending;
        public String taaOffset;
        public boolean excludeLodsFromVanillaDepth;
        public float[] renderScale;
        public boolean useViewportDims;
        public boolean skipShaderDepthHackFix;
        public boolean useDynamicFarPlane;
        //public boolean deferTranslucentRendering;
        private static void checkTargets(int[] targets, String name) {
            if (targets == null) throw new JsonParseException("Missing " + name);
            var seen = new HashSet<Integer>();
            for (int index : targets) {
                if (index < 0 || !seen.add(index)) throw new JsonParseException("Invalid " + name + " index " + index);
            }
        }

        void validate() {
            if (version != VERSION) throw new JsonParseException("Expected patch version " + VERSION + ", got " + version);
            if (opaquePatchData == null || opaquePatchData.isBlank()) throw new JsonParseException("Missing opaque shader");
            if (uniforms == null) throw new JsonParseException("Missing uniforms");
            for (String name : uniforms) {
                if (!identifier(name)) throw new JsonParseException("Invalid uniform " + name);
            }
            checkTargets(opaqueDrawBuffers, "opaqueDrawBuffers");
            checkTargets(translucentDrawBuffers, "translucentDrawBuffers");
            if (blending != null) {
                for (int index : blending.keySet()) {
                    if (index < -1 || index >= translucentDrawBuffers.length) {
                        throw new JsonParseException("Blend output " + index + " out of bounds");
                    }
                }
            }
            if (renderScale != null) {
                if (renderScale.length > 2) throw new JsonParseException("Expected one or two renderScale components");
                for (float scale : renderScale) {
                    if (!Float.isFinite(scale) || scale <= 0) throw new JsonParseException("Invalid renderScale " + scale);
                }
            }
        }
    }

    private final PatchGson patchData;
    private final ShaderPack pack;
    private final Int2ObjectMap<String> ssbos;
    private IrisShaderPatch(PatchGson patchData, ShaderPack pack) {
        this.patchData = patchData;
        this.pack = pack;

        if (patchData.ssbos == null) {
            this.ssbos = new Int2ObjectOpenHashMap<>();
        } else {
            this.ssbos = patchData.ssbos;
        }
    }

    public boolean useViewportDims() {
        return this.patchData.useViewportDims;
    }

    public boolean skipShaderDepthHackFix() { return this.patchData.skipShaderDepthHackFix; }
    public Int2ObjectMap<String> getSSBOs() {
        return new Int2ObjectLinkedOpenHashMap<>(this.ssbos);
    }
    public String getPatchOpaqueSource() {
        return this.patchData.opaquePatchData;
    }
    public String getPatchTranslucentSource() {
        return this.patchData.translucentPatchData;
    }
    public String getTAAShift() {
        return this.patchData.taaOffset;// == null?"{return vec2(0.0);}":this.patchData.taaOffset;
    }
    public String[] getUniformList() {
        return this.patchData.uniforms;
    }
    public Object2ObjectLinkedOpenHashMap<String, String> getSamplerSet() {
        return this.patchData.samplers;
    }


    public int[] getOpqaueTargets() {
        return this.patchData.opaqueDrawBuffers;
    }

    public int[] getTranslucentTargets() {
        return this.patchData.translucentDrawBuffers;
    }

    public boolean emitToVanillaDepth() {
        return !this.patchData.excludeLodsFromVanillaDepth;
    }

    public float[] getRenderScale() {
        if (this.patchData.renderScale == null || this.patchData.renderScale.length==0) {
            return new float[]{1,1};
        }
        if (this.patchData.renderScale.length == 1) {
            float scale = Math.max(0.01f, this.patchData.renderScale[0]);
            return new float[]{scale, scale};
        }
        return new float[]{Math.max(0.01f,this.patchData.renderScale[0]),Math.max(0.01f,this.patchData.renderScale[1])};
    }

    public boolean fitsViewport(int width, int height, int limit) {
        float[] scale = getRenderScale();
        return (int) (width * scale[0]) <= limit && (int) (height * scale[1]) <= limit;
    }

    public boolean deferedTranslucentRendering() {
        return false;//this.patchData.deferTranslucentRendering;
    }

    public boolean useDynamicFarPlane() {
        return this.patchData.useDynamicFarPlane;
    }

    /** Resolve the pack's blend rule by fragment output location, before mapping to colortex indices. */
    public BlendState getBlendState(int location) {
        var blending = patchData.blending;
        if (blending == null) return null;
        return blending.getOrDefault(location, blending.get(-1));
    }

    public void validateOpenGlBlendLimits() {
        int count = getTranslucentTargets().length;
        for (int i = 0; i < count; i++) {
            var rule = getBlendState(i);
            if (rule != null && rule.usesSecondarySource() && count > glGetInteger(GL_MAX_DUAL_SOURCE_DRAW_BUFFERS)) {
                throw new IllegalArgumentException("Too many draw buffers for dual-source OpenGL blending: " + count);
            }
        }
    }

    public Runnable createBlendSetup() {
        validateOpenGlBlendLimits();
        if (this.patchData.blending == null || this.patchData.blending.isEmpty()) {
            return ()->{};//No blending change
        }
        return ()->{
            final var BS = this.patchData.blending;
            //Set inital state
            var init = BS.getOrDefault(-1, null);
            if (init != null) {
                if (init.off) {
                    glDisable(GL_BLEND);
                } else {
                    glEnable(GL_BLEND);
                    glBlendFuncSeparate(init.sRGB, init.dRGB, init.sA, init.dA);
                }
            }
            for (var entry:BS.int2ObjectEntrySet()) {
                if (entry.getIntKey() == -1) continue;
                final var s = entry.getValue();
                if (s.off) {
                    glDisablei(GL_BLEND, s.buffer);
                } else {
                    glEnablei(GL_BLEND, s.buffer);
                    // Preserve the extension path on NVIDIA. Core contexts may omit the ARB alias.
                    if (GL.getCapabilities().GL_ARB_draw_buffers_blend) {
                        ARBDrawBuffersBlend.glBlendFuncSeparateiARB(s.buffer, s.sRGB, s.dRGB, s.sA, s.dA);
                    } else {
                        GL40C.glBlendFuncSeparatei(s.buffer, s.sRGB, s.dRGB, s.sA, s.dA);
                    }
                }
            }
        };
    }

    private static final Gson GSON = new GsonBuilder()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
            .setStrictness(Strictness.LENIENT)
            .create();

    public static IrisShaderPatch makePatch(ShaderPack ipack, AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider) {
        String voxyPatchData = sourceProvider.apply(directory.resolve("voxy.json"));
        if (voxyPatchData == null) {//No voxy patch data in shaderpack
            return null;
        }

        //A more graceful exit on blank string
        if (voxyPatchData.isBlank()) {
            return null;
        }

        IrisShaderPatch patch;
        try {
            patch = parse(ipack, voxyPatchData, name -> sourceProvider.apply(directory.resolve(name)));
        } catch (RuntimeException e) {
            Logger.error("Failed to parse Voxy shader patch", e);
            try {
                Files.writeString(Path.of("JSON_DUMP.txt"), voxyPatchData);
            } catch (IOException failure) {
                e.addSuppressed(failure);
            }
            throw new ShaderLoadError("Failed to parse Voxy shader patch", e);
        }
        var patchData = patch.patchData;
        boolean gl41 = me.cortex.voxy.client.VoxyClient.usesGl41();
        patchData.opaquePatchData = adaptDepthWrites(patchData.opaquePatchData, gl41);
        patchData.translucentPatchData = adaptDepthWrites(patchData.translucentPatchData, gl41);
        if (me.cortex.voxy.client.core.util.IrisUtil.usesPackFragments()) {
            patchData.opaquePatchData = PackUniforms.splitDeclarations(patchData.opaquePatchData);
            patchData.translucentPatchData = PackUniforms.splitDeclarations(patchData.translucentPatchData);
            patchData.taaOffset = PackUniforms.splitDeclarations(patchData.taaOffset);
        } else {
            if (patchData.opaquePatchData != null) {
                patchData.opaquePatchData = transformDepthReads(patchData.opaquePatchData);
            }
            if (patchData.translucentPatchData != null) {
                patchData.translucentPatchData = transformDepthReads(patchData.translucentPatchData);
            }
        }

        return patch;
    }

    // Parse independently of the active renderer. Fail the entire patch before
    // allocating any GPU resources, even when one invalid rule follows valid ones.
    static IrisShaderPatch parse(ShaderPack pack, String json, Function<String, String> external) {
        json = json.replace("void _cfi_ignoreMarker() {}", "");
        PatchGson data;
        try {
            data = GSON.fromJson(json, PatchGson.class);
        } catch (JsonSyntaxException original) {
            // Older packs embed preprocessed GLSL in a multiline string, including
            // raw backslashes and unescaped quotes inside shader comments.
            StringBuilder escaped = new StringBuilder(json.length());
            for (String line : json.replace("\\", "\\\\").split("\n")) {
                int comment = line.indexOf("//");
                if (comment >= 0) {
                    escaped.append(line, 0, comment).append(line.substring(comment).replace("\"", "\\\""));
                } else {
                    escaped.append(line);
                }
                escaped.append('\n');
            }
            try {
                data = GSON.fromJson(escaped.toString(), PatchGson.class);
            } catch (RuntimeException failure) {
                failure.addSuppressed(original);
                throw failure;
            }
        }
        if (data == null) throw new JsonParseException("Missing Voxy shader patch");
        data.opaquePatchData = source(external, "voxy_opaque.glsl", data.opaquePatchData);
        data.translucentPatchData = source(external, "voxy_translucent.glsl", data.translucentPatchData);
        data.taaOffset = source(external, "voxy_taa.glsl", data.taaOffset);
        data.validate();
        return new IrisShaderPatch(data, pack);
    }

    private static String source(Function<String, String> external, String name, String inline) {
        String override = external.apply(name);
        if (override != null && !override.isBlank()) {
            Logger.info("External shader patch applied: " + name);
            return override;
        }
        return inline == null || inline.isBlank() ? null : inline;
    }

    // Inverting the left hand side of a GLSL assignment produces an invalid lvalue.
    // Keep a writable forward-depth variable inside the pack, convert it once on exit.
    // Wrapping the entry point also handles writes in helpers and early returns.
    static String adaptDepthWrites(String source, boolean gl41) {
        if (source == null || !source.contains("gl_FragDepth")) return source;
        String code = source.replaceAll("//[^\\n]*|/\\*[\\s\\S]*?\\*/", " ");
        if (!code.matches("(?s).*\\bgl_FragDepth\\b.*")) return source;
        String pack = source.replaceAll("\\bgl_FragDepth\\b", "vxPackOutputDepth")
                .replaceAll("\\bvoxy_emitFragment\\b", "vxPackOutputFragment");
        String depth = gl41 ? "vxDepth(vxPackOutputDepth)" : "1.0 - vxPackOutputDepth";
        return "float vxPackOutputDepth;\n" + pack + """

                void voxy_emitFragment(VoxyFragmentParameters p) {
                    vxPackOutputDepth = gl_FragCoord.z;
                    vxPackOutputFragment(p);
                    gl_FragDepth = %s;
                }
                """.formatted(depth);
    }

    private static String transformDepthReads(String source) {
        var parser = new ASTParser();
        var transform = new SingleASTTransformer<>((translationUnit, root)->{
            root.replaceReferenceExpressions(parser, "gl_FragCoord", "(vec4(gl_FragCoord.xy,1.0-gl_FragCoord.z,gl_FragCoord.w))");
            DepthTransformerAccessor.voxy$invertDepthReads(parser, translationUnit, root, DepthTransformerAccessor.voxy$getDepthSamplers());
        });
        return transform.transform(source);
    }
}
