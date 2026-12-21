package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Optional real Vulkan compute exercise for a Vulkan 1.2 ICD. This test creates
 * its own device. It needs no window, Minecraft instance or shaderInt64 support.
 * Use VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation for validation output.
 */
public final class VulkanComputeRegression {
    private record Host(VkInstance instance, VkPhysicalDevice physicalDevice, VkDevice device, VkQueue graphicsQueue,
                        int graphicsQueueFamily) implements IVkHost {
        @Override public VkCommandBuffer frameCommandBuffer() { throw new AssertionError("No Minecraft frame"); }
        @Override public GpuFence fenceForCurrentSubmit() { throw new AssertionError("Unexpected host submit"); }
    }

    public static void main(String[] args) throws IOException {
        try (var stack = MemoryStack.stackPush()) {
            var app = VkApplicationInfo.calloc(stack).sType$Default().apiVersion(VK12.VK_API_VERSION_1_2);
            var info = VkInstanceCreateInfo.calloc(stack).sType$Default().pApplicationInfo(app);
            var address = stack.mallocPointer(1);
            check(vkCreateInstance(info, null, address), "vkCreateInstance");
            var instance = new VkInstance(address.get(0), info);
            try {
                var count = stack.mallocInt(1);
                check(vkEnumeratePhysicalDevices(instance, count, null), "count devices");
                if (count.get(0) < 1) throw new IllegalStateException("No Vulkan physical device");
                var devices = stack.mallocPointer(count.get(0));
                check(vkEnumeratePhysicalDevices(instance, count, devices), "enumerate devices");
                var gpu = new VkPhysicalDevice(devices.get(0), instance);
                vkGetPhysicalDeviceQueueFamilyProperties(gpu, count, null);
                var families = VkQueueFamilyProperties.malloc(count.get(0), stack);
                vkGetPhysicalDeviceQueueFamilyProperties(gpu, count, families);
                int family = 0;
                int required = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT;
                while (family < families.capacity() && (families.get(family).queueFlags() & required) != required) family++;
                if (family == families.capacity()) throw new IllegalStateException("No graphics and compute queue");
                var queue = VkDeviceQueueCreateInfo.calloc(1, stack).sType$Default()
                        .queueFamilyIndex(family).pQueuePriorities(stack.floats(1.0f));
                var create = VkDeviceCreateInfo.calloc(stack).sType$Default().pQueueCreateInfos(queue)
                        .pEnabledFeatures(VkPhysicalDeviceFeatures.calloc(stack))
                        .pNext(VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default());
                check(VulkanDevicePatcher.createDevice(gpu, create, null, address), "create test device");
                var device = new VkDevice(address.get(0), gpu, create);
                try {
                    vkGetDeviceQueue(device, family, 0, address);
                    var host = new Host(instance, gpu, device, new VkQueue(address.get(0), device), family);
                    long start = System.nanoTime();
                    for (int i = 0; i < 4; i++) exercise(host, i);
                    System.out.printf("PASS 4 contexts, 512 queue dispatches and image lifecycles, 4 draw batches, %d live buffers, %.1f ms%n",
                            VkBuffer.getCount(), (System.nanoTime() - start) / 1e6);
                } finally {
                    VulkanBackend.releaseDeviceLifetimeObjects(device);
                    vkDestroyDevice(device, null);
                }
            } finally {
                vkDestroyInstance(instance, null);
            }
        }
    }

