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

#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
layout(location = 3) out vec3 cornerLight;

#ifdef ADJACENT_BLOCK_SHADE
vec3 sampleCornerLight(Quad rawQuad, uint sky, inout uint corner) {
    uint flags = cornerLightFlags(rawQuad);
    uint count = (flags & 4u) != 0u ? 3u : 0u;
    vec2 lightUv = getLightmapUv(extractLightId(rawQuad));
    if ((flags & 2u) != 0u) {
        uint packedCounts = extractFluidCornerHeights(rawQuad);
        uvec4 counts = (uvec4(packedCounts) >> uvec4(0, 2, 4, 6)) & 3u;
        uvec4 sums = (uvec4(sky) >> uvec4(0, 8, 16, 24)) & 63u;
        // The index buffer joins corners 1 and 2. Rotate the face to join
        // the brighter pair, keeping the winding and provoking vertex.
        uint a = counts.x + counts.w, b = counts.y + counts.z;
        if (a < b || (a == b && sums.x + sums.w > sums.y + sums.z)) {
            corner = ((corner & 1u) << 1) | (1u - (corner >> 1));
        }
        count = counts[corner];
        if ((flags & 4u) != 0u) lightUv.y = (0.25 * float(sums[corner]) + 0.5) / 16.0;
    }
    // Bit 63 holds the fourth sample, shared by all four corners.
    count += extractAdjacentShadeLevel(rawQuad) >> 1;
    float shade = mix(1.0, ADJACENT_BLOCK_SHADE, float(count) * 0.25);
    return textureLod(lightSampler, lightUv, 0.0).rgb * shade;
}
#endif
#endif

#if defined(VOXY_VULKAN) && defined(TRANSLUCENT)
//Clip-space z and w for the chunk-bound test of the translucent passes, which divides them to get the fragment's
// depth without the depth bias of the nearest water pass (quads.frag says why). Every pass must keep and drop the
// same fragments, so the value is invariant like gl_Position (chunkBoundClipDepth computes it).
invariant layout(location = 3) out vec2 clipDepth;
#endif

#ifdef TRANSLUCENT
layout(location = 4) out vec3 waterTint;
#endif

uvec2 quadWords(Quad data) {
    #ifdef QUAD_DATA_USE_64_BIT
    return uvec2(uint(data), uint(data >> 32));
    #else
    return uvec2(data);
    #endif
}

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

#if defined(VOXY_VULKAN) && !defined(USE_NV_JANK)
//The fluid depth pass writes the nearest water depth, and the fluid colour pass then blends only the fragments at that
// depth (VkTerrainRenderer.renderTranslucent). The two pipelines are built from separate modules, so without this the
// compiler may round the same corner differently in each, and the colour pass would miss water it should blend.
invariant gl_Position;
#endif

vec2 taaShift();

#ifdef TRANSLUCENT
//Loaded chunks never draw a translucent face from behind, because Sodium keeps back-face culling on in its translucent
// pass. A face seen from behind, such as the bottom of an ice sheet or the lower face of a glass block seen from above,
// would add a layer that loaded chunks do not have. Where depth writes stay on while blending (some Iris packs
// and Vulkan with -Dvoxy.translucentDepthPass=false), it would also
// hide the face in front of it wherever it is drawn first.
// A pipeline cull mode cannot do this: the winding of a quad differs per axis, and an inward copy needs the reverse rule.
//Fluid faces follow the same rule. Where Sodium also draws a fluid face facing inward, such as an open water surface
// seen from below, the mesh holds an inward copy of the face (RenderDataFactory.inwardCopyOfFace), which is kept only
// where the camera is behind it. The face and its copy are both fluid quads, so on Vulkan the fluid pass still blends
// one of them per pixel.
bool isDroppedFromBehind(const in QuadData quad, uint face, bool inwardCopy) {
    vec3 toCamera = cameraSubPos - quad.basePoint;
    float cameraInFront = quad.axis == 0 ? toCamera.y : (quad.axis == 1 ? toCamera.z : toCamera.x);
    //basePoint lies on the top of the cell, but getQuadCornerPos draws a fluid top face lower, at the vanilla surface
    // height. Test against the drawn surface, so that a camera between the two (in a boat, or swimming at the
    // surface) still sees the surface from above.
    bool isFluidTopFace = quad.fluidCornerHeights != uint(-1) && face == 1u;
    if (isFluidTopFace) {
        cameraInFront += fluidSurfaceDrop(quad.lodScale);
    }
    //Odd faces point toward +y, +z or +x
    if ((face&1u) == 0u) {
        cameraInFront = -cameraInFront;
    }
    return (cameraInFront < 0.0) != inwardCopy;
}

