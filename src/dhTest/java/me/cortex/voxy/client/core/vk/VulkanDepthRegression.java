package me.cortex.voxy.client.core.vk;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.vk.render.VkHiZ;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/** Read every texel produced by the normal or optional six-level depth reducer. */
final class VulkanDepthRegression {
    static void verify(VkFrameCtx ctx, VkDownloadStream down) {
        var fill = new VkShaderPipeline(ctx, "depth fixture", """
                #version 460
                layout(local_size_x=8, local_size_y=8) in;
                layout(binding=0, r32f) uniform writeonly image2D outputDepth;
                void main() {
                    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                    if (any(greaterThanEqual(p, imageSize(outputDepth)))) return;
                    int code = (p.x * 73 + p.y * 189 + p.x * p.y * 125) & 65535;
                    imageStore(outputDepth, p, vec4(float(code) / 65536.0));
                }
                """, 0, List.of(VkShaderPipeline.image(0)));
        var fetch = new VkShaderPipeline(ctx, "read full pyramid", """
                #version 460
                layout(local_size_x=8, local_size_y=8) in;
                layout(binding=0) uniform sampler2D pyramid;
                layout(binding=1, std430) writeonly buffer Result { float depth[]; };
                void main() {
                    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                    int offset = 0;
                    for (int mip = 0; mip < textureQueryLevels(pyramid); ++mip) {
                        ivec2 size = textureSize(pyramid, mip);
                        if (any(greaterThanEqual(p, size))) break;
                        depth[offset + p.y * size.x + p.x] = texelFetch(pyramid, p, mip).r;
                        offset += size.x * size.y;
                    }
                }
                """, 0, List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.ssbo(1)));
        int accelerated = 0;
        for (boolean reversed : new boolean[]{false, true}) {
            var pyramid = new VkHiZ(ctx, new RenderProperties(true, reversed, false));
            // Two full-tile aspect ratios, a narrow per-level fallback, then a resize back.
            for (int[] extent : new int[][]{{129, 95}, {65, 253}, {63, 151}, {255, 91}}) {
                int w = extent[0], h = extent[1];
                var source = new VkImage2D(ctx, w, h, 1, VK_FORMAT_R32_SFLOAT,
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT, false);
                source.transition(VK_IMAGE_LAYOUT_GENERAL, 0, 0, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
                var cmd = ctx.cmd();
                fill.bind(cmd);
                try (var b = fill.binder()) {
                    b.image(0, source.view).push(cmd);
                }
                vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);
                source.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                pyramid.buildMipChain(source.view, w, h);
                boolean requested = Boolean.getBoolean("voxy.hizSubgroup") && ctx.vk().deviceSupportsSubgroups;
                if (pyramid.usesSubgroupReduction() != (requested && w >= 64 && h >= 64))
                    throw new AssertionError("Unexpected reduction path at " + w + "x" + h);
                if (pyramid.usesSubgroupReduction()) accelerated++;

                var expected = reference(w, h, reversed);
                var result = new VkBuffer(ctx, expected.length * 4L);
                fetch.bind(cmd);
                try (var b = fetch.binder()) {
                    b.sampler(0, pyramid.pyramidView(), pyramid.sampler, VK_IMAGE_LAYOUT_GENERAL).ssbo(1, result).push(cmd);
                }
                vkCmdDispatch(cmd, Integer.highestOneBit(w) / 8, Integer.highestOneBit(h) / 8, 1);
                boolean[] complete = {false};
                down.download(result, (p, size) -> {
                    for (int i = 0; i < expected.length; i++) {
                        float actual = MemoryUtil.memGetFloat(p + 4L * i);
                        if (expected[i] != actual) throw new AssertionError("Pyramid " + w + "x" + h + " reversed="
                                + reversed + " texel " + i + " got " + actual + " expected " + expected[i]);
                    }
                    complete[0] = true;
                });
                down.tick();
                ctx.finishCaptureBatch();
                if (!complete[0]) throw new AssertionError("Missing pyramid readback");
                source.free();
                result.free();
            }
            pyramid.free();
        }
        fill.free();
        fetch.free();
        System.out.println("PASS 8 resized Vulkan depth pyramids, all mip texels, forward and reversed depth, "
                + accelerated + " subgroup builds");
    }

    private static float[] reference(int sw, int sh, boolean reversed) {
        float[] src = new float[sw * sh];
        for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++)
            src[y * sw + x] = ((x * 73 + y * 189 + x * y * 125) & 65535) / 65536f;
        int w = Integer.highestOneBit(sw), h = Integer.highestOneBit(sh);
        float[] all = new float[2 * w * h];
        int offset = 0;
        while (w > 1 || h > 1) {
            float[] level = new float[w * h];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int firstX = (int) ((x + .5) * sw / w - .5);
                int firstY = (int) ((y + .5) * sh / h - .5);
                float value = reversed ? 1 : 0;
                for (int j = firstY; j <= Math.min(sh - 1, firstY + 1); j++) {
                    for (int i = firstX; i <= Math.min(sw - 1, firstX + 1); i++) {
                        float sample = src[j * sw + i];
                        value = reversed ? Math.min(value, sample) : Math.max(value, sample);
                    }
                }
                all[offset++] = level[y * w + x] = value;
            }
            src = level;
            sw = w;
            sh = h;
            w = Math.max(1, w / 2);
            h = Math.max(1, h / 2);
        }
        return java.util.Arrays.copyOf(all, offset);
    }
}