    private static void exercise(Host host, int batch) throws IOException {
        var vk = VulkanContext.adopt(host);
        var ctx = new VkFrameCtx(vk);
        try {
            var upload = new VkUploadStream(ctx, 65536);
            var down = new VkDownloadStream(ctx, 65536);
            var metadata = new VkBuffer(ctx, 32);
            var source = new VkBuffer(ctx, 256 * 4L).fill(1);
            var sink = new VkBuffer(ctx, 257 * 4L);
            String include;
            try (var in = VulkanComputeRegression.class.getResourceAsStream(
                    "/assets/voxy/shaders/lod/hierarchical/queue.glsl")) {
                include = new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
            }
            String shader = """
                    #version 460 core
                    #define NODE_QUEUE_META_BINDING 0
                    #define NODE_QUEUE_SOURCE_BINDING 1
                    #define NODE_QUEUE_SINK_BINDING 2
                    #define MAX_ITERATIONS 2
                    #define LOCAL_SIZE_BITS 5
                    #define LOCAL_SIZE_MSK 31
                    layout(local_size_x=32) in;
                    """ + include + """

                    void main() {
                        if (getCurrentNode() == SENTINAL_OUT_OF_BOUNDS || !pushNodesInit(4u)) return;
                        for (uint i = 0; i < 4; i++) pushNode(i + 1u);
                    }
                    """;
            var pipeline = new VkShaderPipeline(ctx, "queue fixture", shader, 4,
                    List.of(VkShaderPipeline.ssbo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2)));
            int[] results = {0};
            for (int frame = 0; frame < 128; frame++) {
                int parents = (frame * 37) % 257;
                int expected = Math.min(parents * 4, 256);
                int size = 32 << (frame % 4);
                var image = new VkImage2D(ctx, size, size, 5, VK_FORMAT_R32_SFLOAT,
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT, true);
                image.transition(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                sink.zero();
                long ptr = upload.uploadTo(metadata);
                MemoryUtil.memSet(ptr, 0, metadata.size());
                MemoryUtil.memPutInt(ptr + 12, parents);
                upload.tick();
                var cmd = ctx.cmd();
                pipeline.bind(cmd);
                try (var stack = MemoryStack.stackPush(); var binder = pipeline.binder()) {
                    binder.ssbo(0, metadata).ssbo(1, source).ssbo(2, sink).push(cmd);
                    pipeline.pushConstants(cmd, stack.calloc(4));
                }
                vkCmdDispatch(cmd, 8, 1, 1);
                down.download(metadata, (p, n) -> {
                    int groups = MemoryUtil.memGetInt(p + 16), nodes = MemoryUtil.memGetInt(p + 28);
                    if (nodes != expected || groups != (expected + 31) / 32)
                        throw new AssertionError("Parents " + parents + ", nodes " + nodes + ", groups " + groups);
                    results[0]++;
                });
                down.download(sink, (p, n) -> {
                    for (int i = 0; i < 257; i++) {
                        if (MemoryUtil.memGetInt(p + i * 4L) != (i < expected ? i % 4 + 1 : 0))
                            throw new AssertionError("Unexpected child at " + i + " for " + parents + " parents");
                    }
                    results[0]++;
                });
                down.tick();
                image.free();
                image.free();
                ctx.finishCaptureBatch();
            }
            if (results[0] != 256) throw new AssertionError("Lost readbacks");
            pipeline.free();
            sink.free();
            source.free();
            metadata.free();
            drawBatch(ctx, upload, down, new int[]{1, 4, 8, 128}[batch]);
            upload.free();
            down.free();
        } finally {
            ctx.free();
            vk.destroy();
        }
        if (VkBuffer.getCount() != 0 || VkBuffer.getTotalSize() != 0) throw new AssertionError("Live buffer leak");
    }