//The Vulkan path draws the translucent quads in several passes over the same draws (VkTerrainRenderer.renderTranslucent):
// some passes draw only the fluid quads, others only the other translucent quads (ice, glass, slime and the rest). A
// pass built with TRANSLUCENT_FLUID_QUADS_ONLY or TRANSLUCENT_OTHER_QUADS_ONLY leaves out the quads of the other kind.
// Without either define it draws them all, as on OpenGL and in the depth-only pass of -Dvoxy.translucentBehindWater=false.
bool isDrawnByTheOtherPass(const in QuadData quad) {
    bool isFluid = quad.fluidCornerHeights != uint(-1);
    #ifdef TRANSLUCENT_FLUID_QUADS_ONLY
    return !isFluid;
    #else
    #ifdef TRANSLUCENT_OTHER_QUADS_ONLY
    return isFluid;
    #else
    return false;
    #endif
    #endif
}
#endif

#if defined(VOXY_VULKAN) && defined(TRANSLUCENT)
//The height of the vanilla water surface that the chunk-bound test takes for a fluid top face, relative to the
// section of the camera, as basePoint is.
//A cell of LOD level L is 2^L blocks tall and keeps one block, so it does not say which of its blocks holds the top
// of the water. The LOD draws the surface as if it were the second-highest block (lod/fluid.glsl), which is where the
// sea's surface lies at every level, and for a cell that holds the sea's surface block the test takes that surface
// too. For any other cell the test takes the surface that never leaves a gap between the LOD water and Minecraft's.
// Seen from above, a test point above Minecraft's surface drops LOD water on the rows where the ray leaves the loaded
// chunks above Minecraft's surface, and Minecraft has no water there: a strip of lake floor along the loaded edge, a
// pixel per block of difference. So from above the test takes the lowest surface the cell can hold, the surface of its
// bottom block, and from below the highest, that of its top block. Where Minecraft's surface lies elsewhere in the
// cell, both draw the water on those rows instead: one more layer of water, which reads as a thin darker line where
// the floor reads far brighter (see "The raised lake" in docs/WATER_CONTRACT.md). At level 0 all three surfaces are the
// same.
float vanillaSurfaceForChunkBound(const in QuadData quad, bool cameraIsAbove) {
    float cellTop = quad.basePoint.y;
    float cellBottom = cellTop - quad.lodScale;
    float seaBlockMiddle = float(SEA_SURFACE_BLOCK_Y - (baseSectionPos.y<<5)) + 0.5;
    bool holdsSeaSurface = cellBottom < seaBlockMiddle && seaBlockMiddle < cellTop;
    if (holdsSeaSurface) {
        return cellTop - fluidSurfaceDrop(quad.lodScale) + VANILLA_FLUID_SURFACE_ABOVE_LOD;
    }
    float topBlockBottom = cameraIsAbove ? cellBottom : cellTop - 1.0;
    return topBlockBottom + VANILLA_FLUID_SURFACE_IN_BLOCK;
}

//The clip z and w the chunk-bound test reads for this corner. For most quads it is the corner itself.
//A fluid top face is drawn at the LOD surface, and at the edge of the loaded chunks the height of Minecraft's surface
// decides who draws a pixel. Seen from below, a ray can meet the LOD surface just inside the edge, where the test
// drops it, and the vanilla surface just outside, where vanilla has no water: neither draws the pixel, and a line of
// the colour behind shows along the edge. So the test uses the point where the same ray meets the vanilla surface
// (vanillaSurfaceForChunkBound), the corner moved along its ray by the ratio of the two surface heights above the
// camera. That point lies on the same pixel, and clip space is linear in the move, so mixing the clip position of the
// camera with that of the corner gives it.
vec2 chunkBoundClipDepth(const in QuadData quad, uint face, vec4 corner) {
    bool isLoweredFluidTop = quad.fluidCornerHeights != uint(-1) && face == 1u && !quad.sameFluidAbove;
    if (!isLoweredFluidTop) {
        return corner.zw;
    }
    float lodSurfaceAboveCamera = quad.basePoint.y - fluidSurfaceDrop(quad.lodScale) - cameraSubPos.y;
    float vanillaSurfaceAboveCamera =
            vanillaSurfaceForChunkBound(quad, lodSurfaceAboveCamera < 0.0) - cameraSubPos.y;
    //A camera between the two surfaces sees them from opposite sides, and no point of the ray lies on both.
    if (lodSurfaceAboveCamera * vanillaSurfaceAboveCamera <= 0.0) {
        return corner.zw;
    }
    vec4 camera = MVP * vec4(cameraSubPos, 1.0);
    return mix(camera.zw, corner.zw, vanillaSurfaceAboveCamera / lodSurfaceAboveCamera);
}
#endif

