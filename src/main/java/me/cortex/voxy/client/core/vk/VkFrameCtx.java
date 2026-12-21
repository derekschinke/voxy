package me.cortex.voxy.client.core.vk;

import com.mojang.renderpearl.api.commands.GpuFence;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import static me.cortex.voxy.client.core.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

//The per-frame Vulkan recording context for the pure-VK path.
//
//ALL of Voxy's GPU work is recorded into MC's live frame command buffer between
// MC's own render passes (upload copies -> compute -> raster passes -> draws ->
// readback copies), ordered with pipeline barriers. This class owns:
//
//  - the current recording target (cmd()), either MC's frame command buffer
//    (inside the render hook) or a one-shot immediate buffer (resource
//    construction outside a frame);
//  - frame completion tracking with Minecraft's own submit fence: each Voxy
//    frame takes a fence on the Minecraft submit that carries it, and retires
//    once Minecraft's timeline semaphore shows that submit finished on the GPU.
//    Taking the fence records no command, so it is valid inside a rendering
//    scope too. A VkEvent needs the portability "events" feature, which
//    Minecraft does not enable on MoltenVK, so the validation layer rejected
//    every vkCreateEvent. Upload / download streams and deferred destruction
//    retire on these fences;
//  - deferred destruction of Vulkan objects still referenced by frames in
//    flight (buffers, images, pipelines, samplers).
//
//Thread model: render thread only (MC records its VK frame on its render
// thread, and every Voxy entry point here is called from that thread).
public final class VkFrameCtx {
    public interface FrameRetireListener {
        /** Called when GPU work for frame {@code frameIdx} has provably completed. */
        void onFramesRetired(long retiredUpToInclusive);
    }

    private final VulkanContext ctx;
    private VkCommandBuffer frameCmd;      //MC's frame command buffer while inside the hook
    private VkCommandBuffer immediateCmd;  //one-shot fallback outside the hook
    private boolean anyWorkThisFrame;

    private long frameCounter = 0;         //index of the frame currently being recorded
    private long retiredCounter = -1;      //all frames <= this have completed on the GPU

    private static final long STALL_LOG_INTERVAL_NANOS = 5_000_000_000L;
    private long frameStartStalls;         //frame starts that had immediate work to wait for
    private long stallsAtLastLog;
    private long lastStallLogNanos;
    private boolean frameStartStallLogged;

    private final Deque<InFlightFrame> inFlight = new ArrayDeque<>();
    private final ArrayList<PendingDestroy> pendingDestroys = new ArrayList<>();
    private final ArrayList<FrameRetireListener> retireListeners = new ArrayList<>();
    //Keep allocations reachable until explicit teardown, including buffers in a
    //subsystem whose constructor failed before it could return to its owner.
    private final Set<VkBuffer> liveBuffers = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VkShaderPipeline> livePipelines = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VkImage2D> liveImages = Collections.newSetFromMap(new IdentityHashMap<>());

    private record InFlightFrame(long frameIdx, GpuFence submitFence) {}
    private record PendingDestroy(long frameIdx, Runnable destroy) {}

    private final VkRenderPasses renderPasses;

    public VkFrameCtx(VulkanContext ctx) {
        this.ctx = ctx;
        this.renderPasses = new VkRenderPasses(this);
    }

    /** Classic render passes (Minecraft 26.4 has no dynamic rendering). */
    public VkRenderPasses passes() {
        return this.renderPasses;
    }

    public VulkanContext vk() {
        return this.ctx;
    }

    void registerBuffer(VkBuffer buffer) { this.liveBuffers.add(buffer); }
    void unregisterBuffer(VkBuffer buffer) { this.liveBuffers.remove(buffer); }
    void registerPipeline(VkShaderPipeline pipeline) { this.livePipelines.add(pipeline); }
    void unregisterPipeline(VkShaderPipeline pipeline) { this.livePipelines.remove(pipeline); }
    void registerImage(VkImage2D image) { this.liveImages.add(image); }
    void unregisterImage(VkImage2D image) { this.liveImages.remove(image); }

    public void addRetireListener(FrameRetireListener listener) {
        this.retireListeners.add(listener);
    }

    /** Frame index currently being recorded; work recorded now completes when this frame retires. */
    public long currentFrame() {
        return this.frameCounter;
    }

    long lastRetiredFrame() {
        return this.retiredCounter;
    }

    //==================================================================================
    // Recording targets

