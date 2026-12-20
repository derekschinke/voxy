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
