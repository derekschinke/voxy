package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.vk.VkDynamicRendering;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkCmd;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;

//The two fullscreen passes bracketing Voxy's VK frame, mirroring the GL
// NormalRenderPipeline:
//
//  SETUP  — clear Voxy's offscreen depth-stencil (depth=clear, stencil=1) and
//           colour, then copy MC's depth in (transformed into Voxy's projection
//           space by the fragment shader) writing stencil=0 where vanilla
//           terrain exists. LOD terrain then renders with stencil==1 only.
//
//  COMPOSITE — alpha-blend Voxy's offscreen colour into MC's frame, emitting
//           depth transformed back into vanilla's projection space, with the
//           environmental fog ramp and the far-edge fade the fog mode asks for.
public class VkCompositor {
    private final VkFrameCtx ctx;
    private final VkUploadStream uploadStream;
    private final RenderProperties properties;
    private final NormalRenderPipeline.FogMode fogMode;

    private final VkBuffer compositeParams;
    private final long depthSampler;
    private final long colourSampler;

    private VkShaderPipeline depthSetup;
    private VkShaderPipeline composite;
    private int setupDepthFormat = -1;
    private int compositeColorFormat = -1, compositeDepthFormat = -1;

    //Reused each frame for the composite-param matrices (no per-frame allocation)
    private final Matrix4f scratchA = new Matrix4f();

    public VkCompositor(VkFrameCtx ctx, VkUploadStream uploadStream, RenderProperties properties,
                        NormalRenderPipeline.FogMode fogMode) {
        this.ctx = ctx;
        this.uploadStream = uploadStream;
        this.properties = properties;
        this.fogMode = fogMode;
        this.compositeParams = new VkBuffer(ctx, 256).zero();
        //One uint the setup pass atomicAdd's per fragment the face mask throws away.
        this.faceMaskCounter = new VkBuffer(ctx, 4).zero();
        ctx.flushImmediate();
        this.depthSampler = VkImage2D.createSampler(ctx.vk(), false, false);
        this.colourSampler = VkImage2D.createSampler(ctx.vk(), false, false);
    }

    //Voxy's own two depth images for planet-face masking. The caller passes only a face
    //index: after a face Voxy copies Minecraft's depth into one of these, binds it as
    //binding 1 or 2 on the next face, and owns every layout transition. The copy is a
    //draw (post/copy_depth.frag) because the image Minecraft hands us has no
    //TRANSFER_SRC usage to copy from.
    private VkImage2D[] faceDepthRing;
    //One view per ring image that names the depth aspect only, for sampling. Vulkan does
    // not allow a sampled view of a depth/stencil image to name both aspects
    // (VUID-VkDescriptorImageInfo-imageView-01976); the ring images take the format of
    // Voxy's depth/stencil image. Each view is freed with its image.
    private long[] faceDepthRingSampleViews;
    private int faceDepthRingNext;
    private int faceDepthRingW, faceDepthRingH, faceDepthRingFormat = -1;
    private VkShaderPipeline depthCopy;
    private int depthCopyFormat = -1;
    private VkBuffer faceMaskCounter;
    //Fragments the face mask threw away, as atomicAdd'ed by the setup pass.
    private int faceMaskPollFrame;
    //-Dvoxy.debugFaceMask=true shifts the earlier faces in the setup shader, so the mask
    //path throws fragments away on a still picture and the counter has something to say.
    //-Dvoxy.debugFaceMask=false (default) never does that.
    private static final int FACE_MASK_DEBUG_OFFSET = Boolean.getBoolean("voxy.debugFaceMask")
            ? Integer.getInteger("voxy.debugFaceMaskOffset", 48) : 0;

