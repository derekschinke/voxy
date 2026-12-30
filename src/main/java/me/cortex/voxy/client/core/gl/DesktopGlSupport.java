package me.cortex.voxy.client.core.gl;

import org.lwjgl.opengl.GLCapabilities;
import static org.lwjgl.opengl.GL20C.*;

public final class DesktopGlSupport {
    private DesktopGlSupport() {}

    public static boolean hasDesktopBuffers(GLCapabilities gl) {
        return gl.OpenGL45 || (gl.GL_ARB_direct_state_access && gl.GL_ARB_buffer_storage
                && gl.GL_ARB_shader_storage_buffer_object && gl.GL_ARB_compute_shader
                && gl.GL_ARB_multi_draw_indirect && gl.GL_ARB_clip_control
                && gl.glCreateBuffers != 0 && gl.glNamedBufferStorage != 0
                && gl.glDispatchComputeIndirect != 0 && gl.glBindImageTexture != 0);
    }

    // RenderPearl requests 3.3. NVIDIA exposes newer operations through extensions
    // in that context. Check the shader compiler separately before using them.
    public static boolean canCompileDesktopShaders(GLCapabilities gl) {
        if (gl.OpenGL45) return true;
        if (!hasDesktopBuffers(gl)) return false;
        int shader = glCreateShader(GL_VERTEX_SHADER);
        if (shader == 0) return false;
        try {
            glShaderSource(shader, "#version 450 core\n#extension GL_ARB_shader_draw_parameters : require\n"
                    + "void main() { gl_Position = vec4(float(gl_BaseInstanceARB)); }");
            glCompileShader(shader);
            return glGetShaderi(shader, GL_COMPILE_STATUS) != 0;
        } finally {
            glDeleteShader(shader);
        }
    }
}
