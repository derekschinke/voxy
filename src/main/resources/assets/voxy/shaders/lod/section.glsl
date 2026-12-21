#import <voxy:lod/pos_util.glsl>
/*
struct SectionMeta {
    uint posA;
    uint posB;
    uint AABB;
    uint ptr;
    uint cntA;
    uint cntB;
    uint cntC;
    uint cntD;
};
*/
struct SectionMeta {
    uvec4 a;
    uvec4 b;
};

uvec2 extractRawPos(SectionMeta section) {
    return uvec2(section.a.x, section.a.y & ~15u);
}

// Mirrors SectionMetadata.write. The position's low nibble and the top two
// AABB bits do not participate in coordinate or bounds decoding.
uint translucentQuads(SectionMeta section) {
    return (section.b.x & 65535u) | ((section.a.y & 15u) << 16);
}

uint doubleSidedQuads(SectionMeta section) {
    return (section.b.x >> 16) | ((section.a.z >> 30) << 16);
}

uint extractDetail(SectionMeta section) {
    return getLoDLevel(section.a.xy);
}

ivec3 extractPosition(SectionMeta section) {
    return getLoDPosition(section.a.xy);
}

uint extractQuadStart(SectionMeta meta) {
    return meta.a.w;
}

ivec3 extractAABBOffset(SectionMeta meta) {
    return (ivec3(meta.a.z)>>ivec3(0,5,10))&31;
}

ivec3 extractAABBSize(SectionMeta meta) {
    return ((ivec3(meta.a.z)>>ivec3(15,20,25))&31)+1;//The size is + 1 cause its always at least 1x1x1
}