    // Use deliberately small adjacent slices, so even eight sections exercise
    // all three bounds. Each section has one double-sided and one translucent
    // range. Both include a count bit above 16 to exercise packed metadata.
    private static void drawBatch(VkFrameCtx ctx, VkUploadStream upload, VkDownloadStream down, int sections) {
        int[] capacity = {8, 7, 5};
        int cube = SharedIndexBuffer.CUBE_INDEX_OFFSET / Short.BYTES;
        var prep = new VkShaderPipeline(ctx, "prep", VkShaderSource.load("voxy:lod/gl46/prep.comp",
                VkShaderSource.defs().def("CUBE_FIRST_INDEX", cube).build()), 0,
                List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2)));
        var generate = new VkShaderPipeline(ctx, "cmdgen", VkShaderSource.load("voxy:lod/gl46/cmdgen.comp",
                VkShaderSource.defs().def("TRANSLUCENT_WRITE_BASE", 1024).def("TRANSLUCENT_OFFSET", 8)
                        .def("TEMPORAL_OFFSET", 15).def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)
                        .def("HAS_STATISTICS").def("STATISTICS_BUFFER_BINDING", 8).build()), 0,
                List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5),
                        VkShaderPipeline.ssbo(6), VkShaderPipeline.ssbo(7), VkShaderPipeline.ssbo(8)));
        var prefix = new VkShaderPipeline(ctx, "prefix", VkShaderSource.load("voxy:util/prefixsum/simple.comp",
                VkShaderSource.defs().def("IO_BUFFER", 0).build()), 0, List.of(VkShaderPipeline.ssbo(0)));
        var sorted = new VkShaderPipeline(ctx, "buildtranslucents",
                VkShaderSource.load("voxy:lod/gl46/buildtranslucents.comp", VkShaderSource.defs()
                        .def("TRANSLUCENT_WRITE_BASE", 1024).def("TRANSLUCENT_OFFSET", 8)
                        .def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5).build()), 0,
                List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5)));
        var scene = new VkBuffer(ctx, 96).zero();
        var draws = new VkBuffer(ctx, 20 * 20).zero();
        var counts = new VkBuffer(ctx, 44).zero();
        var data = new VkBuffer(ctx, sections * 32L);
        var visible = new VkBuffer(ctx, sections * 4L).zero();
        var lookup = new VkBuffer(ctx, (sections + 1) * 4L);
        var positions = new VkBuffer(ctx, sections * 8L).zero();
        var buckets = new VkBuffer(ctx, (1024 + capacity[1]) * 4L).zero();
        var stats = new VkBuffer(ctx, 40).zero();
        var ids = MemoryUtil.memIntBuffer(upload.uploadTo(lookup), sections + 1);
        ids.put(sections);
        var metadata = MemoryUtil.memIntBuffer(upload.uploadTo(data), sections * 8);
        for (int i = 0; i < sections; i++) {
            ids.put(i);
            metadata.put(0).put(1).put(1 << 30).put(0).put((2 << 16) | 3).put(0).put(0).put(0);
        }
        upload.tick();
        dispatch(ctx, prep, scene, counts, lookup);
        dispatch(ctx, generate, scene, draws, counts, data, visible, lookup, positions, buckets, stats);
        dispatch(ctx, prefix, buckets);
        dispatch(ctx, sorted, scene, draws, counts, data, lookup, buckets);
        int[] completed = {0};
        down.download(counts, (p, size) -> {
            for (int i = 0; i < capacity.length; i++) {
                if (MemoryUtil.memGetInt(p + 12 + i * 4L) != Math.min(sections, capacity[i]))
                    throw new AssertionError("Draw count for region " + i);
            }
            if (MemoryUtil.memGetInt(p + 32) != cube) throw new AssertionError("Cube offset");
            completed[0]++;
        });
        down.download(draws, (p, size) -> {
            for (int region = 0; region < capacity.length; region++) {
                for (int slot = 0; slot < capacity[region]; slot++, p += 20) {
                    int expected = slot >= sections ? 0 : 6 * (region == 1 ? 65539 : 65538);
                    if (MemoryUtil.memGetInt(p) != expected) throw new AssertionError("Draw region " + region
                            + " slot " + slot + " got " + MemoryUtil.memGetInt(p) + " expected " + expected);
                }
            }
            completed[0]++;
        });
        down.download(stats, (p, size) -> {
            if (MemoryUtil.memGetInt(p) != sections || MemoryUtil.memGetInt(p + 20) != sections * (65539 + 65538))
                throw new AssertionError("GPU debug counters");
            completed[0]++;
        });
        down.tick();
        ctx.finishCaptureBatch();
        if (completed[0] != 3) throw new AssertionError("Lost draw readbacks");
        for (var pipeline : List.of(prep, generate, prefix, sorted)) pipeline.free();
        for (var buffer : List.of(scene, draws, counts, data, visible, lookup, positions, buckets, stats)) buffer.free();
        System.out.println("PASS Vulkan draw generation, prefix sort and counters, sections=" + sections);
    }

    private static void dispatch(VkFrameCtx ctx, VkShaderPipeline pipeline, VkBuffer... buffers) {
        var cmd = ctx.cmd();
        pipeline.bind(cmd);
        try (var binder = pipeline.binder()) {
            for (int i = 0; i < buffers.length; i++) {
                if (i == 0 && buffers.length != 1) binder.ubo(0, buffers[0]);
                else binder.ssbo(i, buffers[i]);
            }
            binder.push(cmd);
        }
        vkCmdDispatch(cmd, 1, 1, 1);
        ctx.computeToComputeBarrier();
    }
}
