package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.core.TerrainShadowMap;
import me.cortex.voxy.client.core.rendering.bounding.ColumnStreamedBoundStore;
import me.cortex.voxy.client.core.vk.VkRenderPasses;
import com.mojang.blaze3d.pipeline.RenderTarget;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.DimensionFog;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.ViewportSelector;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.model.bakery.IAtlasTextureReader;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.util.AbstractDownloadStream;
import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.MinecraftVkHostAdapter;
import me.cortex.voxy.client.core.vk.VkAtlasTextureReader;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkCaptureBudget;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.client.core.vk.VulkanBackend;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.fog.FogData;

import java.util.Arrays;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Deque;

import static org.lwjgl.vulkan.VK10.*;

//The pure-Vulkan render core: constructed instead of the GL pipeline when MC
// itself runs on Vulkan. Owns every GPU-facing subsystem (streams, geometry,
// models, traversal, terrain renderer, compositor) on MC's adopted device, and
// shares the CPU-side services (node manager, mesh generation, model bakery,
// render-distance tracking) with the GL path.
//
// Compatible packs consume Voxy's terrain before deferred shading. Other packs
// use the late composite. Without Iris, draw before classic transparency.
public class VkRenderCore {
    private final WorldEngine worldIn;
    private static final java.util.concurrent.atomic.AtomicInteger FRAME_LOGS = new java.util.concurrent.atomic.AtomicInteger(3);

    private final VkFrameCtx frameCtx;
    private final VkUploadStream uploadStream;
    private final VkDownloadStream downloadStream;

    private final RenderProperties properties;
    private final VkModelStore modelStore;
    private final ModelBakerySubsystem modelService;
    private final RenderGenerationService renderGen;
    private final VkSectionGeometryData geometryData;
    private final AsyncNodeManager nodeManager;
    private final VkNodeCleaner nodeCleaner;
    private final VkTraversal traversal;
    private final VkTerrainRenderer terrainRenderer;
    private final TerrainShadowMap terrainShadows;
    private final VkCompositor compositor;
    private final VkIrisTerrain irisTerrain;
    private final VkSSAO ssao;
    private final VkBoundRenderer boundRenderer;
    private final StreamedBoundStore visibleSectionStream;
    private ColumnStreamedBoundStore captureBounds;
    private boolean warnedCaptureLimit;
    private final VkGpuTimer gpuTimer;
    private boolean shutDown = false;
    private final RenderDistanceTracker renderDistanceTracker;
    private final ViewportSelector<VkViewport> viewportSelector;
    //The stretch stretchClearAirFog applied to this frame's fog; 1 when it applied none.
    private float clearAirFogStretch = 1.0f;

