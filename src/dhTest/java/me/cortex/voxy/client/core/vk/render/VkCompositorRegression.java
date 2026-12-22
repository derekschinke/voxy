package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkUploadStream;

import java.util.ArrayList;

import static org.lwjgl.vulkan.VK10.*;

/** Exercise the live format cache, failing before each new graphics pipeline in turn. */
public final class VkCompositorRegression {
    public static void run(VkFrameCtx ctx, VkUploadStream upload) {
        class Check extends VkCompositor {
            final ArrayList<VkShaderPipeline> created = new ArrayList<>();
            int failAt = -1;
            Check() {
                super(ctx, upload, new RenderProperties(true, true, false), NormalRenderPipeline.FogMode.FOG_AND_FADE);
            }
            @Override VkShaderPipeline createCompositeStage(VkShaderPipeline.GfxDesc desc) {
                if (created.size() == failAt) throw new IllegalStateException("injected composite failure");
                var pipeline = super.createCompositeStage(desc);
                created.add(pipeline);
                return pipeline;
            }
        }
        var test = new Check();
        int initial = VK_FORMAT_R8G8B8A8_UNORM;
        int other = VK_FORMAT_B8G8R8A8_UNORM;
        try {
            test.ensureCompositePipeline(initial, VK_FORMAT_D32_SFLOAT);
            int stages = VoxyDebugPassTint.enabled(VoxyDebugPassTint.Pass.HOLE) ? 2 : 3;
            if (test.created.size() != stages) throw new AssertionError("Unexpected composite stage count");
            for (int i = 0; i < stages; i++) {
                test.failAt = test.created.size() + i;
                try {
                    test.ensureCompositePipeline(other, VK_FORMAT_D32_SFLOAT);
                    throw new AssertionError("Accepted partial composite at stage " + i);
                } catch (IllegalStateException failure) {
                    if (!"injected composite failure".equals(failure.getMessage())) throw failure;
                }
                ctx.finishCaptureBatch();
                int partial = test.failAt;
                test.failAt = -1;
                test.ensureCompositePipeline(initial, VK_FORMAT_D32_SFLOAT);
                if (test.created.size() != partial) throw new AssertionError("Lost previous format after failure");
                for (int j = 0; j < partial; j++) assertRetired(test.created.get(j), j >= stages);
            }
            int before = test.created.size();
            test.ensureCompositePipeline(other, VK_FORMAT_D32_SFLOAT);
            if (test.created.size() != before + stages) throw new AssertionError("Failed retry");
            for (int j = 0; j < test.created.size(); j++) assertRetired(test.created.get(j), j < before);
        } finally {
            test.free();
            ctx.finishCaptureBatch();
        }
        for (var pipeline : test.created) assertRetired(pipeline, true);
        System.out.println("PASS Vulkan compositor format rollback, partial cleanup and retry, "
                + test.created.size() + " real pipelines released");
    }

    private static void assertRetired(VkShaderPipeline pipeline, boolean expected) {
        // Inspect lifetime before any bind. A test must never submit a freed pipeline.
        try {
            var field = VkShaderPipeline.class.getDeclaredField("freed");
            field.setAccessible(true);
            if (field.getBoolean(pipeline) != expected) throw new AssertionError("Incorrect pipeline lifetime");
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
