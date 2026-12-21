package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.util.Arrays;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Opt-in GPU timing of each Voxy frame and of its translucent passes, from Vulkan timestamp queries.
 *
 * <p>The GPU debug overlay or -Dvoxy.gpuTimer=true enables the query pool. A timed
 * frame writes four timestamps: where the Voxy frame starts and ends, and where the translucent passes start and end.
 * They are read once the Minecraft submit that carried the frame has finished (see {@link VkFrameCtx}), so reading
 * never waits for the GPU. Every {@value #FRAMES_PER_LOG} timed frames the log gets one line with the mean of both
 * durations over those frames. The line names the translucent pass order of those frames, and a change of order
 * ends the window early, so a run that switches the order while it plays logs each order apart.
 */
public final class VkGpuTimer implements VkFrameCtx.FrameRetireListener {
    public static final boolean ENABLED = Boolean.getBoolean("voxy.gpuTimer");

    /** Where in the frame a timestamp is written. The ordinal is the query's place within its frame's slot. */
    public enum Mark { FRAME_START, TRANSLUCENT_START, TRANSLUCENT_END, FRAME_END }

    private static final int MARKS = Mark.values().length;
    //More slots than Minecraft keeps frames in flight, so a slot has been read before it is needed again. A frame
    // whose slot is still unread is not timed.
    private static final int SLOTS = 8;
    private static final int FRAMES_PER_LOG = 240;

    private final VkFrameCtx ctx;
    private final long queryPool;//VK_NULL_HANDLE when the timer is off or the queue cannot write timestamps
    private final double nanosPerTick;
    private final long validBitsMask;
    private final Slot[] slots = new Slot[SLOTS];
    private Slot current;//the slot of the frame being recorded; null when this frame is not timed
    private boolean freed;

    private String windowOrder;
    private int windowFrames;
    private double windowFrameMillis;
    private int windowTranslucentFrames;
    private double windowTranslucentMillis;
    private double lastFrameMillis = -1, lastTranslucentMillis = -1;

    private static final class Slot {
        final int firstQuery;
        long frameIndex;
        boolean waitingForResults;
        final boolean[] written = new boolean[MARKS];
        String translucentOrder;

        Slot(int firstQuery) {
            this.firstQuery = firstQuery;
        }
    }

    public VkGpuTimer(VkFrameCtx ctx) {
        this.ctx = ctx;
        if (!ENABLED && !RenderStatistics.enabled) {
            this.queryPool = VK_NULL_HANDLE;
            this.nanosPerTick = 0;
            this.validBitsMask = 0;
            return;
        }
        var vk = ctx.vk();
        int validBits;
        float period;
        try (MemoryStack stack = stackPush()) {
            var count = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(vk.physicalDevice, count, null);
            var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(vk.physicalDevice, count, families);
            validBits = families.get(vk.queueFamily).timestampValidBits();
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(vk.physicalDevice, properties);
            period = properties.limits().timestampPeriod();
        }
        if (validBits == 0) {
            Logger.warn("Voxy GPU timer: queue family " + vk.queueFamily
                    + " writes no timestamps (timestampValidBits 0); -Dvoxy.gpuTimer is ignored");
            this.queryPool = VK_NULL_HANDLE;
            this.nanosPerTick = 0;
            this.validBitsMask = 0;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            var info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(SLOTS * MARKS);
            var pool = stack.mallocLong(1);
            check(vkCreateQueryPool(vk.device, info, null, pool), "vkCreateQueryPool(gpu timer)");
            this.queryPool = pool.get(0);
        }
        this.nanosPerTick = period;
        this.validBitsMask = validBits >= 64 ? -1L : (1L << validBits) - 1;
        for (int i = 0; i < SLOTS; i++) {
            this.slots[i] = new Slot(i * MARKS);
        }
        ctx.addRetireListener(this);
        Logger.info("Voxy GPU timer: on, " + period + " ns per tick, " + validBits + " valid bits");
    }

    /**
     * Starts timing the frame being recorded: resets its queries and writes {@link Mark#FRAME_START}. Call it outside
     * any rendering scope, before the frame's first Voxy command.
     */
    public void beginFrame() {
        this.current = null;
        if (this.queryPool == VK_NULL_HANDLE) return;
        long frame = this.ctx.currentFrame();
        var slot = this.slots[(int) (frame % SLOTS)];
        if (slot.waitingForResults) return;
        vkCmdResetQueryPool(this.ctx.cmd(), this.queryPool, slot.firstQuery, MARKS);
        Arrays.fill(slot.written, false);
        slot.frameIndex = frame;
        slot.translucentOrder = null;
        this.current = slot;
        this.mark(Mark.FRAME_START);
    }

    /** Writes one timestamp once every command recorded before it has finished. Does nothing on an untimed frame. */
    public void mark(Mark mark) {
        if (this.current == null) return;
        vkCmdWriteTimestamp(this.ctx.cmd(), VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, this.queryPool,
                this.current.firstQuery + mark.ordinal());
        this.current.written[mark.ordinal()] = true;
    }

    /** Names the translucent pass order this frame drew, so the log keeps the orders apart. */
    public void translucentOrder(String order) {
        if (this.current != null) this.current.translucentOrder = order;
    }

    /** Writes {@link Mark#FRAME_END}; the frame's results are read once the frame has finished on the GPU. */
    public void endFrame() {
        if (this.current == null) return;
        this.mark(Mark.FRAME_END);
        this.current.waitingForResults = true;
        this.current = null;
    }

    @Override
    public void onFramesRetired(long retiredUpToInclusive) {
        if (this.freed || this.queryPool == VK_NULL_HANDLE) return;
        for (var slot : this.slots) {
            if (slot.waitingForResults && slot.frameIndex <= retiredUpToInclusive) {
                this.readSlot(slot);
                slot.waitingForResults = false;
            }
        }
    }

    private void readSlot(Slot slot) {
        long frameStart = this.readTimestamp(slot, Mark.FRAME_START);
        long frameEnd = this.readTimestamp(slot, Mark.FRAME_END);
        if (frameStart < 0 || frameEnd < 0) return;
        double frameMillis = this.millisBetween(frameStart, frameEnd);
        double translucentMillis = -1;
        long translucentStart = this.readTimestamp(slot, Mark.TRANSLUCENT_START);
        long translucentEnd = this.readTimestamp(slot, Mark.TRANSLUCENT_END);
        if (translucentStart >= 0 && translucentEnd >= 0) {
            translucentMillis = this.millisBetween(translucentStart, translucentEnd);
        }
        lastFrameMillis = frameMillis;
        lastTranslucentMillis = translucentMillis;
        if (ENABLED) {
            this.addToWindow(slot.translucentOrder == null ? "none" : slot.translucentOrder, frameMillis,
                    translucentMillis);
        }
    }

    String debug() {
        if (queryPool == VK_NULL_HANDLE) return "Vulkan GPU timestamps unavailable";
        return timingLine(lastFrameMillis, lastTranslucentMillis);
    }

    static String timingLine(double frame, double translucent) {
        if (frame < 0) return "Vulkan GPU timing pending";
        return String.format(java.util.Locale.ROOT, "Vulkan GPU %.2f ms, translucent %s", frame,
                translucent < 0 ? "not drawn" : String.format(java.util.Locale.ROOT, "%.2f ms", translucent));
    }

    /** The timestamp of one mark, or -1 when the frame did not write it or the GPU has not made it available. */
    private long readTimestamp(Slot slot, Mark mark) {
        if (!slot.written[mark.ordinal()]) return -1;
        try (MemoryStack stack = stackPush()) {
            var result = stack.mallocLong(1);
            int status = vkGetQueryPoolResults(this.ctx.vk().device, this.queryPool,
                    slot.firstQuery + mark.ordinal(), 1, result, Long.BYTES, VK_QUERY_RESULT_64_BIT);
            return status == VK_SUCCESS ? result.get(0) & this.validBitsMask : -1;
        }
    }

    private double millisBetween(long startTicks, long endTicks) {
        long ticks = (endTicks - startTicks) & this.validBitsMask;
        return ticks * this.nanosPerTick / 1_000_000.0;
    }

    private void addToWindow(String order, double frameMillis, double translucentMillis) {
        if (!order.equals(this.windowOrder)) {
            this.logWindow();
            this.windowOrder = order;
        }
        this.windowFrames++;
        this.windowFrameMillis += frameMillis;
        if (translucentMillis >= 0) {
            this.windowTranslucentFrames++;
            this.windowTranslucentMillis += translucentMillis;
        }
        if (this.windowFrames >= FRAMES_PER_LOG) {
            this.logWindow();
        }
    }

    private void logWindow() {
        if (this.windowFrames > 0) {
            String translucent = this.windowTranslucentFrames == 0 ? "not drawn"
                    : String.format("%.3f ms (%d frames)", this.windowTranslucentMillis / this.windowTranslucentFrames,
                    this.windowTranslucentFrames);
            Logger.info(String.format("Voxy GPU time, translucent order %s: Voxy frame %.3f ms, translucent passes %s,"
                            + " mean of %d frames", this.windowOrder, this.windowFrameMillis / this.windowFrames,
                    translucent, this.windowFrames));
        }
        this.windowFrames = 0;
        this.windowFrameMillis = 0;
        this.windowTranslucentFrames = 0;
        this.windowTranslucentMillis = 0;
    }

    /** Destroys the query pool once no frame in flight can write it. A second call does nothing. */
    public void free() {
        if (this.freed) return;
        this.freed = true;
        if (this.queryPool == VK_NULL_HANDLE) return;
        var device = this.ctx.vk().device;
        long pool = this.queryPool;
        this.ctx.deferDestroy(() -> vkDestroyQueryPool(device, pool, null));
    }
}
