#version 460 core
//Use quad shuffling to compute fragment mip
//#extension GL_KHR_shader_subgroup_quad: enable
#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#ifdef USE_NV_BARRY
#extension GL_NV_fragment_shader_barycentric: require
#endif

#ifdef VOXY_VULKAN
layout(binding = 8) uniform sampler2D blockModelAtlas;
layout(binding = 10) uniform sampler2D depthTex;
#ifdef TRANSLUCENT_BEHIND_WATER
//The pass that draws the non-fluid translucent faces behind a water surface (VkTerrainRenderer.renderTranslucent)
// runs after the fluid depth pass has written the nearest water depth into the depth buffer. Its depth test keeps the
// faces behind that water; this copy of the opaque LOD depth, taken before the translucent passes, drops the faces
// that the opaque terrain hides.
layout(binding = 12) uniform sampler2D opaqueDepthCopy;
#endif
#else
layout(binding = 0) uniform sampler2D blockModelAtlas;
layout(binding = 2) uniform sampler2D depthTex;
#endif

//#define DEBUG_RENDER

//TODO: need to fix when merged quads have discardAlpha set to false but they span multiple tiles
// however they are not a full block

layout(location = 0) in flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) in vec2 uv;
#endif
//View-axis distance in blocks, sent by the vertex shader.
layout(location = 2) in float viewDistance;
#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
layout(location = 3) in vec3 cornerLight;
#endif
#if defined(VOXY_VULKAN) && defined(TRANSLUCENT)
//Clip-space z and w of this fragment, for the chunk-bound test (see main).
layout(location = 3) in vec2 clipDepth;
#endif
#ifdef TRANSLUCENT
layout(location = 4) in vec3 waterTint;
#endif

//Width of the band behind the vanilla border over which the water colour becomes the
//vanilla water colour. -Dvoxy.waterBand sets it, 64 by default.
#ifndef WATER_BORDER_BAND
#define WATER_BORDER_BAND 64.0f
#endif

#ifdef DEBUG_RENDER
layout(location = 7) in flat uint quadDebug;
#endif

//On non-Apple macOS GPUs, older MoltenVK/SPIRV-Cross builds can misclassify
//covered fragments while guarding stores after OpKill.  The result is a depth
//write without the matching colour write, which the SSAO pass deliberately
//visualises as red.  A zero sample mask has the same framebuffer semantics as
//discard for this single-sample pipeline without entering MoltenVK's broken
//discard/helper-thread path.  Other backends retain the original OpKill path.
#ifdef VOXY_VULKAN_SAMPLE_MASK_DISCARD
#define VOXY_DISCARD_FRAGMENT() { gl_SampleMask[0] = 0; return; }
#else
#define VOXY_DISCARD_FRAGMENT() { discard; return; }
#endif


#ifndef PATCHED_SHADER
layout(location = 0) out vec4 outColour;
#endif

#if defined(PATCHED_SHADER) || (defined(VOXY_VULKAN) && !defined(TRANSLUCENT))
//Bind the model buffer and import the model system as we need it
#define MODEL_BUFFER_BINDING 3
#import <voxy:lod/block_model.glsl>

#endif

#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:lod/lighting.glsl>
#import <voxy:lod/fluid.glsl>

//Alpha of the LOD water. The sheet is one plane at sea level, so the depth of the water
//column is not in the pixels: the distance of the surface along the view stands for it,
//because a ray that leaves the eye at an angle goes deeper as it goes further.
//WATER_LINE_ALPHA is the alpha on the seam itself, where the sheet must keep the flat
//vanilla colour and hide the join; WATER_SEE_ALPHA is the alpha just behind it, low
//enough to read the sand and the kelp through the water; WATER_DEEP_ALPHA is reached
//again further out, where the water is thick and only blue should be left.
#ifndef WATER_LINE_ALPHA
#define WATER_LINE_ALPHA 0.92f
#endif
#ifndef WATER_SEE_ALPHA
#define WATER_SEE_ALPHA 0.55f
#endif
#ifndef WATER_DEEP_ALPHA
#define WATER_DEEP_ALPHA 0.95f
#endif
//Distance in blocks over which the water thickens back to blue.
#ifndef WATER_ABSORB_LENGTH
#define WATER_ABSORB_LENGTH 900.0f
#endif
#define WATER_MIN_ALPHA_VALUE 0.90f