    private void ensureFaceDepthRing(VkViewportRT rt) {
        var viewport = rt.viewport;
        int format = viewport.depthStencil.format;
        if (this.faceDepthRing != null && this.faceDepthRingW == viewport.width
                && this.faceDepthRingH == viewport.height && this.faceDepthRingFormat == format) return;
        if (this.faceDepthRing != null) {
            for (var img : this.faceDepthRing) img.free();
        }
        int usage = org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
        int aspect = org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_DEPTH_BIT
                | org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_STENCIL_BIT;
        this.faceDepthRing = new VkImage2D[]{
                new VkImage2D(this.ctx, viewport.width, viewport.height, 1, format, usage, aspect, false),
                new VkImage2D(this.ctx, viewport.width, viewport.height, 1, format, usage, aspect, false)};
        this.faceDepthRingSampleViews = new long[]{
                this.faceDepthRing[0].createAspectView(VK_IMAGE_ASPECT_DEPTH_BIT),
                this.faceDepthRing[1].createAspectView(VK_IMAGE_ASPECT_DEPTH_BIT)};
        this.faceDepthRingNext = 0;
        this.faceDepthRingW = viewport.width;
        this.faceDepthRingH = viewport.height;
        this.faceDepthRingFormat = format;
        //New images have undefined contents and the UNDEFINED layout, but the setup pass
        //samples both in SHADER_READ_ONLY_OPTIMAL from the first frame on. Clear them to
        //the far depth, so an empty ring hides nothing, and leave them ready for sampling.
        //This records a rendering scope, so callers must call it outside any other scope.
        var cmd = this.ctx.cmd();
        for (var ring : this.faceDepthRing) {
            ring.transition(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            this.ctx.passes().begin(cmd, me.cortex.voxy.client.core.vk.VkRenderPasses.DEPTH_CLEAR,
                    0, VK_FORMAT_UNDEFINED,
                    ring.view, ring.format,
                    viewport.width, viewport.height,
                    0f, 0f, 0f, 0f,
                    this.properties.clearDepth(), 0);
            this.ctx.passes().end(cmd);
            ring.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        }
        //Outside a frame the commands above went to an immediate buffer: submit them.
        //Inside a frame they are in Minecraft's frame buffer, and this does nothing.
        this.ctx.flushImmediate();
    }

    private void ensureDepthCopyPipeline(VkViewportRT rt) {
        var viewport = rt.viewport;
        int format = viewport.depthStencil.format;
        if (this.depthCopy != null && this.depthCopyFormat == format) return;
        if (this.depthCopy != null) this.depthCopy.free();
        var d = new VkShaderPipeline.GfxDesc();
        d.name = "face-depth-copy";
        d.vertGlsl = VkShaderSource.load("voxy:post/fullscreen2.vert", VkShaderSource.defs().props(this.properties).build());
        d.fragGlsl = VkShaderSource.load("voxy:post/copy_depth.frag", VkShaderSource.defs().props(this.properties).build());
        d.pushConstantBytes = 12;
        //Depth only: the copy writes no colour. With a colour attachment the scope would
        //declare viewport.colour as COLOR_ATTACHMENT_OPTIMAL while SSAO has left it in
        //SHADER_READ_ONLY_OPTIMAL, and would clear it on every face.
        d.colorFormat = VK_FORMAT_UNDEFINED;
        d.depthFormat = format;
        d.stencilFormat = format;
        d.depthTest = true;
        d.depthWrite = true;
        d.depthCompare = VK_COMPARE_OP_ALWAYS;
        d.colorWrite = false;
        d.blend = false;
        d.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
        d.bindings = List.of(VkShaderPipeline.sampler(0));
        d.renderPassUsage = me.cortex.voxy.client.core.vk.VkRenderPasses.DEPTH_CLEAR;
        this.depthCopy = new VkShaderPipeline(this.ctx, d);
        this.depthCopyFormat = format;
    }

    /**
     * Copy Minecraft's depth of the face just drawn into Voxy's ring, for the next face.
     * Called by {@link VkRenderCore} only when a face index above 0 is in use.
     */
    public void captureFaceDepth(VkViewportRT rt) {
        this.ensureFaceDepthRing(rt);
        this.ensureDepthCopyPipeline(rt);
        var viewport = rt.viewport;
        var ring = this.faceDepthRing[this.faceDepthRingNext];
        var cmd = this.ctx.cmd();
        VkFrameHost.syncMcImageForSampling(cmd, rt.mcDepth(), true);
        ring.transition(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        this.ctx.passes().begin(cmd, me.cortex.voxy.client.core.vk.VkRenderPasses.DEPTH_CLEAR,
                0, VK_FORMAT_UNDEFINED,
                ring.view, ring.format,
                viewport.width, viewport.height,
                0f, 0f, 0f, 0f, 0f, 1);
        this.depthCopy.bind(cmd);
        VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
        try (var b = this.depthCopy.binder()) {
            b.sampler(0, VkFrameHost.vkView(rt.mcDepth()), this.depthSampler, MinecraftVkHost.IMAGE_LAYOUT)
                    .push(cmd);
        }
        try (MemoryStack stack = stackPush()) {
            var pc = stack.malloc(12);
            pc.putFloat(0, ((float) viewport.width) / rt.mcWidth());
            pc.putFloat(4, ((float) viewport.height) / rt.mcHeight());
            pc.putInt(8, 0);
            this.depthCopy.pushConstants(cmd, pc);
        }
        vkCmdDraw(cmd, 4, 1, 0, 0);
        this.ctx.passes().end(cmd);
        ring.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        VkFrameHost.syncMcImageForAttachment(cmd, rt.mcDepth(), true);
        this.faceDepthRingNext ^= 1;
    }

    /** Queue a readback of the masked-fragment counter every 20 frames.
     *  Only logs while a face mask is in use, so other users never see a line. */
    private static final boolean FACE_MASK_STATS = Boolean.getBoolean("voxy.debugFaceMaskStats");

    public void pollFaceMaskCount(me.cortex.voxy.client.core.vk.VkDownloadStream download, boolean inUse) {
        if (!inUse && !FACE_MASK_STATS) return;
        if ((this.faceMaskPollFrame++ % 20) != 0) return;
        //No barrier of its own: download() commits at once, and the commit's barrier
        //orders the setup shader's atomicAdd (FRAGMENT_SHADER, SHADER_WRITE) before the copy.
        download.download(this.faceMaskCounter, 0, 4,
                (ptr, size) -> me.cortex.voxy.common.Logger.info("Voxy VK face mask: "
                        + org.lwjgl.system.MemoryUtil.memGetInt(ptr) + " fragments rejected by the mask"));
    }

    private void ensureSetupPipeline(VkViewportRT viewport) {
        if (this.depthSetup != null && this.setupDepthFormat == viewport.viewport.depthStencil.format) return;
        if (this.depthSetup != null) this.depthSetup.free();
        var d = new VkShaderPipeline.GfxDesc();
        d.name = "depth-setup";
        d.vertGlsl = VkShaderSource.load("voxy:post/fullscreen2.vert", VkShaderSource.defs().props(this.properties).build());
        var setupDefs = VkShaderSource.defs().props(this.properties).def("VOXY_FACE_MASK_COUNT");
        if (FACE_MASK_DEBUG_OFFSET > 0) {
            setupDefs.def("VOXY_FACE_MASK_DEBUG_OFFSET", Integer.toString(FACE_MASK_DEBUG_OFFSET));
        }
        d.fragGlsl = VkShaderSource.load("voxy:post/setup_stencil_depth.frag", setupDefs.build());
        //12 bytes: vec2 scaleFactor + uint faceIndex (see VkFaceMask)
        d.pushConstantBytes = 12;
        d.colorFormat = viewport.viewport.colour.format;
        d.depthFormat = viewport.viewport.depthStencil.format;
        d.stencilFormat = viewport.viewport.depthStencil.format;
        d.depthTest = true;
        d.depthWrite = true;
        d.depthCompare = VK_COMPARE_OP_ALWAYS;
        d.colorWrite = false;
        d.blend = false;
        d.stencilWriteAlways1 = true;
        d.stencilWriteRef = 0;//mark vanilla-covered pixels with 0; LOD renders where stencil==1
        d.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
        //0 = the depth of the face being drawn, 1 and 2 = the depth of the faces
        //already drawn. Bindings 1 and 2 are declared by the shader whether the face
        //mask is used or not, so the layout carries them from the start.
        d.bindings = List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.sampler(1),
                VkShaderPipeline.sampler(2), VkShaderPipeline.ssbo(3));
        d.renderPassUsage = me.cortex.voxy.client.core.vk.VkRenderPasses.SETUP;
        this.depthSetup = new VkShaderPipeline(this.ctx, d);
        me.cortex.voxy.common.Logger.info("Voxy VK setup pass: " + d.bindings.size()
                + " sampler bindings (0 current depth, 1 and 2 earlier faces), "
                + d.pushConstantBytes + " push constant bytes");
        this.setupDepthFormat = viewport.viewport.depthStencil.format;
    }

    private void ensureCompositePipeline(int mcColorFormat, int mcDepthFormat) {
        if (this.composite != null && this.compositeColorFormat == mcColorFormat && this.compositeDepthFormat == mcDepthFormat) return;
        if (this.composite != null) this.composite.free();
        boolean holeTint = VoxyDebugPassTint.enabled(VoxyDebugPassTint.Pass.HOLE);
        var d = new VkShaderPipeline.GfxDesc();
        d.name = "composite";
        d.vertGlsl = VkShaderSource.load("voxy:post/fullscreen2.vert", VkShaderSource.defs().props(this.properties).build());
        d.fragGlsl = VkShaderSource.load("voxy:post/blit_texture_depth_cutout.frag", VkShaderSource.defs().props(this.properties)
                .def("EMIT_COLOUR")
                .defIf("HAS_FOG", this.fogMode.hasFog)
                .defIf("HAS_FADE", this.fogMode.hasFade)
                .defIf("VOXY_DEBUG_HOLE_TINT", holeTint)
                .build());
        d.colorFormat = mcColorFormat;
        d.depthFormat = mcDepthFormat;
        d.stencilFormat = VK_FORMAT_UNDEFINED;
        d.depthTest = true;
        if (holeTint) {
            //-Dvoxy.debugPassTint=hole: the shader paints a pixel with no LOD depth and
            // returns before it writes gl_FragDepth, so a depth write there would store an
            // undefined value into Minecraft's depth. With the tint on, every composite
            // pixel passes and none writes depth: each hole keeps its paint and Minecraft's
            // depth stays as Minecraft left it. Debug runs therefore hand no LOD depth to
            // Minecraft: its later passes are depth-tested as if the LOD were not there.
            d.depthWrite = false;
            d.depthCompare = VK_COMPARE_OP_ALWAYS;
        } else {
            d.depthWrite = true;
            d.depthCompare = VkCmd.closerEqual(this.properties);
        }
        d.blend = true;
        d.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
        d.bindings = List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.ubo(1), VkShaderPipeline.sampler(3));
        d.renderPassUsage = me.cortex.voxy.client.core.vk.VkRenderPasses.COMPOSITE;
        this.composite = new VkShaderPipeline(this.ctx, d);
        VoxyDebugPassTint.painted(VoxyDebugPassTint.Pass.HOLE);
        this.compositeColorFormat = mcColorFormat;
        this.compositeDepthFormat = mcDepthFormat;
    }

