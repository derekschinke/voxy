package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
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
                    for (int i = 0; i < 4; i++) exercise(host);
                    System.out.printf("PASS 4 contexts, 512 queue dispatches and image lifecycles, %d live buffers, %.1f ms%n",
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

    private static void exercise(Host host) throws IOException {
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
            upload.free();
            down.free();
        } finally {
            ctx.free();
            vk.destroy();
        }
        if (VkBuffer.getCount() != 0 || VkBuffer.getTotalSize() != 0) throw new AssertionError("Live buffer leak");
    }
}