#import <voxy:util/depthutils.glsl>


vec4 uint2vec4RGBA(uint colour) {
    return vec4((uvec4(colour)>>uvec4(24,16,8,0))&uvec4(0xFF))/255.0;
}

//bool useMipmaps() {
//    return (interData.x&2u)==0u;
//}

uint tintingState() {
    return (interData.x>>2)&3u;
}

bool useDiscard() {
    return (interData.x&1u)==1u;
}

uint getFace() {
    return (interData.x>>4)&7u;
}


uint getModelId() {
    return interData.x>>16;
}

vec2 getBaseUV() {
    uint face = getFace();
    uint modelId = interData.x>>16;
    vec2 modelUV = vec2(modelId&0xFFu, (modelId>>8)&0xFFu)*(1.0/(256.0));
    return modelUV + (vec2(face>>1, face&1u) * (1.0/(vec2(3.0, 2.0)*256.0)));
}

//On a partly tinted face the lowest alpha bit of each level 0 texel says whether the texel takes the tint (written by
// MipGen.putTextures). Only level 0 carries the bit, so it is read there with an explicit level: this can run after the
// helper invocations have returned (see main), where a level from implicit derivatives would be undefined.
bool isTintedFromTexture(vec2 uv) {
    vec4 colour = textureLod(blockModelAtlas, uv, 0);
    //Rounded, so an alpha that converts to just under its integer still gives the right bit
    uint alpha = uint(round(colour.a*255.0));
    return (alpha&1u)==1u;
}

vec4 computeTint(vec2 uv) {
    uint tintingFunction = tintingState();
    bool tint = tintingFunction == 2;//Always tint if function == 2
    if (tintingFunction == 1) {//Partial tint
        tint = isTintedFromTexture(uv);
    }
    #ifdef TRANSLUCENT
    //A negative value selects the original flat tint. Water gets its alpha from the sprite.
    if (tint && waterTint.r >= 0.0) {
        return vec4(waterTint, 1.0);
    }
    #endif
    return mix(vec4(1), uint2vec4RGBA(interData.z).yzwx, bvec4(tint));
}


#ifdef PATCHED_SHADER
struct VoxyFragmentParameters {
    //TODO: pass in derivative data
    vec4 sampledColour;
    vec2 tile;
    vec2 uv;
    uint face;
    uint modelId;
    vec2 lightMap;
    vec4 tinting;
    uint customId;//Same as iris's modelId
};

void voxy_emitFragment(VoxyFragmentParameters parameters);
#else

vec4 computeColour(vec2 texturePos, vec4 colour) {
    return (colour * computeTint(texturePos) * uint2vec4RGBA(interData.y)) + vec4(0,0,0,float(interData.w&0xFFu)/255);
}

#endif


#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
//Slots 3, 4 and 5 of the counter buffer carry the colour a water fragment really
//sends: rgba, the vertex UV and the atlas alpha it read.
layout(binding = 11, std430) restrict buffer FluidQuadCountBufferFrag {
    uint fluidQuadsDrawn;
    float fluidProbe[49];
    //One slot per LOD level (0..4): level, rgba, and the light of the quad.
    float levelProbe[35];
};
#endif