    /** Wrapper carrying the per-frame MC attachment info alongside Voxy's viewport. */
    public record VkViewportRT(VkViewport viewport,
                               GpuTextureView mcColour, GpuTextureView mcDepth,
                               int mcWidth, int mcHeight) {}

    //SETUP pass. MC's depth image is sampled in MC's own layout; barriers order the
    // sampling after MC's depth writes and before the composite's.
    public void setupDepthStencil(VkViewportRT rt) {
        this.setupDepthStencil(rt, VkFaceMask.NONE);
    }

    /**
     * SETUP pass with optional planet-face masking.
     *
     * <p>With {@link VkFaceMask#NONE} this is the pass every other user gets, unchanged.
     * With a face index of 1 or more the shader masks only the pixels an earlier face
     * hides, so a caller that draws the LOD once per face does not draw the hidden ones.
     * The caller owns the two face depth images. They are Minecraft textures, so they
     * are in Minecraft's own layout ({@link MinecraftVkHost#IMAGE_LAYOUT}) and stay in it.
     */
    public void setupDepthStencil(VkViewportRT rt, VkFaceMask mask) {
        this.ensureSetupPipeline(rt);
        var cmd = this.ctx.cmd();
        var viewport = rt.viewport;

        //Voxy offscreen images -> attachment layouts (first use each frame).
        //Batched into a single vkCmdPipelineBarrier (colour + depthStencil together)
        // instead of two separate transitions
        VkImage2D.transitionBatch(java.util.List.of(
                new VkImage2D.BatchEntry(viewport.colour, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT),
                new VkImage2D.BatchEntry(viewport.depthStencil, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                        VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)),
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT);
        //depth-bound image: the clear happens inline as LOAD_OP_CLEAR inside
        // VkBoundRenderer's render pass (or a no-section clear-only pass when
        // there are no visible sections). Leave depthBound in its current layout;
        // VkBoundRenderer transitions it to DEPTH_STENCIL_ATTACHMENT directly.

        //MC depth -> sample-able
        VkFrameHost.syncMcImageForSampling(cmd, rt.mcDepth, true);

        //The counter is zeroed before every setup pass, so the readback is this pass's.
        //The fill and its barrier must come before the rendering scope begins: Vulkan
        //allows no vkCmdFillBuffer inside a render pass instance. On MoltenVK the fill
        //inside the scope made the scope's clear of depth, stencil and colour never
        //happen, so Voxy's images kept old contents and the far terrain and sky broke.
        vkCmdFillBuffer(cmd, this.faceMaskCounter.buffer, 0, 4, 0);
        this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);

