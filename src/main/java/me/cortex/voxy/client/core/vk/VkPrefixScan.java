package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.common.Logger;

import java.util.List;

import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK11.VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
import static org.lwjgl.vulkan.VK11.VK_SUBGROUP_FEATURE_BASIC_BIT;

/** Scan 1,024 translucent buckets in one workgroup, independently of traversal and Hi-Z. */
public enum VkPrefixScan {
    COMPACT, SIMPLE, SUBGROUP;

    static VkPrefixScan supported(int ops, int stages, int width, int maxX, int maxInvocations, int sharedBytes) {
        // The fallback scan needs one shared uint per thread. On Vulkan 1.2 the
        // minimum compute limits permit 128 threads, but not necessarily 256.
        int threads = Math.min(Math.min(maxX, maxInvocations), sharedBytes / Integer.BYTES);
        if (threads < 128) throw new IllegalStateException("Insufficient Vulkan compute limits for bucket scan");
        if (threads < 256) return COMPACT;
        int required = VK_SUBGROUP_FEATURE_BASIC_BIT | VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
        return (stages & VK_SHADER_STAGE_COMPUTE_BIT) != 0 && (ops & required) == required
                && width >= 4 && width <= 128 && 256 % width == 0 ? SUBGROUP : SIMPLE;
    }

    VkPrefixScan select(boolean enabled) {
        return this == SUBGROUP && !enabled ? SIMPLE : this;
    }

    public static VkShaderPipeline create(VkFrameCtx ctx) {
        boolean requested = Boolean.getBoolean("voxy.vkSubgroupScan");
        var scan = ctx.vk().supportedPrefixScan.select(requested);
        if (requested) Logger.info("Vulkan translucent bucket scan", scan, "subgroup width", ctx.vk().subgroupSize);
        try {
            return scan.compile(ctx);
        } catch (IllegalStateException failure) {
            if (scan != SUBGROUP) throw failure;
            Logger.warn("Vulkan subgroup scan pipeline failed, using shared memory", failure);
            return SIMPLE.compile(ctx);
        }
    }

    VkShaderPipeline compile(VkFrameCtx ctx) {
        String file = this == SUBGROUP ? "inital3_vk.comp" : "simple.comp";
        return new VkShaderPipeline(ctx, "prefixsum/" + file,
                VkShaderSource.load("voxy:util/prefixsum/" + file, VkShaderSource.defs()
                        .def("IO_BUFFER", 0).defIf("VOXY_SCAN_128", this == COMPACT).build()),
                0, List.of(VkShaderPipeline.ssbo(0)));
    }
}