void main() {
#ifdef VOXY_TRANSLUCENT_PAINT_ALL
    //Test only: paint before every discard, so this says whether any fragment of the
    //pass exists at all.
    outColour = vec4(1.0, 0.0, 1.0, 1.0);
    return;
#endif
    #ifdef VOXY_VULKAN_SAMPLE_MASK_DISCARD
    gl_SampleMask[0] = 1;
    #endif

    #if defined(VOXY_DEBUG_NO_CULL) && defined(VOXY_DEBUG_FLUID_MARKER) && !defined(PATCHED_SHADER)
    //-Dvoxy.debugWaterNoCull=true with -Dvoxy.debugFluidMarker=true: a marked quad
    //is painted before the tile, depth and alpha tests, so the frame shows the water
    //the draw received. The pipeline also drops its depth and stencil tests, so this
    //colour reaches the screen wherever the quad is.
    if (((interData.x>>7)&1u)!=0u) {
        outColour = vec4(0.0, 1.0, 0.156862745, 1.0);
        return;
    }
    #endif

    //vec2 uv = vec2(0);
    //Tile is the tile we are in
    vec2 tile;
    //Water repeats its tile once per block (lod/quad_util.glsl), so its UV runs past
    //the model tile and starts negative on the grown edge. modf() keeps the sign of
    //its input and would sample the neighbouring model tile, so water wraps with
    //fract() instead, and the bounds check below (which belongs to the model tile)
    //must not clip it.
    bool isFluidQuad = (interData.w&(1u<<11))!=0u;
    #ifdef USE_NV_BARRY
    #ifdef USE_SINGLE_TRI
    if (gl_BaryCoordNV.x>=0.5||gl_BaryCoordNV.y>=0.5) VOXY_DISCARD_FRAGMENT();
    vec2 uv = gl_BaryCoordNV.yx*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1)*2;
    #else
    vec2 uv = mix(gl_BaryCoordNV.yx, 1-gl_BaryCoordNV.xz, gl_PrimitiveID&1)*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1);
    #endif
    #endif

    vec2 uv2;
    if (isFluidQuad) {
        tile = vec2(0);
        uv2 = (uv-floor(uv))*(1.0/(vec2(3.0,2.0)*256.0));
    } else {
        uv2 = modf(uv, tile)*(1.0/(vec2(3.0,2.0)*256.0));
    }
    vec4 colour;
    vec2 texPos = uv2 + getBaseUV();
#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT)
    bool cutoutLeaf = (interData.x & 2u) != 0u;