    public VkRenderCore(WorldEngine world, ServiceManager sm) {
        world.acquireRef();
        Logger.info("Creating Voxy pure-Vulkan render core");
        Deque<Runnable> cpuRollback = new ArrayDeque<>();
        Deque<Runnable> gpuRollback = new ArrayDeque<>();
        VkFrameCtx initializationContext = null;
        boolean callbacksInstalled = false;
        try {
            this.worldIn = world;
            var host = MinecraftVkHost.get();
            if (host == null) throw new IllegalStateException("No Minecraft Vulkan host adapter registered");
            var vctx = VulkanBackend.context();//adopts MC's device
            this.frameCtx = new VkFrameCtx(vctx);
            initializationContext = this.frameCtx;
            gpuRollback.addFirst(() -> { this.frameCtx.passes().free(); this.frameCtx.free(); });

            //Install the VK streams BEFORE any shared class touches the singletons
            this.uploadStream = new VkUploadStream(this.frameCtx, 1 << 26);//64 mb, same as GL
            gpuRollback.addFirst(this.uploadStream::free);
            this.downloadStream = new VkDownloadStream(this.frameCtx, 1 << 25);//32 mb, same as GL
            gpuRollback.addFirst(this.downloadStream::free);
            AbstractUploadStream.setInstance(this.uploadStream);
            AbstractDownloadStream.setInstance(this.downloadStream);

            this.properties = RenderProperties.getRenderProperties();

            //Install the VK atlas readback BEFORE the model bakery reads the block atlas
            // (its constructor does a synchronous GPU->CPU copy)
            IAtlasTextureReader.setInstance(
                    new VkAtlasTextureReader(this.frameCtx));

            this.modelStore = new VkModelStore(this.frameCtx, this.uploadStream);
            Runnable releaseModelStore = this.modelStore::free;
            gpuRollback.addFirst(releaseModelStore);
            this.modelService = new ModelBakerySubsystem(world.getMapper(), this.modelStore);
            //Ownership transfers to the bakery after its constructor succeeds.
            gpuRollback.remove(releaseModelStore);
            gpuRollback.addFirst(this.modelService::shutdown);
            if (me.cortex.voxy.client.core.util.IrisUtil.irisPipelineActive()) {
                this.modelService.factory.setCustomBlockStateMapping(
                        net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.getBlockStateIds());
            }
            this.renderGen = new RenderGenerationService(world, this.modelService, sm, false);
            cpuRollback.addFirst(this.renderGen::shutdown);

            this.geometryData = new VkSectionGeometryData(this.frameCtx, 1 << 20,
                    geometryCapacity(System.getProperty("voxy.geometryBufferSizeOverrideMB", ""), vctx.maxStorageBufferRange));
            gpuRollback.addFirst(this.geometryData::free);
            var nodeGpuOps = new VkNodeGpuOps(this.frameCtx, this.uploadStream);
            Runnable releaseNodeOps = nodeGpuOps::free;
            gpuRollback.addFirst(releaseNodeOps);
            this.nodeManager = new AsyncNodeManager(1 << 21, this.geometryData, this.renderGen,
                    nodeGpuOps);
            gpuRollback.remove(releaseNodeOps);
            cpuRollback.addFirst(this.nodeManager::stop);
            this.nodeCleaner = new VkNodeCleaner(this.frameCtx, this.uploadStream, this.downloadStream, this.nodeManager);
            gpuRollback.addFirst(this.nodeCleaner::free);
            this.traversal = new VkTraversal(this.frameCtx, this.uploadStream, this.downloadStream,
                    this.properties, this.nodeManager, this.nodeCleaner, this.renderGen);
            gpuRollback.addFirst(this.traversal::free);
            this.gpuTimer = new VkGpuTimer(this.frameCtx);
            gpuRollback.addFirst(this.gpuTimer::free);
            this.terrainShadows = new TerrainShadowMap(world);
            cpuRollback.addFirst(this.terrainShadows::close);
            this.terrainRenderer = new VkTerrainRenderer(terrainShadows, this.frameCtx, this.uploadStream, this.downloadStream,
                    this.properties, this.geometryData, this.modelStore, this.gpuTimer);
            gpuRollback.addFirst(this.terrainRenderer::free);
            this.compositor = new VkCompositor(this.frameCtx, this.uploadStream, this.properties,
                    VoxyConfig.CONFIG.getFogMode());
            gpuRollback.addFirst(this.compositor::free);
            this.irisTerrain = new VkIrisTerrain(this.frameCtx, this.properties);
            gpuRollback.addFirst(this.irisTerrain::free);
            this.ssao = new VkSSAO(this.frameCtx, this.uploadStream, this.properties, VoxyConfig.CONFIG.getSSAOMode());
            gpuRollback.addFirst(this.ssao::free);
            //Depth-bound culling: Sodium's visibility mixins feed the store; the bound
            // renderer rasters visible-chunk AABBs into the depth-bound image so the
            // terrain shaders can discard LOD fragments vanilla terrain will cover.
            this.visibleSectionStream = new StreamedBoundStore(
                    size -> new VkBuffer(this.frameCtx, size));
            gpuRollback.addFirst(this.visibleSectionStream::free);
            this.boundRenderer = new VkBoundRenderer(this.frameCtx, this.uploadStream, this.properties);
            gpuRollback.addFirst(this.boundRenderer::free);

            callbacksInstalled = true;
            world.setDirtyCallback((section, flags, neighbors) -> {
                this.terrainShadows.invalidate(section.key);
                this.nodeManager.worldEvent(section, flags, neighbors);
            });
            Arrays.stream(world.getMapper().getBiomeEntries()).forEach(this.modelService::addBiome);
            world.getMapper().setBiomeCallback(this.modelService::addBiome);
            this.nodeManager.start();

            this.viewportSelector = new ViewportSelector<>(() ->
                    new VkViewport(this.frameCtx, this.properties, this.geometryData.getMaxSectionCount()));
            gpuRollback.addFirst(this.viewportSelector::free);

            int minSec = Minecraft.getInstance().level.getMinSectionY() >> 5;
            int maxSec = (Minecraft.getInstance().level.getMaxSectionY() - 1) >> 5;
            this.renderDistanceTracker = new RenderDistanceTracker(40, minSec, maxSec,
                    this.nodeManager::addTopLevel, this.nodeManager::removeTopLevel);
            this.setRenderDistance(VoxyConfig.CONFIG.renderSections());

            this.frameCtx.flushImmediate();
            Logger.info("Voxy pure-Vulkan render core created with " + this.geometryData.getMaxCapacity() + " geometry capacity");
        } catch (RuntimeException | Error e) {
            if (callbacksInstalled) {
                world.setDirtyCallback(null);
                world.getMapper().setBiomeCallback(null);
                world.getMapper().setStateCallback(null);
            }
            //Some stop methods also free GPU objects. Complete initialization
            //commands first, then stop producers before destroying consumers.
            if (initializationContext != null) {
                try { initializationContext.waitIdleRetireAll(); }
                catch (RuntimeException | Error cleanupFailure) { e.addSuppressed(cleanupFailure); }
            }
            rollback(cpuRollback, e);
            rollback(gpuRollback, e);
            AbstractUploadStream.clearInstance();
            AbstractDownloadStream.clearInstance();
            IAtlasTextureReader.clearInstance();
            world.releaseRef();
            throw e;
        }
    }

