#ifdef QUAD_DATA_USE_64_BIT
#define Quad uint64_t

#define Eu32(data, amountBits, shift) (uint((data)>>(shift))&((1u<<(amountBits))-1))

vec3 extractPos(uint64_t quad) {
    //TODO: pull out the majic constants into #defines (specifically the shift amount)
    return vec3(Eu32(quad, 5, 21), Eu32(quad, 5, 16), Eu32(quad, 5, 11));
}

ivec2 extractSize(uint64_t quad) {
    return ivec2(Eu32(quad, 4, 3), Eu32(quad, 4, 7)) + ivec2(1);//the + 1 is cause you cant actually have a 0 size quad
}

//The size bits of a fluid quad. The value tells fluid quads apart and feeds a debug probe; it no longer reads
// bits 42 to 45, which carry the inward-copy flags and the debug fluid marker.
uint extractFluidCornerHeights(uint64_t quad) {
    return Eu32(quad, 8, 3);
}

uint extractFace(uint64_t quad) {
    return Eu32(quad, 3, 0);
}

uint extractStateId(uint64_t quad) {
    return Eu32(quad, 16, 26);
}

uint extractBiomeId(uint64_t quad) {
    return Eu32(quad, 9, 46);
}

uint extractLightId(uint64_t quad) {
    return Eu32(quad, 8, 55);
}

//How much the block the face looks into darkens it with smooth lighting (ice, slime, leaves): 0 not at all, 1 to 3
// more and more, from the blocks around that block (RenderDataFactory.withAdjacentShadeLevel). Bit 63 is the high bit
// and bit 44 the low one. On a side face of an opaque fluid such as lava, bit 44 is the same-fluid-above mark instead;
// such a fluid is lit flat, so computeAdjacentBlockShade in quad_util.glsl never reads its level.
uint extractAdjacentShadeLevel(uint64_t quad) {
    return (Eu32(quad, 1, 63)<<1)|Eu32(quad, 1, 44);
}

//Set on the inward copy of a fluid face, a copy that is drawn only where the camera is behind the face (see
// isDroppedFromBehind in gl46/quads3.vert). RenderDataFactory writes it as IS_INWARD_COPY.
bool isInwardCopy(uint64_t quad) {
    return Eu32(quad, 1, 42) != 0u;
}

//Set on a side face of an opaque fluid, such as lava, whose block above holds the same fluid. The fluid fills its
// block to the top there, as in vanilla, so getQuadCornerPos keeps the top edge of the face at the top of its cell.
// RenderDataFactory writes it as SAME_FLUID_ABOVE. Read it only on opaque fluids: elsewhere bit 44 is part of the
// adjacent shade level.
bool hasSameFluidAbove(uint64_t quad) {
    return Eu32(quad, 1, 44) != 0u;
}

//Bit 42 marks the inward copy of a fluid face (isInwardCopy). Bit 43 marks a
//face that needs one while meshing. After sorting, both renderers reuse bit 43
//for translucent water tint references (gl46/quads3.vert). Bit 44 marks
//a side face of an opaque fluid with the same fluid above (hasSameFluidAbove),
//and on every other quad it is the low bit of the adjacent shade level, whose
//high bit is 63 (extractAdjacentShadeLevel). So the debug fluid marker takes bit 45. The fluid mesher sets the marker on every quad it
//emits (-Dvoxy.debugFluidMarker), so the marker is baked into the geometry at
//emission and needs no pass shader to be switched on.
bool isFluidMarkerQuad(uint64_t quad) {
    return ((quad>>45)&1u)!=0u;
}

bool isQuadEmpty(uint64_t quad) {
    return quad == uint64_t(0);
}

#else
//TODO: FIXME, ivec2 swaps around the data of the x and y cause its written in little endian

#define Quad ivec2

//#define Eu32(data, amountBits, shift) (uint((data)>>(shift))&((1u<<(amountBits))-1))

uint Eu32v(ivec2 data, int amount, int shift) {
    if (shift > 31) {
        shift -= 32;
        return (uint(data.y)>>uint(shift))&((1u<<uint(amount))-1);
    } else {
        return (uint(data.x)>>uint(shift))&((1u<<uint(amount))-1);
    }
}

vec3 extractPos(ivec2 quad) {
    return vec3(Eu32v(quad, 5, 21), Eu32v(quad, 5, 16), Eu32v(quad, 5, 11));
}

ivec2 extractSize(ivec2 quad) {
    return ivec2(Eu32v(quad, 4, 3), Eu32v(quad, 4, 7)) + ivec2(1);//the + 1 is cause you cant actually have a 0 size quad
}

//See the 64-bit form above.
uint extractFluidCornerHeights(ivec2 quad) {
    return Eu32v(quad, 8, 3);
}

uint extractFace(ivec2 quad) {
    return Eu32v(quad, 3, 0);
}

uint extractStateId(ivec2 quad) {
    //The CPU format and the uint64 path both allocate 16 bits to the model id.
    return Eu32v(quad, 6, 26)|(Eu32v(quad, 10, 32)<<6);
}

uint extractBiomeId(ivec2 quad) {
    return Eu32v(quad, 9, 46);
}

uint extractLightId(ivec2 quad) {
    return Eu32v(quad, 8, 55);
}

//See the 64-bit form above.
uint extractAdjacentShadeLevel(ivec2 quad) {
    return (Eu32v(quad, 1, 63)<<1)|Eu32v(quad, 1, 44);
}

//Set on the inward copy of a fluid face, a copy that is drawn only where the camera is behind the face (see
// isDroppedFromBehind in gl46/quads3.vert). RenderDataFactory writes it as IS_INWARD_COPY.
bool isInwardCopy(ivec2 quad) {
    return Eu32v(quad, 1, 42) != 0u;
}

//See the 64-bit form above.
bool hasSameFluidAbove(ivec2 quad) {
    return Eu32v(quad, 1, 44) != 0u;
}

//Bit 45 of the quad, bit 13 of its upper word. See the 64-bit form above for
//why the marker takes this bit.
bool isFluidMarkerQuad(ivec2 quad) {
    return ((uint(quad.y)>>13)&1u)!=0u;
}

bool isQuadEmpty(ivec2 quad) {
    return all(equal(quad, ivec2(0)));
}
#endif

#if defined(VOXY_VULKAN) && !defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
// Full-resolution solid and leaf faces reuse the fluid flags. Bit 42 marks baked
// lighting. Bit 43 repurposes the size byte on a single block face.
uint cornerLightFlags(Quad quad) {
    #ifdef QUAD_DATA_USE_64_BIT
    return Eu32(quad, 3, 42);
    #else
    return Eu32v(quad, 3, 42);
    #endif
}
#endif
