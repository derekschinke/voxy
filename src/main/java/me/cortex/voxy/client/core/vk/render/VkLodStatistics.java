package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/** Two contiguous uint arrays, matching the shared traversal and command-generation shaders. */
final class VkLodStatistics {
    private final int binding;
    private final int[] first, second;
    private final VkBuffer buffer;

    VkLodStatistics(VkFrameCtx ctx, int binding, int[] first, int[] second) {
        this.binding = binding;
        this.first = first;
        this.second = second;
        // The debug menu rebuilds the renderer on toggle. Compile the corresponding
        // shader variant only when enabled and do no readbacks in normal play.
        this.buffer = RenderStatistics.enabled ? new VkBuffer(ctx, (first.length + second.length) * 4L) : null;
        if (buffer != null) {
            Arrays.fill(first, 0);
            Arrays.fill(second, 0);
        }
    }

    boolean enabled() { return buffer != null; }

    List<VkShaderPipeline.Binding> bindings(List<VkShaderPipeline.Binding> base) {
        if (!enabled()) return base;
        var bindings = new ArrayList<>(base);
        bindings.add(VkShaderPipeline.ssbo(binding));
        return bindings;
    }

    void reset(VkFrameCtx ctx) {
        if (!enabled()) return;
        // Prior copy reads must finish before reusing the counters.
        ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        buffer.zero();
    }

    void bind(VkShaderPipeline.Binder binder) {
        if (enabled()) binder.ssbo(binding, buffer);
    }

    void read(VkDownloadStream downloads) {
        if (enabled()) downloads.download(buffer, (ptr, size) -> decode(ptr, size, first, second));
    }

    static void decode(long ptr, long size, int[] first, int[] second) {
        if (size != (first.length + second.length) * 4L) throw new IllegalArgumentException("LOD counter size");
        MemoryUtil.memIntBuffer(ptr, first.length + second.length).get(first).get(second);
    }

    void free() {
        if (enabled()) buffer.free();
    }
}