    /** Enter the render hook: record into MC's frame command buffer. */
    public void beginFrame(VkCommandBuffer mcFrameCommandBuffer) {
        if (this.frameCmd != null) throw new IllegalStateException("Frame already begun");
        if (this.capturePending()) throw new IllegalStateException("A capture submission is still pending");
        this.frameCmd = mcFrameCommandBuffer;
    }

    /** Leave the render hook: take the fence that retires this frame and advance the frame counter. */
    public void endFrame() {
        if (this.frameCmd == null) throw new IllegalStateException("No frame begun");
        this.frameCmd = null;
        if (this.anyWorkThisFrame) {
            //Voxy recorded into the command buffer of the submit Minecraft is building now, so that
            // submit carries this frame. The fence names it; it records nothing.
            this.inFlight.add(new InFlightFrame(this.frameCounter, this.ctx.host.fenceForCurrentSubmit()));
            this.frameCounter++;
            this.anyWorkThisFrame = false;
        }
    }

    //The command buffer to record into. Inside the render hook this is MC's
    // frame command buffer; outside it, a one-shot immediate command buffer is
    // begun on demand and submitted synchronously by flushImmediate().
    public VkCommandBuffer cmd() {
        this.anyWorkThisFrame = true;
        if (this.frameCmd != null) return this.frameCmd;
        if (this.immediateCmd == null) {
            try (MemoryStack stack = stackPush()) {
                var cbai = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                        .commandPool(this.ctx.commandPool)
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                var pCmd = stack.mallocPointer(1);
                check(vkAllocateCommandBuffers(this.ctx.device, cbai, pCmd), "vkAllocateCommandBuffers(immediate)");
                this.immediateCmd = new VkCommandBuffer(pCmd.get(0), this.ctx.device);
                var begin = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                check(vkBeginCommandBuffer(this.immediateCmd, begin), "vkBeginCommandBuffer(immediate)");
            }
        }
        return this.immediateCmd;
    }

    /**
     * Called at the start of each Voxy frame: submits any commands recorded since the last
     * frame and waits for the GPU to finish them. Steady play records none, so each submit here
     * is a render-thread stall; count them and log the running total, at most once per interval
     * so a run of stalls cannot flood the log.
     */
    public void flushImmediateAtFrameStart() {
        this.flushImmediateAtFrameStart(null);
    }

    public boolean flushImmediateAtFrameStart(VkCaptureBudget budget) {
        if (this.capturePending()) {
            this.pollRetired();
            if (this.capturePending()) return false;
        }
        if (this.immediateCmd != null) {
            this.frameStartStalls++;
            if (!this.submitAndWait(budget)) return false;
        }
        this.logUnreportedFrameStartStalls();
        return true;
    }

    //Runs on every frame, stall or not: stalls held back by the interval are logged on the first
    // frame after it, so the last stalls of a run show even when no stall follows them.
    private void logUnreportedFrameStartStalls() {
        if (this.frameStartStalls == this.stallsAtLastLog) return;
        long now = System.nanoTime();
        if (this.frameStartStallLogged && now - this.lastStallLogNanos < STALL_LOG_INTERVAL_NANOS) return;
        Logger.warn("Voxy VK: a frame waited for GPU work recorded outside a frame ("
                + (this.frameStartStalls - this.stallsAtLastLog) + " since the last report, "
                + this.frameStartStalls + " in total)");
        this.frameStartStallLogged = true;
        this.lastStallLogNanos = now;
        this.stallsAtLastLog = this.frameStartStalls;
    }

    /**
     * Submits any pending immediate commands (resource init outside a frame) and waits for them.
     *
     * @return true if there were commands to submit, false if there was nothing to do
     */
    public boolean flushImmediate() {
        if (this.immediateCmd == null) return false;
        this.submitAndWait(null);
        return true;
    }

    // Only capture submits are allowed to time out. A timed-out command buffer is
    // still owned by the GPU. The normal retirement queue keeps its staging,
    // callbacks, descriptors and deferred destroys alive until the fence signals.
    private final class ImmediateFence implements GpuFence {
        private final VkCommandBuffer cmd;
        private final long handle;

        ImmediateFence(VkCommandBuffer cmd, long handle) {
            this.cmd = cmd;
            this.handle = handle;
        }

        @Override public boolean awaitCompletion(long nanos) {
            int status = vkWaitForFences(ctx.device, handle, true, nanos);
            if (status == VK_TIMEOUT) return false;
            check(status, "vkWaitForFences(immediate)");
            return true;
        }

        @Override public void close() {
            vkDestroyFence(ctx.device, handle, null);
            vkFreeCommandBuffers(ctx.device, ctx.commandPool, cmd);
        }
    }

