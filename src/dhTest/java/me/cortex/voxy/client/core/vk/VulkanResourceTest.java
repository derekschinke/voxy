package me.cortex.voxy.client.core.vk;

import java.util.function.Supplier;
import java.util.stream.LongStream;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
import static org.lwjgl.vulkan.VK11.VK_SUBGROUP_FEATURE_BASIC_BIT;

/** Stand-in descriptor handles exercise the actual ring without a Vulkan device. */
public final class VulkanResourceTest {
    private static void captureBudget() {
        var clock = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE - 100);
        var capture = new VkCaptureBudget(clock::get);
        int[] columns = {0};
        if (!capture.drainColumns(() -> {
            clock.addAndGet(500_000_000L);
            return ++columns[0] < 3;
        }) || capture.remainingNanos() != 1_500_000_000L)
            throw new AssertionError("column budget or nanoTime overflow");
        int batches = 0;
        while (capture.nextBatch(() -> false)) {
            // The first readback is quiet, the second queues meshes. Require
            // two subsequent quiet readbacks before accepting the draw list.
            capture.afterCallbacks(++batches == 2);
        }
        if (batches != 4 || !capture.settled()) throw new AssertionError("early quiet capture");
        clock.addAndGet(1_500_000_000L);
        if (capture.settled() || capture.remainingNanos() != 0 ||
                capture.drainColumns(() -> { throw new AssertionError("late column work"); }))
            throw new AssertionError("accepted results past deadline");

        var saturated = new VkCaptureBudget(clock::get);
        int retries = 0;
        while (saturated.nextBatch(() -> false)) {
            if (++retries > 512) throw new AssertionError("unbounded batches");
            saturated.afterCallbacks(true);
        }
        if (retries != 512 || saturated.settled() || !saturated.limit().contains("512"))
            throw new AssertionError("busy worker limit");
        if (saturated.nextBatch(() -> { throw new AssertionError("late mesh wait"); }))
            throw new AssertionError("late traversal");

        var timeout = new VkCaptureBudget(clock::get);
        if (timeout.nextBatch(() -> { clock.addAndGet(3_000_000_000L); return true; }))
            throw new AssertionError("deadline exceeded in worker wait");

