package me.cortex.voxy.client.core.gl;

import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.common.Logger;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL20C;

import java.util.Locale;

import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.NVXGPUMemoryInfo.*;

public class Capabilities {

    public static final Capabilities INSTANCE = new Capabilities();

    public final boolean repFragTest;
    public final boolean meshShaders;
    public final boolean INT64_t;
    public final long ssboMaxSize;
    public final int ssboBindingAlignment;
    public final boolean isMesa;
    public final boolean canQueryGpuMemory;
    public final long totalDedicatedMemory;//Bytes, dedicated memory
    public final long totalDynamicMemory;//Bytes, total allocation memory - dedicated memory
    public final boolean compute;
    public final boolean indirectParameters;
    public final boolean isIntel;
    public final boolean subgroup;
    public final boolean sparseBuffer;
    public final boolean isNvidia;
    public final boolean isAmd;
    public final boolean nvBarryCoords;
    public final boolean hasBrokenDepthSampler;

    public Capabilities() {
        var cap = GL.getCapabilities();
        this.sparseBuffer = cap.GL_ARB_sparse_buffer;
        this.compute = cap.glDispatchComputeIndirect != 0;
        this.indirectParameters = cap.glMultiDrawElementsIndirectCount != 0
                || cap.glMultiDrawElementsIndirectCountARB != 0;
        this.repFragTest = cap.GL_NV_representative_fragment_test;
        this.meshShaders = cap.GL_NV_mesh_shader;
        this.canQueryGpuMemory = cap.GL_NVX_gpu_memory_info;
        //this.INT64_t = cap.GL_ARB_gpu_shader_int64 || cap.GL_AMD_gpu_shader_int64;
        //The only reliable way to test for int64 support is to try compile a shader
        this.INT64_t = testShaderCompilesOk(ShaderType.COMPUTE, """
                #version 430
                #extension GL_ARB_gpu_shader_int64 : require
                layout(local_size_x=32) in;
                void main() {
                    uint64_t a = 1234;
                }
                """);
        if (cap.GL_KHR_shader_subgroup) {
            this.subgroup = testShaderCompilesOk(ShaderType.COMPUTE, """
                #version 430
                #extension GL_KHR_shader_subgroup_basic : require
                #extension GL_KHR_shader_subgroup_arithmetic : require
                layout(local_size_x=32) in;
                void main() {
                    uint a = subgroupExclusiveAdd(gl_LocalInvocationIndex);
                }
                """);
        } else {
            this.subgroup = false;
        }

        this.ssboMaxSize = glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
        this.ssboBindingAlignment = glGetInteger(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT);

        this.isMesa = glGetString(GL_VERSION).toLowerCase(Locale.ROOT).contains("mesa");
        var vendor = glGetString(GL_VENDOR).toLowerCase(Locale.ROOT);
        this.isIntel = vendor.contains("intel");
        this.isNvidia = vendor.contains("nvidia");
        this.isAmd = vendor.contains("amd")||vendor.contains("radeon");

        if (this.canQueryGpuMemory) {
            this.totalDedicatedMemory = glGetInteger64(GL_GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX)*1024;//Since its in Kb
            this.totalDynamicMemory = (glGetInteger64(GL_GPU_MEMORY_INFO_TOTAL_AVAILABLE_MEMORY_NVX)*1024) - this.totalDedicatedMemory;//Since its in Kb
        } else {
            this.totalDedicatedMemory = -1;
            this.totalDynamicMemory = -1;
        }

        this.nvBarryCoords = cap.GL_NV_fragment_shader_barycentric;

        if (this.compute&&this.isAmd) {
            this.hasBrokenDepthSampler = testDepthSampler();
        } else {
            this.hasBrokenDepthSampler = false;
        }
    }

    public static void init() {
    }

    private static boolean testDepthSampler() {
        String src = """
                #version 450 core
                layout(local_size_x=16,local_size_y=16) in;
                
                layout(binding = 0) uniform sampler2D depthSampler;
                layout(std430, binding = 1) buffer OutData {
                    uint result;
                };
                
                layout(location = 2) uniform int dynamicSampleThing;
                layout(location = 3) uniform float sampleData;
                
                void main() {
                    if (abs(texelFetch(depthSampler, ivec2(gl_GlobalInvocationID.xy), dynamicSampleThing).r-sampleData)>0.000001f) {
                        atomicOr(result, 2u);
                    }
                    if (all(equal(gl_GlobalInvocationID.xy, uvec2(0)))) {
                        atomicOr(result, 1u);
                    }
                }
                """;
        int program = 0, shader = 0, buffer = 0, texture = 0, framebuffer = 0;
        try {
            shader = glCreateShader(GL_COMPUTE_SHADER);
            if (shader == 0) throw new IllegalStateException("Could not create shader");
            glShaderSource(shader, src);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
                throw new IllegalStateException("Shader compile failed: " + glGetShaderInfoLog(shader));
            }
            program = glCreateProgram();
            if (program == 0) throw new IllegalStateException("Could not create program");
            glAttachShader(program, shader);
            glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) {
                throw new IllegalStateException("Program link failed: " + glGetProgramInfoLog(program));
            }

