package me.cortex.voxy.client.core;

import me.cortex.voxy.client.iris.LeafLighting;

import java.util.Map;
import java.util.regex.Pattern;

/** Keep the pack’s fragment outputs in their declared locations. */
final class Gl41PackShader {
    private static final String DEPTH_ARGUMENT = "(depthtex[012]?|vxDepthTexOpaque|vxDepthTexTrans)\\s*,";

    private static final Pattern OUTPUT = Pattern.compile(
            "(layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*out\\s+)([iu]?vec[234]|float|uint|int)\\s+(\\w+)\\s*;");
    private static final Pattern FRAGMENT_INPUT = Pattern.compile(
            "\\b(?:voxy_emitFragment|vxPackOutputFragment)\\s*\\(\\s*VoxyFragmentParameters\\s+(\\w+)\\s*\\)");
    private static final Pattern FRAGMENT_COORD = Pattern.compile(
            "\\bgl_FragCoord\\b(?:\\s*\\.\\s*([xyzwrgbastpq]{1,4})\\b)?");
    private static final String FORWARD_Z = "(vxReversed ? 1.0 - gl_FragCoord.z : gl_FragCoord.z)";

    private Gl41PackShader() {}

    static String fragment(String source, String layout, boolean water, boolean maps, Map<String, String> types) {
        // Interpolation gives the true position even when the vertex depth is clamped.
        String pack = forwardCoordinates(unsignedFaceParity(source))
                .replaceAll("vec3 viewPos = ScreenToView\\(.*?\\);", "vec3 viewPos = (vxModelView * vec4(position, 1.0)).xyz;")
                .replaceAll("\\b(?:texture|texture2D)\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxReadDepth($1,")
                .replaceAll("\\b(?:textureLod|texture2DLod)\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxReadDepthLod($1,")
                .replaceAll("\\btexelFetch\\s*\\(\\s*" + DEPTH_ARGUMENT, "vxFetchDepth($1,")
                .replace("miplevel", "vxMipLevel")
                .replace("textureLod(tex, texCoord, 0)", "vxSample")
                .replace("texture(colortex18, screenSpaceShadowPos.xy).r", "vxShadow(playerPos, worldGeoNormal, shadowMapBias)");
        if (!water) pack = LeafLighting.matchTransmission(pack);
        if (water) {
            pack = pack.replace("shadowMult *= skyLightShadowMult;",
                    "shadowMult *= skyLightShadowMult * vxShadow(playerPos, worldGeoNormal, shadowMapBias);");
        }
        // Apple’s linker walks the global use graph even for unused sampler declarations.
        // Keep the declared set small and have main alone write the framebuffer outputs.
        var samplers = new StringBuilder();
        for (var entry : types.entrySet()) {
            if (!Pattern.compile("\\b" + Pattern.quote(entry.getKey()) + "\\b").matcher(pack).find()) continue;
            samplers.append("uniform ").append(entry.getValue()).append(' ').append(entry.getKey()).append(";\n");
        }
        var stores = new StringBuilder();
        pack = OUTPUT.matcher(pack).replaceAll(match -> {
            String output = "vxFragmentOutput" + match.group(2);
            stores.append(output).append(" = ").append(match.group(4)).append(";\n");
            return match.group(1) + match.group(3) + " " + output + ";\n"
                    + match.group(3) + " " + match.group(4) + ";";
        });
        return INPUTS + samplers + Gl41TerrainRenderer.SURFACE + "\nlayout(std140) uniform PackUniforms " + layout + ";\n"
                + TerrainShadowMap.GLSL + "\n" + LeafLighting.GLSL
                + (maps ? "#define VX_SHADOW_MAPS\n" : "") + SHADOWS + pack
                + (water ? "" : "\n#define VX_OPAQUE\n") + MAIN + stores + "}\n";
    }

    // A pack can initialize a global pixel coordinate from gl_FragCoord.xy.
    // Keep those reads independent of depth and avoid introducing a function
    // call in a global initializer, which Apple's program linker walks.
    private static String forwardCoordinates(String source) {
        return FRAGMENT_COORD.matcher(source).replaceAll(match -> {
            String swizzle = match.group(1);
            if (swizzle != null) {
                if (swizzle.indexOf('z') < 0 && swizzle.indexOf('b') < 0 && swizzle.indexOf('p') < 0) {
                    return match.group();
                }
                if (swizzle.length() == 1) return FORWARD_Z;
            }
            // Preserve whole vectors, indexed access and arbitrary component order.
            return "vec4(gl_FragCoord.xy, " + FORWARD_Z + ", gl_FragCoord.w)"
                    + (swizzle == null ? "" : "." + swizzle);
        });
    }

    // Apple GLSL 4.10 rejects uint & int in the Complementary and BSL normal flip.
    // Preserve the uint face ABI and match the pack argument even after depth wrapping.
    private static String unsignedFaceParity(String source) {
        var inputs = FRAGMENT_INPUT.matcher(source);
        while (inputs.find()) {
            String name = inputs.group(1);
            source = source.replaceAll("\\(\\s*" + name + "\\s*\\.\\s*face\\s*&\\s*1\\s*\\)\\s*==\\s*0\\b(?!\\.)",
                    "(" + name + ".face & 1u) == 0u");
        }
        return source;
    }