#endif
//This is deprecated, TODO: remove the non mip code path
    //if (useMipmaps())
    {
        vec2 uvSmol = uv*(1.0/(vec2(3.0,2.0)*256.0));
        vec2 dx = dFdx(uvSmol);//vec2(lDx, dDx);
        vec2 dy = dFdy(uvSmol);//vec2(lDy, dDy);
#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT)
        if (cutoutLeaf) {
            // The quad extends slightly past its face. Keep those fragments inside
            // the leaf sprite so a neighbouring atlas tile cannot flash at the edge.
            vec2 inset = 0.0625 / vec2(textureSize(blockModelAtlas, 0));
            vec2 origin = getBaseUV();
            vec2 extent = 1.0 / (vec2(3.0, 2.0) * 256.0);
            vec2 scale = 1.0 - 2.0 * inset / extent;
            texPos = origin + inset + clamp(uv2, vec2(0.0), extent) * scale;
            dx *= scale;
            dy *= scale;
        }
#endif
        colour = textureGrad(blockModelAtlas, texPos, dx, dy);
#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT)
        bool otherCutout = (interData.w & (1u << 16)) != 0u;
        if (cutoutLeaf || otherCutout) {
            // The sampler stops at 2x2. Continue its mip blend to the full
            // sprite average when an oblique pixel covers over half a face.
            vec2 faceDx = dx * (vec2(3.0, 2.0) * 256.0);
            vec2 faceDy = dy * (vec2(3.0, 2.0) * 256.0);
            float span2 = max(dot(faceDx, faceDx), dot(faceDy, faceDy));
            if (span2 > 0.25) {
                uint last = modelData[getModelId()].cutoutMip[getFace()];
                if (otherCutout || last != 0u || (modelData[getModelId()].cutoutMipMask & (1u << getFace())) != 0u) {
                    float weight = min(1.0, 0.5 * log2(4.0 * span2));
                    colour = mix(colour, unpackUnorm4x8(last), weight);
                }
            }
        }
        // Full-resolution leaves have real interior faces behind the cutouts.
        // Reserve the wider coverage approximation for coarse canopy shells.
        if (cutoutLeaf && ((interData.w >> 13u) & 7u) != 0u && colour.a < 0.5) {
            // Keep the fine colour. A gap that vanishes one mip farther away
            // can expose a bright sky pixel as the camera crosses a texel.
            // Weight that wider footprint for coverage only, keeping large gaps.
            vec4 wider = textureGrad(blockModelAtlas, texPos, dx * 2.0, dy * 2.0);
            // An empty fine texel has no reliable color. Use the surrounding
            // leaves when the wider sample fills that gap.
            colour.rgb = mix(wider.rgb, colour.rgb, smoothstep(0.0, 0.5, colour.a));
            colour.a = mix(colour.a, wider.a, 0.75);
        }
#endif
    }// else {
    //    colour = textureLod(blockModelAtlas, texPos, 0);
    //}

    //If we are in shaders and are a helper invocation, just exit, as it enables extra performance gains for small sized
    // fragments, we do this here after derivative computation
    //Trying it with all shaders
    //#ifdef PATCHED_SHADER
    #if !defined(PATCHED_SHADER_ALLOW_DERIVATIVES) && !defined(VOXY_VULKAN_SAMPLE_MASK_DISCARD)
    if (gl_HelperInvocation) {
        return;
    }
    #endif
    //#endif

    if (any(notEqual(clamp(tile, vec2(0), vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)), tile))) {
        VOXY_DISCARD_FRAGMENT();
    }

    //Runtime form of the water test switch: the shader needs a value even when the
    //define is absent, or the module does not compile.
    #ifdef VOXY_WATER_NO_REJECT
    #define WATER_NO_REJECT true
    #else
    #define WATER_NO_REJECT false
    #endif

    //The chunk-bound image holds, per pixel, the farthest depth of the boxes of the loaded chunk sections that
    // Minecraft draws (VkBoundRenderer). A fragment nearer than that lies inside those sections, where Minecraft draws
    // the same world, so it is dropped. Every kind of quad takes the test, translucent ones included: a LOD water or
    // glass face kept there blends under Minecraft's own face, a second layer that reads as a light band on the water
    // along the loaded edge. Far water is not lost to it: a fragment past the loaded edge lies beyond every box on its
    // line of sight, so it passes, as the opaque terrain there does.
    #if defined(VOXY_VULKAN) && defined(TRANSLUCENT)
    //The translucent passes test the depth the vertex shader computed, not gl_FragCoord.z. The nearest water pass
    // moves its fragments closer with a depth bias, and a driver may include that bias in gl_FragCoord.z. Near the
    // loaded edge the water depth pass could then keep a water fragment that the nearest water pass drops, leaving
    // the stored water depth with no water colour (a hole). This depth carries no bias, so every pass keeps and drops
    // the same fragments. For a fluid top face it is the depth where the pixel's ray meets the vanilla water surface,
    // which lies a little above the LOD surface (chunkBoundClipDepth in quads3.vert says why).
    float depthForChunkBound = clipDepth.x / clipDepth.y;
    #else
    float depthForChunkBound = gl_FragCoord.z;
    #endif
    //-Dvoxy.translucentSkipBound=water or =all: fluid quads, or every translucent quad, skip the test, as they did
    // before. For comparison only.
    #if defined(TRANSLUCENT) && defined(VOXY_TRANSLUCENT_SKIP_BOUND_ALL)
    bool skipsChunkBound = true;
    #elif defined(TRANSLUCENT) && defined(VOXY_TRANSLUCENT_SKIP_BOUND_FLUID)
    bool skipsChunkBound = isFluidQuad;
    #else
    bool skipsChunkBound = false;
    #endif
    #ifndef VOXY_DEBUG_NO_CHUNK_BOUND
    //-Dvoxy.debugNoChunkBound=true: this test is skipped, so the frame shows which
    //fragments the vanilla chunk bounds throw away. Never on by default.
    if (!skipsChunkBound
            && DEPTH_SCALAR_COMPARE(depthForChunkBound, texelFetch(depthTex, ivec2(gl_FragCoord.xy), 0).r)) {
        VOXY_DISCARD_FRAGMENT();
    }
    #endif

    #ifdef TRANSLUCENT_BEHIND_WATER
    //Strictly closer than the opaque terrain, the same test the other translucent pass gets from the depth buffer.
    if (!DEPTH_SCALAR_COMPARE(gl_FragCoord.z, texelFetch(opaqueDepthCopy, ivec2(gl_FragCoord.xy), 0).r)) {
        VOXY_DISCARD_FRAGMENT();
    }
    #endif


    //The alpha tests read the mipped colour, as vanilla and Sodium do. A test on the level 0 texel under the pixel
    // centre kept a far face opaque wherever that one texel was, so iron bars, plants and glass turned into a pattern of
    // lines. MipGen keeps the alpha of an alpha tested face (the cutout ones) at the coverage of level 0, so the 0.5
    // cutoff of loaded chunks neither thins nor fills them with distance.
    #ifndef TRANSLUCENT
    #ifdef VOXY_UPSTREAM_CUTOUT
    // Desktop GL comparison with 26.3. Keep the filtered RGB and test the original texel.
    bool dropsFragment = useDiscard() && textureLod(blockModelAtlas, texPos, 0).a <= 0.1f;
    #else
    bool dropsFragment = useDiscard() && colour.a < 0.5f;
    #endif
    #if defined(VOXY_VULKAN) && !defined(PATCHED_SHADER)
    // A surviving cutout can still cover only part of its pixel. Pass its
    // coverage to SSAO before replacing alpha with opaque surface metadata.
    float leafCoverage = colour.a;
    #endif
    colour.a = 1.0f;
    #else
    //Other translucent faces keep Sodium's translucent cutoff on the mipped alpha: far glass is a faint blend of its
    // border, not the border alone. A fluid keeps its test on the level 0 texel, which the water passes rely on.
    //-Dvoxy.waterNoFragmentReject=true: a water quad is never dropped by the atlas sample.
    bool dropsFragment = isFluidQuad
            ? (!WATER_NO_REJECT && textureLod(blockModelAtlas, texPos, 0).a == 0.0f)
            : colour.a < 0.01f;
    #endif
    if (dropsFragment) {
        #ifndef DEBUG_RENDER
        VOXY_DISCARD_FRAGMENT();
        #endif
    }

    #if !defined(PATCHED_SHADER_ALLOW_DERIVATIVES) && !defined(VOXY_VULKAN_SAMPLE_MASK_DISCARD)
    if (gl_HelperInvocation) {
        return;
    }
    #endif

    //Water is translucent, and translucency is only pleasant while the sea bed under it
    //reads as a bed: drawn at the sprite alpha alone the sheet turns into a dark band
    //with a grid of one-block tiles over it, drawn at alpha 1 it loses the depth and the
    //relief. The alpha therefore has a floor, and it rises to 1 over the band that meets
    //the vanilla water, where the two colours must match to hide the seam.
    //Lava is not touched: it is an opaque model, so it goes to the terrain pass and
    //never reaches this one. The tint test is a second guard on this path: water
    //carries a biome tint (interData.z) and an untinted fluid carries 0. The patched
    //path keeps the tint in another word, so there the fluid quad alone decides.
    #ifdef TRANSLUCENT
    float waterBorder = 0.0;
    #ifdef PATCHED_SHADER
    bool isWater = isFluidQuad;
    #else
    //A far water quad can carry biome id 0. Treat that as water, not as nothing.
    bool isWater = isFluidQuad && (WATER_NO_REJECT || interData.z != 0u);
    #endif
    #ifdef VOXY_WATER_TOP_ONLY
    //Only the surface of the water is drawn at LOD range. A water side face there is a
    //wall standing in the sea, and the mesher can emit one far from any bank: it shows
    //as a vertical rectangle in open water. The surface always covers the water column,
    //so dropping the walls loses no surface.
    if (isFluidQuad && !WATER_NO_REJECT && ((interData.x>>4)&7u) != 1u) {
        VOXY_DISCARD_FRAGMENT();
    }
    #endif
    if (isWater) {
#ifdef VOXY_WATER_NO_REJECT
        //Flat opaque magenta, no fog, no absorption: the test that says whether the water
        //fragment runs at all at LOD range.
        colour = vec4(1.0f, 0.0f, 1.0f, 1.0f);
        return;
#endif
#if !defined(VOXY_VULKAN) || defined(VOXY_WATER_VANILLA)
        //-Dvoxy.waterVanilla=true: reference build. The sheet keeps the colour and the
        //alpha the sprite and the vertex carry, the way the vanilla water path draws it:
        //no synthetic alpha, no depth tint, no border colour, no water colour of its own.
        //It answers one question: is the seam a colour this shader invents, or a
        //difference of what stands behind the sheet?
#else
        //Transparency by the thickness of the water the ray goes through. Vanilla water
        //shows the bed on a shallow bank and turns into blue over deep water; a single
        //alpha cannot do both, and at 0.90 the sheet hid the bed everywhere. The alpha is
        //therefore built from three parts: opaque on the seam line, clear just behind it
        //so the bed and its relief come through, then thickening with distance, which is
        //the absorption of the water column.
        float behindSeam = max(viewDistance - 256.0f, 0.0f);
        //Opaque on the line, clear within a few blocks behind it: the seam needs the flat
        //vanilla colour, and the metric reads the sheet on the very line.
        float onLine = 1.0f - smoothstep(0.0f, 24.0f, behindSeam);
        float seeThrough = mix(WATER_SEE_ALPHA, WATER_LINE_ALPHA, onLine);
        //Absorption: the longer the water column along the ray, the more of the sheet's
        //own blue and the less of the bed. Exponential, so the near water stays clear and
        //the far water settles to blue instead of stepping.
        float thick = 1.0f - exp(-behindSeam / WATER_ABSORB_LENGTH);
        colour.a = clamp(mix(seeThrough, WATER_DEEP_ALPHA, thick), 0.0f, 1.0f);
        //A blend can only mix the water colour with the bed; it cannot filter the bed like
        //real water does. A clear sheet over a fully lit sand bank therefore read as a
        //washed-out white patch. The water colour itself goes to a deeper blue as the
        //column thickens, so the sand comes through tinted blue and the far water ends on
        //blue alone.
        //The tint starts just behind the seam line and grows with the thickness, so a
        //shallow bank reads as sand seen through blue water and not as a pale patch.
        float depthTint = clamp((1.0f - onLine) * 0.35f + thick * 0.45f, 0.0f, 0.75f);
        colour.rgb = mix(colour.rgb, vec3(0.05f, 0.18f, 0.44f), depthTint);
        //The vanilla water stops at the render distance and the LOD water starts there,
        //so the two meet in a line. Vanilla water at that distance reads as one flat
        //colour, measured from the capture at (0.33, 0.41, 0.70), and this sheet's own
        //colour matches it to the unit. Over WATER_BORDER_BAND blocks behind the border
        //the sheet's colour becomes that flat vanilla colour, and it fades back into the
        //textured water further out, so the two waters meet on one colour. The blend is
        //applied after computeColour, which multiplies the colour by the tint and light.
        waterBorder = 1.0 - smoothstep(256.0f, 256.0f + WATER_BORDER_BAND, viewDistance);
        #ifdef VOXY_WATER_NO_BORDER
        //-Dvoxy.waterNoBorder=true: no quad takes the flat vanilla colour, so the
        //rings cannot alternate between two colours.
        waterBorder = 0.0;
        #endif
#endif //VOXY_WATER_VANILLA
        #ifdef VOXY_DEBUG_WATER_INVISIBLE
        //-Dvoxy.debugWaterInvisible=true draws the water at alpha 0: whatever shows in
        //its place is the geometry that stands behind it. Sand or kelp under the sheet
        //means the sea bed is meshed and drawn; sky or nothing means it is culled.
        colour.a = 0.0;
        #endif
    }
    #endif

    #ifndef PATCHED_SHADER
    colour = computeColour(texPos, colour);
    #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT)
    if ((cutoutLeaf || (interData.w & (1u << 12)) != 0u) && (interData.w & 64u) != 0u) {
        // Bit 7 marks an occluder with explicit coverage. Reuse the three LOD bits for opacity here,
        // keeping the face and occlusion flag intact.
        uint coverage = cutoutLeaf ? uint(round(clamp(leafCoverage, 0.0, 1.0) * 7.0)) : 7u;
        uint metadata = 128u | (coverage << 3u) | (interData.w & 71u);
        if ((interData.w & (1u << 12)) != 0u) {
            // Keep this face as an occluder for other surfaces. Its own
            // corners already include the shade from adjacent blocks.
            colour.rgb *= cornerLight;
            metadata &= ~64u;
        }
        colour.a = float(metadata) / 255.0;
    }
    #endif