    /** Returns false only when an immediate submission could not retire in the capture budget. */
    private boolean submitAndWait(VkCaptureBudget budget) {
        if (this.immediateCmd == null) return true;
        var cmd = this.immediateCmd;
        this.immediateCmd = null;
        try (MemoryStack stack = stackPush()) {
            check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer(immediate)");
            var fci = VkFenceCreateInfo.calloc(stack).sType$Default();
            var pFence = stack.mallocLong(1);
            check(vkCreateFence(this.ctx.device, fci, null, pFence), "vkCreateFence(immediate)");
            var fence = new ImmediateFence(cmd, pFence.get(0));
            var submit = VkSubmitInfo.calloc(stack).sType$Default()
                    .pCommandBuffers(stack.pointers(cmd));
            int result = vkQueueSubmit(this.ctx.queue, submit, fence.handle);
            if (result != VK_SUCCESS) {
                fence.close();
                check(result, "vkQueueSubmit(immediate)");
            }
            long timeout = budget == null ? Long.MAX_VALUE : budget.remainingNanos();
            if (timeout == 0 || !fence.awaitCompletion(timeout)) {
                this.inFlight.add(new InFlightFrame(this.frameCounter++, fence));
                this.anyWorkThisFrame = false;
                return false;
            }
            fence.close();
        }
        return true;
    }

    /** A timeout skips rendering until the previous Voxy-only submission has retired. */
    public boolean capturePending() {
        return !this.inFlight.isEmpty() && this.inFlight.getLast().submitFence instanceof ImmediateFence;
    }

    //==================================================================================
    // Frame retirement

    /** Retire the frames whose submit has finished on the GPU (recycles staging space, runs destroys). */
    public void pollRetired() {
        boolean any = false;
        while (!this.inFlight.isEmpty()) {
            var frame = this.inFlight.peek();
            //A timeout of 0 only checks, it never waits. For the submit Minecraft is still
            // building it returns false. Frames are in submit order, so the first one not yet
            // finished ends the scan.
            if (!frame.submitFence.awaitCompletion(0)) break;
            this.inFlight.pop();
            frame.submitFence.close();
            this.retiredCounter = frame.frameIdx;
            any = true;
        }
        if (any) {
            this.runRetirement();
        }
    }

    /** Staging pressure can wait for submitted work only. An open host submit has
     * no GPU work to idle yet and its staging bytes must remain reserved. */
    void awaitSubmittedWork() {
        if (!this.inFlight.isEmpty()) {
            check(vkQueueWaitIdle(this.ctx.queue), "vkQueueWaitIdle(staging)");
            this.pollRetired();
        }
    }

    /** A capture can reuse Voxy buffers only after all previous host submissions have retired. */
    public boolean canPrepareCapture() {
        return this.canPrepareCapture(new VkCaptureBudget());
    }

    public boolean canPrepareCapture(VkCaptureBudget budget) {
        if (this.frameCmd != null) return false;
        this.pollRetired();
        if (this.capturePending() || budget.remainingNanos() == 0) return false;
        if (!this.inFlight.isEmpty()) {
            // Wait for our own queue marker only. A previous face may still be in a host
            // command buffer that has not been submitted. Never wait for that host fence.
            this.cmd();
            if (!this.submitAndWait(budget)) return false;
            this.pollRetired();
        }
        return this.inFlight.isEmpty() && budget.remainingNanos() != 0;
    }

    /** Deliver readbacks and recycle staging for a completed, Voxy-only capture batch. */
    public void finishCaptureBatch() {
        this.finishCaptureBatch(null);
    }

    public boolean finishCaptureBatch(VkCaptureBudget budget) {
        if (this.frameCmd != null || !this.inFlight.isEmpty()) {
            throw new IllegalStateException("A host frame still owns the capture buffers");
        }
        if (!this.submitAndWait(budget)) return false;
        this.anyWorkThisFrame = false;
        this.retiredCounter = this.frameCounter++;
        this.runRetirement();
        return true;
    }

    /** Synchronous readback requires an actual submission for every recorded frame. */
    public void waitIdleRetireAll() {
        if (!retireSubmitted()) throw new IllegalStateException("Minecraft still owns an open Vulkan submission");
    }

    // Device idle says nothing about commands recorded in an unsubmitted host
    // buffer. Poll those fences before recycling staging or destroying objects.
    boolean retireSubmitted() {
        if (this.frameCmd != null) throw new IllegalStateException("Voxy is still recording a host frame");
        this.flushImmediate();
        check(vkDeviceWaitIdle(this.ctx.device), "vkDeviceWaitIdle(retirement)");
        this.pollRetired();
        if (!this.inFlight.isEmpty()) return false;
        this.anyWorkThisFrame = false;
        this.retiredCounter = this.frameCounter++;
        this.runRetirement();
        return true;
    }

