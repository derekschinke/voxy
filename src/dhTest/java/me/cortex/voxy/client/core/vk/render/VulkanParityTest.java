package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.vk.VkShaderPipeline.Blend;
import me.cortex.voxy.client.core.vk.VulkanContext;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.vulkan.VK10;

import java.util.List;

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

    private static void partialPipelines() {
        var released = new java.util.HashSet<Integer>();
        var group = new VkTerrainPipelines<Integer>(id -> require(released.add(id), "double release " + id));
        int color = VK10.VK_FORMAT_R8G8B8A8_UNORM, depth = VK10.VK_FORMAT_D32_SFLOAT_S8_UINT;
        var key = new VkTerrainPipelines.Key(color, depth, "none", false, null);

        // First activation of an opaque-only pack. The built-in water shader
        // inherits a dual-source blend unsupported on the selected device.
        rejects(() -> group.rebuild(key, () -> {
            group.opaque = 1;
            var rule = new Blend(VK10.VK_BLEND_FACTOR_SRC1_COLOR, 0, 1, 0);
            VkIrisTerrain.validateBlends(new Blend[]{rule}, true, 0);
        }), "dual-source");
        require(released.equals(java.util.Set.of(1)) && group.opaque == null
                && !group.matches(key), "incomplete Iris pipelines escaped");

        // The late composite reuses the format key. Every default pass is independent.
        group.rebuild(key, () -> {
            group.opaque = 2;
            group.temporal = 3;
            group.fluidDepth = 4;
            group.otherBehindWater = 5;
            group.fluidNearest = 6;
            group.other = 7;
            group.otherDepth = 8;
            group.fluid = 9;
            group.depth = 10;
            group.fluidWritingDepth = 11;
            group.otherWritingDepth = 12;
            group.flatWater = 13;
        });
        require(group.matches(key) && !group.matches(new VkTerrainPipelines.Key(color, depth, "water", false, null))
                && !group.matches(new VkTerrainPipelines.Key(color, depth, "none", true, null)), "fallback cache key");

        rejects(() -> group.rebuild(key, () -> {
            group.opaque = 14;
            group.fluid = 15;
            throw new IllegalStateException("failed pipeline creation");
        }), "failed pipeline creation");
        require(released.size() == 15 && group.opaque == null && group.flatWater == null && group.fluid == null
                && !group.matches(key), "partial reload retained state");
        group.clear();
        group.rebuild(key, () -> {
            group.opaque = 16;
            group.irisTranslucent = 17;
        });
        group.clear();
        group.clear();
        require(released.size() == 17 && group.irisTranslucent == null
                && !group.matches(key), "shutdown retained pipelines");
    }

    private static void fixedDrawCoverage() {
        var left = new VkFixedDrawCounts();
        var right = new VkFixedDrawCounts();
        require(left.opaque() == 0, "no previous opaque buffer");
        long first = left.begin(1, true);
        require(left.opaque() == 8 && left.translucent() == 1 && left.temporal() == 7,
                "missing first-frame commands");
        long second = left.begin(50_000, false);
        right.begin(3, false);
        left.accept(first, 1, 1, 1);
        require(left.opaque() == 350_000 && left.temporal() == VkViewport.TEMPORAL_DRAW_COUNT
                && left.translucent() == 50_000, "delayed callback truncated camera turn");
        left.accept(second, 120_000, 17, 9);
        require(left.opaque() == 120_000 && left.temporal() == 9 && left.translucent() == 17,
                "completed capture did not use exact counts");
        require(right.opaque() == 21 && right.translucent() == 3 && right.temporal() == 21, "eye contamination");
        var random = new java.util.Random(2604);
        for (int i = 0; i < 100_000; i++) {
            int sections = random.nextInt(1_048_577);
            boolean water = random.nextBoolean();
            long current = left.begin(sections, water);
            left.accept(current - 1, 0, 0, 0);
            int opaque = Math.min(VkViewport.OPAQUE_DRAW_COUNT, sections * (water ? 8 : 7));
            int temporal = Math.min(VkViewport.TEMPORAL_DRAW_COUNT, sections * 7);
            int translucent = Math.min(VkViewport.TRANSLUCENT_DRAW_COUNT, sections);
            require(left.opaque() == opaque && left.translucent() == translucent && left.temporal() == temporal,
                    "command bound");
            int a = random.nextInt(opaque + 1), b = random.nextInt(translucent + 1), c = random.nextInt(temporal + 1);
            left.accept(current, a, b, c);
            require(left.opaque() == a && left.translucent() == b && left.temporal() == c, "exact callback");
        }
        left.accept(left.begin(Integer.MAX_VALUE, true), -1, -1, -1);
        require(left.opaque() == VkViewport.OPAQUE_DRAW_COUNT && left.temporal() == VkViewport.TEMPORAL_DRAW_COUNT
                && left.translucent() == VkViewport.TRANSLUCENT_DRAW_COUNT, "unsigned command limits");
        left.begin(0, false);
        require(left.opaque() == 0 && left.translucent() == 0 && left.temporal() == 0, "empty view");
        System.out.println("PASS 100000 fixed draw generations, startup, stale counts, eye isolation and capture");
    }

    private static void packFallback() {
        var iris = new VkIrisTerrain(null, null);
        Object first = new String("same data"), second = new String("same data");
        require(!iris.usesPackTargets(null) && iris.usesPackTargets(first), "initial mode");
        iris.recorded(first, false);
        require(!iris.usesPackTargets(first) && iris.output().contains("fallback"), "late fallback hidden");
        require(iris.usesPackTargets(second), "fallback followed pipeline replacement");
        iris.recorded(first, true);
        require(iris.usesPackTargets(first) && iris.output().contains("Iris"), "resized targets not restored");
        iris.recorded(null, false);
        require(!iris.usesPackTargets(null) && !iris.output().contains("fallback"), "disabled pack");
        require(VkIrisTerrain.scaledExtent(1, .25f) == 1 && VkIrisTerrain.scaledExtent(17, .5f) == 8,
                "scaled blank and exported depth disagree");
        for (float scale : new float[]{0, -1, Float.NaN, Float.POSITIVE_INFINITY})
            rejects(() -> VkIrisTerrain.scaledExtent(1, scale), "Invalid Iris render extent");
        var outputs = new java.util.ArrayList<>(List.of(37, 43));
        var formats = new VkTerrainPipelines.Formats(outputs, List.of(37));
        var group = new VkTerrainPipelines<Integer>(id -> {});
        group.rebuild(new VkTerrainPipelines.Key(37, 130, "", false, formats), () -> group.opaque = 1);
        outputs.clear();
        require(group.matches(new VkTerrainPipelines.Key(37, 130, "", false,
                new VkTerrainPipelines.Formats(List.of(37, 43), List.of(37)))), "format metadata retained views");
        for (var changed : List.of(new VkTerrainPipelines.Formats(List.of(43, 37), List.of(37)),
                new VkTerrainPipelines.Formats(List.of(37, 43), List.of(43)),
                new VkTerrainPipelines.Formats(List.of(37), List.of(37)),
                new VkTerrainPipelines.Formats(List.of(37, 43), List.of()))) {
            require(!group.matches(new VkTerrainPipelines.Key(37, 130, "", false, changed)),
                    "reused incompatible target formats");
        }
        require(!group.matches(new VkTerrainPipelines.Key(37, 130, "", false, null)), "early pipeline in late pass");
        group.clear();
        System.out.println("PASS Vulkan fallback menu, pipeline identity, scaled depth and attachment cache");
    }

    public static void main(String[] args) throws Exception {
        me.cortex.voxy.client.iris.VulkanFrameDepthTest.verify();
        me.cortex.voxy.client.core.rendering.hierachical.CaptureWorkTest.verify();
        blends();
        partialPipelines();
        packFallback();
        fixedDrawCoverage();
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