#ifdef VOXY_WATER_FLAT_LIGHT
    //-Dvoxy.waterFlatLight=true: a water quad takes no per-cell light. Water is a flat
    //surface in the sun, so one light for all of it removes the per-quad steps.
    if (isFluidQuad) {
        colour.rgb /= max(uint2vec4RGBA(interData.y).rgb, vec3(0.001));
    }
#endif
    #ifdef TRANSLUCENT
    colour.rgb = mix(colour.rgb, vec3(0.33f, 0.41f, 0.70f), waterBorder);
    #endif
    outColour = colour;

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //The colour a water quad really sends, per LOD level, with its light term.
    if (isFluidQuad && !WATER_NO_REJECT) {
        uint lvl = (interData.w>>13)&7u;
        if (lvl < 5u && levelProbe[lvl*7] == 0.0) {
            int lo = int(lvl)*7;
            levelProbe[lo+0] = float(lvl);
            levelProbe[lo+1] = outColour.r;
            levelProbe[lo+2] = outColour.g;
            levelProbe[lo+3] = outColour.b;
            levelProbe[lo+4] = outColour.a;
            levelProbe[lo+5] = float((interData.y>>24)&0xFFu)/255.0;
            levelProbe[lo+6] = 1.0;
        }
    }
#endif

#ifdef VOXY_DEBUG_FLUID_QUAD_COUNT
    //One slot per distance band (near, ~200, ~348), first water fragment only.
    if (isFluidQuad) {
        int fs = viewDistance < 150.0 ? 3 : (viewDistance < 280.0 ? 4 : 5);
        int o = fs*7;
        if (fluidProbe[o] == 0.0 && fluidProbe[o+1] == 0.0 && fluidProbe[o+2] == 0.0) {
            fluidProbe[o+0] = outColour.r;
            fluidProbe[o+1] = outColour.g;
            fluidProbe[o+2] = outColour.b;
            fluidProbe[o+3] = outColour.a;
            fluidProbe[o+4] = uv.x;
            fluidProbe[o+5] = uv.y;
            fluidProbe[o+6] = textureLod(blockModelAtlas, texPos, 0).a;
        }
        //Slot 6: the face a far water quad really carries, the value the top-only
        //test reads. 1 is the surface, anything else is a vertical wall.
        if (viewDistance > 280.0 && fluidProbe[42] == 0.0) {
            fluidProbe[42] = float((interData.x>>4)&7u) + 1.0;
        }
    }