    private static void rollback(Deque<Runnable> actions, Throwable failure) {
        while (!actions.isEmpty()) {
            try { actions.removeFirst().run(); }
            catch (RuntimeException | Error cleanupFailure) { failure.addSuppressed(cleanupFailure); }
        }
    }

    static long geometryCapacity(String override, long maxStorageBufferRange) {
        // Both the terrain and upload shaders bind the entire allocation as one storage buffer.
        // The draw command also has a signed 32-bit vertex offset (four vertices per 8-byte quad).
        long maxMiB = Math.min(4095L, maxStorageBufferRange >>> 20);
        if (maxMiB < 128) throw new IllegalStateException("Vulkan storage buffer range below 128 MiB");
        long requested = 2048;
        if (!override.isBlank()) {
            try {
                requested = Long.parseLong(override.trim());
                if (requested <= 0) throw new NumberFormatException("Expected positive MiB");
            } catch (NumberFormatException invalid) {
                Logger.warn("Invalid voxy.geometryBufferSizeOverrideMB '" + override + "', using the Vulkan default", invalid);
                requested = 2048;
            }
        }
        long capacity = Math.min(maxMiB, Math.max(256, requested));
        if (capacity != requested) {
            Logger.warn("Vulkan geometry capacity adjusted from " + requested + " to " + capacity
                    + " MiB for the device's storage range and the renderer's allocation limits");
        }
        return capacity << 20;
    }

    //Renders one Voxy frame into MC's frame command buffer. Called from the
    // render hook after Minecraft or Iris finishes the world pass, on the render thread.
    //
    //matrices are Sodium's per-frame ChunkRenderMatrices — the exact
    // projection+modelView MC/Sodium just drew the terrain with, INCLUDING
    // per-frame view bobbing/nausea/portal warps. They must be used instead of
    // the raw cameraRenderState matrices: computeProjectionMat extracts the
    // bob delta as rawMCProj^-1 x base, which collapses to identity if base IS
    // rawMCProj, and viewRotationMatrix is rotation-only — both of which made
    // the LODs bounce relative to vanilla terrain while walking.
    public void renderFrame(RenderTarget target, MinecraftVkHostAdapter adapter, ChunkRenderMatrices matrices,
                            double camX, double camY, double camZ) {
        this.renderFrame(target, adapter, matrices, camX, camY, camZ, VkFaceMask.NONE);
    }

    //-Dvoxy.debugFaceIndex=1 forces the face-mask branch on, with the current frame's
    //depth bound as both earlier faces. Nothing should be hidden then (the earlier faces
    //are this one), so the LOD draws over the vanilla terrain everywhere: a frame that
    //changes that way proves the push constant and the two extra bindings reach the
    //shader. Off by default.
    //-Dvoxy.debugFaceMask=true also forces the index, so one switch turns the whole
    //debug path on: masked branch, shifted earlier faces (see VkCompositor), counter.
    private static final int DEBUG_FACE_INDEX = Integer.getInteger("voxy.debugFaceIndex",
            Boolean.getBoolean("voxy.debugFaceMask") ? 1 : 0);
    private static final java.util.concurrent.atomic.AtomicInteger FACE_MASK_LOGS = new java.util.concurrent.atomic.AtomicInteger(2);

