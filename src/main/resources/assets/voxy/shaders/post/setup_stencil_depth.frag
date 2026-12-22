#version 330 core

layout(binding = 0) uniform sampler2D depthTex;
//bindings 1 and 2 carry the depth of the faces already drawn this frame. Voxy fills
//them from its own two depth images, see VkFaceMask and tools/voxywater.py.
layout(binding = 1) uniform sampler2D faceDepthA;
layout(binding = 2) uniform sampler2D faceDepthB;
//Fragments the face mask throws away this pass. One uint, zeroed by the CPU before
//every setup pass; the count is read back at the frame end.
layout(binding = 3) buffer FaceMaskCounter { uint masked; };
#ifdef VOXY_VULKAN
//SPIR-V refuses a global for this: the face index comes in the push constant block.
layout(push_constant) uniform PushConstants { vec2 scaleFactor; uint faceIndex; };
#else
layout(location = 1) uniform vec2 scaleFactor;
uniform uint faceIndex;
#endif

#import <voxy:util/depthutils.glsl>

in vec2 UV;
void main() {
    gl_FragDepth = NEAR;
    vec2 uv = UV*scaleFactor;
    float here = texture(depthTex, uv).r;

    bool hidden;
    if (faceIndex == 0u) {
        //No face masking: the pixel is masked where the vanilla terrain covers it.
        //This is the only path other users take, and it is unchanged.
        hidden = here != FAR;
    } else {
        //Face masking: the pixel is masked only where a face drawn before this one
        //sits closer than this face's own depth. Everywhere else the fragment is
        //dropped, the stencil keeps its clear value and the LOD draws.
        // Stored face copies already use viewport dimensions. Identify the same
        // pixel in each image even if the game target is larger than the copy.
        vec2 pixel = uv * vec2(textureSize(depthTex, 0));
#ifdef VOXY_FACE_MASK_DEBUG_OFFSET
        //-Dvoxy.debugFaceMask=true: shift the earlier faces to prove that this branch
        //really throws fragments away on a moving picture. Never on by default.
        pixel += vec2(float(VOXY_FACE_MASK_DEBUG_OFFSET));
#endif
        float a = texture(faceDepthA, pixel / vec2(textureSize(faceDepthA, 0))).r;
        float b = texture(faceDepthB, pixel / vec2(textureSize(faceDepthB, 0))).r;
        float prev = DEPTH_SCALAR_COMPARE(a, b) ? a : b;
        hidden = DEPTH_SCALAR_COMPARE(prev, here);
    }

    // A discarded setup fragment leaves its stencil untouched, allowing LOD.
    // Only fragments that write the blocking stencil actually hide terrain.
    if (!hidden) discard;
#ifdef VOXY_FACE_MASK_COUNT
    if (faceIndex != 0u) atomicAdd(masked, 1u);
#endif
}
