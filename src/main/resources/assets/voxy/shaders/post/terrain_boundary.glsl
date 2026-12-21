layout(binding=5, std430) readonly buffer TileColors { vec4 tiles[]; };

// Iris resolves the near image before the Vulkan composite. Match the remaining
// high-frequency contrast without blurring through the sky or a foreground edge.
vec3 resolveTerrain(vec3 color, ivec2 pixel, ivec2 size, float smoothing, float influence, vec3 correction) {
    float depth = texelFetch(depthTex, pixel, 0).r;
    vec3 sum = 4.0 * color;
    float total = 4.0;
    const vec3 luma = vec3(0.2126, 0.7152, 0.0722);
    vec3 crossSum = vec3(0.0);
    float count = 0.0, support = 0.0, loaded = 0.0;
    for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
        if (x == 0 && y == 0) continue;
        ivec2 p = clamp(pixel + ivec2(x,y), ivec2(0), size - 1);
        float z = texelFetch(depthTex, p, 0).r;
        if (z == NEAR && (x == 0 || y == 0)) loaded += 1.0;
        if (z == NEAR || z == FAR) continue;
        vec4 neighbor = texelFetch(colourTex, p, 0);
        if (neighbor.a < 0.95) continue;
        vec3 rgb = neighbor.rgb / neighbor.a;
        if (x == 0 || y == 0) {
            crossSum += rgb;
            count += 1.0;
            support += smoothstep(-0.14, -0.045, dot(rgb - color, luma));
        }
        float weight = (x == 0 || y == 0 ? 2.0 : 1.0)
                     * (1.0 - smoothstep(0.025, 0.10, abs(z - depth) / max(depth, 1e-7)));
        sum += rgb * weight;
        total += weight;
    }
    vec3 filtered = mix(color, sum / total, smoothing);
    // A subpixel gap can reveal a much brighter surface behind the canopy.
    // At the loaded edge use the local background for missing neighbors.
    // Never read or overwrite a loaded pixel in this pass.
    if (loaded > 0.0 && count + loaded == 4.0) {
        ivec2 grid = ivec2(boundary.yz);
        ivec2 cell = pixel / 48;
        vec4 estimate = tiles[4 * grid.x * grid.y + cell.y * grid.x + cell.x];
        if (estimate.a > 0.0) {
            vec3 rgb = estimate.rgb - correction;
            crossSum += loaded * rgb;
            support += loaded * smoothstep(-0.14, -0.045, dot(rgb - color, luma));
            count += loaded;
        }
    }
    // Keep continuous edges, night lights and silhouettes against sky or water.
    if (count == 4.0) {
        vec3 around = crossSum * 0.25;
        float peak = dot(color - around, luma);
        float isolated = 1.0 - smoothstep(1.0, 2.0, support);
        float daylight = smoothstep(0.08, 0.25, dot(around, luma));
        // A silhouette can move by less than a pixel each frame. Give the
        // surrounding terrain a small share of that pixel without blurring
        // across the loaded edge or introducing a history trail.
        if (loaded == 0.0) {
            // Reprojected terrain already shares coverage with its neighboring
            // pixels. Preserve fine edges where several samples support them.
            float base = history.y > 0.0 ? 0.10 : 0.17;
            float coverage = mix(base, 0.32, smoothstep(0.07, 0.15, abs(peak)));
            filtered = mix(filtered, around, coverage * influence * daylight * (1.0 - boundary.w));
        }
        float weight = isolated * daylight * smoothstep(0.07, 0.16, peak);
        filtered = mix(filtered, around, weight * influence * 0.78);
    }
    return filtered;
}

vec4 boundaryAt(ivec2 tile, ivec2 grid) {
    tile = clamp(tile, ivec2(0), grid - 1);
    return tiles[3 * grid.x * grid.y + tile.y * grid.x + tile.x];
}

#import <voxy:post/rain_transition.glsl>

void blendRainEdge(inout vec4 surface, vec2 uv, vec3 point) {
    if (boundary.w <= 0.0 || length(point.xz) > 1.8 * boundary.x) return;
    vec4 haze = rainTransition(uv, false);
    if (haze.a <= 0.0) return;
    vec3 rgb = mix(surface.rgb * surface.a, haze.rgb, haze.a);
    surface.a = mix(surface.a, 1.0, haze.a);
    surface.rgb = rgb / surface.a;
}

