// The buffers contain one fit per 48-pixel tile and one material sample
// every six pixels. Positive samples belong to Iris, negative ones to Voxy.
vec4 rainFit(ivec2 p, ivec2 grid) {
    p = clamp(p, ivec2(0), grid - 1);
    return tiles[4 * grid.x * grid.y + p.y * grid.x + p.x];
}

bool bordersDistantTerrain(vec2 uv) {
    ivec2 size = textureSize(depthTex, 0);
    ivec2 pixel = ivec2(uv * vec2(size));
    const ivec2 offsets[4] = ivec2[4](ivec2(-1, 0), ivec2(1, 0), ivec2(0, -1), ivec2(0, 1));
    for (int i = 0; i < 4; ++i) {
        float depth = texelFetch(depthTex, clamp(pixel + offsets[i], ivec2(0), size - 1), 0).r;
        if (depth != NEAR && depth != FAR) return true;
    }
    return false;
}

vec4 rainTransition(vec2 uv, bool loaded) {
    ivec2 grid = ivec2(boundary.yz);
    vec2 pixel = uv * vec2(textureSize(depthTex, 0));
    vec2 cell = pixel / 48.0 - 0.5;
    ivec2 tile = ivec2(floor(cell));
    vec2 f = fract(cell);
    vec4 fit = mix(mix(rainFit(tile, grid), rainFit(tile + ivec2(1, 0), grid), f.x),
                   mix(rainFit(tile + ivec2(0, 1), grid), rainFit(tile + 1, grid), f.x), f.y);
    if (fit.a <= 0.0) return vec4(0.0);

    vec2 location = pixel / 6.0 - 0.5;
    ivec2 base = ivec2(round(location));
    int start = 5 * grid.x * grid.y;
    vec4 nearSum = vec4(0.0);
    float distantWeight = 0.0;
    for (int y = -4; y <= 4; ++y) for (int x = -4; x <= 4; ++x) {
        ivec2 p = base + ivec2(x, y);
        if (any(lessThan(p, ivec2(0))) || any(greaterThanEqual(p, 8 * grid))) continue;
        vec2 delta = vec2(p) - location;
        float weight = max(0.0, 1.0 - dot(delta, delta) / 20.25);
        vec4 sampleColor = tiles[start + p.y * (8 * grid.x) + p.x];
        if (sampleColor.a > 0.0) nearSum += sampleColor * weight * weight;
        if (sampleColor.a < 0.0) distantWeight += weight * weight;
    }
    float opposite = loaded ? distantWeight : nearSum.a;
    float coverage = boundary.w * fit.a * smoothstep(0.0, 7.0, opposite);
    if (!loaded) return vec4(fit.rgb, coverage * 0.60);

    // Suppress only the extra light on the loaded canopy. Multiplication
    // keeps leaf texture and color even where bloom is strongest.
    vec3 luma = vec3(0.2126, 0.7152, 0.0722);
    float local = dot(nearSum.rgb, luma) / max(nearSum.a, 0.001);
    float excess = max(0.0, local - dot(fit.rgb, luma));
    if (coverage <= 0.0 || excess <= 0.0) return vec4(0.0);
    // The last covered pixel includes more of the sky than the interior.
    float strength = bordersDistantTerrain(uv) ? 2.10 : 1.65;
    float attenuation = min(0.16, strength * excess / max(local, 0.08));
    return vec4(0.0, 0.0, 0.0, coverage * attenuation * smoothstep(0.0, 3.0, nearSum.a));
}
