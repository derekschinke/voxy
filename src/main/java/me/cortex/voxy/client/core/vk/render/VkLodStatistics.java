package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.core.TerrainDiagnostics;
import me.cortex.voxy.client.core.rendering.util.ShaderPrintf;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.common.Logger;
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
    private final boolean hierarchy;
    private final ShaderPrintf printf;
    private int debugFrame;

    VkLodStatistics(VkFrameCtx ctx, int binding, int[] first, int[] second) {
        this(ctx, binding, first, second, false);
    }

    VkLodStatistics(VkFrameCtx ctx, int binding, int[] first, int[] second, boolean traversal) {
        this.binding = binding;
        this.first = first;
        this.second = second;
        // The debug menu rebuilds the renderer on toggle. Compile the corresponding
        // shader variant only when enabled and do no readbacks in normal play.
        hierarchy = traversal && TerrainDiagnostics.HIERARCHY;
        printf = traversal && TerrainDiagnostics.PRINTF
                ? new ShaderPrintf(-1, line -> Logger.info("Vulkan shader printf " + line), null) : null;
        // Append the stream to the counter block so debug mode costs no extra descriptor.
        long bytes = (first.length + second.length) * 4L + (printf == null ? 0 : 4L * (1 + printfWords()));
        this.buffer = RenderStatistics.enabled || hierarchy || printf != null ? new VkBuffer(ctx, bytes) : null;
        if (buffer != null) {
            Arrays.fill(first, 0);
            Arrays.fill(second, 0);
        }
    }

    ShaderPrintf printf() { return printf; }
    int printfWords() { return printf == null ? 0 : 128; }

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
        if (enabled()) downloads.download(buffer, this::readback);
    }

    private void readback(long ptr, long size) {
        if (size != buffer.size()) throw new IllegalArgumentException("LOD readback size");
        long counters = (first.length + second.length) * 4L;
        decode(ptr, counters, first, second);
        if (!hierarchy && printf == null) return;
        if (Arrays.stream(first).sum() == 0 && (printf == null || MemoryUtil.memGetInt(ptr + counters) == 0)) return;
        if (debugFrame++ % 120 != 0) return;
        if (hierarchy) Logger.info("Vulkan hierarchy L0-L" + (first.length - 1)
                + " traversed=" + Arrays.toString(first) + " rendered=" + Arrays.toString(second));
        if (printf != null) printf.processResult(ptr + counters, size - counters);
    }

    static void decode(long ptr, long size, int[] first, int[] second) {
        if (size != (first.length + second.length) * 4L) throw new IllegalArgumentException("LOD counter size");
        MemoryUtil.memIntBuffer(ptr, first.length + second.length).get(first).get(second);
    }

    void free() {
        if (enabled()) buffer.free();
    }
}
