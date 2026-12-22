#import <voxy:lod/pos_util.glsl>
#import <voxy:lod/lighting.glsl>
#import <voxy:lod/fluid.glsl>
//Common utility functions for decoding and operating on quads

vec3 swizzelDataAxis(uint axis, vec3 data) {
    return mix(mix(data.zxy,data.xzy,bvec3(axis==0)),data,bvec3(axis==1));
}

vec4 getFaceSize(uint faceData) {
    float EPSILON = 0.00005f;

    vec4 faceOffsetsSizes = extractFaceSizes(faceData);

    //Expand the quads by a very small amount (because of the subtraction after this also becomes an implicit add)
    faceOffsetsSizes.xz -= vec2(EPSILON);

    //Make the end relative to the start
    faceOffsetsSizes.yw -= faceOffsetsSizes.xz;

    return faceOffsetsSizes;
}


vec2 taaOffset = vec2(0);//TODO: compute this

struct QuadData {
    uvec4 attributeData;

    float lodScale;
    uint axis;
    //Used for computing the 4 corners of the quad
    vec3 basePoint;
    vec2 quadSizeAddin;
    vec2 uvCorner;
    vec2 uvSizeAddin;
    uint face;
    uint fluidCornerHeights;
    //A fluid side face whose block above holds the same fluid: its top edge stays at the top of the cell
    bool sameFluidAbove;
};

uint makeQuadFlags(uint faceData, uint modelId, ivec2 quadSize, const in BlockModel model, uint face) {
    //bit: 0-cutout, 1-cutout leaves, 2|3-tint state, 4|6-face, 8|11-width, 12|15-height, 16|31-model id
    uint flags = 0;

    flags |= modelId<<16;//Model id
    flags |= (uint(quadSize.x-1)<<8)|(uint(quadSize.y-1)<<12);//quad size

    {//Cuttout
        flags |= faceHasAlphaCuttout(faceData);
        flags |= uint(any(greaterThan(quadSize, ivec2(1)))) & faceHasAlphaCuttoutOverride(faceData);
    }

#ifdef VOXY_VULKAN
    flags |= (model.flagsA & 128u) >> 6;
#endif

    flags |= faceTintState(faceData)<<2;
    flags |= face<<4;//Face

    return flags;
}

uint packVec4(vec4 vec) {
    uvec4 vec_=uvec4(vec*255)<<uvec4(24,16,8,0);
    return vec_.x|vec_.y|vec_.z|vec_.w;
}


#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face);
float computeFluidFaceShade(const in BlockModel model, uint face);
#endif

#ifdef ADJACENT_BLOCK_SHADE
//How far each shade level takes a face from 1 toward ADJACENT_BLOCK_SHADE: the share of Sodium's sixteen corner
// samples that darken, for the case each level stands for. Level 1 is the face behind a lone block (4 of 16, 0.8 in
// Sodium), level 2 the face behind the edge of an ice sheet (12 of 16, 0.4: corners of 0.6 and 0.2), level 3 the face
// behind the inside of a sheet (16 of 16, 0.2). RenderDataFactory.withAdjacentShadeLevel picks the nearest level.
const float ADJACENT_SHADE_LEVEL_WEIGHT[4] = float[4](0.0, 0.25, 0.75, 1.0);

//Sodium's smooth lighting darkens a face under ice by the ice's shade brightness (ADJACENT_BLOCK_SHADE, defined only
// while smooth lighting is on), averaged at each corner with the blocks beside the ice. The mesher rounds that average
// to a level from 1 (the face behind a lone block, 0.8 in Sodium) to 3 (the face behind the inside of an ice
// sheet, ADJACENT_BLOCK_SHADE), see RenderDataFactory.withAdjacentShadeLevel. An inset face blends the shade of the
// block in front (weight 1-depth) with that of its own block (weight depth), see
// SmoothLightPipeline.applyInsetPartialFaceVertex; the face's own block is taken to have shade 1. Models that Sodium
// lights flat ignore the block in front.
//A fluid side face is left out: against the one-block ice sheet of a frozen sea its corner samples take in the air
// above and the water below, so Sodium shades it about 0.6, and at LOD range that face drew a black outline around
// the sheet that loaded chunks do not show. Water under the sheet (an up face) keeps the shade
float computeAdjacentBlockShade(const in BlockModel model, const in Quad quad, uint face) {
    bool isFluidSideFace = modelIsFluid(model) && (face>>1)!=0u;
    uint level = extractAdjacentShadeLevel(quad);
    if (level != 0u && modelUsesSmoothLighting(model) && !isFluidSideFace) {
        float shade = mix(1.0, ADJACENT_BLOCK_SHADE, ADJACENT_SHADE_LEVEL_WEIGHT[level]);
        float depth = extractFaceIndentation(model.faceData[face]);
        return mix(shade, 1.0, depth);
    }
    return 1.0;
}
#endif

