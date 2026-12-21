package me.cortex.voxy.client.core.vk;

import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/** Evaluate the pack's GLSL once per view, before either capture or ordinary visibility work. */
public final class VkViewJitter {
    // Keep in sync with lod/vulkan/view_jitter.glsl. Pack storage bindings start at 22.
    public static final int BINDING = 17;
    private static final int READERS = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
    private final VkFrameCtx ctx;
    private final VkBuffer offset;
    private boolean shifted;

    public VkViewJitter(VkFrameCtx ctx) {
        this.ctx = ctx;
        this.offset = new VkBuffer(ctx, 16).zero();
    }

    public static VkShaderPipeline compile(VkFrameCtx ctx, boolean beforeDeferred, String layout, String shift) {
        if (!beforeDeferred || shift == null || shift.isBlank()) return null;
        String source = """
                #version 460 core
                layout(local_size_x=1) in;
                layout(std430, binding=1) writeonly buffer VoxyJitterOutput { vec2 vxOffset; };
                layout(std140, binding=0) uniform PackUniforms %s;
                vec2 taaShift() %s
                void main() {
                    vec2 value = taaShift();
                    vxOffset = any(isnan(value)) || any(isinf(value)) ? vec2(0.0) : value;
                }
                """.formatted(layout, shift);
        return new VkShaderPipeline(ctx, "pack-view-jitter", source, 0,
                List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1)));
    }

    public void update(VkShaderPipeline program, VkBuffer uniforms) {
        if (program == null && !shifted) return;
        // An earlier view can still be reading this slot when the next frame starts.
        ctx.barrier(READERS, VK_ACCESS_UNIFORM_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT,
                program == null ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                program == null ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_SHADER_WRITE_BIT);
        if (program == null) {
            offset.zero();
            shifted = false;
            return;
        }
        var cmd = ctx.cmd();
        program.bind(cmd);
        try (var b = program.binder()) {
            b.ubo(0, uniforms).ssbo(1, offset).push(cmd);
        }
        vkCmdDispatch(cmd, 1, 1, 1);
        ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                READERS, VK_ACCESS_UNIFORM_READ_BIT);
        shifted = true;
    }

    public void bind(VkShaderPipeline.Binder binder) {
        binder.ubo(BINDING, offset);
    }

    public void free() {
        offset.free();
    }
}