    /**
     * Entry point for a caller that draws the LOD once per planet face (Cubism).
     *
     * <p>Pass {@link VkFaceMask#NONE} for the normal single-pass frame: the picture is
     * exactly the same as before face masking existed. With a face index of 1 or more,
     * the setup pass masks only the pixels that a face drawn earlier hides, and the
     * depth images the caller passes in must stay in Minecraft's own layout (GENERAL).
     *
     * <p>Voxy does not drive the loop itself: the caller owns the per-face depth target
     * it renders into and the faces it has finished, see {@link #depthTarget()}.
     */
    /**
     * Face-mask entry point for a caller that draws the LOD once per planet face.
     *
     * <p>The caller passes only a face index. Voxy keeps its own two depth images, copies
     * the face's depth into them itself and feeds them to the next face, so the caller
     * needs no depth view of its own. Passing 0 is the normal single-pass frame.
     */
    public void renderFrame(RenderTarget target, MinecraftVkHostAdapter adapter, ChunkRenderMatrices matrices,
                            double camX, double camY, double camZ, int faceIndex) {
        this.renderFrame(target, adapter, matrices, camX, camY, camZ, new VkFaceMask(faceIndex, null, null));
    }

    public void renderFrame(RenderTarget target, MinecraftVkHostAdapter adapter, ChunkRenderMatrices matrices,
                            double camX, double camY, double camZ, VkFaceMask faceMask) {
        renderFrame(target, adapter, matrices, camX, camY, camZ, faceMask, null);
    }

    public boolean prepareIris(VkIrisTerrain.Targets targets, RenderTarget target) {
        return irisTerrain.prepare(targets, target.width, target.height, viewportSelector.getViewport(), terrainRenderer);
    }

    public void renderBeforeDeferred(RenderTarget target, MinecraftVkHostAdapter adapter, ChunkRenderMatrices matrices,
                                     double camX, double camY, double camZ, VkIrisTerrain.Targets targets) {
        renderFrame(target, adapter, matrices, camX, camY, camZ, VkFaceMask.NONE, targets);
    }

    private void renderFrame(RenderTarget target, MinecraftVkHostAdapter adapter, ChunkRenderMatrices matrices,
                             double camX, double camY, double camZ, VkFaceMask faceMask, VkIrisTerrain.Targets targets) {
        var frameCmd = adapter.frameCommandBuffer();
        if (frameCmd == null) {
            Logger.warn("Voxy VK: no frame command buffer at hook point, skipping frame");
            return;
        }
        var crs = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        if (crs == null || !crs.initialized) return;

        me.cortex.voxy.client.core.vk.VkStats.frame(this.frameCtx.vk().physicalDevice, this.frameCtx.vk().device);
        if (FRAME_LOGS.getAndDecrement() > 0) {
            me.cortex.voxy.common.Logger.info("Voxy VK frame cmd=0x" + Long.toHexString(frameCmd.address()));
        }
        boolean capture = VoxyClient.isFrexActive();
        var budget = capture ? new VkCaptureBudget() : null;
        if (!this.frameCtx.flushImmediateAtFrameStart(budget)) {
            warnIncompleteCapture("a Voxy GPU submission is still in flight");
            return;
        }
        if (me.cortex.voxy.commonImpl.VoxyCommon.IS_MINE_IN_ABYSS) {//same camera trickery as the GL setupViewport
            int sector = (((int) Math.floor(camX) >> 4) + 512) >> 10;
            camX -= sector << 14;//10+4
            camY += (16 + (256 - 32 - sector * 30)) * 16;
        }

        var viewport = this.viewportSelector.getViewport();
        float far = targets == null ? 48000 : me.cortex.voxy.client.iris.VulkanVoxyFrame.farPlane();
        var voxyProjection = VoxyRenderSystem.computeProjectionMat(this.properties, matrices.projection(),
                VoxyRenderSystem.getNearPlane(), far);
        var fog = crs.fogData == null ? null : new FogParameters(
                crs.fogData.color.x, crs.fogData.color.y, crs.fogData.color.z, crs.fogData.color.w,
                crs.fogData.environmentalStart, crs.fogData.environmentalEnd,
                crs.fogData.renderDistanceStart, crs.fogData.renderDistanceEnd);
        viewport.setVanillaProjection(matrices.projection())
                .setProjection(voxyProjection, VoxyRenderSystem.getNearPlane(), far)
                .setModelView(matrices.modelView())//setModelView copies into the viewport's own matrix
                .setCamera(camX, camY, camZ)
                .setScreenSize(targets == null ? target.width : viewport.width, targets == null ? target.height : viewport.height)
                .setFogParameters(fog)
                .setFogStretch(this.clearAirFogStretch)
                .update();
        viewport.frameId++;
        if (viewport.width <= 0 || viewport.height <= 0) return;
        viewport.ensureTargets();
        if (capture && captureBounds == null) {
            captureBounds = new ColumnStreamedBoundStore(size -> new VkBuffer(frameCtx, size));
        } else if (!capture && captureBounds != null) {
            captureBounds.free();
            captureBounds = null;
            warnedCaptureLimit = false;
        }
        boolean prepared = false;
        boolean viewPrepared = false;
        // Retire prior counts before consuming the previous opaque command list.
        // This poll never waits for a host submit that is still open.
        downloadStream.tick();
        if (!capture) frameCtx.pollRetired();
        if (capture) {
            if (frameCtx.canPrepareCapture(budget) && budget.drainColumns(() ->
                    renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ))) {
                // Use the same view offset in every capture traversal and draw,
                // even when a late timeout forces the normal rendering path.
                this.terrainRenderer.prepareView(viewport, targets != null);
                viewPrepared = true;
                prepared = prepareCapture(viewport, budget);
            } else {
                warnIncompleteCapture(budget.remainingNanos() == 0 ? budget.limit()
                        : "the previous host submission is still open");
            }
            // On GPU timeout, leave staging and callbacks with the submission.
            // A later frame polls its fence before touching any of these resources.
            if (frameCtx.capturePending()) return;
        }

