#version 450 core

layout(binding = 0) uniform sampler2D depthTex;
#ifdef VOXY_VULKAN
layout(binding = 1, std140) uniform CompositeParams {
    mat4 invProjMat;
    mat4 projMat;
    vec4 endParams;
    vec4 fogColour;
    //Byte 160. VkCompositor.composite writes it; it is read only under HAS_FADE.
    vec4 fadeParams;
    vec4 boundary;
    mat4 invVanilla;
    mat4 previousView;
    vec2 history;
    vec2 atmosphere;
};
#ifdef EMIT_COLOUR
layout(binding = 3) uniform sampler2D colourTex;
#endif
#else
layout(location = 1) uniform mat4 invProjMat;
layout(location = 2) uniform mat4 projMat;

#ifdef EMIT_COLOUR
layout(binding = 3) uniform sampler2D colourTex;
#ifdef HAS_FOG
layout(location = 4) uniform vec4 endParams;
layout(location = 5) uniform vec4 fogColour;
#endif
#ifdef HAS_FADE
layout(location = 6) uniform vec4 fadeParams;
#endif
layout(binding = 4) uniform sampler2D skyTex;
layout(location = 7) uniform bool blendOverSky;
#endif
#endif

#import <voxy:util/depthutils.glsl>

out vec4 colour;
in vec2 UV;

vec3 rev3d(vec3 clip) {
    vec4 view = invProjMat * vec4(SCREEN2NDC(clip),1.0f);
    return view.xyz/view.w;
}

float projDepth(vec3 pos) {
    vec4 view = projMat * vec4(pos, 1);
    return view.z/view.w;
}

#if defined(VOXY_VULKAN) && defined(EMIT_COLOUR)
#import <voxy:post/terrain_air.glsl>
#import <voxy:post/terrain_boundary.glsl>
#endif

void main() {
    float depth = texture(depthTex, UV.xy).r;
    if (depth == 0.0f || depth == 1.0f) {
        #ifdef VOXY_DEBUG_HOLE_TINT
        //-Dvoxy.debugPassTint=hole: Voxy has no depth at this pixel, so nothing
        // of Voxy's is on screen here. Paint it and write no depth. Without
        // this the early discard hid the case, and a pixel Voxy never drew looked
        // exactly like a pixel Voxy drew in its own colour.
        // Cyan: the depth is 0.0. Blue: the depth is 1.0. With reverse Z, 0.0 is the
        // cleared value and 1.0 is what the setup pass writes where Minecraft drew.
        colour = depth == 0.0f ? vec4(0.0, 1.0, 1.0, 1.0) : vec4(0.0, 0.0, 1.0, 1.0);
        return;
        #else
        discard;
        #endif
    }

    vec3 point = rev3d(vec3(UV.xy, depth));
    depth = projDepth(point);
    //TODO: HERE make an option/define to emit the output depth as something other then the input (i.e. if voxy is reverse z and vanilla isnt, transform and emit as not reverrse z)
    depth = REDUCTION2(NDC_FAR+CLOSER_SIGN*(2.0f/((1<<24)-1)), depth);
    depth = NDC2SCREEN_DEPTH(depth);

#ifndef VOXY_VULKAN
    depth = gl_DepthRange.diff * depth + gl_DepthRange.near;//TODO: dont think this is right at all so should fix this
#endif

    gl_FragDepth = depth;

    #ifdef EMIT_COLOUR
    colour = texture(colourTex, UV.xy);
    if (colour.a == 0.0) {
        #ifdef VOXY_DEBUG_HOLE_TINT
        //-Dvoxy.debugPassTint=hole: paint the pixels Voxy has a depth for but no
        // colour. Orange here means a Voxy pass wrote depth at that pixel and the
        // colour the composite samples has alpha 0.
        colour = vec4(1.0, 0.5, 0.0, 1.0);
        #else
        discard;
        #endif
    }
    //Where nothing of Voxy's is behind a translucent face, the face is blended onto a clear
    // pixel (0,0,0,0). That blend multiplies the face's colour by its alpha and keeps the
    // alpha, so the pixel holds colour*alpha. The blend onto Minecraft's frame multiplies by
    // alpha again, so divide it out here. Where Voxy's opaque terrain is behind, alpha is 1
    // and this changes nothing.
    colour.rgb /= colour.a;
    #ifdef VOXY_VULKAN
    vec4 endSky = filteredEndSky(UV.xy);
    if (endSky.a > 0.0) colour.rgb = addEndBeams(colour.rgb, endSky.rgb, point);
    colour.rgb = matchBoundary(colour.rgb, UV.xy, point);
    #endif
    #ifdef HAS_FOG
    #ifdef VOXY_VULKAN
    // Only sky pixels survive the world depth mask. The destination already
    // contains the sky and atmosphere that Iris rendered for this view.
    // Keep the original coverage over the filtered End sky. Reducing alpha
    // here would reveal the individual stars behind solid terrain.
    if (endSky.a > 0.0) colour.rgb = mix(endSky.rgb, colour.rgb, terrainTransmission(point));
    else colour.a *= terrainTransmission(point);
    #endif
    if (fogColour.a>0.0){
        float fogLerp = clamp(fma(length(point.xyz),endParams.x,endParams.y),0,endParams.z);//512 is 32*16 which is the render distance in blocks
        colour.rgb = mix(colour.rgb, fogColour.rgb, fogLerp*fogColour.a);
    }
    #ifdef VOXY_VULKAN
    blendRainEdge(colour, UV.xy, point);
    #endif
    #endif
    #ifdef HAS_FADE
    //yes am aware how inefficent this is, this could all be packed into endParams.w
    if (fadeParams.x>0) {
        float len = fadeParams.x>1.5?length(point.xyz):length(point.xz);
        colour.a *= 1-clamp(fma(len, fadeParams.z, fadeParams.y), 0,1);
    }
    //TODO: maybe discard if colour.a == 0?
    #endif
    #ifndef VOXY_VULKAN
    if (blendOverSky) {
        colour = vec4(mix(texture(skyTex, UV.xy).rgb, colour.rgb, colour.a), 1.0);
    }
    #endif
    #else
    colour = vec4(0);
    #endif

}
