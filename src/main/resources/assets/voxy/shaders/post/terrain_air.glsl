// Use the same sky contribution for the tile measurements and final blend.
// Dense air near sea level scatters more light than the air above a ridge.
float valleyHaze(vec3 point) {
    float distanceToEye = length(point);
    float altitude = atmosphere.x + point.y;
    float density = 1.0 - smoothstep(0.0, 52.0, altitude);
    // The existing sky blend already increases with distance. Limit the
    // additional haze to the part of the ray passing through the valley.
    float path = smoothstep(70.0, 220.0, distanceToEye);
    return 0.34 * atmosphere.y * density * path;
}

float terrainTransmission(vec3 point) {
    // A negative sky mix rate selects the linear Nether or End fog curve.
    if (endParams.w < 0.0) {
        return 1.0 - clamp(length(point) * endParams.x + endParams.y, 0.0, 1.0);
    }
    return (1.0 - valleyHaze(point)) / (1.0 + length(point) * endParams.w);
}

// Vulkan draws distant terrain after Complementary adds the End beams.
// Estimate that light from the resolved sky before applying the fog slider.
bool useEndBeams() {
    return endParams.w < -1.5;
}

vec3 addEndBeams(vec3 terrain, vec3 sky, vec3 point) {
    // Match Complementary's End ray extension and volumetric sample weights.
    float distanceToEye = length(point);
    float ratio = distanceToEye / boundary.x;
    float extension = 1.0 - exp(-3.0 * ratio * ratio * ratio * ratio);
    float path = mix(min(distanceToEye / 1536.0, 1.0), 1.0, extension);
    float weight = smoothstep(0.0, 1.0, pow(path, 0.55));

    // The resolved sky includes the dim background. Only the brighter
    // shafts contribute light. Approximate the pack's linear-light addition
    // with a screen blend so bright surfaces retain their detail.
    float brightness = dot(sky, vec3(0.2126, 0.7152, 0.0722));
    vec3 light = sky * sky * smoothstep(0.05, 0.5, brightness) * weight;
    return sqrt(mix(terrain * terrain, vec3(1.0), light));
}
