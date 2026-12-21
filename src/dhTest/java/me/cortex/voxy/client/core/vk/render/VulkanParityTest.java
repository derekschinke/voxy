package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.vk.VkShaderPipeline.Blend;
import me.cortex.voxy.client.core.vk.VulkanContext;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.vulkan.VK10;

/** CPU-only coverage of the Vulkan decisions made before any draw is submitted. */
public final class VulkanParityTest {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejects(Runnable operation, String message) {
        try {
            operation.run();
            throw new AssertionError(message);
        } catch (IllegalArgumentException | IllegalStateException expected) {
            require(expected.getMessage().contains(message), expected.getMessage());
        }
    }

    private static void blends() throws ReflectiveOperationException {
        String[] names = ("ZERO ONE SRC_COLOR ONE_MINUS_SRC_COLOR SRC_ALPHA ONE_MINUS_SRC_ALPHA "
                + "DST_ALPHA ONE_MINUS_DST_ALPHA DST_COLOR ONE_MINUS_DST_COLOR SRC_ALPHA_SATURATE "
                + "SRC1_COLOR ONE_MINUS_SRC1_COLOR SRC1_ALPHA ONE_MINUS_SRC1_ALPHA "
                + "CONSTANT_COLOR ONE_MINUS_CONSTANT_COLOR CONSTANT_ALPHA ONE_MINUS_CONSTANT_ALPHA").split(" ");
        for (String name : names) {
            int gl = GL33C.class.getField("GL_" + name).getInt(null);
            int vk = VK10.class.getField("VK_BLEND_FACTOR_" + name).getInt(null);
            require(VkIrisTerrain.factor(gl) == vk, name);
            if (!name.contains("SRC1")) continue;
            for (int i = 0; i < 4; i++) {
                int[] factors = new int[4];
                factors[i] = vk;
                Blend rule = new Blend(factors[0], factors[1], factors[2], factors[3]);
                VkIrisTerrain.validateBlends(new Blend[]{rule}, false, 1);
                rejects(() -> VkIrisTerrain.validateBlends(new Blend[]{rule}, true, 0), "dual-source");
                rejects(() -> VkIrisTerrain.validateBlends(new Blend[]{rule, null}, true, 1), "dual-source");
            }
        }
        rejects(() -> VkIrisTerrain.factor(-1), "Unsupported");
        var standard = new Blend(1, 0, 1, 0);
        VkIrisTerrain.validateBlends(new Blend[]{standard, standard}, false, 0);
        VkIrisTerrain.validateBlends(new Blend[]{null, standard}, true, 0);
        rejects(() -> VkIrisTerrain.validateBlends(new Blend[]{null, standard}, false, 0), "independent");
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        blends();
        // There must be no borrowed views to clean up after a skipped Iris frame,
        // including returns before VkFrameCtx.beginFrame and failures during resize.
        for (var field : VkTerrainRenderer.class.getDeclaredFields()) {
            require(field.getType() != VkIrisTerrain.Targets.class && field.getType() != VkIrisTerrain.DrawTargets.class,
                    "A borrowed Iris target escaped the rendering call: " + field.getName());
        }
        me.cortex.voxy.client.core.vk.VulkanResourceTest.verify();
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long ptr = org.lwjgl.system.MemoryUtil.memAddress(stack.ints(1, 2, 3, 4, 5, 6, 7, 8, 9, 10));
            int[] a = new int[5], b = new int[5];
            VkLodStatistics.decode(ptr, 40, a, b);
            for (int i = 0; i < 5; i++) require(a[i] == i + 1 && b[i] == i + 6, "counter order " + i);
            rejects(() -> VkLodStatistics.decode(ptr, 36, a, b), "counter size");
        }
        require(VkGpuTimer.timingLine(-1, -1).contains("pending"), "timing warmup");
        require(VkGpuTimer.timingLine(4.125, -1).contains("not drawn"), "no translucent draw");
        require(VkGpuTimer.timingLine(4.25, 1.25).contains("1.25 ms"), "timing units");
        require(VulkanContext.indirectBatchLimit(false, -1) == 1, "no multi-draw");
        require(VulkanContext.indirectBatchLimit(true, -1) == Integer.MAX_VALUE, "unsigned limit");
        require(VulkanContext.indirectBatchLimit(true, 65535) == 65535, "small multi-draw limit");
        long mib = 1L << 20;
        require(VkRenderCore.geometryCapacity("", 0xffff_ffffL) == 2048 * mib, "default");
        require(VkRenderCore.geometryCapacity("768", 0xffff_ffffL) == 768 * mib, "override");
        require(VkRenderCore.geometryCapacity("2048", 512 * mib) == 512 * mib, "SSBO limit");
        require(VkRenderCore.geometryCapacity("9223372036854775807", 0xffff_ffffL) == 4095 * mib, "overflow");
        require(VkRenderCore.geometryCapacity("8", 2048 * mib) == 256 * mib, "allocation floor");
        require(VkRenderCore.geometryCapacity("-1", 0xffff_ffffL) == 2048 * mib, "negative");
        require(VkRenderCore.geometryCapacity("nan", 0xffff_ffffL) == 2048 * mib, "invalid");
        rejects(() -> VkRenderCore.geometryCapacity("", 32 * mib), "storage buffer range");
        require(VkIrisTerrain.covers(1024, 768, 1024, 768), "exact target");
        require(VkIrisTerrain.covers(1024, 768, 512, 576), "nonuniform render scale");
        require(!VkIrisTerrain.covers(1024, 768, 1025, 576), "short width");
        require(!VkIrisTerrain.covers(1024, 768, 512, 769), "short height");
        require(!VkIrisTerrain.covers(1024, 768, 512, 0), "minimized");
    }
}
