package me.cortex.voxy.client.core.vk;

import java.util.function.Supplier;
import java.util.stream.LongStream;

import static org.lwjgl.vulkan.VK10.*;

/** Stand-in descriptor handles exercise the actual ring without a Vulkan device. */
public final class VulkanResourceTest {
    public static void verify() {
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
