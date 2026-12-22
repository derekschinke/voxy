package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkViewJitter;

import static org.lwjgl.vulkan.VK10.*;

//Pure-VK viewport: the MDICViewport buffer set as VkBuffers, plus the
// offscreen render targets (colour + D32S8 depth-stencil), the depth-bound
// image (vanilla-coverage optimisation), and the HiZ pyramid.
public class VkViewport extends Viewport<VkViewport> {
    public static final int OPAQUE_DRAW_COUNT = 400_000;
    public static final int TRANSLUCENT_DRAW_COUNT = 100_000;
    public static final int TEMPORAL_DRAW_COUNT = 100_000;

    private final VkFrameCtx ctx;

    // Each eye keeps its own commands, but all eyes and capture batches share
    // one geometry heap. A recycled offset no longer names the original quads.
    private long drawRevision = -1;

    boolean hasCurrentDraws(VkSectionGeometryData geometry) {
        return this.drawRevision == geometry.revision();
    }

    void invalidateDraws() {
        this.drawRevision = -1;
    }

    void publishDraws(VkSectionGeometryData geometry) {
        this.drawRevision = geometry.revision();
    }

    final VkFixedDrawCounts fixedCounts = new VkFixedDrawCounts();
    public final VkBuffer drawCountCallBuffer;
    public final VkBuffer drawCallBuffer;
    public final VkBuffer positionScratchBuffer;
    public final VkBuffer indirectLookupBuffer;
    public final VkBuffer visibilityBuffer;

    //Offscreen targets, lazily (re)created on resize
    public VkImage2D colour;
    public VkImage2D depthStencil;
    private static final boolean REPORT_COMBINED_DEPTH_VIEW = Boolean.getBoolean("voxy.depthSampleCombinedView");
    public long depthSampleView;//DEPTH-aspect view of depthStencil for sampling
    public VkImage2D depthBound;
    public long depthBoundSampleView;
    //SSAO output colour: the compute pass reads `colour` and writes the AO-modulated
    // result (alpha sanitized to 1/0) here; translucents then draw onto it and the
    // compositor samples it — mirroring the GL colourTex/colourSSAOTex pair.
    public VkImage2D colourSSAO;
    //Copy of the opaque LOD depth, taken before the translucent passes (VkTerrainRenderer.copyOpaqueDepth). The
    // translucent pass that draws the faces behind a water surface writes the water depth into depthStencil first,
    // so it reads the opaque depth from here. Made on first use, see opaqueDepthCopy().
    private VkImage2D opaqueDepthCopy;
    public final VkHiZ hiZ;
    final VkViewJitter jitter;
    //How much VkRenderCore.stretchClearAirFog stretched the clear-air fog in fogParameters
    // this frame; 1 means no stretch, which is the value in every fog except clear air.
    // fogParameters already hold the stretched distances, the same ones loaded chunks use, so
    // the compositor stretches only its cap distance with this.
    public float fogStretch = 1.0f;

    public VkViewport(VkFrameCtx ctx, RenderProperties properties, int maxSectionCount) {
        super(properties);
        this.ctx = ctx;
        this.drawCountCallBuffer = new VkBuffer(ctx, 1024).zero();
        this.drawCallBuffer = new VkBuffer(ctx, 5L * 4 * (OPAQUE_DRAW_COUNT + TRANSLUCENT_DRAW_COUNT + TEMPORAL_DRAW_COUNT)).zero();
        this.positionScratchBuffer = new VkBuffer(ctx, 8L * 400000).zero();
        this.indirectLookupBuffer = new VkBuffer(ctx, HierarchicalOcclusionTraverser.MAX_QUEUE_SIZE * 4L + 4).zero();
        this.visibilityBuffer = new VkBuffer(ctx, maxSectionCount * 4L).zero();
        this.jitter = new VkViewJitter(ctx);
        this.hiZ = new VkHiZ(ctx, properties);
        ctx.flushImmediate();
    }

    public VkViewport setFogStretch(float fogStretch) {
        this.fogStretch = fogStretch;
        return this;
    }

    @Override
    protected boolean useGlViewportHelpers() {
        return false;
    }

    protected VkImage2D createTarget(int format, int usage, int aspect) {
        return new VkImage2D(this.ctx, this.width, this.height, 1, format, usage, aspect, false);
    }

