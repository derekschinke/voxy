package me.cortex.voxy.client.core.vk;

import java.util.function.Supplier;
import java.util.stream.LongStream;

import static org.lwjgl.vulkan.VK10.*;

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

    public static void verify() {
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
