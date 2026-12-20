#version 450 core
#import <voxy:util/depthutils.glsl>
layout(binding=0) uniform sampler2D depthTex;
layout(binding=1, std140) uniform CompositeParams {
    mat4 invProjMat;
    mat4 projMat;
    vec4 endParams;
    vec4 fogColour;
    vec4 fadeParams;
    vec4 boundary;
    mat4 invVanilla;
};
layout(binding=5, std430) readonly buffer TileColors { vec4 tiles[]; };
#import <voxy:post/rain_transition.glsl>
in vec2 UV;
layout(location=0) out vec4 correction;

void main() {
    if (texture(depthTex, UV).r != NEAR) discard;
    correction = rainTransition(UV, true);
    if (correction.a <= 0.0) discard;
    // Depth-test against the start of the sampling band. This protects
    // foreground objects even if they cross a distant treetop on screen.
    vec4 ray = invVanilla * vec4(SCREEN2NDC(vec3(UV, 0.5)), 1.0);
    vec3 point = ray.xyz * (0.64 * boundary.x / max(length(ray.xz), 1e-5));
    vec4 clip = projMat * vec4(point, 1.0);
    gl_FragDepth = NDC2SCREEN_DEPTH(clip.z / clip.w);
}