    private static final String INPUTS = """
            #version 410 core
            in vec3 position;
            in vec3 localPosition;
            flat in vec4 vxBase;
            vec4 vxSample;
            flat in vec3 vxTint;
            in vec2 vxLight;
            flat in uint vxFace;
            flat in int vxMaterial;
            uniform vec2 distanceRange;
            uniform sampler2D vxLoadedDepth;
            uniform vec2 vxDepthExtent;
            uniform bool vxReversed;
            uniform sampler2D vxTerrainDepth;
            uniform mat4 vxTerrainTransform;
            uniform float vxShadowRange;
            struct VoxyFragmentParameters {
                vec4 sampledColour;
                vec2 tile;
                vec2 uv;
                uint face;
                uint modelId;
                vec2 lightMap;
                vec4 tinting;
                uint customId;
            };
            float vxMipLevel;
            float vxDepth(float depth) {
                return vxReversed ? 1.0 - depth : depth;
            }
            #define shadow2D(s,c) vec4(texture(s,c))
            vec4 vxForwardDepth(vec4 value) {
                value.r = vxDepth(value.r);
                return value;
            }
            vec4 vxReadDepth(sampler2D s, vec2 p) { return vxForwardDepth(texture(s,p)); }
            vec4 vxReadDepth(sampler2D s, vec2 p, float b) { return vxForwardDepth(texture(s,p,b)); }
            vec4 vxReadDepthLod(sampler2D s, vec2 p, float l) { return vxForwardDepth(textureLod(s,p,l)); }
            vec4 vxFetchDepth(sampler2D s, ivec2 p, int l) { return vxForwardDepth(texelFetch(s,p,l)); }
            """;

    private static final String SHADOWS = """
            #ifdef VX_SHADOW_MAPS
            uniform sampler2DShadow vxShadow0;
            uniform sampler2DShadow vxShadow1;
            uniform sampler2D vxShadowColor;
            float vxDirect(vec3 pos, vec3 n, float bias) {
                if (voxyShadowRange <= 0.0) return 1.0;
                vec3 p = (shadowProjection * shadowModelView * vec4(pos + n * 0.15, 1.0)).xyz;
                p.xy /= mix(1.0, length(p.xy), bias);
                p.z *= 0.2;
                float edge = max(abs(p.x), abs(p.y));
                if (edge >= 1.0 || abs(p.z) >= 1.0) return 1.0;
                p = p * 0.5 + 0.5;
                p.z -= 0.00015;
                float direct = texture(vxShadow0, p);
                float transmitted = texture(vxShadow1, p) * dot(texture(vxShadowColor, p.xy).rgb, vec3(0.2126, 0.7152, 0.0722));
                return mix(max(0.02, mix(transmitted, 1.0, direct)), 1.0, smoothstep(0.97, 1.0, edge));
            }
            #endif

            float vxShadow(vec3 pos, vec3 n, float bias) {
                if (vxShadowRange <= 0.0) return 1.0;
                float d = length(pos.xz);
                float fade = smoothstep(0.82 * vxShadowRange, 1.26 * vxShadowRange, d);
                float direct = 1.0;
                #ifdef VX_SHADOW_MAPS
                if (fade < 1.0) direct = vxDirect(pos, n, bias);
                #endif
                return fade > 0.0 ? mix(direct, vxTerrainShadow(pos, n), fade) : direct;
            }
            """;

    private static final String MAIN = """

            void main() {
                // Measure the footprint before any neighboring cutout can discard.
                vec2 span = vec2(length(dFdx(localPosition)), length(dFdy(localPosition)));
                vxMipLevel = log2(max(1.0, max(span.x, span.y) * vxSprite.z));
                vxSample = vxSurfaceSample();
                #ifdef VX_OPAQUE
                if ((vxFlags & 0x80000000u) != 0u) {
                    // The shorter axis estimates how much leaf detail remains
                    // visible on a tilted face. Avoid amplifying a bright texel
                    // when the face is resolved or the whole crown is tiny.
                    float light = vxLeafLight(vxFace, vxLight.y, vxShade);
                    float width = min(span.x, span.y);
                    float filtered = smoothstep(.20, .26, width) * (1. - smoothstep(.32, .43, width));
                    float gain = vxVoxelSize == 1. ? mix(.415, .665, filtered) : .45;
                    if (light > 1. && vxVoxelSize == 1.) {
                        float highlight = dot(vxSample.rgb - vxBase.rgb, vec3(.2126, .7152, .0722));
                        gain *= 1. - smoothstep(.07, .20, highlight);
                    }
                    vxSample.rgb *= mix(1., light, gain);
                }
                #endif
                float distanceXZ = length(position.xz);
                vxSelectMesh(distanceXZ);
                if (vxDepth(textureLod(vxLoadedDepth, gl_FragCoord.xy / vxDepthExtent, 0.0).r) < 1.0) discard;
                voxy_emitFragment(VoxyFragmentParameters(vxSample, vxTile, vxAtlasUV,
                        vxFace, vxModelId, vxLight, vec4(vxTint, vxShade), uint(vxMaterial)));
            """;
}
