package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

//Debug check for -Dvoxy.hizCompare=true. One build of the pyramid in CHECK_INTERVAL it
// tests the Hi-Z pyramid of VkHiZ on the GPU in use, in two parts, and logs the counts in
// one line:
// 1. Every level against the image it was built from: level 0 against the depth image,
//    every other level against the level below. A texel must be at least as far as every
//    source pixel whose centre lies in the texel's part of the image
//    (hiz_compare_with_source.comp says why that is the rule). A level 0 texel that is
//    nearer is a fault. One that is further is not: the shader that built it may have read
//    a neighbouring pixel too. From level 1 up a texel holds exactly those pixels, so any
//    difference is a fault.
// 2. When the subgroup path built the pyramid (hiz_subgroup.comp and the levels after it):
//    levels 1 and up against a second pyramid, which hiz_reduce.comp alone builds from the
//    same level 0. The two must be equal: both keep the furthest depth of the same texels.
//
//How to read the line: "wrong texels: 0" says that no texel is too near, which is what
// culling needs. A level 0 that is further than needed costs only culling, and shows only
// in its "further" count.
//Limits: the check takes min or max from the same define in depthutils.glsl as the shaders
// it checks, so it cannot catch a wrong choice there. And the shaders reduce their pixels
// in another order than the check, so a depth that is not a number, or -0.0 beside +0.0,
// can show as a difference where there is no fault.
public class VkHiZReferenceCheck {
    private static final int CHECK_INTERVAL = 60;//builds of the pyramid
    //Both compare shaders declare three counters for each of 16 levels.
    private static final int MAX_LEVELS = 16;
    private static final int COUNTERS_PER_LEVEL = 3;
    //The counts buffer has two parts of that size: first the counts against the reference,
    // then the counts against the source. hiz_compare.comp declares the first part only.
    private static final int AGAINST_REFERENCE = 0;
    private static final int AGAINST_SOURCE = 1;
    private static final int COUNTS_BYTES = 2 * MAX_LEVELS * COUNTERS_PER_LEVEL * Integer.BYTES;

    //What one check looked at; poll() needs it to word the log line.
    private record Checked(int build, int baseWidth, int baseHeight, int levels,
                           int sourceWidth, int sourceHeight, boolean comparedWithReference) {}

    private final VkFrameCtx ctx;
    private final VkShaderPipeline reduce;//owned by VkHiZ
    private final VkShaderPipeline compareWithSource;
    private final VkShaderPipeline compareWithReference;
    private final VkBuffer counts;
    private final long sampler;//owned by VkImage2D's sampler cache
    private final boolean reverseZ;

    private VkImage2D reference;
    private boolean referenceInGeneralLayout;
    //Calls of check(): one for each build of the pyramid.
    private int builds;
    //The check whose counts poll() has still to read back, or null.
    private Checked pending;

