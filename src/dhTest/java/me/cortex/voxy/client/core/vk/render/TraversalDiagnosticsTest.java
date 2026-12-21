package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.TerrainDiagnostics;
import me.cortex.voxy.client.core.rendering.util.ShaderPrintf;
import me.cortex.voxy.client.core.vk.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.util.List;
import static org.lwjgl.vulkan.VK10.*;

/** One real traversal dispatch against a leaf at the camera. Run each property in its own JVM. */
public final class TraversalDiagnosticsTest {
    public static void run(VkFrameCtx ctx, VkUploadStream upload, VkDownloadStream down) {
        checkCodec();
        int[] traversed = new int[5], rendered = new int[5];
        int initial = VkBuffer.getCount();
        var stats = new VkLodStatistics(ctx, 9, traversed, rendered, true);
        boolean debug = TerrainDiagnostics.HIERARCHY || TerrainDiagnostics.PRINTF;
        if (stats.enabled() != debug || (stats.printf() != null) != TerrainDiagnostics.PRINTF
                || VkBuffer.getCount() - initial != (debug ? 1 : 0))
            throw new AssertionError("Unexpected diagnostic allocation");
        var defs = VkShaderSource.defs().def("MAX_ITERATIONS", 5).def("LOCAL_SIZE_BITS", 5)
                .def("MAX_REQUEST_QUEUE_SIZE", 50).def("HIZ_BINDING", 0).def("SCENE_UNIFORM_BINDING", 1)
                .def("REQUEST_QUEUE_BINDING", 2).def("RENDER_QUEUE_BINDING", 3).def("NODE_DATA_BINDING", 4)
                .def("NODE_QUEUE_META_BINDING", 5).def("NODE_QUEUE_SOURCE_BINDING", 6)
                .def("NODE_QUEUE_SINK_BINDING", 7).def("RENDER_TRACKER_BINDING", 8)
                .def("USE_ZERO_ONE_DEPTH").def("USE_REVERSE_Z").def("WATER_NO_OCC")
                .defIf("HAS_STATISTICS", stats.enabled()).def("STATISTICS_BUFFER_BINDING", 9)
                .def("VOXY_TRAVERSAL_PRINTF", stats.printfWords()).build();
        var shader = VkShaderSource.load("voxy:lod/hierarchical/traversal_dev.comp", defs, stats.printf());
        var traversal = new VkShaderPipeline(ctx, "traversal debug fixture", shader, 4,
                stats.bindings(List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.ubo(1),
                        VkShaderPipeline.ssbo(2), VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4),
                        VkShaderPipeline.ssbo(5), VkShaderPipeline.ssbo(6), VkShaderPipeline.ssbo(7),
                        VkShaderPipeline.ssbo(8), VkShaderPipeline.ubo(VkViewJitter.BINDING))));
        if (traversal.hasBinding(9) != debug) throw new AssertionError("Unexpected counter binding");
        var hiz = new VkImage2D(ctx, 8, 8, 1, VK_FORMAT_R32_SFLOAT, VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT, false);
        hiz.transition(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        var sampler = VkImage2D.createSampler(ctx.vk(), true, false);
        var data = new VkBuffer[9];
        var jitter = new VkViewJitter(ctx);
        for (int i = 1; i < 9; i++) data[i] = new VkBuffer(ctx, 1024).zero();
        long scene = upload.uploadTo(data[1]);
        MemoryUtil.memSet(scene, 0, 1024);
        for (int i = 0; i < 4; i++) MemoryUtil.memPutFloat(scene + 20L * i, 1);
        MemoryUtil.memPutInt(scene + 192, 1); // renderQueueMaxSize
        long node = upload.uploadTo(data[4]);
        MemoryUtil.memSet(node, 0, 1024);
        MemoryUtil.memPutInt(node + 8, 7);
        MemoryUtil.memPutInt(node + 12, 0xffffff);
        long meta = upload.uploadTo(data[5]);
        MemoryUtil.memSet(meta, 0, 1024);
        MemoryUtil.memPutInt(meta + 12, 1);
        upload.tick();
        for (int pass = 0; pass < 2; pass++) {
            stats.reset(ctx);
            data[3].zero();
            var cmd = ctx.cmd();
            traversal.bind(cmd);
            try (var stack = MemoryStack.stackPush(); var b = traversal.binder()) {
                stats.bind(b);
                jitter.bind(b);
                b.sampler(0, hiz.view, sampler, VK_IMAGE_LAYOUT_GENERAL).ubo(1, data[1]);
                for (int i = 2; i < 9; i++) b.ssbo(i, data[i]);
                b.push(cmd);
                traversal.pushConstants(cmd, stack.calloc(4));
            }
            vkCmdDispatch(cmd, 1, 1, 1);
            stats.read(down);
            boolean[] read = {false};
            down.download(data[3], (ptr, size) -> read[0] = MemoryUtil.memGetInt(ptr) == 1
                    && MemoryUtil.memGetInt(ptr + 4) == 7);
            down.tick();
            ctx.finishCaptureBatch();
            if (!read[0] || traversed[0] != (debug ? 1 : 0) || rendered[0] != traversed[0])
                throw new AssertionError("Debug controls changed traversal results");
        }
        traversal.free();
        jitter.free();
        stats.free();
        hiz.free();
        for (int i = 1; i < 9; i++) data[i].free();
        if (VkBuffer.getCount() != initial) throw new AssertionError("Debug buffer leak");
        System.out.println("PASS traversal diagnostics, two identical draws, diagnostic bindings=" + (debug ? 1 : 0));
    }

    private static void checkCodec() {
        var lines = new java.util.ArrayList<String>();
        var codec = new ShaderPrintf(20, lines::add, null);
        String source = codec.transformInject("""
                #version 460 core
                // printf("ignored");
                void main() { printf("%d %% %f", -2, max(0.5, 0.25)); }
                """);
        if (!source.contains("binding = 20") || !source.contains("voxyPrintOutput.stream.length()"))
            throw new AssertionError("Missing desktop GL stream or bounds check");
        try (var stack = MemoryStack.stackPush()) {
            var words = stack.ints(3, 0, -2, Float.floatToRawIntBits(0.5f));
            codec.processResult(MemoryUtil.memAddress(words), 16);
            words.put(0, -1);
            codec.processResult(MemoryUtil.memAddress(words), 16);
            if (!lines.equals(List.of("-2 % 0.500000", "Shader printf overflow, batch dropped")))
                throw new AssertionError("Unexpected shader printf text " + lines);
        }
    }
}
