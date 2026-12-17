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

uint extractFluidCornerHeights(uint64_t quad) {
    return Eu32(quad, 8, 3)|(Eu32(quad, 4, 42)<<8);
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

//Set on the inward copy of a fluid face, a copy that is drawn only where the camera is behind the face (see
// isDroppedFromBehind in gl46/quads3.vert). The mesher does not emit inward copies yet, so the bit is always 0.
bool isInwardCopy(uint64_t quad) {
    return Eu32(quad, 1, 42) != 0u;
}

//Bits 42 to 45 and 63 carry no mesh data. 42 and 43 are kept for the inward
//copies of fluid faces and 63 for the flag of a face darkened by the block in
//front of it, so the debug fluid marker takes bit 45. extractFluidCornerHeights
//also reads bits 42 to 45, but its value is used only to tell fluid quads apart
//and in a debug probe. The fluid mesher sets the marker on every quad it emits
//(-Dvoxy.debugFluidMarker), so the marker is baked into the geometry at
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

uint extractFluidCornerHeights(ivec2 quad) {
    return Eu32v(quad, 8, 3)|(Eu32v(quad, 4, 42)<<8);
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

//Set on the inward copy of a fluid face, a copy that is drawn only where the camera is behind the face (see
// isDroppedFromBehind in gl46/quads3.vert). The mesher does not emit inward copies yet, so the bit is always 0.
bool isInwardCopy(ivec2 quad) {
    return Eu32v(quad, 1, 42) != 0u;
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
