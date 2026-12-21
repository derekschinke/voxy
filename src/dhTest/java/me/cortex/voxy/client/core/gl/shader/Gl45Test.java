package me.cortex.voxy.client.core.gl.shader;

public final class Gl45Test {
    public static void main(String[] args) {
        String vertex = "#version 460 core\n#define BASE_INSTANCE gl_BaseInstance\nint gl_BaseInstanceSuffix;\n";
        String converted = Shader.Builder.forGl45(ShaderType.VERTEX, vertex);
        if (!converted.equals("#version 450 core\n#extension GL_ARB_shader_draw_parameters : require\n"
                + "#define BASE_INSTANCE gl_BaseInstanceARB\nint gl_BaseInstanceSuffix;\n")) {
            throw new AssertionError(converted);
        }
        if (!Shader.Builder.forGl45(ShaderType.VERTEX, converted).equals(converted)) throw new AssertionError();
        String compute = Shader.Builder.forGl45(ShaderType.COMPUTE, ShaderLoader.parse("voxy:util/scatter.comp"));
        if (!compute.startsWith("#version 450 core\n") || compute.contains("#import")) throw new AssertionError();
        String terrain = Shader.Builder.forGl45(ShaderType.VERTEX, ShaderLoader.parse("voxy:lod/gl46/quads3.vert"));
        if (!terrain.contains("#define BASE_INSTANCE gl_BaseInstanceARB\n")) throw new AssertionError();
    }
}
