#version 460 core
#define VISIBILITY_BUFFER_BINDING 2
layout(binding = VISIBILITY_BUFFER_BINDING, std430) restrict buffer VisibilityBuffer {
    uint visibilityData[];
};

layout(early_fragment_tests) in;

flat in uint id;
flat in uint value;
#ifdef SODIUM_COVERAGE
#import <voxy:util/depthutils.glsl>
layout(binding = 4) uniform sampler2D sodiumBounds;
flat in float farDepth;
#endif

void main() {
#ifdef SODIUM_COVERAGE
    // One uncovered pixel is enough to keep this section in the draw list.
    // Leave its visibility stamp untouched when every pixel is covered so
    // the temporal pass draws it immediately after Sodium unloads it.
    if (DEPTH_SCALAR_COMPARE(farDepth, texelFetch(sodiumBounds, ivec2(gl_FragCoord.xy), 0).r)) return;
#endif
    visibilityData[id] = value;
}