        var interrupted = new VkCaptureBudget(clock::get);
        Thread.currentThread().interrupt();
        try {
            if (interrupted.nextBatch(() -> false) || interrupted.drainColumns(() -> true)
                    || !Thread.currentThread().isInterrupted())
                throw new AssertionError("capture did not preserve interruption");
        } finally {
            Thread.interrupted();
        }
        System.out.println("PASS Vulkan capture handoffs, 512-batch limit, shared deadline and interruption");
    }

    private static void prefixScan() {
        int basic = VK_SUBGROUP_FEATURE_BASIC_BIT, arithmetic = VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
        int both = basic | arithmetic;
        for (int width : new int[]{4, 8, 16, 32, 64, 128}) {
            var scan = VkPrefixScan.supported(both, VK_SHADER_STAGE_COMPUTE_BIT, width, 256, 256, 1024);
            if (scan.select(true) != VkPrefixScan.SUBGROUP || scan.select(false) != VkPrefixScan.SIMPLE)
                throw new AssertionError("scan selection, width " + width);
        }
        for (int width : new int[]{-1, 0, 1, 2, 3, 12, 48, 96, 256}) {
            if (VkPrefixScan.supported(both, VK_SHADER_STAGE_COMPUTE_BIT, width, 256, 256, 1024)
                    .select(true) != VkPrefixScan.SIMPLE) throw new AssertionError("bad width " + width);
        }
        for (int ops : new int[]{0, basic, arithmetic}) {
            if (VkPrefixScan.supported(ops, VK_SHADER_STAGE_COMPUTE_BIT, 32, 256, 256, 1024)
                    .select(true) != VkPrefixScan.SIMPLE) throw new AssertionError("missing subgroup operation");
        }
        if (VkPrefixScan.supported(both, VK_SHADER_STAGE_FRAGMENT_BIT, 32, 256, 256, 1024)
                .select(true) != VkPrefixScan.SIMPLE) throw new AssertionError("no compute subgroup support");
        for (int[] limits : new int[][]{{128, 256, 1024}, {256, 255, 1024}, {256, 256, 1023}}) {
            var scan = VkPrefixScan.supported(both, VK_SHADER_STAGE_COMPUTE_BIT, 32, limits[0], limits[1], limits[2]);
            if (scan.select(true) != VkPrefixScan.COMPACT || scan.select(false) != VkPrefixScan.COMPACT)
                throw new AssertionError("ignored workgroup limits");
        }
        int shuffle = basic | org.lwjgl.vulkan.VK11.VK_SUBGROUP_FEATURE_SHUFFLE_BIT;
        int compute = VK_SHADER_STAGE_COMPUTE_BIT;
        for (int width : new int[]{4, 8, 16, 32, 64, 128}) {
            int bits = width == 32 || width == 64 ? 6 : 5;
            if (VulkanContext.traversalBits(true, basic, compute, width, 64, 64) != bits
                    || VulkanContext.traversalBits(false, basic, compute, width, 64, 64) != 5
                    || VulkanContext.traversalBits(true, basic, compute, width, 32, 64) != 5
                    || VulkanContext.traversalBits(true, basic, compute, width, 64, 32) != 5
                    || VulkanContext.traversalBits(true, basic, 0, width, 64, 64) != 5
                    || VulkanContext.traversalBits(true, 0, compute, width, 64, 64) != 5)
                throw new AssertionError("traversal width " + width);
        }
        if (!VulkanContext.supportsHiZ(shuffle, compute, 4, 256, 256, 1024, 6, 6)
                || VulkanContext.supportsHiZ(both, compute, 32, 256, 256, 1024, 6, 6)
                || VulkanContext.supportsHiZ(shuffle, compute, 32, 256, 256, 1024, 5, 6)
                || VulkanContext.supportsHiZ(shuffle, compute, 32, 256, 256, 1024, 6, 5)
                || VulkanContext.supportsHiZ(shuffle, compute, 32, 128, 256, 1024, 6, 6)
                || VulkanContext.supportsHiZ(shuffle, compute, 32, 256, 128, 1024, 6, 6)
                || VulkanContext.supportsHiZ(shuffle, compute, 32, 256, 256, 512, 6, 6))
            throw new AssertionError("Hi-Z subgroup requirements");
        System.out.println("PASS Vulkan traversal, Hi-Z and bucket scan device limits, operation masks and opt-in");
    }

    public static void verify() {
        prefixScan();
        captureBudget();
        int[] allocations = {0};
        Supplier<long[]> allocate = () -> {
            int start = ++allocations[0] * 32;
            return LongStream.rangeClosed(start - 31, start).toArray();
        };
        var ring = new VkShaderPipeline.DescriptorRing();
        for (int i = 0; i < 1024; i++) {
            if (ring.acquire(1, -1, allocate) != i + 1) throw new AssertionError("early reuse at " + i);
        }
        if (ring.available(0)) throw new AssertionError("pending submit");
        try {
            ring.acquire(2, 0, allocate);
            throw new AssertionError("pending descriptor was recycled");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("in flight")) throw expected;
        }
        if (ring.acquire(2, 1, allocate) != 1 || allocations[0] != 32) throw new AssertionError("retirement");
        allocations[0] = 0;
        ring = new VkShaderPipeline.DescriptorRing();
        for (int frame = 0; frame < 100_000; frame++) {
            for (int i = 0; i < 8; i++) ring.acquire(frame, frame - 1, allocate);
        }
        if (allocations[0] != 1) throw new AssertionError("descriptor page growth");
        int stages = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
                | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
        if ((VkUploadStream.BUFFER_STAGES & stages) != stages) throw new AssertionError("upload barrier");
    }
}