    public VkHiZReferenceCheck(VkFrameCtx ctx, RenderProperties properties, VkShaderPipeline reduce, long sampler) {
        this.ctx = ctx;
        this.reduce = reduce;
        this.sampler = sampler;
        this.reverseZ = properties.isReverseZ();
        var bindings = List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.sampler(1), VkShaderPipeline.ssbo(2));
        var defines = VkShaderSource.defs().props(properties).build();
        this.compareWithSource = new VkShaderPipeline(ctx, "hiz_compare_with_source.comp",
                VkShaderSource.load("voxy:hiz/vk/hiz_compare_with_source.comp", defines), 5 * Integer.BYTES, bindings);
        this.compareWithReference = new VkShaderPipeline(ctx, "hiz_compare.comp",
                VkShaderSource.load("voxy:hiz/vk/hiz_compare.comp", defines), 4 * Integer.BYTES, bindings);
        this.counts = new VkBuffer(ctx, COUNTS_BYTES);
        Logger.info("Voxy Hi-Z compare: on, one build of the pyramid in " + CHECK_INTERVAL + " (-Dvoxy.hizCompare=true)");
    }

    /**
     * Tests the finished pyramid, one build in CHECK_INTERVAL. {@link #poll} logs the result.
     *
     * @param sourceDepthView      the depth view that level 0 was built from, in
     *                             SHADER_READ_ONLY_OPTIMAL layout
     * @param tested               the pyramid, in GENERAL layout with one view per mip level
     * @param compareWithReference true when the subgroup path built levels 1 and up. Then
     *                             they are also compared with a pyramid from the per-level
     *                             path.
     */
    public void check(long sourceDepthView, int sourceWidth, int sourceHeight, VkImage2D tested,
                      boolean compareWithReference) {
        if ((this.builds++ % CHECK_INTERVAL) != 0) return;
        if (tested.mipLevels > MAX_LEVELS) return;
        var cmd = this.ctx.cmd();
        this.zeroCounts(cmd);
        this.countDifferencesFromSource(cmd, sourceDepthView, sourceWidth, sourceHeight, tested);
        if (compareWithReference) {
            this.ensureReference(tested);
            this.buildReference(cmd, tested);
            this.countDifferencesFromReference(cmd, tested);
        }
        this.pending = new Checked(this.builds - 1, tested.width, tested.height, tested.mipLevels,
                sourceWidth, sourceHeight, compareWithReference);
    }

    /**
     * Reads back the counts of the last check and logs them. Call right after
     * {@link #check}, in the same frame: the download stream records the copy at once, into
     * the command buffer that holds the counting dispatches.
     */
    public void poll(VkDownloadStream download) {
        if (this.pending == null) return;
        Checked checked = this.pending;
        this.pending = null;
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        download.download(this.counts, 0, COUNTS_BYTES,
                (ptr, size) -> Logger.info(this.describe(ptr, checked)));
    }

    public void free() {
        if (this.reference != null) this.reference.free();
        this.compareWithSource.free();
        this.compareWithReference.free();
        this.counts.free();
    }

    private void zeroCounts(VkCommandBuffer cmd) {
        //The copy that read the last check's counts comes before this fill.
        this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        vkCmdFillBuffer(cmd, this.counts.buffer, 0, COUNTS_BYTES, 0);
        this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    //Level 0 is compared with the depth image, every other level with the level below.
    private void countDifferencesFromSource(VkCommandBuffer cmd, long sourceDepthView, int sourceWidth, int sourceHeight,
                                            VkImage2D tested) {
        this.compareWithSource.bind(cmd);
        for (int level = 0; level < tested.mipLevels; level++) {
            boolean builtFromDepthImage = level == 0;
            long source = builtFromDepthImage ? sourceDepthView : tested.mipViews[level - 1];
            int sourceLayout = builtFromDepthImage ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
            try (var binder = this.compareWithSource.binder()) {
                binder.sampler(0, source, this.sampler, sourceLayout)
                        .sampler(1, tested.mipViews[level], this.sampler, VK_IMAGE_LAYOUT_GENERAL)
                        .ssbo(2, this.counts)
                        .push(cmd);
            }
            int width = levelSize(tested.width, level), height = levelSize(tested.height, level);
            pushInts(cmd, this.compareWithSource, width, height,
                    builtFromDepthImage ? sourceWidth : levelSize(tested.width, level - 1),
                    builtFromDepthImage ? sourceHeight : levelSize(tested.height, level - 1),
                    level);
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
            this.barrierAfterCounting();
        }
    }

    private void ensureReference(VkImage2D tested) {
        if (this.reference != null && this.reference.width == tested.width
                && this.reference.height == tested.height && this.reference.mipLevels == tested.mipLevels) return;
        var next = new VkImage2D(this.ctx, tested.width, tested.height, tested.mipLevels, tested.format,
                VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT, true);
        if (this.reference != null) this.reference.free();
        this.reference = next;
        this.referenceInGeneralLayout = false;
    }

    //Level 1 reads level 0 of the pyramid under test, so both pyramids start from the same
    // values. Every later level reads the reference level before it.
    private void buildReference(VkCommandBuffer cmd, VkImage2D tested) {
        if (!this.referenceInGeneralLayout) {
            this.reference.transition(VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
            this.referenceInGeneralLayout = true;
        }
        this.reduce.bind(cmd);
        for (int level = 1; level < this.reference.mipLevels; level++) {
            long source = level == 1 ? tested.mipViews[0] : this.reference.mipViews[level - 1];
            try (var binder = this.reduce.binder()) {
                binder.sampler(0, source, this.sampler, VK_IMAGE_LAYOUT_GENERAL)
                        .image(1, this.reference.mipViews[level])
                        .push(cmd);
            }
            int width = levelSize(this.reference.width, level), height = levelSize(this.reference.height, level);
            pushInts(cmd, this.reduce, width, height,
                    levelSize(this.reference.width, level - 1), levelSize(this.reference.height, level - 1));
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
            this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        }
    }

    private void countDifferencesFromReference(VkCommandBuffer cmd, VkImage2D tested) {
        this.compareWithReference.bind(cmd);
        for (int level = 1; level < this.reference.mipLevels; level++) {
            try (var binder = this.compareWithReference.binder()) {
                binder.sampler(0, tested.mipViews[level], this.sampler, VK_IMAGE_LAYOUT_GENERAL)
                        .sampler(1, this.reference.mipViews[level], this.sampler, VK_IMAGE_LAYOUT_GENERAL)
                        .ssbo(2, this.counts)
                        .push(cmd);
            }
            int width = levelSize(this.reference.width, level), height = levelSize(this.reference.height, level);
            pushInts(cmd, this.compareWithReference, width, height, level, 0);
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);
            this.barrierAfterCounting();
        }
    }

    //Orders one counting dispatch before the next one, which adds to the same buffer.
    private void barrierAfterCounting() {
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    //One log line with both parts of the check. Per level it gives the texels at fault out
    // of the texels of that level, and for a level with a difference, in which direction.
    private String describe(long countsPtr, Checked checked) {
        var line = new StringBuilder("Voxy Hi-Z compare: pyramid build " + checked.build()
                + ", base " + checked.baseWidth() + "x" + checked.baseHeight()
                + " from " + checked.sourceWidth() + "x" + checked.sourceHeight()
                + ". Against the image each level is built from:");
        long tooNear = this.nearer(countsPtr, AGAINST_SOURCE, 0);
        long neitherAtLevel0 = readCounter(countsPtr, AGAINST_SOURCE, 0, 2);
        line.append(" L0 ").append(tooNear).append('/').append((long) checked.baseWidth() * checked.baseHeight())
                .append(" too near (").append(this.further(countsPtr, AGAINST_SOURCE, 0)).append(" further, ")
                .append(neitherAtLevel0).append(" neither)");
        long wrong = tooNear + neitherAtLevel0;
        for (int level = 1; level < checked.levels(); level++) {
            wrong += this.appendDiffering(line, countsPtr, AGAINST_SOURCE, level, checked);
        }
        line.append("; wrong texels: ").append(wrong).append(". Against the per-level path:");
        if (!checked.comparedWithReference()) {
            return line.append(" not compared, the subgroup path did not run").toString();
        }
        long differing = 0;
        for (int level = 1; level < checked.levels(); level++) {
            differing += this.appendDiffering(line, countsPtr, AGAINST_REFERENCE, level, checked);
        }
        return line.append("; texels that differ: ").append(differing).toString();
    }

    //Appends the texels of one level that differ, out of the texels of that level, and
    // returns how many differ.
    private long appendDiffering(StringBuilder line, long countsPtr, int part, int level, Checked checked) {
        long nearer = this.nearer(countsPtr, part, level), further = this.further(countsPtr, part, level);
        //Neither greater nor smaller although the bits differ: one of the two values is
        // not a number, or one is +0.0 and the other is -0.0.
        long neither = readCounter(countsPtr, part, level, 2);
        long differing = nearer + further + neither;
        long texels = (long) levelSize(checked.baseWidth(), level) * levelSize(checked.baseHeight(), level);
        line.append(" L").append(level).append(' ').append(differing).append('/').append(texels);
        if (differing != 0) {
            line.append(" (").append(nearer).append(" nearer, ").append(further).append(" further, ")
                    .append(neither).append(" neither)");
        }
        return differing;
    }

    //The shaders count where the tested value is greater (counter 0) and where it is
    // smaller (counter 1). Under reversed depth the greater value is the nearer one.
    private long nearer(long countsPtr, int part, int level) {
        return readCounter(countsPtr, part, level, this.reverseZ ? 0 : 1);
    }

    private long further(long countsPtr, int part, int level) {
        return readCounter(countsPtr, part, level, this.reverseZ ? 1 : 0);
    }

    private static long readCounter(long countsPtr, int part, int level, int counter) {
        long index = (long) COUNTERS_PER_LEVEL * (part * MAX_LEVELS + level) + counter;
        return Integer.toUnsignedLong(MemoryUtil.memGetInt(countsPtr + index * Integer.BYTES));
    }

    private static int levelSize(int baseSize, int level) {
        return Math.max(baseSize >> level, 1);
    }

    private static void pushInts(VkCommandBuffer cmd, VkShaderPipeline pipeline, int... values) {
        try (MemoryStack stack = stackPush()) {
            var constants = stack.malloc(values.length * Integer.BYTES);
            for (int i = 0; i < values.length; i++) {
                constants.putInt(i * Integer.BYTES, values[i]);
            }
            pipeline.pushConstants(cmd, constants);
        }
    }
}