vec4 localBackground(ivec2 tile, ivec2 grid) {
    tile = clamp(tile, ivec2(0), grid - 1);
    return tiles[4 * grid.x * grid.y + tile.y * grid.x + tile.x];
}

// The End has no rain. Reuse its sample grid to interpolate sky light,
// excluding nearby geometry and samples beyond the viewport.
vec4 endSkySample(ivec2 p, ivec2 grid) {
    p = clamp(p, ivec2(0), 8 * grid - 1);
    return tiles[5 * grid.x * grid.y + p.y * (8 * grid.x) + p.x];
}

vec4 filteredEndSky(vec2 uv) {
    if (!useEndBeams() || boundary.x <= 0.0) return vec4(0.0);
    ivec2 grid = ivec2(boundary.yz);
    vec2 cell = (uv * vec2(textureSize(depthTex, 0)) - 3.5) / 6.0;
    ivec2 p = ivec2(floor(cell));
    vec2 t = fract(cell);
    vec4 sky = mix(mix(endSkySample(p, grid), endSkySample(p + ivec2(1, 0), grid), t.x),
                   mix(endSkySample(p + ivec2(0, 1), grid), endSkySample(p + 1, grid), t.x), t.y);
    return sky.a > 0.0 ? vec4(sky.rgb / sky.a, 1.0) : vec4(0.0);
}

vec3 matchBoundary(vec3 color, vec2 uv, vec3 point) {
    if (boundary.x <= 0.0) return color;
    float distanceRatio = length(point.xz) / boundary.x;
    float influence = 1.0 - smoothstep(1.15, 3.0, distanceRatio);
    if (influence <= 0.0) return color;
    ivec2 size = textureSize(depthTex, 0);
    ivec2 grid = ivec2(boundary.yz);
    vec2 location = uv * vec2(size) / 48.0 - 0.5;
    ivec2 base = ivec2(floor(location));
    vec2 f = fract(location);
    vec4 fit = mix(mix(boundaryAt(base, grid), boundaryAt(base + ivec2(1, 0), grid), f.x),
                   mix(boundaryAt(base + ivec2(0, 1), grid), boundaryAt(base + ivec2(1, 1), grid), f.x), f.y);
    if (colour.a >= 0.95) {
        // Fine leaf cutouts already filter the atlas. Retain their contrast
        // in clear air and let the rain haze soften them as it builds.
        float smoothing = fit.a * influence * mix(history.x > 0.0 ? 0.12 : 0.35, 1.0, boundary.w);
        color = resolveTerrain(color, ivec2(uv * vec2(size)), size, smoothing, influence, fit.rgb);
        // Match local contrast without shifting the edges of individual leaves.
        // Fade out when the two surfaces disagree or rain takes over.
        float edge = (1.0 - smoothstep(1.0, 1.35, distanceRatio)) * (1.0 - boundary.w);
        if (edge > 0.0 && history.x > 0.0) {
            vec4 bg = mix(mix(localBackground(base, grid), localBackground(base + ivec2(1, 0), grid), f.x),
                          mix(localBackground(base + ivec2(0, 1), grid), localBackground(base + 1, grid), f.x), f.y);
            float difference = dot(bg.rgb - 0.5 * fit.rgb - color, vec3(0.2126, 0.7152, 0.0722));
            color += clamp(difference, -0.2, 0.2) * (0.29 * edge * bg.a * fit.a);
        }
    }
    // The sky is already present in the fitted colors. Undo only the attenuation
    // of the correction when the final blend adds that sky to the terrain.
    float gain = 1.0 / max(terrainTransmission(point), 1.0 / 1.65);
    // A nearby hillside and a valley can occupy the same tile. Do not
    // pull the valley back to the hillside's brightness through the haze.
    float correction = influence * (1.0 - smoothstep(0.0, 0.35, valleyHaze(point)));
    return clamp(color + fit.rgb * gain * correction, 0.0, 1.0);
}
