package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Optional graphics and compute exercise for a Vulkan 1.2 ICD. This test creates
 * its own device. It needs no window, Minecraft instance or shaderInt64 support.
 * Use VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation for validation output.
 */
public final class VulkanComputeRegression {
    private record Host(VkInstance instance, VkPhysicalDevice physicalDevice, VkDevice device, VkQueue graphicsQueue,
                        int graphicsQueueFamily, GpuFence submitFence) implements IVkHost {
        @Override public VkCommandBuffer frameCommandBuffer() { throw new AssertionError("No Minecraft frame"); }
        @Override public GpuFence fenceForCurrentSubmit() {
            return Objects.requireNonNull(submitFence, "Unexpected host submit");
        }
    }

    public static void main(String[] args) throws IOException {
        try (var stack = MemoryStack.stackPush()) {
            var app = VkApplicationInfo.calloc(stack).sType$Default().apiVersion(VK12.VK_API_VERSION_1_2);
            var info = VkInstanceCreateInfo.calloc(stack).sType$Default().pApplicationInfo(app);
            boolean validate = String.valueOf(System.getenv("VK_INSTANCE_LAYERS")).contains("VK_LAYER_KHRONOS_validation");
            if (validate) {
                info.ppEnabledExtensionNames(stack.pointers(stack.UTF8(VK_EXT_DEBUG_UTILS_EXTENSION_NAME),
                        stack.UTF8(EXTValidationFeatures.VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)));
                info.pNext(VkValidationFeaturesEXT.calloc(stack).sType$Default()
                        .pEnabledValidationFeatures(stack.ints(
                                EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT)));
            }
            var address = stack.mallocPointer(1);
            check(vkCreateInstance(info, null, address), "vkCreateInstance");
            var instance = new VkInstance(address.get(0), info);
            var errors = new java.util.concurrent.atomic.AtomicInteger();
            var callback = VkDebugUtilsMessengerCallbackEXT.create((severity, type, data, user) -> {
                errors.incrementAndGet();
                System.err.println(VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString());
                return VK_FALSE;
            });
            long messenger = 0;
            try {
                if (validate) {
                    var debug = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack).sType$Default()
                            .messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                            .messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                    | VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT).pfnUserCallback(callback);
                    var out = stack.mallocLong(1);
                    check(vkCreateDebugUtilsMessengerEXT(instance, debug, null, out), "validation callback");
                    messenger = out.get(0);
                }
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
                    var host = new Host(instance, gpu, device, new VkQueue(address.get(0), device), family, null);
                    long start = System.nanoTime();
                    for (int i = 0; i < 4; i++) exercise(host, i);
                    System.out.printf("PASS 4 contexts, 512 queue dispatches and image lifecycles, 4 draw batches, %d live buffers, %.1f ms%n",
                            VkBuffer.getCount(), (System.nanoTime() - start) / 1e6);
                } finally {
                    VulkanBackend.releaseDeviceLifetimeObjects(device);
                    vkDestroyDevice(device, null);
                }
            } finally {
                if (messenger != 0) vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
                callback.free();
                vkDestroyInstance(instance, null);
            }
            if (errors.get() != 0) throw new AssertionError(errors.get() + " Vulkan validation errors");
            if (validate) System.out.println("PASS Vulkan synchronization validation, zero errors");
        }
    }

    private static void exercise(Host host, int batch) throws IOException {
        var gate = new GpuFence() {
            int polls;
            boolean closed;
            long handle;

            @Override public boolean awaitCompletion(long timeout) {
                if (timeout != 0 || closed) throw new AssertionError("Blocked or stale host fence");
                polls++;
                int status = vkGetFenceStatus(host.device, handle);
                if (status == VK_NOT_READY) return false;
                check(status, "probe fence poll");
                return true;
            }

            @Override public void close() {
                if (closed || vkGetFenceStatus(host.device, handle) != VK_SUCCESS)
                    throw new AssertionError("Early or repeated host release");
                vkDestroyFence(host.device, handle, null);
                closed = true;
            }
        };
        var vk = VulkanContext.adopt(new Host(host.instance, host.physicalDevice, host.device,
                host.graphicsQueue, host.graphicsQueueFamily, gate));
        var ctx = new VkFrameCtx(vk);
        try {
            var upload = new VkUploadStream(ctx, 65536);
            var down = new VkDownloadStream(ctx, 65536);
            if (batch == 0) viewJitter(ctx, upload, down);

            // Hold an actual command buffer open, as a second face in the same
            // Minecraft submit would. Only a zero-time fence poll is permitted.
            try (var stack = MemoryStack.stackPush()) {
                var fence = stack.mallocLong(1);
                check(vkCreateFence(vk.device, VkFenceCreateInfo.calloc(stack).sType$Default(), null, fence), "probe fence");
                gate.handle = fence.get(0);
                var allocation = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                        .commandPool(vk.commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
                var pointer = stack.mallocPointer(1);
                check(vkAllocateCommandBuffers(vk.device, allocation, pointer), "probe command buffer");
                var open = new VkCommandBuffer(pointer.get(0), vk.device);
                check(vkBeginCommandBuffer(open, VkCommandBufferBeginInfo.calloc(stack).sType$Default()), "probe begin");
                ctx.beginFrame(open);
                var payload = new VkBuffer(ctx, 4).fill(123);
                int[] deliveries = {0};
                down.download(payload, (ptr, n) -> {
                    if (MemoryUtil.memGetInt(ptr) != 123) throw new AssertionError("Missing host copy");
                    deliveries[0]++;
                });
                if (ctx.canPrepareCapture()) throw new AssertionError("Reentered active frame");
                ctx.endFrame();
                // Test both late registration and normal registration of host copies.
                if (batch % 2 == 0) down.tick();
                for (int i = 0; i < 3; i++) {
                    if (ctx.canPrepareCapture() || gate.closed || deliveries[0] != 0)
                        throw new AssertionError("Reused an unsubmitted frame");
                }
                if (gate.polls == 0) throw new AssertionError("Missing host check");
                check(vkEndCommandBuffer(open), "probe end");
                var submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(open));
                check(vkQueueSubmit(vk.queue, submit, gate.handle), "probe submit");
                check(vkWaitForFences(vk.device, gate.handle, true, 3_000_000_000L), "probe completion");
                if (!ctx.canPrepareCapture() || !gate.closed) throw new AssertionError("Host never retired");
                down.tick();
                if (deliveries[0] != 1) throw new AssertionError("Missing or repeated host callback");
                vkFreeCommandBuffers(vk.device, vk.commandPool, open);

                // Expire the same budget immediately after queue submission.
                // Staging and pending destroys must survive until a later poll.
                var clock = new java.util.concurrent.atomic.AtomicLong();
                var budget = new VkCaptureBudget(clock::get);
                payload.fill(456);
                down.download(payload, (ptr, n) -> {
                    if (MemoryUtil.memGetInt(ptr) != 456 || deliveries[0] != 1)
                        throw new AssertionError("Incorrect capture callback order");
                    deliveries[0]++;
                });
                down.tick();
                payload.free();
                ctx.deferDestroy(() -> {
                    if (deliveries[0] != 2) throw new AssertionError("Destruction before readback");
                    deliveries[0]++;
                });
                clock.set(3_000_000_000L);
                if (ctx.finishCaptureBatch(budget) || deliveries[0] != 1 || !ctx.capturePending())
                    throw new AssertionError("Expired batch retired early");
                check(vkQueueWaitIdle(vk.queue), "late capture completion");
                if (!ctx.flushImmediateAtFrameStart(new VkCaptureBudget()) || ctx.capturePending()
                        || deliveries[0] != 3 || !ctx.canPrepareCapture())
                    throw new AssertionError("Pending capture leaked");
                ctx.pollRetired();
                if (deliveries[0] != 3) throw new AssertionError("Duplicate callback");
                System.out.println("PASS open host submission, callback ordering and deferred capture retirement");
            }
            if (batch == 0) me.cortex.voxy.client.core.vk.render.TraversalDiagnosticsTest.run(ctx, upload, down);
            if (VulkanDevicePatcher.dynamicRenderingFeatureEnabled() && VkDynamicRendering.available(vk.device)) {
                attachmentLoads(ctx, down);
            } else if (batch == 0) {
                System.out.println("SKIP dynamic rendering unavailable");
            }
            var metadata = new VkBuffer(ctx, 32);
            var source = new VkBuffer(ctx, 256 * 4L).fill(1);
            var sink = new VkBuffer(ctx, 257 * 4L);
            String include;
            try (var in = VulkanComputeRegression.class.getResourceAsStream(
                    "/assets/voxy/shaders/lod/hierarchical/queue.glsl")) {
                include = new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
            }
            // Test both queue layouts even on drivers with narrower subgroups.
            int threads = (batch & 1) == 0 ? 32 : 64;
            String shader = """
                    #version 460 core
                    #define NODE_QUEUE_META_BINDING 0
                    #define NODE_QUEUE_SOURCE_BINDING 1
                    #define NODE_QUEUE_SINK_BINDING 2
                    #define MAX_ITERATIONS 2
                    #define LOCAL_SIZE_BITS %d
                    #define LOCAL_SIZE_MSK ((1 << LOCAL_SIZE_BITS) - 1)
                    layout(local_size_x=(1 << LOCAL_SIZE_BITS)) in;
                    """.formatted(Integer.numberOfTrailingZeros(threads)) + include + """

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
                vkCmdDispatch(cmd, 256 / threads, 1, 1);
                down.download(metadata, (p, n) -> {
                    int groups = MemoryUtil.memGetInt(p + 16), nodes = MemoryUtil.memGetInt(p + 28);
                    if (nodes != expected || groups != (expected + threads - 1) / threads)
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
            System.out.println("PASS 128 traversal queue dispatches with " + threads + " threads");
            pipeline.free();
            sink.free();
            source.free();
            metadata.free();
            if (batch == 0) {
                bucketScans(ctx, upload, down);
                VulkanDepthRegression.verify(ctx, down);
            }
            drawBatch(ctx, upload, down, new int[]{1, 4, 8, 128}[batch]);
            upload.free();
            down.free();
        } finally {
            ctx.free();
            vk.destroy();
        }
        if (VkBuffer.getCount() != 0 || VkBuffer.getTotalSize() != 0) throw new AssertionError("Live buffer leak");
    }

    // Exercise the real traversal shader at all four viewport edges. Move a node
    // by fractions of a pixel and compare against projection without any culling.
    private static void viewJitter(VkFrameCtx ctx, VkUploadStream upload, VkDownloadStream down) {
        for (String id : List.of("voxy:chunkoutline/outline.vsh", "voxy:lod/gl46/cull/raster.vert")) {
            var defs = VkShaderSource.defs().def("USE_ZERO_ONE_DEPTH").def("USE_REVERSE_Z").def("SODIUM_COVERAGE");
            ShadercCompiler.compile(VkShaderSource.load(id, defs.build()), ShaderType.VERTEX, id);
        }
        for (int variant = 0; variant < 4; variant++) {
            // Include built-in translucency paired with a patched opaque shader.
            var defs = VkShaderSource.defs().def("USE_ZERO_ONE_DEPTH").def("USE_REVERSE_Z")
                    .def("SEA_SURFACE_BLOCK_Y", 62).def("NO_SHADE_FACE_TINT", 1f).def("UP_FACE_TINT", 1f)
                    .def("DOWN_FACE_TINT", .5f).def("Z_AXIS_FACE_TINT", .8f).def("X_AXIS_FACE_TINT", .6f)
                    .defIf("TRANSLUCENT", (variant & 1) != 0).defIf("PATCHED_SHADER", (variant & 2) != 0);
            ShadercCompiler.compile(VkShaderSource.load("voxy:lod/gl46/quads3.vert", defs.build()),
                    ShaderType.VERTEX, "terrain-jitter-" + variant);
        }
        String layout = "{ vec2 pixelShift; vec2 extent; }";
        var pack = VkViewJitter.compile(ctx, true, layout, "{ return pixelShift / extent; }");
        var reloaded = VkViewJitter.compile(ctx, true, layout, "{ return -pixelShift / extent; }");
        var late = VkViewJitter.compile(ctx, false, layout, "{ return pixelShift; }");
        if (late != null || VkViewJitter.compile(ctx, true, layout, " ") != null ||
                VkViewJitter.compile(ctx, true, layout, null) != null) throw new AssertionError("Unwanted jitter program");
        String source = VkShaderSource.load("voxy:lod/frustum.glsl",
                VkShaderSource.defs().def("USE_ZERO_ONE_DEPTH").def("USE_REVERSE_Z").def("HIZ_BINDING", 2).build())
                + """
                layout(local_size_x=32) in;
                layout(std430, binding=0) writeonly buffer Result { float edge[]; };
                struct UnpackedNode { ivec3 pos; uint lodLevel; };
                ivec3 camSecPos = ivec3(0);
                vec3 camSubSecPos;
                uint packedHizSize;
                float minSSS;
                Frustum frustum;
                mat4 MVP = mat4(vec4(1,0,0,0), vec4(0,1,0,0), vec4(0,0,0.5,1), vec4(0,0,0,0));
                """
                + VkShaderSource.load("voxy:lod/hierarchical/screenspace.glsl", java.util.Map.of())
                        .replace("#version 460 core", "")
                + """
                void main() {
                    uint i = gl_GlobalInvocationID.x;
                    uint axis = i >> 7u;
                    bool low = (i & 64u) == 0u;
                    float delta = (float(i & 63u) - 31.5) * 0.0625;
                    camSubSecPos = vec3(16,16,-1024);
                    float farEdge = 1056.0 + FLUID_EDGE_EPSILON;
                    camSubSecPos[axis] = (low ? farEdge + 32.0 : -farEdge) - delta
                                       + (low ? FLUID_EDGE_EPSILON : -FLUID_EDGE_EPSILON);
                    mat4 rows = transpose(MVP);
                    for (int j=0; j<3; ++j) {
                        frustum.planes[j*2] = rows[3] + rows[j];
                        frustum.planes[j*2+1] = rows[3] - rows[j];
                    }
                    setupScreenspace(UnpackedNode(ivec3(0), 0u));
                    edge[i] = outsideFrustum() ? -1.0 : (low ? _maxBB[axis] : _minBB[axis]);
                }
                """;
        var traversal = new VkShaderPipeline(ctx, "view jitter test", source, 0,
                List.of(VkShaderPipeline.ssbo(0), VkShaderPipeline.ubo(VkViewJitter.BINDING)));
        var uniforms = new VkBuffer(ctx, 16);
        var output = new VkBuffer(ctx, 256 * 4);
        var view = new VkViewJitter(ctx);
        int[] reads = {0};
        var frames = new VkShaderPipeline[]{null, pack, reloaded, late, pack, null, pack, pack};
        for (int frame = 0; frame < frames.length; frame++) {
            var program = frames[frame];
            float x = frame == 6 ? Float.NaN : frame == 7 ? 0f : .75f;
            float y = frame == 7 ? 0f : -.5f;
            long ptr = upload.uploadTo(uniforms);
            MemoryUtil.memFloatBuffer(ptr, 4).put(x).put(y).put(854).put(480);
            upload.tick();
            view.update(program, program == null ? null : uniforms);
            var cmd = ctx.cmd();
            traversal.bind(cmd);
            try (var binder = traversal.binder()) {
                view.bind(binder);
                binder.ssbo(0, output).push(cmd);
            }
            vkCmdDispatch(cmd, 8, 1, 1);
            int sign = program == null || !Float.isFinite(x) ? 0 : program == pack ? 1 : -1;
            down.download(output, (p, size) -> {
                for (int i = 0; i < 256; i++) {
                    boolean low = (i & 64) == 0;
                    float shift = sign == 0 ? 0 : sign * (i < 128 ? x / 854 : y / 480);
                    float delta = ((i & 63) - 31.5f) * .0625f;
                    // Farthest corner of the 32-block cube grown two blocks on each side.
                    float ndc = (low ? -1f : 1f) + delta / 1058f + shift;
                    float expected = Math.abs(ndc) > 1f ? -1f : ndc * .5f + .5f;
                    float actual = MemoryUtil.memGetFloat(p + i * 4L);
                    if (!Float.isFinite(actual) || Math.abs(actual - expected) > 1e-6f) {
                        throw new AssertionError("Jitter frame " + reads[0] + " edge " + i
                                + " expected " + expected + " got " + actual);
                    }
                }
                reads[0]++;
            });
            down.tick();
            ctx.finishCaptureBatch();
        }
        if (reads[0] != frames.length) throw new AssertionError("Missing jitter readback");
        view.free();
        pack.free();
        reloaded.free();
        traversal.free();
        output.free();
        uniforms.free();
        System.out.println("PASS 2048 Vulkan frustum and HiZ edges with signed jitter, reload, late, zero and reset");
    }

    // Dynamic rendering does not supply an implicit dependency between separate
    // render instances. Exercise setup -> terrain -> depth-only cull -> terrain
    // and then two Iris-style passes in GENERAL layout on the same attachments.
    private static void attachmentLoads(VkFrameCtx ctx, VkDownloadStream down) {
        var color = new VkImage2D(ctx, 8, 8, 1, VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_IMAGE_ASPECT_COLOR_BIT, false);
        var depth = new VkImage2D(ctx, 8, 8, 1, VK_FORMAT_D32_SFLOAT,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_IMAGE_ASPECT_DEPTH_BIT, false);
        var result = new VkBuffer(ctx, 8);
        int colorStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        int depthStages = VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
        color.transition(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, 0, 0, colorStage, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        depth.transition(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, 0, 0, depthStages, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        var cmd = ctx.cmd();
        var desc = new VkShaderPipeline.GfxDesc();
        desc.name = "attachment load fixture";
        desc.colorFormat = color.format;
        desc.depthFormat = depth.format;
        desc.depthCompare = VK_COMPARE_OP_GREATER;
        desc.pushConstantBytes = Float.BYTES;
        desc.vertGlsl = """
                #version 450
                layout(push_constant) uniform Input { float depth; };
                void main() {
                    vec2 p = vec2(gl_VertexIndex == 1 ? 3. : -1., gl_VertexIndex == 2 ? 3. : -1.);
                    gl_Position = vec4(p, depth, 1.);
                }
                """;
        desc.fragGlsl = """
                #version 450
                layout(location = 0) out vec4 color;
                void main() { color = gl_FragCoord.z == .5 ? vec4(0,1,0,1) : vec4(0,0,1,1); }
                """;
        var pipeline = new VkShaderPipeline(ctx, desc);
        var passes = ctx.passes();
        for (int i = 0; i < 6; i++) {
            if (i == 4) {
                color.transition(VK_IMAGE_LAYOUT_GENERAL, colorStage, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                        colorStage, VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            }
            boolean clear = i == 0;
            String usage = clear ? VkRenderPasses.SETUP : i < 4 ? VkRenderPasses.LOAD : VkRenderPasses.PACK;
            passes.begin(cmd, usage, color.view, i == 2 ? VK_FORMAT_UNDEFINED : color.format, depth.view, depth.format,
                    8, 8, clear ? 1 : 0, 0, 0, 1, clear ? .25f : 0, 0);
            if (i != 0 && i != 2) {
                // Only the first green triangle may pass the reverse-Z test.
                pipeline.bind(cmd);
                VkCmd.setViewportScissor(cmd, 8, 8);
                try (var stack = MemoryStack.stackPush()) {
                    pipeline.pushConstants(cmd, stack.malloc(Float.BYTES).putFloat(0, i == 1 ? .5f : .375f));
                }
                vkCmdDraw(cmd, 3, 1, 0, 0);
            }
            passes.end(cmd);
        }
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferImageCopy.calloc(1, stack);
            region.imageExtent().set(1, 1, 1);
            for (var image : List.of(color, depth)) {
                boolean isColor = image == color;
                image.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, isColor ? colorStage : depthStages,
                        isColor ? VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT : VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
                region.imageSubresource().aspectMask(isColor ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
                region.bufferOffset(isColor ? 0 : 4);
                vkCmdCopyImageToBuffer(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, result.buffer, region);
            }
        }
        boolean[] read = {false};
        down.download(result, (ptr, size) -> {
            if (MemoryUtil.memGetInt(ptr) != 0xff00ff00 || MemoryUtil.memGetFloat(ptr + 4) != .5f)
                throw new AssertionError("Lost color or depth between dynamic rendering instances");
            read[0] = true;
        });
        down.tick();
        ctx.finishCaptureBatch();
        if (!read[0]) throw new AssertionError("Missing attachment readback");
        pipeline.free();
        result.free();
        color.free();
        depth.free();
        System.out.println("PASS dynamic rendering clear, depth-only, terrain and pack attachment loads");
    }

    // Compare all buckets, including the last lane of every subgroup. The extra
    // words share the production buffer and must survive the in-place scan.
    private static void bucketScans(VkFrameCtx ctx, VkUploadStream upload, VkDownloadStream down) {
        int count = 1024, guard = 8;
        var buckets = new VkBuffer(ctx, (count + guard) * Integer.BYTES);
        var best = ctx.vk().supportedPrefixScan;
        var supported = java.util.EnumSet.of(VkPrefixScan.COMPACT, best.select(false), best.select(true));
        for (var scan : VkPrefixScan.values()) {
            if (!supported.contains(scan)) {
                System.out.println("SKIP unsupported Vulkan scan " + scan);
                continue;
            }
            var pipeline = scan.compile(ctx);
            var random = new java.util.Random(0x196c);
            int[] completed = {0};
            for (int trial = 0; trial < 20; trial++) {
                var words = MemoryUtil.memIntBuffer(upload.uploadTo(buckets), count + guard);
                var expected = new int[count + guard];
                int sum = 0;
                for (int i = 0; i < count; i++) {
                    int value = switch (trial) {
                        case 0 -> 0;
                        case 1 -> 1;
                        case 2 -> (i & 15) == 15 ? i : 0;
                        case 3 -> random.nextInt(); // include unsigned wrap
                        default -> random.nextInt(512);
                    };
                    words.put(value);
                    expected[i] = sum;
                    sum += value;
                }
                for (int i = count; i < count + guard; i++) words.put(expected[i] = random.nextInt());
                upload.tick();
                dispatch(ctx, pipeline, buckets);
                down.download(buckets, (ptr, size) -> {
                    for (int i = 0; i < expected.length; i++) {
                        int actual = MemoryUtil.memGetInt(ptr + i * 4L);
                        if (actual != expected[i]) throw new AssertionError(scan + " trial " + completed[0]
                                + " bucket " + i + " got " + actual + " expected " + expected[i]);
                    }
                    completed[0]++;
                });
                down.tick();
                ctx.finishCaptureBatch();
            }
            if (completed[0] != 20) throw new AssertionError("Lost bucket readbacks");
            pipeline.free();
            System.out.println("PASS " + scan + " 20 x 1024 exclusive offsets and guard words");
        }
        buckets.free();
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
        var prefix = VkPrefixScan.create(ctx);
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