            buffer = glCreateBuffers();
            texture = glCreateTextures(GL_TEXTURE_2D);
            framebuffer = glCreateFramebuffers();
            if (buffer == 0 || texture == 0 || framebuffer == 0) {
                throw new IllegalStateException("Could not allocate depth probe objects");
            }
            glNamedBufferStorage(buffer, Integer.BYTES, GL_DYNAMIC_STORAGE_BIT);
            glTextureStorage2D(texture, 2, GL_DEPTH24_STENCIL8, 256, 256);
            glTextureParameteri(texture, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(texture, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glNamedFramebufferDrawBuffer(framebuffer, GL_NONE);
            glNamedFramebufferReadBuffer(framebuffer, GL_NONE);
            return runDepthProbe(program, buffer, texture, framebuffer);
        } catch (RuntimeException failure) {
            Logger.warn("Depth sampler probe failed", failure);
            return true;
        } finally {
            if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
            if (texture != 0) glDeleteTextures(texture);
            if (buffer != 0) glDeleteBuffers(buffer);
            if (program != 0) glDeleteProgram(program);
            if (shader != 0) glDeleteShader(shader);
        }
    }

    private static boolean runDepthProbe(int program, int buffer, int texture, int framebuffer) {
        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int activeTexture = glGetInteger(GL_ACTIVE_TEXTURE);
        int oldTexture = glGetIntegeri(GL_TEXTURE_BINDING_2D, 0);
        int sampler = glGetIntegeri(GL_SAMPLER_BINDING, 0);
        int genericBuffer = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int indexedBuffer = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        long offset = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, 1);
        long size = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, 1);
        boolean scissor = glIsEnabledi(GL_SCISSOR_TEST, 0);
        boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        try {
            glUseProgram(program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindSampler(0, 0);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, buffer);
            glDisablei(GL_SCISSOR_TEST, 0);
            glDepthMask(true);
            int[] result = new int[1];
            for (int level = 0; level <= 1; level++) {
                glNamedFramebufferTexture(framebuffer, GL_DEPTH_STENCIL_ATTACHMENT, texture, level);
                if (glCheckNamedFramebufferStatus(framebuffer, GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                    throw new IllegalStateException("Depth probe framebuffer incomplete");
                }
                glUniform1i(2, level);
                for (int i = 0; i <= 10; i++) {
                    float value = i / 10.0f;
                    glClearNamedFramebufferfi(framebuffer, GL_DEPTH_STENCIL, 0, value, 1);
                    // Ensure the dispatch sees this clear even when the texture remains bound.
                    glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
                    glUniform1f(3, value);
                    result[0] = 0;
                    glNamedBufferSubData(buffer, 0, result);
                    glDispatchCompute(16 >> level, 16 >> level, 1);
                    glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                    glGetNamedBufferSubData(buffer, 0, result);
                    // Bit 0 proves the dispatch ran. Any incorrect sample sets bit 1.
                    if (result[0] != 1) {
                        Logger.warn("Depth probe failed at mip", level, "depth", value, "flags", result[0]);
                        return true;
                    }
                }
            }
            return false;
        } finally {
            glDepthMask(depthMask);
            if (scissor) glEnablei(GL_SCISSOR_TEST, 0);
            if (size > 0) {
                glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 1, indexedBuffer, offset, size);
            } else {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, indexedBuffer);
            }
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, genericBuffer);
            glBindSampler(0, sampler);
            // Limit the restore to 2D. Binding texture unit zero to name 0 would clear every target.
            glBindTexture(GL_TEXTURE_2D, oldTexture);
            glActiveTexture(activeTexture);
            glUseProgram(oldProgram);
        }
    }

    private static boolean testShaderCompilesOk(ShaderType type, String src) {
        int shader = GL20C.glCreateShader(type.gl);
        GL20C.glShaderSource(shader, src);
        GL20C.glCompileShader(shader);
        int result = GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS);
        GL20C.glDeleteShader(shader);

        return result == GL20C.GL_TRUE;
    }

    public long getFreeDedicatedGpuMemory() {
        if (!this.canQueryGpuMemory) {
            throw new IllegalStateException("Cannot query gpu memory, missing extension");
        }
        return glGetInteger64(GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX)*1024;//Since its in Kb
    }

    //TODO: add gpu eviction tracking
}