    /** (Re)creates the offscreen targets on size change; true if recreated. */
    public boolean ensureTargets() {
        if (this.width <= 0 || this.height <= 0) return false;
        if (this.colour != null && this.colour.width == this.width && this.colour.height == this.height) return false;
        // Keep the current viewport intact until all attachments and views exist.
        VkImage2D colour = null, colourSSAO = null, depthStencil = null, depthBound = null;
        long depthSampleView;
        try {
            colour = createTarget(VK_FORMAT_R8G8B8A8_UNORM,
                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_IMAGE_ASPECT_COLOR_BIT);
            colourSSAO = createTarget(VK_FORMAT_R8G8B8A8_UNORM,
                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT
                            //-Dvoxy.debugFluidMarker=true copies one texel of this image back.
                            | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                    VK_IMAGE_ASPECT_COLOR_BIT);
            depthStencil = createTarget(VK_FORMAT_D32_SFLOAT_S8_UINT,
                    VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT);
            //Mesa's Intel driver segfaults on a render pass whose depth attachment is a
            // mutable-format D32_SFLOAT_S8_UINT image, so the image keeps its single format.
            //The view the shaders sample names the depth aspect only. Vulkan does not allow a
            // sampled view of a depth/stencil image to name both aspects
            // (VUID-VkDescriptorImageInfo-imageView-01976), and what a driver returns for
            // such a view is undefined. A view of one aspect keeps the image's format, so it
            // needs no mutable-format image.
            depthSampleView = depthStencil.createAspectView(VK_IMAGE_ASPECT_DEPTH_BIT);
            depthBound = createTarget(VK_FORMAT_D32_SFLOAT,
                    VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK_IMAGE_ASPECT_DEPTH_BIT);
        } catch (RuntimeException | Error failure) {
            if (colour != null) colour.free();
            if (colourSSAO != null) colourSSAO.free();
            if (depthStencil != null) depthStencil.free();
            if (depthBound != null) depthBound.free();
            // Restore the size as well as the images. A caller may ask for the
            // lazy opaque depth copy while recovering from a failed resize.
            if (this.colour != null) setScreenSize(this.colour.width, this.colour.height);
            throw failure;
        }
        this.releaseTargets();
        this.colour = colour;
        this.colourSSAO = colourSSAO;
        this.depthStencil = depthStencil;
        this.depthSampleView = depthSampleView;
        this.depthBound = depthBound;
        this.depthBoundSampleView = depthBound.view;
        if (REPORT_COMBINED_DEPTH_VIEW) {
            // Keep the old diagnostic flag useful without binding an invalid descriptor.
            me.cortex.voxy.common.Logger.warn("voxy.depthSampleCombinedView: Vulkan requires a single sampled aspect. "
                    + this.width + "x" + this.height + " D32_SFLOAT_S8_UINT attachment uses depth and stencil, "
                    + "sampled view uses only depth. Distinct views=" + (depthSampleView != depthStencil.view));
        }
        return true;
    }

    /**
     * The copy of the opaque LOD depth, one float per pixel, the size of the targets. It is made on first use, so a
     * frame that never draws faces behind water costs no memory, and made again after a resize.
     */
    public VkImage2D opaqueDepthCopy() {
        if (this.opaqueDepthCopy == null) {
            this.opaqueDepthCopy = createTarget(VK_FORMAT_R32_SFLOAT,
                    VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_IMAGE_ASPECT_COLOR_BIT);
        }
        return this.opaqueDepthCopy;
    }

    private void freeOpaqueDepthCopy() {
        if (this.opaqueDepthCopy != null) {
            this.opaqueDepthCopy.free();
            this.opaqueDepthCopy = null;
        }
    }

    private void releaseTargets() {
        if (this.colour != null) {
            this.colour.free();
            this.colourSSAO.free();
            this.depthStencil.free();
            this.depthBound.free();
        }
        this.freeOpaqueDepthCopy();
    }

    @Override
    protected void delete0() {
        super.delete0();
        this.releaseTargets();
        this.jitter.free();
        this.hiZ.free();
        this.visibilityBuffer.free();
        this.indirectLookupBuffer.free();
        this.drawCountCallBuffer.free();
        this.drawCallBuffer.free();
        this.positionScratchBuffer.free();
    }

    @Override
    public VkBuffer getDeviceRenderList() {
        return this.indirectLookupBuffer;
    }

    @Override
    public GlBuffer getRenderList() {
        throw new UnsupportedOperationException("A Vulkan viewport has no OpenGL render list. Use getDeviceRenderList().");
    }
}