        this.frameCtx.beginFrame(frameCmd);
        try {
            this.gpuTimer.beginFrame();
            if (!viewPrepared) this.terrainRenderer.prepareView(viewport, targets != null);

            var rt = new VkCompositor.VkViewportRT(viewport,
                    target.getColorTextureView(), target.getDepthTextureView(), target.width, target.height);

            //1. copy MC depth in + stencil mask (also clears the offscreen targets)
            var mask = faceMask;
            if (DEBUG_FACE_INDEX > 0) {
                mask = new VkFaceMask(DEBUG_FACE_INDEX, null, null);
            }
            if (mask.faceIndex() > 0 && FACE_MASK_LOGS.getAndDecrement() > 0) {
                me.cortex.voxy.common.Logger.info("Voxy VK face mask: index=" + mask.faceIndex()
                        + " two earlier face depths bound, binding 0 is the current depth");
            }
            this.compositor.setupDepthStencil(rt, mask);

            //1.5 raster the vanilla-visible chunk bounds into the depth-bound image
            // (sampled by the terrain draws below to cull LOD fragments behind vanilla)
            if (!prepared) this.boundRenderer.render(viewport, capture ? captureBounds : visibleSectionStream);

            // Another eye may have replaced the shared geometry since this
            // viewport last rendered. Only replay commands with matching offsets.
            var drawTargets = this.irisTerrain.drawTargets(targets);
            boolean replayOpaque = viewport.hasCurrentDraws(this.geometryData);
            if (replayOpaque) this.terrainRenderer.renderOpaque(viewport, drawTargets);

            if (!prepared) {
                this.compositor.offscreenToSampled(viewport);
                viewport.hiZ.buildMipChain(viewport.depthSampleView, viewport.width, viewport.height);
                viewport.hiZ.pollReferenceCheck(this.downloadStream);
                this.compositor.offscreenToAttachment(viewport);
                traverse(viewport);
                this.terrainRenderer.buildDrawCalls(viewport);
                // The temporal slice omits sections visible last frame. If we
                // skipped the previous list, draw all current opaque commands.
                if (replayOpaque) this.terrainRenderer.renderTemporal(viewport, drawTargets);
                else this.terrainRenderer.renderOpaque(viewport, drawTargets);
            }
            if (targets == null) {
                this.ssao.compute(viewport, rt);
            } else {
                this.compositor.offscreenToSampled(viewport);
                this.irisTerrain.captureOpaque(viewport);
                this.compositor.offscreenToAttachment(viewport);
            }
            this.terrainRenderer.renderTranslucent(viewport, drawTargets);
            //Flat ocean pass: last write to the SSAO colour image, the one the composite samples.
            //Called here so no early return inside a pass can skip it.
            if (targets == null) this.terrainRenderer.renderFlatWaterFinal(viewport);

            //6. composite into MC's frame
            this.compositor.offscreenToSampled(viewport);
            if (targets != null) {
                irisTerrain.publish(viewport, targets);
                if (targets.writeVanillaDepth(target.width, target.height, viewport)) {
                    this.compositor.writePackDepth(rt);
                }
            } else {
                this.compositor.composite(rt, this.terrainRenderer.hasPackLighting());
            }

            //6.5 face masking: hand this face's depth to the next face, and report how
            //many fragments the mask threw away. Nothing runs when the index is 0.
            if (mask.faceIndex() > 0) {
                this.compositor.captureFaceDepth(rt);
            }
            this.compositor.pollFaceMaskCount(this.downloadStream, mask.faceIndex() > 0);

            //7. dynamic CPU work (uploads recycled, model baking, render distance tracking)
            if (!capture || budget.remainingNanos() != 0) {
                this.renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ);
                this.modelService.tick(capture ? () -> budget.remainingNanos() != 0 : null);
            }
            // The model service commits texture and buffer copies above. Attach
            // their staging allocations to this host fence, before endFrame().
            this.uploadStream.tick();
            me.cortex.voxy.client.core.rendering.building.VoxyDebugFluidStats.tick();