uvec3 makeRemainingAttributes(const in BlockModel model, const in Quad quad, uint lodLevel, uint face) {
    uvec3 attributes = uvec3(0);

    uint lighting = extractLightId(quad);

    //Apply model colour tinting
    uint tintColour = model.colourTint;

    if (modelHasBiomeLUT(model)) {
        tintColour = colourData[tintColour + extractBiomeId(quad)];
    }

    #ifdef PATCHED_SHADER
    attributes.x = lighting;
    attributes.y = tintColour;
    #ifdef ADJACENT_BLOCK_SHADE
    attributes.z = uint(round(computeAdjacentBlockShade(model, quad, face) * 255.0));
    #endif
    #else
    bool isTranslucent = modelIsTranslucent(model);

    bool isShaded = modelIsShaded(model);
    #ifdef VOXY_UPSTREAM_AO
    // In 26.3 every directionally shaded opaque face also receives SSAO.
    bool hasAO = isShaded;
    #else
    // Match loaded chunks on flat-lit models such as iron bars, panes and plants.
    bool hasAO = isShaded && modelUsesSmoothLighting(model);
    #endif

    // Full-resolution leaves and solid faces interpolate the lightmap at their corners.
    bool cornerLighting = false;
    #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && defined(ADJACENT_BLOCK_SHADE)
    // Match the vertex lightmap fetch even when flat-lit faces opt into upstream SSAO.
    cornerLighting = isShaded && modelUsesSmoothLighting(model) && (cornerLightFlags(quad) & 1u) != 0u;
    #endif
    vec4 tinting = cornerLighting ? vec4(1.0) : getLighting(lighting);

    uint conditionalTinting = 0;
    if (tintColour != uint(-1)) {
        conditionalTinting = tintColour;
    }

    uint addin = 0;
    if (!isTranslucent) {
        tinting.w = 0.0;
        //Encode the face, the lod level and
        uint encodedData = 0;
        encodedData |= face;
        encodedData |= (lodLevel<<3);
        encodedData |= uint(hasAO)<<6;
        addin = encodedData;
    }

    if (modelIsFluid(model)) {
        tinting.rgb *= computeFluidFaceShade(model, face);
    } else {
        tinting.rgb *= computeDirectionalFaceTint(isShaded, face);
    }

    #ifdef ADJACENT_BLOCK_SHADE
    if (!cornerLighting) tinting.rgb *= computeAdjacentBlockShade(model, quad, face);
    #endif

    attributes.x = packVec4(tinting);
    attributes.y = conditionalTinting;
    attributes.z = addin|(face<<8)|(uint(cornerLighting)<<12);
    #endif

    return attributes;
}

