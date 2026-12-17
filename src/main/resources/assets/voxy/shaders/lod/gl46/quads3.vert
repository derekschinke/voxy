#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable

#ifdef GL_ARB_gpu_shader_int64
#define QUAD_DATA_USE_64_BIT
#endif


#ifdef USE_NV_JANK
#extension GL_NV_gpu_shader5 : enable
#endif

#define QUAD_BUFFER_BINDING 1
#define MODEL_BUFFER_BINDING 3
#define MODEL_COLOUR_BUFFER_BINDING 4
#define POSITION_SCRATCH_BINDING 5
#ifdef VOXY_VULKAN
#define LIGHTING_SAMPLER_BINDING 9
#define VERT_ID gl_VertexIndex
#define BASE_INSTANCE gl_InstanceIndex
#else
#define LIGHTING_SAMPLER_BINDING 1
#define VERT_ID gl_VertexID
#define BASE_INSTANCE gl_BaseInstance
#endif

#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#import <voxy:lod/quad_format.glsl>
#import <voxy:lod/block_model.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:lod/quad_util.glsl>

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
//-Dvoxy.debugFluidMarker=true: one uint the vertex shader adds to per marked quad,
//so the log can say how many water quads the draw received after culling.
layout(binding = 11, std430) restrict buffer FluidQuadCountBuffer {
    uint fluidQuadsDrawn;
    //Six probe slots of seven floats (same size as the fragment probe), then the
    //lock and the corners of the detail-2 quad.
    float fluidProbe[49];
    //Lock + the four screen corners (x/w, y/w) of the first detail-2 water quad.
    uint probeLock;
    float probeCorners[8];
    //Per probed quad: base point Y, then the four corner heights in eighths.
    float probeY[15];
    //Water vertices farther than 256 blocks, and how many of those land in frame.
    uint waterFar;
    uint waterFarInFrame;
};
#endif

layout(location = 0) out flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) out vec2 uv;
#endif
//View-axis distance of the corner, in blocks. The fragment shader needs it to fade
//the water over the band that meets the vanilla world; gl_FragCoord.w is not usable
//for that in this pipeline, and the clip w of the corner is exactly that distance.
layout(location = 2) out float viewDistance;

#ifdef USE_NV_JANK
#ifdef GL_NV_gpu_shader5
out gl_PerVertex {
    f16vec4 gl_Position;
};
#endif
#endif

#ifdef DEBUG_RENDER
layout(location = 7) out flat uint quadDebug;
#endif

vec2 taaShift();

#ifdef TRANSLUCENT
//Loaded chunks never draw a translucent face from behind, because Sodium keeps back-face culling on in its translucent
// pass. A face seen from behind, such as the bottom of an ice sheet or the lower face of a glass block seen from above,
// would add a layer that loaded chunks do not have. On Vulkan this pass by default also blends only the first fragment
// of each pixel (the stencil test set up in VkTerrainRenderer), so a face seen from behind that is drawn first would
// take the pixel from the face in front of it.
// A pipeline cull mode cannot do this: the winding of a quad differs per axis, and an inward copy needs the reverse rule.
//Fluid faces are not dropped: the mesher does not emit inward copies yet, so a water surface seen from below is still
// its outward face seen from behind, and a fluid face stays drawn from both sides.
bool isDroppedFromBehind(const in QuadData quad, uint face, bool inwardCopy) {
    if (quad.fluidCornerHeights != uint(-1)) {
        return false;
    }
    vec3 toCamera = cameraSubPos - quad.basePoint;
    float cameraInFront = quad.axis == 0 ? toCamera.y : (quad.axis == 1 ? toCamera.z : toCamera.x);
    //Odd faces point toward +y, +z or +x
    if ((face&1u) == 0u) {
        cameraInFront = -cameraInFront;
    }
    return (cameraInFront < 0.0) != inwardCopy;
}
#endif

