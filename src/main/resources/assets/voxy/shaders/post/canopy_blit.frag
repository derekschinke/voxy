#version 450 core
layout(binding=0) uniform sampler2D depthTex;
layout(binding=6, std430) readonly buffer CurrentFrame { uvec2 current[]; };
layout(location=0) out vec4 result;
in vec2 UV;

void main() {
    ivec2 size = textureSize(depthTex, 0);
    ivec2 pixel = ivec2(UV * vec2(size));
    uvec2 value = current[pixel.y * size.x + pixel.x];
    if (value.y == 0u) discard;
    result = unpackUnorm4x8(value.x);
}