        //The caller may hand in its own earlier-face depths; otherwise the two ring
        //images Voxy filled are used. The ring is made, cleared and transitioned here,
        //before the setup scope begins, for the same reason as the fill above.
        boolean ringed = mask.faceIndex() > 0 && !mask.masksFaces();
        if (ringed) this.ensureFaceDepthRing(rt);

        this.ctx.passes().begin(cmd, me.cortex.voxy.client.core.vk.VkRenderPasses.SETUP,
                viewport.colour.view, viewport.colour.format,
                viewport.depthStencil.view, viewport.depthStencil.format,
                viewport.width, viewport.height,
                0f, 0f, 0f, 0f,
                this.properties.clearDepth(), 1);
        this.depthSetup.bind(cmd);
        VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
        //Without a face mask the two extra bindings point at the same depth as
        //binding 0, which keeps the descriptors valid on the path that never reads them.
        GpuTextureView faceA, faceB;
        long ringA = 0, ringB = 0;
        if (mask.masksFaces()) {
            faceA = mask.depthA();
            faceB = mask.depthB();
        } else {
            faceA = rt.mcDepth;
            faceB = rt.mcDepth;
        }
        if (ringed) {
            ringA = this.faceDepthRingSampleViews[0];
            ringB = this.faceDepthRingSampleViews[1];
        }
        try (var b = this.depthSetup.binder()) {
            b.sampler(0, VkFrameHost.vkView(rt.mcDepth), this.depthSampler, MinecraftVkHost.IMAGE_LAYOUT);
            if (ringed) {
                b.sampler(1, ringA, this.depthSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                        .sampler(2, ringB, this.depthSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            } else {
                b.sampler(1, VkFrameHost.vkView(faceA), this.depthSampler, MinecraftVkHost.IMAGE_LAYOUT)
                        .sampler(2, VkFrameHost.vkView(faceB), this.depthSampler, MinecraftVkHost.IMAGE_LAYOUT);
            }
            b.ssbo(3, this.faceMaskCounter).push(cmd);
        }
        try (MemoryStack stack = stackPush()) {
            var pc = stack.malloc(12);
            pc.putFloat(0, ((float) viewport.width) / rt.mcWidth);
            pc.putFloat(4, ((float) viewport.height) / rt.mcHeight);
            pc.putInt(8, mask.faceIndex());
            this.depthSetup.pushConstants(cmd, pc);
        }
        vkCmdDraw(cmd, 4, 1, 0, 0);
        this.ctx.passes().end(cmd);

        //MC depth back to attachment
        VkFrameHost.syncMcImageForAttachment(cmd, rt.mcDepth, true);
    }

    /** Transition Voxy's offscreen targets for sampling (HiZ build / composite). */
    public void offscreenToSampled(VkViewport viewport) {
        viewport.depthStencil.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    public void offscreenToAttachment(VkViewport viewport) {
        viewport.depthStencil.transition(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
    }

    /** COMPOSITE pass into MC's frame attachments. */
    public void composite(VkViewportRT rt) {
        var viewport = rt.viewport;
        boolean fogCoversAllRendering = viewport.fogParameters != null
                && viewport.fogParameters.environmentalEnd() < VoxyRenderSystem.getVanillaRenderDistance();
        if (fogCoversAllRendering) {
            return;//mirrors the GL "fog covers everything -> skip blit" branch
        }
        int mcColorFormat = VkFrameHost.vkFormat(rt.mcColour);
        int mcDepthFormat = VkFrameHost.vkFormat(rt.mcDepth);
        this.ensureCompositePipeline(mcColorFormat, mcDepthFormat);
        var cmd = this.ctx.cmd();

        {//composite params UBO
            long ptr = this.uploadStream.upload(this.compositeParams, 0, 256);
            this.scratchA.set(viewport.MVP).invert().getToAddress(ptr); ptr += 64;
            this.scratchA.set(viewport.vanillaProjection).mul(viewport.modelView).getToAddress(ptr); ptr += 64;
            //endParams (vec4: invEndFogDelta, startDelta, clampedEnd, 0) + fog
            // colour (vec4). Default all-zero unless environmental fog is active.
            float e0 = 0, e1 = 0, e2 = 0, f0 = 0, f1 = 0, f2 = 0, f3 = 0;
            if (this.fogMode.hasFog && viewport.fogParameters != null) {
                float start = viewport.fogParameters.environmentalStart();
                float endF = viewport.fogParameters.environmentalEnd();
                if (Math.abs(endF - start) > 1) {
                    float invEndFogDelta = 1f / (endF - start);
                    float endDistance = Math.max(VoxyRenderSystem.getVanillaRenderDistance(), 20 * 16) * (float) Math.sqrt(3);
                    float startDelta = -start * invEndFogDelta;
                    e0 = invEndFogDelta;
                    e1 = startDelta;
                    e2 = Math.clamp(endDistance * invEndFogDelta + startDelta, 0, 1);
                    f0 = viewport.fogParameters.red();
                    f1 = viewport.fogParameters.green();
                    f2 = viewport.fogParameters.blue();
                    f3 = viewport.fogParameters.alpha();
                }
            }
            MemoryUtil.memPutFloat(ptr, e0);
            MemoryUtil.memPutFloat(ptr + 4, e1);
            MemoryUtil.memPutFloat(ptr + 8, e2);
            MemoryUtil.memPutFloat(ptr + 12, 0f);
            ptr += 16;
            MemoryUtil.memPutFloat(ptr, f0);
            MemoryUtil.memPutFloat(ptr + 4, f1);
            MemoryUtil.memPutFloat(ptr + 8, f2);
            MemoryUtil.memPutFloat(ptr + 12, f3);
            ptr += 16;
            writeFadeParams(ptr, this.fogMode.hasFade);
            this.uploadStream.commit();
        }

        //SSAO output colour (with translucents composited on top) -> sampled
        viewport.colourSSAO.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        //(depth already SHADER_READ from the HiZ stage — offscreenToSampled)

        this.ctx.passes().begin(cmd, me.cortex.voxy.client.core.vk.VkRenderPasses.COMPOSITE,
                VkFrameHost.vkView(rt.mcColour), mcColorFormat,
                VkFrameHost.vkView(rt.mcDepth), mcDepthFormat,
                rt.mcWidth, rt.mcHeight,
                0f, 0f, 0f, 0f, 1f, 0);
        this.composite.bind(cmd);
        VkCmd.setViewportScissor(cmd, rt.mcWidth, rt.mcHeight);
        try (var b = this.composite.binder()) {
            b.sampler(0, viewport.depthSampleView, this.depthSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .ubo(1, this.compositeParams)
                    .sampler(3, viewport.colourSSAO.view, this.colourSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .push(cmd);
        }
        vkCmdDraw(cmd, 4, 1, 0, 0);
        this.ctx.passes().end(cmd);
    }

    //fadeParams.x as the composite shader reads it: 0 is no fade, 1 measures the distance
    // in the horizontal plane, 2 in all three axes.
    private static final float FADE_OFF = 0, FADE_HORIZONTAL = 1;

    /**
     * Writes fadeParams (vec4: mode, -start*scale, scale, 0) at {@code ptr}, with the values
     * OpenGL's NormalRenderPipeline.finish sets. The shader lowers the alpha from 1 at start
     * to 0 at end, over the last 10% of Voxy's render distance, so the far edge of the LOD
     * fades into what Minecraft drew behind it. Neither point comes closer than Minecraft's
     * own render distance.
     */
    private static void writeFadeParams(long ptr, boolean hasFade) {
        float mode = FADE_OFF, offset = 0, scale = 0;
        if (hasFade) {
            //OpenGL subtracts sqrt(32*32) = 32 blocks for the horizontal mode.
            float voxyDistance = VoxyConfig.CONFIG.sectionRenderDistance * 16 * 32 - 32;
            float vanillaDistance = VoxyRenderSystem.getVanillaRenderDistance();
            float start = Math.max(vanillaDistance, voxyDistance * 0.9f);
            float end = Math.max(vanillaDistance, voxyDistance);
            //When Voxy reaches no farther than Minecraft, start equals end and the scale
            // would be infinite, which the shader turns into NaN. There is no room for a fade
            // then, so leave it off.
            if (end > start) {
                mode = FADE_HORIZONTAL;
                scale = 1.0f / (end - start);
                offset = -start * scale;
            }
        }
        MemoryUtil.memPutFloat(ptr, mode);
        MemoryUtil.memPutFloat(ptr + 4, offset);
        MemoryUtil.memPutFloat(ptr + 8, scale);
        MemoryUtil.memPutFloat(ptr + 12, 0f);
    }

    public void free() {
        if (this.depthSetup != null) this.depthSetup.free();
        if (this.depthCopy != null) this.depthCopy.free();
        if (this.faceDepthRing != null) {
            for (var img : this.faceDepthRing) img.free();
            this.faceDepthRing = null;
            this.faceDepthRingSampleViews = null;
        }
        if (this.faceMaskCounter != null) this.faceMaskCounter.free();
        if (this.composite != null) this.composite.free();
        //depthSampler/colourSampler come from VkImage2D.createSampler's
        // device-lifetime cache (shared across compositor/SSAO/terrain); never
        // destroy them per-object (double vkDestroySampler -> SIGSEGV on unload)
        this.compositeParams.free();
    }
}
