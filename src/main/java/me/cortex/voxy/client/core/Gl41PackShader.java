package me.cortex.voxy.client.core;

import me.cortex.voxy.client.iris.LeafLighting;

/** Adapt Complementary's terrain outputs to the active Iris cutout pass and native GL 4.1 depth. */
final class Gl41PackShader {
    private Gl41PackShader() {}

    static String fragment(String source, String layout, boolean water, boolean maps) {
        // Interpolation gives the true position even when the vertex depth is clamped.
        String pack = source
                .replaceAll("layout\\s*\\(location\\s*=\\s*[01]\\)\\s*out vec4 gbufferData", "vec4 gbufferData")
                .replaceAll("vec3 viewPos = ScreenToView\\(.*?\\);", "vec3 viewPos = (vxModelView * vec4(position, 1.0)).xyz;")
                .replace("gl_FragCoord.z", "vxDepth(gl_FragCoord.z)")
                .replace("texture(depthtex, refPos.xy).r", "vxDepth(texture(depthtex, refPos.xy).r)")
                .replace("texelFetch(vxDepthTexOpaque, texelCoord, 0).r", "vxDepth(texelFetch(vxDepthTexOpaque, texelCoord, 0).r)")
                .replace("miplevel", "vxMipLevel")
                .replace("textureLod(tex, texCoord, 0)", "vxSample")
                .replace("texture(colortex18, screenSpaceShadowPos.xy).r", "vxShadow(playerPos, worldGeoNormal, shadowMapBias)");
        if (!water) pack = LeafLighting.matchTransmission(pack);
        if (water) {
            pack = pack.replace("shadowMult *= skyLightShadowMult;",
                    "shadowMult *= skyLightShadowMult * vxShadow(playerPos, worldGeoNormal, shadowMapBias);");
        }
        return INPUTS + Gl41TerrainRenderer.SURFACE + "\nlayout(std140) uniform PackUniforms " + layout + ";\n"
                + TerrainShadowMap.GLSL + "\n" + LeafLighting.GLSL
                + (maps ? "#define VX_SHADOW_MAPS\n" : "") + SHADOWS + pack
                + (water ? "" : "\n#define VX_OPAQUE\n") + MAIN;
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
            uniform sampler2D noisetex;
            uniform sampler2D gaux2;
            uniform sampler2D gaux4;
            uniform sampler2D vxDepthTexOpaque;
            uniform sampler2D colortex19;
            uniform bool vxReversed;
            uniform sampler2D vxTerrainDepth;
            uniform mat4 vxTerrainTransform;
            uniform float vxShadowRange;
            layout(location = 0) out vec4 vxOutput;
            struct VoxyFragmentParameters {
                vec4 sampledColour;
                vec2 tile;
                vec2 uv;
                int face;
                uint modelId;
                vec2 lightMap;
                vec4 tinting;
                uint customId;
            };
            float vxMipLevel;
            float vxDepth(float depth) {
                return vxReversed ? 1.0 - depth : depth;
            }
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

            #ifdef VX_OPAQUE
            layout(location = 1) out vec4 vxProperties;
            #endif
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
                voxy_emitFragment(VoxyFragmentParameters(vxSample, vec2(0.0), fract(localPosition.xz),
                        int(vxFace), 0u, vxLight, vec4(vxTint, vxShade), uint(vxMaterial)));
                vxOutput = gbufferData0;
                #ifdef VX_OPAQUE
                vxProperties = gbufferData6;
                #endif
            }
            """;
}