#endif

    #ifdef DEBUG_RENDER
    uint hash = quadDebug*1231421+123141;
    hash ^= hash>>16;
    hash = hash*1231421+123141;
    hash ^= hash>>16;
    hash = hash * 1827364925 + 123325621;
    outColour = vec4(float(hash&15u)/15, float((hash>>4)&15u)/15, float((hash>>8)&15u)/15, 0);
    #endif

    #ifdef VOXY_DEBUG_WATER_TINT
    //-Dvoxy.debugWaterTint=true paints every fluid quad a vivid magenta, whatever pass
    //draws it. The water of the terrain LOD shows up on a colour no other block has, so a
    //capture says where that water starts and where it stops.
    if (isFluidQuad) {
        outColour = vec4(1.0, 0.0, 1.0, 1.0);
        #ifdef VOXY_DEBUG_WATER_TINT_BY_LEVEL
        //-Dvoxy.debugWaterTintByLevel=true as well: the colour says the LOD level, because where the far water
        // surface sits against Minecraft's depends on it (lod/fluid.glsl). Level 0 stays magenta, level 1 is yellow,
        // level 2 cyan, and level 3 or more red.
        uint level = (interData.w>>13)&7u;
        if (level == 1u) {
            outColour = vec4(1.0, 1.0, 0.0, 1.0);
        } else if (level == 2u) {
            outColour = vec4(0.0, 1.0, 1.0, 1.0);
        } else if (level >= 3u) {
            outColour = vec4(1.0, 0.0, 0.0, 1.0);
        }
        #endif
    }
    #endif