void setupQuad(out QuadData quad, const in Quad rawQuad, uvec2 sPos, bool generateAttributes) {
    uint lodLevel = getLoDLevel(sPos);
    float lodScale = 1<<lodLevel;
    ivec3 baseSection = (getLoDPosition(sPos)<<lodLevel) - baseSectionPos;

    uint face = extractFace(rawQuad);
    uint modelId = extractStateId(rawQuad);
    BlockModel model = modelData[modelId];
    uint faceData = model.faceData[face];
    bool isFluid = modelIsFluid(model);
    //The span baked by the mesher is the real size of the surface: a fluid quad
    //that merged 8x4 cells must still be DRAWN as 8x4 cells. Its texture repeats
    //inside the model tile instead of being stretched over the span (see the UV
    //block below), so the flags carry the same cell span as any merged quad.
    ivec2 quadSize = extractSize(rawQuad);
    #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
    if ((cornerLightFlags(rawQuad) & 3u) == 3u) {
        quadSize = ivec2(1);
    }
    #endif
    ivec2 textureQuadSize = quadSize;

    if (generateAttributes) {
        quad.attributeData.x = makeQuadFlags(faceData, modelId, textureQuadSize, model, face);
        quad.attributeData.yzw = makeRemainingAttributes(model, rawQuad, lodLevel, face);
        //Water needs the fragment to know two things the flags word has no room for:
        //that the quad repeats its tile and which LOD level it is on (bit 11 is the
        //marker, bits 13-15 the shift). Bit 11 and those bits are free on a
        //translucent model, and the low byte stays 0 so the alpha addin is untouched.
        quad.attributeData.w |= isFluid ? ((1u<<11)|(lodLevel<<13)) : 0u;
        #if defined(VOXY_VULKAN) && !defined(TRANSLUCENT)
        // The other cutouts share the final mip without inheriting leaf shading.
        quad.attributeData.w |= (model.flagsA & 256u) << 8;
        // A coarse leaf shell has no backing faces behind its cutouts.
        if ((model.flagsA & 128u) != 0u) quad.attributeData.w |= lodLevel << 13;
        #endif
        #ifdef VOXY_DEBUG_FLUID_MARKER
        //Bit 7 of the flags word is unused: carry the emission-time fluid marker
        //to the fragment shader, which paints those quads green.
        quad.attributeData.x |= uint(isFluidMarkerQuad(rawQuad))<<7;
        #endif
    }

    #if defined(VOXY_UPSTREAM_FLUID_FACES) && defined(TRANSLUCENT) && !defined(VOXY_VULKAN)
    // Use the baked face at full resolution. Keep fluid shading and coarser LOD seams unchanged.
    isFluid = isFluid && lodLevel != 0u;
    #endif
    vec4 textureFaceSize = getFaceSize(faceData);
    vec4 geometryFaceSize = textureFaceSize;

    //The texture remains cropped to the pixels baked by FluidRenderer. Fluid
    //geometry itself uses exact cell boundaries; its top vertices are dropped to
    //the vanilla surface height in getQuadCornerPos.
    // The dedicated Vulkan fluid pass uses depth and stencil to blend once per
    // pixel. Only that path can overlap surfaces to fill cracks between LODs.
    // In a combined translucent draw, those 2-cell overlaps blend a second time
    // and produce a visible grid over open water. Keep exact cell boundaries there.
    #if defined(VOXY_VULKAN) && defined(TRANSLUCENT_FLUID_QUADS_ONLY)
    float fluidGrowth = (isFluid && modelIsTranslucent(model)) ? FLUID_EDGE_EPSILON : 0.0;
    #else
    const float fluidGrowth = 0.0;
    #endif
    if (isFluid) {
        geometryFaceSize = vec4(-fluidGrowth, 1.0 + 2.0*fluidGrowth,
                                -fluidGrowth, 1.0 + 2.0*fluidGrowth);
    }

    #ifdef USE_SINGLE_TRI
    textureFaceSize *= 2;
    geometryFaceSize *= 2;
    #endif
    vec3 quadStart = extractPos(rawQuad);
    float depthOffset = isFluid ? 0.0 : extractFaceIndentation(faceData);
    quadStart += swizzelDataAxis(face>>1, vec3(geometryFaceSize.xz, mix(depthOffset, 1-depthOffset, float(face&1u))));

    quad.lodScale = lodScale;
    quad.axis = face>>1;
    quad.basePoint = (quadStart*lodScale)+vec3(baseSection<<5);
    #ifdef USE_SINGLE_TRI
    quad.quadSizeAddin = (geometryFaceSize.yw + (quadSize - 1)*2);
    quad.uvSizeAddin = (textureFaceSize.yw + (textureQuadSize - 1)*2);
    #else
    quad.quadSizeAddin = geometryFaceSize.yw + quadSize - 1;
    quad.uvSizeAddin = textureFaceSize.yw + textureQuadSize - 1;
    #endif
    quad.uvCorner = textureFaceSize.xz;
    if (isFluid) {
        //Vanilla fluids repeat their tile once per block at every distance, so the UV
        //advances 2^lodLevel tiles per cell and starts where the grown geometry
        //starts. The tile is then the size of one block, never stretched over the
        //merged span, and lod/gl46/quads.frag wraps it with fract().
        quad.uvCorner = textureFaceSize.xz - vec2(fluidGrowth*lodScale);
        quad.uvSizeAddin = (vec2(quadSize) + vec2(2.0*fluidGrowth))*lodScale;
    }
    quad.face = face;
    quad.fluidCornerHeights = isFluid ? extractFluidCornerHeights(rawQuad) : uint(-1);
    //Only an opaque fluid carries the mark; on other quads bit 44 is part of the adjacent shade level
    quad.sameFluidAbove = isFluid && !modelIsTranslucent(model) && hasSameFluidAbove(rawQuad);
}