//TODO: add a mechanism so that some quads can ignore backface culling
// this would help alot with stuff like crops as they would look kinda weird i think,
// same with flowers etc
void main() {
    #ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //Once per quad (vertex 0 of its four), so the count is quads and not vertices.
    if ((uint(VERT_ID)&3u)==0u && isFluidMarkerQuad(quadData[uint(VERT_ID)>>2])) {
        atomicAdd(fluidQuadsDrawn, 1u);
    }
    #endif

    taaOffset = taaShift();

    QuadData quad;
    uvec2 pos = positionBuffer[BASE_INSTANCE];
    Quad rawQuad = quadData[uint(VERT_ID)>>2];
    setupQuad(quad, rawQuad, pos, (VERT_ID&3) == 1);

    uint cornerId = VERT_ID&3;

    vec4 cornerPos = getQuadCornerPos(quad, cornerId);
    #ifdef TRANSLUCENT
    if (isDroppedFromBehind(quad, extractFace(rawQuad), isInwardCopy(rawQuad))) {
        //The same point outside the view for all 4 corners leaves nothing to rasterize
        cornerPos = vec4(2.0, 2.0, 2.0, 1.0);
    }
    #endif

    gl_Position =
    #ifdef USE_NV_JANK
    #ifdef GL_NV_gpu_shader5
    f16vec4
    #endif
    #endif
    (cornerPos);

    viewDistance = getQuadCornerPos(quad, cornerId).w;

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //Is any far water vertex submitted, and does it land in the frame? Two counters,
    //so the answer does not depend on a probe pixel.
    if (isFluidMarkerQuad(quadData[uint(VERT_ID)>>2]) && gl_Position.w > 256.0) {
        atomicAdd(waterFar, 1u);
        if (abs(gl_Position.x) <= gl_Position.w && abs(gl_Position.y) <= gl_Position.w) {
            atomicAdd(waterFarInFrame, 1u);
        }
    }
#endif

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //The first water quad of detail 0, 2 and 3 writes its numbers to the buffer Java
    //already reads. A slot whose last value is 0 is still free.
    if ((uint(VERT_ID)&3u)==0u && isFluidMarkerQuad(quadData[uint(VERT_ID)>>2])) {
        int dbgDetail = int(round(log2(quad.lodScale)));
        int dbgSlot = dbgDetail == 0 ? 0 : (dbgDetail == 2 ? 1 : (dbgDetail == 3 ? 2 : -1));
        vec2 cornerBitsDbg = vec2(uvec2((uint(VERT_ID)&3u)>>1u, uint(VERT_ID)&1u));
        if (dbgSlot >= 0 && fluidProbe[dbgSlot*7+6] == 0.0) {
            int o = dbgSlot*7;
            fluidProbe[o+0] = quad.lodScale;
            fluidProbe[o+1] = quad.basePoint.x;
            fluidProbe[o+2] = quad.basePoint.y;
            fluidProbe[o+3] = quad.basePoint.z;
            fluidProbe[o+4] = gl_Position.x;
            fluidProbe[o+5] = gl_Position.y;
            fluidProbe[o+6] = gl_Position.w;
            //The corner point exactly as getQuadCornerPos builds it, before MVP:
            //no matrix inverse and no field of view in this number.
            vec3 dbgPoint = quad.basePoint + swizzelDataAxis(quad.axis,
                    vec3(quad.quadSizeAddin*vec2(cornerBitsDbg)*quad.lodScale, 0));
            //point is relative to baseSectionPos, so add the section origin back:
            //this is the world height, directly comparable to the sea level.
            probeY[dbgSlot*5+0] = dbgPoint.y + float(baseSectionPos.y<<5);
            for (int pc = 0; pc < 4; pc++) {
                probeY[dbgSlot*5+1+pc] = float(((quad.fluidCornerHeights>>(uint(pc)*3u))&7u)+1u);
            }
        }
        //Lock the first detail-2 water quad of this draw, then let its four corners
        //write their own normalised screen pair. The CPU then knows the real box.
        uint qid = uint(VERT_ID)>>2;
        if ((uint(VERT_ID)&3u)==0u && dbgDetail == 2) {
            atomicCompSwap(probeLock, 0u, qid + 1u);
        }
        if (probeLock == qid + 1u) {
            uint c = uint(VERT_ID)&3u;
            float iw = gl_Position.w > 0.0001 ? 1.0/gl_Position.w : 0.0;
            probeCorners[c*2+0] = gl_Position.x*iw;
            probeCorners[c*2+1] = gl_Position.y*iw;
        }
    }
#endif

#ifdef VOXY_WATER_SCALE_100
    //Test only: a far quad is drawn a hundred times bigger about the camera, so a quad
    //that sits off-frame becomes impossible to miss.
    if (viewDistance > 256.0) {
        gl_Position.xy *= 100.0;
    }
#endif

#ifdef VOXY_WATER_FORCE_CENTER
    //Test only: a quad farther than 256 blocks ignores its position and lands as a fixed
    //square at the centre of the screen. If magenta appears there, these vertices run.
    if (viewDistance > 256.0) {
        vec2 c = vec2((cornerId == 1u || cornerId == 2u) ? 0.1 : -0.1,
                      (cornerId >= 2u) ? 0.1 : -0.1);
        gl_Position = vec4(c, 0.0, 1.0);
    }
#endif


    #ifndef USE_NV_BARRY
    uv = getCornerUV(quad, cornerId);
    #endif

    //Note: other data is automatically discarded as it is undefiend and has not been generated
    interData = quad.attributeData;


    #ifdef DEBUG_RENDER
    //quadDebug = uint(extractDetail(pos));
    quadDebug = uint(VERT_ID)>>2;
    #endif
}

#ifndef TAA_PATCH
vec2 taaShift() {return vec2(0.0);}
#endif