//TODO: add a mechanism so that some quads can ignore backface culling
// this would help alot with stuff like crops as they would look kinda weird i think,
// same with flowers etc
void main() {
    uint quadIndex = uint(VERT_ID) >> 2;
    uint cornerId = uint(VERT_ID) & 3u;
    Quad rawQuad = quadData[quadIndex];
    #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
    uint sky = 0u;
    // A face with varying skylight borrows its low word for a relative
    // offset. Restore the geometry even when smooth lighting is off.
    if (cornerLightFlags(rawQuad) == 7u) {
        uvec2 words = quadWords(rawQuad);
        uvec2 record = quadWords(quadData[quadIndex - words.x]);
        sky = record.y;
        #ifdef QUAD_DATA_USE_64_BIT
        rawQuad = (uint64_t(words.y) << 32) | uint64_t(record.x);
        #else
        rawQuad = ivec2(record.x, words.y);
        #endif
    }
    #endif
    #ifdef TRANSLUCENT
    //Both copies share the forward quad, so read the winding before following the reference.
    bool inwardCopy = isInwardCopy(rawQuad);
    waterTint = vec3(-1.0);
    uvec2 words = quadWords(rawQuad);
    if ((words.y & (1u << 11)) != 0u) {
        //Bit 43 makes the low word a distance back to the quad and two pairs of ARGB colours.
        uint prefix = quadIndex - words.x;
        rawQuad = quadData[prefix];
        uvec2 colours = quadWords(quadData[prefix + 1u + (cornerId >> 1)]);
        waterTint = unpackUnorm4x8(colours[cornerId & 1u]).bgr;
    }
    #endif

    #ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //Once per quad (vertex 0 of its four), so the count is quads and not vertices.
    if (cornerId == 0u && isFluidMarkerQuad(rawQuad)) {
        atomicAdd(fluidQuadsDrawn, 1u);
    }
    #endif

    taaOffset = taaShift();

    QuadData quad;
    uvec2 pos = positionBuffer[BASE_INSTANCE];
    setupQuad(quad, rawQuad, pos, cornerId == 1u);

    #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
    cornerLight = vec3(1.0);
    if ((cornerLightFlags(rawQuad) & 1u) != 0u) {
        #ifdef ADJACENT_BLOCK_SHADE
        if (modelUsesSmoothLighting(modelData[extractStateId(rawQuad)]) && modelIsShaded(modelData[extractStateId(rawQuad)])) {
            cornerLight = sampleCornerLight(rawQuad, sky, cornerId);
        }
        #endif
    }
    #endif

    vec4 cornerPos = getQuadCornerPos(quad, cornerId);
    #ifdef TRANSLUCENT
    if (isDroppedFromBehind(quad, extractFace(rawQuad), inwardCopy) || isDrawnByTheOtherPass(quad)) {
        //The same point outside the view for all 4 corners leaves nothing to rasterize
        cornerPos = vec4(2.0, 2.0, 2.0, 1.0);
    }
    #elif defined(VOXY_VULKAN)
    // Adjacent leaf blocks share a plane. Even if the draw list contains
    // both directions, only the face toward the camera supplies its light.
    if (quad.lodScale == 1.0 && (modelData[extractStateId(rawQuad)].flagsA & 128u) != 0u) {
        vec3 toCamera = cameraSubPos - quad.basePoint;
        float side = quad.axis == 0u ? toCamera.y : (quad.axis == 1u ? toCamera.z : toCamera.x);
        if ((extractFace(rawQuad) & 1u) == 0u ? side >= 0.0 : side <= 0.0) {
            cornerPos = vec4(2.0, 2.0, 2.0, 1.0);
        }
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
    if (isFluidMarkerQuad(rawQuad) && gl_Position.w > 256.0) {
        atomicAdd(waterFar, 1u);
        if (abs(gl_Position.x) <= gl_Position.w && abs(gl_Position.y) <= gl_Position.w) {
            atomicAdd(waterFarInFrame, 1u);
        }
    }
#endif

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //The first water quad of detail 0, 2 and 3 writes its numbers to the buffer Java
    //already reads. A slot whose last value is 0 is still free.
    if (cornerId == 0u && isFluidMarkerQuad(rawQuad)) {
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

    #if defined(VOXY_VULKAN) && defined(TRANSLUCENT)
    //After every change to gl_Position above, so the depth matches the corner drawn.
    clipDepth = chunkBoundClipDepth(quad, extractFace(rawQuad), gl_Position);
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

#ifdef VOXY_VULKAN
#import <voxy:lod/vulkan/view_jitter.glsl>
vec2 taaShift() { return getTAA(); }
#elif !defined(TAA_PATCH)
vec2 taaShift() {return vec2(0.0);}
#endif