//How far below the top of its cell the top edge of a fluid quad is drawn, in blocks (see lod/fluid.glsl).
//getQuadCornerPos lowers the corners by it, and the translucent vertex shader tests the camera against the
//lowered surface (isDroppedFromBehind in gl46/quads3.vert).
float fluidSurfaceDrop(float lodScale) {
    return lodScale <= 1.0 ? FLUID_SURFACE_DROP_NEAR : FLUID_SURFACE_DROP_FAR;
}

vec4 getQuadCornerPos(in QuadData quad, uint cornerId) {
    uvec2 cornerBits = uvec2((cornerId>>1)&1u, cornerId&1u);
    vec2 cornerMask = vec2(cornerBits)*quad.lodScale;
    vec3 point = quad.basePoint + swizzelDataAxis(quad.axis,vec3(quad.quadSizeAddin*cornerMask,0));

    if (quad.fluidCornerHeights != uint(-1)) {
        //Top edge of the water: the top face itself, and the upper edge of a side face.
        bool topEdge = quad.face == 1u
                || (quad.axis == 1u && cornerBits.y == 1u)
                || (quad.axis == 2u && cornerBits.x == 1u);

        //The drop is a distance in blocks, so it is never scaled by lodScale. The old
        //code read the quad's size bits as four corner heights and multiplied them by
        //lodScale: the surface height then followed the merged span, so the sheet
        //stepped, and a side face at a far level stretched by up to 7 blocks, which
        //drew the dark water walls seen as stripes at the horizon.
        //A side face with the same fluid above keeps its top edge: vanilla fills that block to its top, and the drop
        //would open a band below the fluid above, which has no face there (RenderDataFactory.SAME_FLUID_ABOVE).
        if (topEdge && !quad.sameFluidAbove) {
            point.y -= fluidSurfaceDrop(quad.lodScale);
        }
    }

    vec4 pos = MVP * vec4(point, 1.0f);
    pos.xy += taaOffset*pos.w;
    return pos;
}

#ifndef USE_NV_BARRY
vec2 getCornerUV(const in QuadData quad, uint cornerId) {
    return quad.uvCorner + quad.uvSizeAddin*vec2((cornerId>>1)&1u, cornerId&1u);
}
#endif

#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face) {
    //Apply face tint
    if (isShaded) {
        //just index on a const array with the face as an index, will be much faster
        // or use a vector and select/sum
        // but per face might be easier?


        if ((face>>1) == 1) {//NORTH, SOUTH
            return Z_AXIS_FACE_TINT;
        } else if ((face>>1) == 2) {//EAST, WEST
            return X_AXIS_FACE_TINT;
        } else if (face == 1) {//UP
            return UP_FACE_TINT;
        }
        //DOWN
        return DOWN_FACE_TINT;
    } else {
        return NO_SHADE_FACE_TINT;
    }
}

//Sodium shades every fluid face by the dimension's light from above (NO_SHADE_FACE_TINT: 1 in the overworld, 0.9 in
// the Nether), and side faces also by 0.8 (north, south) or 0.6 (east, west) (DefaultFluidRenderer.updateQuad). The
// fluid bake keeps no shade flag, so before FIX-G every fluid face took NO_SHADE_FACE_TINT alone: LOD lava sides about
// 1.5 times as bright as loaded ones.
//Only opaque fluids such as lava take the side factor. With it, the red of a lava side matches loaded chunks (166
// against 170 on a north face, 139 against 149 on a west face); without it, 208. Water side faces drew darker than
// loaded chunks already, and the factor took them further away: a waterfall from luma 74 to 54 against 86 loaded, the
// edge of an ice sheet from 57 to 37 against 105
float computeFluidFaceShade(const in BlockModel model, uint face) {
    float lightFromAbove = NO_SHADE_FACE_TINT;
    if (modelIsTranslucent(model)) {
        return lightFromAbove;
    }
    if ((face>>1) == 1) {//NORTH, SOUTH
        return lightFromAbove * 0.8;
    } else if ((face>>1) == 2) {//EAST, WEST
        return lightFromAbove * 0.6;
    }
    return lightFromAbove;
}
#endif