#ifdef VOXY_WATER_DIRECT_OUT
    //-Dvoxy.waterDirectOut=true: a water fragment stops right after its colour, so
    //nothing between it and the attachment can still change it.
    if (isFluidQuad) return;
#endif

    #if defined(TRANSLUCENT) && defined(VOXY_DEBUG_WATER_FACE)
    //-Dvoxy.debugWaterFace=true: the water surface (face 1) in green, every other
    //water face in red. A card standing in the sky is a side face if it is red.
    if (isFluidQuad) {
        outColour = (((interData.x>>4)&7u) == 1u) ? vec4(0.0, 1.0, 0.0, 1.0)
                                                  : vec4(1.0, 0.0, 0.0, 1.0);
    }
    #endif

    #if defined(TRANSLUCENT) && defined(VOXY_DEBUG_TRANSLUCENT_TINT)
    //-Dvoxy.debugTranslucentTint=r,g,b: a flat colour replaces the baked texture
    // on this pass only. Magenta where the water was proves that the pass draws
    // it; no magenta proves the blue comes from somewhere else.
    outColour = vec4(VOXY_DEBUG_TRANSLUCENT_TINT_RGB, 1.0);
    #endif

    #ifdef VOXY_DEBUG_LIGHT
    //-Dvoxy.debugLight=true paints the baked light of the quad: the red channel of its
    //lightmap colour, so black is light 0 and white is full day light.
    outColour = vec4(vec3(float((interData.y>>24)&0xFFu)/255.0), 1.0);
    #endif

    #if defined(VOXY_DEBUG_OPAQUE_TINT)
    //-Dvoxy.debugPassTint=opaque: the opaque terrain pass, in green.
    outColour = vec4(0.0, 1.0, 0.0, 1.0);
    #endif

    #if defined(VOXY_DEBUG_TEMPORAL_TINT)
    //-Dvoxy.debugPassTint=temporal: the temporal terrain pass, in yellow.
    outColour = vec4(1.0, 1.0, 0.0, 1.0);
    #endif

    #if defined(VOXY_DEBUG_FLUID_MARKER)
    //-Dvoxy.debugFluidMarker=true: the fluid mesher set bit 45 on every quad it
    //emitted, so this colour comes from the geometry itself. No pass tint is
    //involved: if no mark shows on the water, no water quad was ever emitted.
    //The blue value is 40/255 on purpose: it keeps the mark apart from the debug
    //text green (0,255,0) and from the sky cyan (0,250,250), so a pixel count that
    //wants 30..90 on blue cannot pick up either of them.
    if (((interData.x>>7)&1u)!=0u) {
        outColour = vec4(0.0, 1.0, 0.156862745, 1.0);
    }
    #endif

    #else
    uint modelId = getModelId();
    BlockModel model = modelData[modelId];
    vec4 tint = computeTint(texPos);
    #ifdef ADJACENT_BLOCK_SHADE
    float adjacentBlockShade = float(interData.w & 0xFFu) / 255.0;
    #ifdef VOXY_SEPARATE_AO
    tint.a *= adjacentBlockShade;
    #else
    tint.rgb *= adjacentBlockShade;
    #endif
    #endif
    uint face = getFace();
    // The Vulkan mesh already encodes the outward normal, including inward
    // fluid copies. OpenGL's winding test reverses it in the Vulkan viewport.
    #ifndef VOXY_VULKAN
    face ^= uint((face&1u)!=uint(gl_FrontFacing!=((face>>1)!=0u)));
    #endif
    voxy_emitFragment(VoxyFragmentParameters(colour, tile, texPos, face, modelId, getLightmapUv(interData.y), tint, model.customId));

    #endif
}



//#ifdef GL_KHR_shader_subgroup_quad
/*
uint hash = (uint(tile.x)*(1<<16))^uint(tile.y);
uint horiz = subgroupQuadSwapHorizontal(hash);
bool sameTile = horiz==hash;
uint sv = mix(uint(-1), hash, sameTile);
uint vert = subgroupQuadSwapVertical(sv);
sameTile = sameTile&&vert==hash;
mipBias = sameTile?0:-5.0;
*/
/*
vec2 uvSmol = uv*(1.0/(vec2(3.0,2.0)*256.0));
float lDx = subgroupQuadSwapHorizontal(uvSmol.x)-uvSmol.x;
float lDy = subgroupQuadSwapVertical(uvSmol.y)-uvSmol.y;
float dDx = subgroupQuadSwapDiagonal(lDx);
float dDy = subgroupQuadSwapDiagonal(lDy);
vec2 dx = vec2(lDx, dDx);
vec2 dy = vec2(lDy, dDy);
colour = textureGrad(blockModelAtlas, texPos, dx, dy);
*/
//#else
//colour = texture(blockModelAtlas, texPos);
//#endif

//Undefine the depth stuff
#import <voxy:util/depthutils.glsl>
