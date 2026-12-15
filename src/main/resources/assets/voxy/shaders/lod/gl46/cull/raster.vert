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


#ifdef TAA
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

    //A fluid quad is drawn this many cells past the cells that the AABB counts (lod/quad_util.glsl).
    // Every section is grown: its metadata has no mark for fluids, and lava counts among the
    // opaque quads, so no quad count can rule a fluid out.
    const float EXPANSION = FLUID_EDGE_EPSILON;

    vec3 offset = aabbOffset-EXPANSION;
    offset += vec3(VERT_ID&1, (VERT_ID>>2)&1, (VERT_ID>>1)&1)*(size+2*EXPANSION);

    gl_Position = MVP * vec4(vec3(pos)+offset*(1<<detail),1);

    //Bring closer to camera
    gl_Position.z += (CLOSER_SIGN*0.000001f) * gl_Position.w;

    #ifdef TAA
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
