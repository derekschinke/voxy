// One per-view position offset in normalized device coordinates. Zero for late or absent packs.
layout(std140, binding=17) uniform VoxyViewJitter { vec2 vxOffsetNdc; };
vec2 getTAA() { return vxOffsetNdc; }

#ifdef VOXY_JITTER_FRUSTUM
Frustum vxShiftFrustum(Frustum view, mat4 clip) {
    // Viewport.update() supplies unnormalized rowW +/- rowX/Y planes.
    // Moving clip.xy by offset * clip.w changes each side by +/- offset * rowW.
    vec4 rowW = vec4(clip[0].w, clip[1].w, clip[2].w, clip[3].w);
    view.planes[0] += rowW * vxOffsetNdc.x;
    view.planes[1] -= rowW * vxOffsetNdc.x;
    view.planes[2] += rowW * vxOffsetNdc.y;
    view.planes[3] -= rowW * vxOffsetNdc.y;
    return view;
}
#endif