            //8. Minecraft's encoder records a full barrier after each of its own render passes,
            // clears and copies, and none before one, so nothing orders Voxy's writes before
            // Minecraft's next pass on the same colour and depth images. Make every write Voxy
            // recorded this frame (the composite's attachment writes, shader writes, copies)
            // finish and become visible before any later command. This also runs when the
            // composite skipped itself because fog covers everything.
            this.frameCtx.barrier(
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                            | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            this.gpuTimer.endFrame();
        } finally {
            this.frameCtx.endFrame();
            this.frameCtx.pollRetired();
        }
        irisTerrain.recorded(targets == null ? me.cortex.voxy.client.core.util.IrisUtil.terrainPatchPipeline() : null,
                targets != null);
        me.cortex.voxy.client.core.VoxyTerrainRendering.onFrameRecorded();
    }

    private void traverse(VkViewport viewport) {
        // CPU meshes can already reference a model whose upload was deferred.
        // Continue traversing resident geometry until the model queue catches up.
        if (!this.modelService.hasDeferredUploads()) {
            this.nodeManager.tick(this.traversal.getNodeBuffer(), this.nodeCleaner);
        }
        this.nodeCleaner.tick(this.traversal.getNodeBuffer());
        this.traversal.doTraversal(viewport);
    }

    // Run before adopting Minecraft's recording buffer. Only Voxy-owned images and buffers
    // participate. The empty depth conservatively includes terrain behind Minecraft geometry.
    private boolean prepareCapture(VkViewport viewport, VkCaptureBudget budget) {
        var cmd = frameCtx.cmd();
        compositor.offscreenToAttachment(viewport);
        frameCtx.passes().begin(cmd, VkRenderPasses.DEPTH_CLEAR, 0, VK_FORMAT_UNDEFINED,
                viewport.depthStencil.view, viewport.depthStencil.format, viewport.width, viewport.height,
                0, 0, 0, 0, properties.clearDepth(), 1);
        frameCtx.passes().end(cmd);
        compositor.offscreenToSampled(viewport);
        viewport.hiZ.buildMipChain(viewport.depthSampleView, viewport.width, viewport.height);
        viewport.hiZ.pollReferenceCheck(downloadStream);
        boundRenderer.render(viewport, captureBounds);

        // Keep the depth image sampleable until command generation. A timeout
        // during traversal then leaves it in the same state as a normal frame.
        while (budget.nextBatch(() -> renderGen.hasPendingWork() && modelService.areQueuesEmpty())) {
            modelService.tick(() -> budget.remainingNanos() != 0);
            if (budget.remainingNanos() == 0) break;
            viewport.invalidateDraws();
            traverse(viewport);
            if (!finishCaptureBatch(budget)) {
                warnIncompleteCapture("the traversal fence exceeded the capture deadline");
                return false;
            }
            budget.afterCallbacks(renderGen.hasPendingWork() || nodeManager.hasWork() || modelService.hasCaptureWork());
        }
        if (budget.remainingNanos() == 0) {
            // A model upload or initial depth pass can already have been recorded.
            // Submit it without waiting, and never reuse invalidated draw offsets.
            finishCaptureBatch(budget);
            warnIncompleteCapture(budget.limit());
            return false;
        }
        if (!budget.settled()) {
            warnIncompleteCapture(budget.limit() + " (nodes=" + nodeManager.hasWork()
                    + ", meshes pending=" + renderGen.hasPendingWork()
                    + ", models=" + modelService.getProcessingCount() + ")");
        }

        // Updating geometry invalidates last frame's offsets. Obtain the current
        // draw counts on MoltenVK before issuing any terrain draws.
        compositor.offscreenToAttachment(viewport);
        terrainRenderer.buildDrawCalls(viewport);
        compositor.offscreenToSampled(viewport);
        if (!finishCaptureBatch(budget)) {
            warnIncompleteCapture("the draw-count fence exceeded the capture deadline");
            return false;
        }
        if (budget.remainingNanos() == 0) warnIncompleteCapture(budget.limit());
        else if (renderGen.hasPendingWork() || nodeManager.hasWork() || modelService.hasCaptureWork())
            warnIncompleteCapture("more terrain arrived while the draw list was being built");
        return true;
    }

    private boolean finishCaptureBatch(VkCaptureBudget budget) {
        uploadStream.tick();
        downloadStream.tick();
        return frameCtx.finishCaptureBatch(budget);
    }

    private void warnIncompleteCapture(String reason) {
        if (!warnedCaptureLimit) {
            warnedCaptureLimit = true;
            Logger.warn("Voxy Flawless Frames capture may omit pending terrain because " + reason);
        }
    }

    /**
     * Stretches Minecraft's thin clear-air fog over Voxy's distance, in place, and remembers the
     * stretch for the composite. In any other fog it changes nothing. MixinFogRenderer calls this
     * once a frame, when Minecraft has set up its fog and before anything reads it, so loaded
     * chunks, entities, particles and the LOD all get the stretched fog and the haze runs on across
     * the loaded edge without a step. The composite must not stretch the distances again.
     *
     * <p>The stretch is Voxy's distance divided by Minecraft's, never below 1. Minecraft's clear-air
     * fog distances do not depend on its render distance: they come from the dimension (in the
     * overworld the fog starts at 0 and ends at 1024 blocks; rain moves the start to -160 and the
     * end to 768). Voxy draws many times farther than Minecraft, and with that fog the far LOD, the
     * sea most of all, faded toward the sky colour. Stretched, the fog curve covers Voxy's distance:
     * the LOD edge gets the clear-air fog that Minecraft gives the edge of its own render distance.
     *
     * <p>Water, lava, powder snow, blindness and darkness fog stay as Minecraft set them, and so
     * does thick clear-air fog, so the LOD stays hidden there as on OpenGL. The sky and the clouds
     * read only Minecraft's sky and cloud fog distances, which this leaves alone.
     *
     * @param fog      the fog Minecraft returns from FogRenderer.setupFog this frame
     * @param clearAir true when the current dimension and fog mode allow stretching clear-air fog
     */
    public void stretchClearAirFog(FogData fog, boolean clearAir) {
        this.clearAirFogStretch = DimensionFog.stretchClearAir(fog, clearAir);
    }

    /**
     * Voxy's own depth-stencil target for the face being drawn. A caller that renders
     * the LOD per planet face copies a finished face's depth from here and passes it
     * back through {@link VkFaceMask} on the next face.
     */
    public me.cortex.voxy.client.core.vk.VkImage2D depthTarget() {
        return this.viewportSelector.getViewport().depthStencil;
    }

    public void setRenderDistance(float renderDistance) {
        this.renderDistanceTracker.setRenderDistance((int) Math.ceil(renderDistance + 1));
    }

    public boolean usesPackTargets(Object pipeline) {
        return irisTerrain.usesPackTargets(pipeline);
    }

    public void addDebugInfo(List<String> debug) {
        debug.add("VK host mode: " + VulkanBackend.statusLine());
        debug.add("VK output: " + irisTerrain.output());
        debug.add("VkBuf [#/Mb]: [" + VkBuffer.getCount() + "/"
                + (VkBuffer.getTotalSize() / 1_000_000) + "]");
        this.modelService.addDebugData(debug);
        this.renderGen.addDebugData(debug);
        this.nodeManager.addDebug(debug);
        this.ssao.addDebugInfo(debug);
        if (RenderStatistics.enabled) {
            RenderStatistics.addDebug(debug);
            debug.add(this.gpuTimer.debug());
        }
    }

    public void shutdown() {
        if (this.shutDown) {
            //Idempotent: a second teardown would double-free / re-idle the device
            return;
        }
        this.shutDown = true;
        Logger.info("Shutting down Voxy pure-Vulkan render core");

        //CPU-only stop first: detach world callbacks and join the node/gen worker
        // threads (both produce CPU data only — GPU upload happens on the render
        // thread), so nothing can enqueue more work while we tear down. The model
        // bakery is NOT stopped here — its shutdown() frees GPU resources
        // (VkModelStore), so it must run AFTER the device is idle.
        //nodeManager.stop() also frees the node GPU pipelines while the frame Minecraft
        // submitted last may still use them; VkShaderPipeline.free only queues their
        // destroy, and frameCtx.free() below runs it after the device is idle.
        try {
            this.worldIn.setDirtyCallback(null);
            this.terrainShadows.close();
            this.worldIn.getMapper().setBiomeCallback(null);
            this.worldIn.getMapper().setStateCallback(null);
            this.nodeManager.stop();
            this.renderGen.shutdown();
        } catch (Exception e) {
            Logger.error("Error stopping VK render core CPU services", e);
        }

        //Only touch the GPU if MC's adopted device is still alive. On full game
        // exit MC's VulkanDevice.close() (which clears the host) can run before
        // the level renderer closes; issuing vkDeviceWaitIdle / vkDestroy*
        // against a destroyed device is a use-after-free in the driver. If the
        // host is already gone the objects are unreachable anyway, so leaking
        // them is strictly safer than a native crash.
        boolean deviceAlive = MinecraftVkHost.get() != null;
        if (deviceAlive) {
            try {
                //Idle the device BEFORE destroying anything, so no destroy races
                // GPU work still referencing these objects
                //Discard readback callbacks as their CPU recipients are stopped.
                //This also drains the current frame before any source is freed.
                this.downloadStream.waitDiscard();
                //modelService.shutdown() joins the (CPU) baking thread and frees
                // the VkModelStore exactly once. It OWNS the store's lifetime —
                // VkRenderCore must not free modelStore itself (double
                // vkDestroySampler, observed NVIDIA SIGSEGV on world unload).
                cleanupComponent("model service", this.modelService::shutdown);
                cleanupComponent("bound renderer", this.boundRenderer::free);
                cleanupComponent("visible section stream", this.visibleSectionStream::free);
                if (captureBounds != null) cleanupComponent("capture columns", captureBounds::free);
                cleanupComponent("traversal", this.traversal::free);
                cleanupComponent("node cleaner", this.nodeCleaner::free);
                cleanupComponent("geometry data", this.geometryData::free);
                cleanupComponent("terrain renderer", this.terrainRenderer::free);
                cleanupComponent("GPU timer", this.gpuTimer::free);
                cleanupComponent("SSAO", this.ssao::free);
                cleanupComponent("compositor", this.compositor::free);
                cleanupComponent("Iris terrain", this.irisTerrain::free);
                cleanupComponent("viewport selector", this.viewportSelector::free);
                cleanupComponent("upload stream", this.uploadStream::free);
                cleanupComponent("download stream", this.downloadStream::free);
                cleanupComponent("frame context", () -> { this.frameCtx.passes().free(); this.frameCtx.free(); });
            } catch (Exception e) {
                Logger.error("Error shutting down VK render core GPU resources", e);
            }
        } else {
            Logger.warn("Voxy VK: Minecraft's Vulkan device is already gone at shutdown; "
                    + "skipping GPU teardown to avoid destroying objects on a dead device");
        }

        AbstractUploadStream.clearInstance();
        AbstractDownloadStream.clearInstance();
        IAtlasTextureReader.clearInstance();

        this.worldIn.releaseRef();
        Logger.info("VK render core shutdown completed");
    }

    public StreamedBoundStore getVisibleSectionStream() {
        return this.visibleSectionStream;
    }

    private static void cleanupComponent(String name, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Exception e) {
            Logger.error("Error shutting down VK render core component: " + name, e);
        }
    }

    public WorldEngine getEngine() {
        return this.worldIn;
    }
}
