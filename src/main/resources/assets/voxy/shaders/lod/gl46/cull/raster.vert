#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable
#define VISIBILITY_ACCESS

#ifdef VOXY_VULKAN
#define VERT_ID gl_VertexIndex
#define INSTANCE_ID gl_InstanceIndex
#else
#define VERT_ID gl_VertexID
#define INSTANCE_ID gl_InstanceID
#endif

#define SECTION_METADATA_BUFFER_BINDING 1
#define VISIBILITY_BUFFER_BINDING 2
#define INDIRECT_SECTION_LOOKUP_BINDING 3

#import <voxy:lod/section.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:util/depthutils.glsl>
#import <voxy:lod/fluid.glsl>

flat out uint id;
flat out uint value;

#ifdef SODIUM_COVERAGE
flat out float farDepth;

// The front of the box can lie inside Sodium while the back extends past it.
// With positive w the projected depth reaches its extremes at the corners.
float farthestDepth(vec3 origin, vec3 extent) {
    vec2 base = (MVP * vec4(origin, 1)).zw;
    vec2 dx = MVP[0].zw * extent.x;
    vec2 dy = MVP[1].zw * extent.y;
    vec2 dz = MVP[2].zw * extent.z;
    float depth = NEAR;
    for (int i = 0; i < 8; i++) {
        vec2 clip = base + dx * (i & 1) + dy * ((i >> 1) & 1) + dz * (i >> 2);
        if (clip.y <= 0.0) return FAR;
        float corner = NDC2SCREEN_DEPTH(clip.x / clip.y);
        // Clipping the front face can leave only the back face for the depth test.
        if (DEPTH_SCALAR_COMPARE_EQUAL(corner + CLOSER_SIGN * 0.000001, NEAR)) return FAR;
        depth = REDUCTION(depth, corner);
    }
    // Round away from the camera so a depth tie keeps the section.
    return depth - CLOSER_SIGN * 0.000001;
}
#endif

#ifdef VOXY_VULKAN
#import <voxy:lod/vulkan/view_jitter.glsl>
#elif defined(TAA)
vec2 getTAA();
#endif

void main() {
    uint sid = indirectLookup[INSTANCE_ID];

    SectionMeta section = sectionData[sid];

    uint detail = extractDetail(section);
    ivec3 ipos = extractPosition(section);
    ivec3 aabbOffset = extractAABBOffset(section);
    ivec3 size = extractAABBSize(section);

    //Transform ipos with respect to the vertex corner
    ivec3 pos = (((ipos<<detail)-baseSectionPos)<<5);

    //A translucent fluid quad (water) is drawn this many cells past the cells that the AABB counts
    // (lod/quad_util.glsl). Every section is grown: its metadata has no mark for fluids. Lava and
    // other opaque fluids keep their exact cells, so for them the growth only costs a larger box.
    const float EXPANSION = FLUID_EDGE_EPSILON;

#ifdef SODIUM_COVERAGE
    // A water surface can test a different depth along the ray (chunkBoundClipDepth).
    // Leave mixed and translucent sections to the existing per-pixel test.
    farDepth = FAR;
    if (translucentQuads(section) == 0u) {
        farDepth = farthestDepth(vec3(pos) + (aabbOffset - EXPANSION) * (1 << detail),
                                 (size + 2 * EXPANSION) * (1 << detail));
    }
#endif

    vec3 offset = aabbOffset-EXPANSION;
    offset += vec3(VERT_ID&1, (VERT_ID>>2)&1, (VERT_ID>>1)&1)*(size+2*EXPANSION);

    gl_Position = MVP * vec4(vec3(pos)+offset*(1<<detail),1);

    //Bring closer to camera
    gl_Position.z += (CLOSER_SIGN*0.000001f) * gl_Position.w;

    #if defined(TAA) || defined(VOXY_VULKAN)
    gl_Position.xy += getTAA()*gl_Position.w;//Apply TAA if we have it
    #endif

    //Write to the section id, to track temporal over time (litterally just need a single bit, 1 fking bit, but no)
    id = sid;

    //Me when data race condition between visibilityData in the vert shader and frag shader
    uint previous = visibilityData[sid]&0x7fffffffu;
    bool wasVisibleLastFrame = previous==(frameId-1);
    value = (frameId&0x7fffffffu)|(uint(wasVisibleLastFrame)<<31);//Encode if it was visible last frame
}


//Undefine depth stuff
#import <voxy:util/depthutils.glsl>
