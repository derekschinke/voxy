package me.cortex.voxy.client.iris;

/** Keep the same face shading on both sides of a renderer switch. */
public final class LeafLighting {
    private LeafLighting() {}

    // Complementary runs temporal antialiasing after the OpenGL terrain pass.
    // A cutout can reveal a sunlit surface for one frame on either side of the
    // loaded edge. Check both the current neighborhood and reprojected color.
    public static String stabilizeHighlights(String shader) {
        String resolve = "color = mix(color, tempColor, blendFactor);";
        String neighbor = "vec3 clr = texelFetch(colortex3, texelCoordM2, 0).rgb;";
        String clamp = "void NeighbourhoodClamping(";
        if (!shader.contains(resolve) || !shader.contains(neighbor) || !shader.contains(clamp)
                || shader.contains("vxSurround") || !shader.contains("bool clouds = false;")
                || !shader.contains("void DoTAA(inout vec3 color, inout vec3 temp, float z1)")
                || !shader.contains("ivec2 texelCoordM2 = texelCoordM1 + neighbourhoodOffsets[i];")
                || !shader.contains("for (int i = 0; i < 8; i++)")
                || !shader.contains("int materialMask = int(texelFetch(colortex6, texelCoord, 0).g * 255.1)")
                || !shader.contains("float lViewPos1 = length(viewPos1);")
                || !shader.contains("neighbourhoodOffsets[8]")) return shader;
        return shader.replace(clamp, HIGHLIGHT_INPUTS + clamp)
                .replace(neighbor, neighbor + HIGHLIGHT_NEIGHBORS)
                .replace(resolve, LEAF_HISTORY + resolve + HIGHLIGHT_LIMIT);
    }

    private static final String LEAF_HISTORY = """
            // At a short render distance the same gap spans a larger fraction
            // of the depth range. Preserve the clamped history inside a crown
            // while keeping the pack's response at foreground silhouettes.
            if (materialMask == 253 && blendFactor > 0.0 && !clouds && z1 < 1.0) {
                float continuity = 1.0 - smoothstep(0.05, 0.18, abs(dot(tempColor - color, vxLuma)));
                float distant = smoothstep(72.0, 128.0, lViewPos1);
                blendFactor += (1.0 - blendFactor) * 0.26 * continuity * distant;
            }
            """;

    private static final String HIGHLIGHT_INPUTS = """
            const vec3 vxLuma = vec3(0.2126, 0.7152, 0.0722);
            float vxPeak = 0.0;
            vec3 vxSurround = vec3(0.0);
            """;

    private static final String HIGHLIGHT_NEIGHBORS = """

            if (i >= 4) {
                vxPeak = max(vxPeak, dot(clr, vxLuma));
                vxSurround += 0.25 * clr;
            }
            """;

    private static final String HIGHLIGHT_LIMIT = """

            float vxY = dot(color, vxLuma);
            float vxExcess = vxY - max(vxPeak, dot(tempColor, vxLuma));
            float vxDelta = vxY - dot(vxSurround, vxLuma);
            if (blendFactor > 0.0 && lViewPos1 > 48.0 && vxExcess > 0.025 && vxDelta > 0.065
                    && !clouds && z1 < 1.0) {
                // Mask 253 identifies leaves. The middle pixel can be a gap.
                int vxLeaves = 0;
                for (int j = 4; j < 8; ++j) {
                    ivec2 p = clamp(texelCoord + neighbourhoodOffsets[j], ivec2(0), ivec2(view) - 1);
                    if (int(texelFetch(colortex6, p, 0).g * 255.1) == 253) vxLeaves++;
                }
                if (materialMask == 253 || vxLeaves >= 2) {
                    float amount = smoothstep(0.025, 0.075, vxExcess) * smoothstep(48.0, 80.0, lViewPos1);
                    color = mix(color, vxSurround, amount * (1.0 - 0.065 / vxDelta));
                }
            }
            """;

    public static String matchTransmission(String shader) {
        // Use Complementary's terrain response for distant translucent leaves.
        // The opaque pack still applies its sky light and shadow visibility.
        if (!shader.contains("float NdotL =")) return shader;
        return shader.replace("shadowMult *= mix(baseLeafShadowMult, NdotU, extraLeafShadeMix);",
                "shadowMult *= NdotL * 0.4999 + 0.5;");
    }

    public static final String GLSL = """
            // Mip filtering averages the pattern on a face. Separate the
            // exposed tops from shaded sides before the pack lights them.
            float vxLeafLight(uint face, float sky, float shade) {
                float exposure = smoothstep(.45, .98, sky) * shade;
                // Diffuse skylight reaches a crown even when the neighboring
                // leaves partly block it. Vertical faces rely more on the
                // local light sample to distinguish close layers of leaves.
                float response = face == 1u ? mix(.92, 1.30, exposure)
                        : mix(.55, .81, face == 0u ? 0.0 : exposure);
                return mix(1.0, response, smoothstep(.2, .8, sky));
            }
            """;
}