    private void runRetirement() {
        for (var l : this.retireListeners) {
            l.onFramesRetired(this.retiredCounter);
        }
        if (this.pendingDestroys.isEmpty()) return;
        //Take the due destroys out of the list before running them, so a destroy that defers
        // another one does not change the list while it is being walked.
        var due = new ArrayList<PendingDestroy>();
        this.pendingDestroys.removeIf(d -> {
            if (d.frameIdx > this.retiredCounter) return false;
            due.add(d);
            return true;
        });
        for (var d : due) {
            d.destroy.run();
        }
    }

    //==================================================================================
    // Deferred destruction

    /**
     * Runs {@code destroy} once every frame that may still use the objects it destroys has
     * finished on the GPU. The tag is the frame being recorded now, or the next one when called
     * between frames, so every frame that recorded a use of the objects is at or before it.
     * Shutdown runs every remaining destroy after the device is idle (waitIdleRetireAll).
     */
    public void deferDestroy(Runnable destroy) {
        this.pendingDestroys.add(new PendingDestroy(this.frameCounter, destroy));
    }

    public void deferDestroy(long buffer, long memory) {
        var device = this.ctx.device;
        this.deferDestroy(() -> {
            if (buffer != VK_NULL_HANDLE) vkDestroyBuffer(device, buffer, null);
            if (memory != VK_NULL_HANDLE) vkFreeMemory(device, memory, null);
        });
    }

    public void deferDestroyImage(long image, long view, long memory) {
        var device = this.ctx.device;
        this.deferDestroy(() -> {
            if (view != VK_NULL_HANDLE) vkDestroyImageView(device, view, null);
            if (image != VK_NULL_HANDLE) vkDestroyImage(device, image, null);
            if (memory != VK_NULL_HANDLE) vkFreeMemory(device, memory, null);
        });
    }

    //==================================================================================
    // Command helpers

    public void fillBuffer(VkBuffer buffer, long offset, long size, int value) {
        vkCmdFillBuffer(this.cmd(), buffer.buffer, offset, size, value);
        this.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }

    /** Global memory barrier in the current command buffer. */
    public void barrier(int srcStage, int srcAccess, int dstStage, int dstAccess) {
        try (MemoryStack stack = stackPush()) {
            var mb = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(srcAccess).dstAccessMask(dstAccess);
            vkCmdPipelineBarrier(this.cmd(), srcStage, dstStage, 0, mb, null, null);
        }
    }

    /** Compute-write -> compute-read barrier (compute-to-compute chaining). */
    public void computeToComputeBarrier() {
        this.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    /** Compute-write -> draw-indirect/vertex-read barrier (cmdgen -> raster draw). */
    public void computeToDrawBarrier() {
        this.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT);
    }

    /** Compute-write -> transfer-read barrier (compute output -> download copy). */
    public void computeToTransferBarrier() {
        this.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    }

    public void free() {
        boolean completed = this.retireSubmitted();
        if (!this.liveBuffers.isEmpty() || !this.livePipelines.isEmpty() || !this.liveImages.isEmpty()) {
            Logger.warn("Releasing " + this.liveBuffers.size() + " remaining VK buffers and "
                    + this.livePipelines.size() + " pipelines and " + this.liveImages.size() + " images at context teardown");
            for (var pipeline : new ArrayList<>(this.livePipelines)) pipeline.free();
            for (var image : new ArrayList<>(this.liveImages)) image.free();
            for (var buffer : new ArrayList<>(this.liveBuffers)) buffer.free();
        }
        this.retireListeners.clear();
        if (completed) {
            finishTeardown();
        } else {
            // An immediate marker can sit behind an open host frame. Device idle
            // guarantees this submitted marker is complete. Release its private
            // command buffer before the Voxy command pool can be destroyed.
            while (!this.inFlight.isEmpty() && this.inFlight.getLast().submitFence instanceof ImmediateFence) {
                this.inFlight.removeLast().submitFence.close();
            }
            this.ctx.host.queueAfterSubmit(this::finishTeardown);
        }
    }

    private void finishTeardown() {
        while (!this.inFlight.isEmpty()) this.inFlight.pop().submitFence.close();
        this.retiredCounter = this.frameCounter;
        this.runRetirement();
        if (!this.pendingDestroys.isEmpty()) {
            Logger.warn("VkFrameCtx freed with " + this.pendingDestroys.size() + " pending destroys remaining");
        }
    }
}
