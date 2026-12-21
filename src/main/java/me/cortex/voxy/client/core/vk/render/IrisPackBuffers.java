package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

/** Maps the patch's Iris buffer indices to free Vulkan descriptor bindings. */
final class IrisPackBuffers {
    private final ShaderStorageBufferHolder buffers;
    private final int[] indices;
    private static final int FIRST_BINDING = 22;
    private final String layout;

    IrisPackBuffers(IrisShaderPatch patch) {
        var declarations = patch.getSSBOs();
        // Like the OpenGL adapter, reserve index -1 for shared GLSL declarations.
        String header = declarations.remove(-1);
        var source = new StringBuilder();
        if (header != null) source.append(header).append('\n');
        indices = declarations.keySet().toIntArray();
        buffers = indices.length == 0 ? null
                : ((IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable()).getStorageBuffers();
        for (int i = 0; i < indices.length; i++) {
            if (buffers == null || buffers.getBuffer(indices[i]) == null) {
                throw new IllegalStateException("Missing Iris storage buffer " + indices[i]);
            }
            source.append("layout(binding=").append(FIRST_BINDING + i)
                    .append(") restrict buffer IrisBufferBinding").append(i)
                    .append(' ').append(declarations.get(indices[i])).append(";\n");
        }
        layout = source.toString();
    }

    int nextBinding() {
        return FIRST_BINDING + indices.length;
    }

    String layout(VkShaderPipeline.GfxDesc desc) {
        for (int i = 0; i < indices.length; i++) desc.bindings.add(VkShaderPipeline.ssbo(FIRST_BINDING + i));
        return layout;
    }

    void bind(VkShaderPipeline.Binder binder) {
        // Relative-size buffers can change when Iris resizes the targets.
        for (int i = 0; i < indices.length; i++) {
            var slice = buffers.getBuffer(indices[i]).slice();
            var buffer = (VulkanGpuBuffer) slice.buffer();
            binder.ssbo(FIRST_BINDING + i, buffer.vkBuffer(), slice.offset(), slice.length());
        }
    }
}
