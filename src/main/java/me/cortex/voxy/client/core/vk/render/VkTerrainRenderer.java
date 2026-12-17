package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.VkDynamicRendering;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.rendering.building.VoxyDebugFluidStats;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkCmd;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.common.Logger;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount;

//Pure-VK mirror of MDICSectionRenderer: the same six GPU passes (prep,
// raster-cull, command generation, translucency prefix sort + build, then
// opaque / temporal / translucent indexed-indirect-count draws) against the
// same buffer layouts, recorded into MC's frame command buffer with dynamic
// rendering over Voxy's offscreen colour + depth-stencil targets.
public class VkTerrainRenderer {
    //Draw-command offsets shared with the cmdgen/translucent shader defines.
    private static final int TRANSLUCENT_OFFSET = VkViewport.OPAQUE_DRAW_COUNT;
    private static final int TEMPORAL_OFFSET = TRANSLUCENT_OFFSET + VkViewport.TRANSLUCENT_DRAW_COUNT;

    private final VkFrameCtx ctx;
    private final VkUploadStream uploadStream;
    private final VkDownloadStream downloadStream;
    private final RenderProperties properties;
    private final VkSectionGeometryData geometry;
    private final VkModelStore modelStore;

    //MoltenVK fixed-count fallback state: the last-known REAL per-pass draw counts,
    // read back from drawCountCallBuffer each frame. On desktop the GPU sources
    // these counts itself via vkCmdDrawIndexedIndirectCount. Initialised to 0 and
    // gated by hasAnyReadback: before the first async readback lands, fixedCountBudget
    // returns 0 — no draws at all — so renderOpaque (which runs BEFORE buildDrawCalls
    // and uses last frame's commands) skips entirely on the first frame with geometry.
    // Without this, the headroom floor (1024/256/256) would issue 1024+ no-op Metal
    // draws/frame from the zeroed drawCallBuffer, causing the "2D floating blocks"
    // loading glitch on macOS. Once the first readback lands, hasAnyReadback flips
    // true and fixedCountBudget operates normally (lastKnown*1.5 + headroom).
    private int fbOpaqueDraws = 0;
    private int fbTranslucentDraws = 0;
    private int fbTemporalDraws = 0;
    private boolean hasAnyReadback = false;

    private final VkBuffer uniform;
    private final VkBuffer distanceCountBuffer;
    private final VkBuffer indexBuffer;
    private final long depthBoundSampler;
    private final long lightmapSampler;

    private final VkShaderPipeline prep;
    private final VkShaderPipeline cmdGen;
    private final VkShaderPipeline prefixSum;
    private final VkShaderPipeline translucentGen;
    private final VkShaderPipeline cullRaster;
    private VkShaderPipeline terrainOpaque;
    private VkShaderPipeline terrainTemporal;//only built when the temporal tint is asked for
    private VkShaderPipeline terrainTranslucent;
    private int pipelineColorFormat = -1, pipelineDepthFormat = -1;
    private static final boolean DEBUG_WATER_NO_BLEND = Boolean.getBoolean("voxy.debugWaterNoBlend");
    //Water side faces at LOD range are walls standing in the sea: the mesher emits one
    //far from any bank and it shows as a vertical rectangle in open water. Only the
    //surface is drawn, which covers the water column anyway. On by default,
    //-Dvoxy.waterTopOnly=false brings the walls back.
    //Off by default: measured, it did not remove the vertical rectangle (that one is a
    //top face, not a wall) and it opened bright gaps along the far edge of the sheet,
    //because the walls were covering them. Kept as a switch for the next attempt.
    private static final boolean WATER_TOP_ONLY = Boolean.getBoolean("voxy.waterTopOnly");
    //-Dvoxy.debugLight=true paints the baked light of every terrain quad, so a black
    //sea bed shows whether its light is 0 or its colour is black.
    private static final boolean DEBUG_LIGHT = Boolean.getBoolean("voxy.debugLight");
    //Width, in blocks, of the band behind the vanilla border over which the water colour
    //becomes the vanilla water colour. -Dvoxy.waterBand sets it, 64 by default.
    private static final String WATER_BORDER_BAND = System.getProperty("voxy.waterBand", "64");
    //-Dvoxy.debugWaterNoCull=true draws the translucent pass with no depth test, no
    //stencil test and no depth write, and the shader paints a marked quad before
    //every discard. With -Dvoxy.debugFluidMarker=true the frame then shows the water
    //quads the draw received, not only the ones that survived the tests: green with
    //this switch and no green without it puts the fault in the tests, no green with
    //either switch puts it in the draw list.
    private static final boolean DEBUG_WATER_NO_CULL = Boolean.getBoolean("voxy.debugWaterNoCull");
    private static boolean debugNoCullLogged = false;
    //-Dvoxy.debugFluidMarker=true paints every quad the fluid mesher emitted green.
    //The bit is baked into the geometry, so no pass tint has to be on.
    //Same two names as RenderDataFactory: the geometry carries the mark, and this
    //side turns on the shader define that paints it. Reading only the old name here
    //is why -Dvoxy.debugWaterOnly painted nothing while the mark was in the quads.
    private static final boolean FLUID_MARKER = Boolean.getBoolean("voxy.debugFluidMarker")
            || Boolean.getBoolean("voxy.debugWaterOnly");
    private int statsFrame;
    private static final boolean DEBUG_DRAW_COUNTS = Boolean.getBoolean("voxy.debugDrawCounts");
    private int drawCountsFrame;
    private int waterQuadStatsFrame;
    //One uint the translucent vertex shader adds to, per marked quad (debug only).
    private final VkBuffer translucentWaterQuadCounter;
    //1x1 readback of colourSSAO at the pixel the far water probe lands on. Its alpha
    //is the mask the compositor reads (1 where a LOD pixel is present, 0 elsewhere).
    private final VkBuffer probeTexelBuffer;
    private int probeSampleW = 1, probeSampleH = 1;
    //minX,minY,maxX,maxY of the detail-2 water quad, in pixels; null until known.
    private float[] probeBox;
    private boolean probeTexelDone;
    //-Dvoxy.debugTranslucentTint=r,g,b paints every fragment of the translucent
    // terrain pass a flat colour. Magenta where the old blue was means this pass
    // draws that water and the fault is in its colour or alpha; no magenta means
    // the blue comes from another pass. Null (the default) keeps the normal path.
    private static final int[] DEBUG_TRANSLUCENT_TINT = parseDebugTint(System.getProperty("voxy.debugTranslucentTint"));
    private static boolean debugTintLogged = false;

    private static int[] parseDebugTint(String value) {
        if (value == null) return null;
        String[] parts = value.split(",");
        try {
            if (parts.length == 3) {
                return new int[] {
                        Math.clamp(Integer.parseInt(parts[0].trim()), 0, 255),
                        Math.clamp(Integer.parseInt(parts[1].trim()), 0, 255),
                        Math.clamp(Integer.parseInt(parts[2].trim()), 0, 255)};
            }
        } catch (NumberFormatException ignored) {
            //fall through to the warning
        }
        Logger.warn("Voxy debug: voxy.debugTranslucentTint needs r,g,b in 0..255, ignoring '" + value + "'");
        return null;
    }

    public VkTerrainRenderer(VkFrameCtx ctx, VkUploadStream uploadStream, VkDownloadStream downloadStream,
                             RenderProperties properties, VkSectionGeometryData geometry, VkModelStore modelStore) {
        this.ctx = ctx;
        this.uploadStream = uploadStream;
        this.downloadStream = downloadStream;
        this.properties = properties;
        this.geometry = geometry;
        this.modelStore = modelStore;

        this.uniform = new VkBuffer(ctx, 1024).zero();
        this.distanceCountBuffer = new VkBuffer(ctx, 1024L * 4 + VkViewport.TRANSLUCENT_DRAW_COUNT * 4L).zero();
        //4 bytes for the quad count, then 21 floats: three water probe slots (lodScale,
        //base xy,z, clip x,z,w), read back with the count.
        this.translucentWaterQuadCounter = new VkBuffer(ctx, 512).zero();
        this.probeTexelBuffer = new VkBuffer(ctx, 64, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);

        //Shared index buffer: u16 quad pattern + u16 cube indices at CUBE_INDEX_OFFSET
        this.indexBuffer = new VkBuffer(ctx, SharedIndexBuffer.CUBE_INDEX_OFFSET + 6 * 2 * 3 * 2L);
        {
            var quads = SharedIndexBuffer.generateQuadIndicesShort(16380);
            long ptr = uploadStream.upload(this.indexBuffer, 0, this.indexBuffer.size());
            quads.cpyTo(ptr);
            VkCmd.writeCubeIndicesU16(ptr + SharedIndexBuffer.CUBE_INDEX_OFFSET);
            quads.free();
            uploadStream.commit();
            ctx.flushImmediate();
        }
        this.depthBoundSampler = VkImage2D.createSampler(ctx.vk(), false, false);
        this.lightmapSampler = VkImage2D.createSampler(ctx.vk(), false, true);

        //================= compute pipelines =================
        this.prep = new VkShaderPipeline(ctx, "prep.comp",
                VkShaderSource.load("voxy:lod/gl46/prep.comp", VkShaderSource.defs().build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2)));

        this.cmdGen = new VkShaderPipeline(ctx, "cmdgen.comp",
                VkShaderSource.load("voxy:lod/gl46/cmdgen.comp", VkShaderSource.defs()
                        .def("TRANSLUCENT_WRITE_BASE", 1024)
                        .def("TEMPORAL_OFFSET", TEMPORAL_OFFSET)
                        .def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)
                        //The water sheet goes out as a plain opaque command **and** in the
                        //sorted translucent pass. The opaque copy is what the player saw: the
                        //opaque shader forces alpha to 1, so that copy is opaque and hides the
                        //translucent one, the sea bed included. Measured on 2026-12-14: with
                        //the copy on, the frame does not change when the translucent pass
                        //draws the water at alpha 0.
                        //Default is now OFF, so the water is only translucent.
                        //-Dvoxy.waterInOpaque=true brings the plain command back.
                        .defIf("VOXY_WATER_IN_OPAQUE", Boolean.parseBoolean(System.getProperty("voxy.waterInOpaque", "false")))
                        //-Dvoxy.waterForceVisible=true: a section with translucent quads counts
                        //as visible even when the visibility buffer does not mark it.
                        .defIf("VOXY_WATER_FORCE_VISIBLE", Boolean.getBoolean("voxy.waterForceVisible"))
                        .build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5),
                        VkShaderPipeline.ssbo(6), VkShaderPipeline.ssbo(7)));

        //Subgroup prefix sum on VK when the device advertises subgroup arithmetic
        // (MoltenVK/Metal simdgroups, NVIDIA, AMD, Intel — virtually every VK 1.1+
        // device). Falls back to the shared-memory Hillis-Steele scan otherwise.
        boolean useSubgroup = ctx.vk().subgroupArithmetic;
        this.prefixSum = new VkShaderPipeline(ctx, "prefixsum.comp",
                VkShaderSource.load(useSubgroup ? "voxy:util/prefixsum/inital3_vk.comp" : "voxy:util/prefixsum/simple.comp",
                        VkShaderSource.defs().def("IO_BUFFER", 0).build()),
                0, List.of(VkShaderPipeline.ssbo(0)));

        //Flat ocean pass: flat quads at sea level, depth tested against the scene, no write,
        //no stencil, no blending.
        var flatDesc = new VkShaderPipeline.GfxDesc();
        flatDesc.name = "flatwater";
        flatDesc.vertGlsl = VkShaderSource.load("voxy:flatwater/flatwater.vert",
                VkShaderSource.defs().props(this.properties)
                        .defIf("VOXY_FLATWATER_FULLSCREEN", Boolean.getBoolean("voxy.flatWaterFullscreen"))
                        .build());
        flatDesc.fragGlsl = VkShaderSource.load("voxy:flatwater/flatwater.frag",
                VkShaderSource.defs()
                        .defIf("VOXY_FLATWATER_TINT", Boolean.getBoolean("voxy.debugWaterTint"))
                        .build());
        //Proof the variant reaches the compiler: these strings carry the injected defines.
        me.cortex.voxy.common.Logger.info("Voxy flatwater defs: fullscreen="
                + flatDesc.vertGlsl.contains("#define VOXY_FLATWATER_FULLSCREEN")
                + " tint=" + flatDesc.fragGlsl.contains("#define VOXY_FLATWATER_TINT"));
        flatDesc.colorFormat = VK_FORMAT_R8G8B8A8_UNORM;
        flatDesc.depthFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        flatDesc.stencilFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        //The descriptor layout must carry every binding the shaders declare. Leaving it empty
        //made vkUpdateDescriptorSets write into a layout with no bindings and the Intel driver
        //took the process down with SIGSEGV.
        flatDesc.bindings = java.util.List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1));
        //Test A: no depth test at all, to tell a depth reject from a transform error.
        //-Dvoxy.flatWaterDepth=false brings the test back.
        flatDesc.depthTest = Boolean.parseBoolean(System.getProperty("voxy.flatWaterDepth", "false"));
        flatDesc.depthWrite = false;
        flatDesc.depthCompare = org.lwjgl.vulkan.VK10.VK_COMPARE_OP_LESS_OR_EQUAL;
        flatDesc.blend = false;
        //Same stencil as the LOD terrain: the compositor only copies pixels the terrain marked with
        //1, so the flat water draws where that mark is and never marks vanilla pixels itself.
        //-Dvoxy.flatWaterStencil=false: drop the stencil test too, on the live path.
        flatDesc.stencilTestEqual1 = Boolean.parseBoolean(System.getProperty("voxy.flatWaterStencil", "true"));
        flatDesc.stencilWriteAlways1 = false;
        //The pipeline itself is built later, as a clone of the working translucent description.
        this.flatVertSrc = flatDesc.vertGlsl;
        this.flatFragSrc = flatDesc.fragGlsl;
        this.flatWaterBuffer = new VkBuffer(this.ctx, 24L * 200_000);

        this.translucentGen = new VkShaderPipeline(ctx, "buildtranslucents.comp",
                VkShaderSource.load("voxy:lod/gl46/buildtranslucents.comp", VkShaderSource.defs()
                        .def("TRANSLUCENT_WRITE_BASE", 1024)
                        .def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5)
                        .def("TRANSLUCENT_OFFSET", TRANSLUCENT_OFFSET)
                        //-Dvoxy.translucentHardcode=true: every sorted command draws quad 0,
                        //so the metadata cannot be the reason nothing appears.
                        .defIf("VOXY_TRANSLUCENT_HARDCODE", Boolean.getBoolean("voxy.translucentHardcode"))
                        //-Dvoxy.translucentNoSort=true: command i goes straight to slot i,
                        //so the bucket offsets and the prefix sum are out of the picture.
                        .defIf("VOXY_TRANSLUCENT_NO_SORT", Boolean.getBoolean("voxy.translucentNoSort"))
                        .build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5)));

        //================= raster cull pipeline (depth-only, no writes) =================
        var cullDesc = new VkShaderPipeline.GfxDesc();
        cullDesc.name = "cullraster";
        cullDesc.vertGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.vert", VkShaderSource.defs().props(properties).build());
        cullDesc.fragGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.frag", VkShaderSource.defs().props(properties).build());
        cullDesc.colorFormat = VK_FORMAT_UNDEFINED;
        cullDesc.depthFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.stencilFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.depthTest = true;
        cullDesc.depthWrite = false;
        cullDesc.colorWrite = false;
        cullDesc.depthCompare = VkCmd.closerEqual(this.properties);
        cullDesc.bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1),
                VkShaderPipeline.ssbo(2), VkShaderPipeline.ssbo(3));
        this.cullRaster = new VkShaderPipeline(ctx, cullDesc);
    }

    private void ensureTerrainPipelines(VkViewport viewport) {
        int cf = viewport.colour.format;
        int df = viewport.depthStencil.format;
        if (this.terrainOpaque != null && cf == this.pipelineColorFormat && df == this.pipelineDepthFormat) return;
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.terrainTranslucent.free();
        }
        var cardinalLight = net.minecraft.client.Minecraft.getInstance().level.cardinalLighting();
        String vert = VkShaderSource.load("voxy:lod/gl46/quads3.vert", VkShaderSource.defs().props(this.properties)
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                //-Dvoxy.waterForceCenter=true: far quads land as a fixed square at the centre.
                .defIf("VOXY_WATER_FORCE_CENTER", Boolean.getBoolean("voxy.waterForceCenter"))
                .defIf("VOXY_WATER_SCALE_100", Boolean.getBoolean("voxy.waterScale100"))
                .def("NO_SHADE_FACE_TINT", cardinalLight.up())
                .def("UP_FACE_TINT", cardinalLight.up())
                .def("DOWN_FACE_TINT", cardinalLight.down())
                .def("Z_AXIS_FACE_TINT", cardinalLight.north())
                .def("X_AXIS_FACE_TINT", cardinalLight.east())
                .build());

        //Binding 11 carries the debug water-quad counter. Only the translucent vertex
        //module declares it, so the other passes leave the slot unused.
        var bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(3),
                VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5), VkShaderPipeline.ssbo(11),
                VkShaderPipeline.sampler(8), VkShaderPipeline.sampler(9), VkShaderPipeline.sampler(10));

        var opaque = new VkShaderPipeline.GfxDesc();
        opaque.name = "terrain-opaque";
        opaque.vertGlsl = vert;
        opaque.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties)
                .defIf("VOXY_VULKAN_SAMPLE_MASK_DISCARD", this.ctx.vk().needsSampleMaskDiscard)
                .defIf("VOXY_DEBUG_OPAQUE_TINT", VoxyDebugPassTint.enabled(VoxyDebugPassTint.Pass.OPAQUE))
                //Same magenta test on the opaque pipeline, so one draw can compare the two.
                .defIf("VOXY_TRANSLUCENT_PAINT_ALL", Boolean.getBoolean("voxy.translucentPaintAll"))
                .defIf("VOXY_DEBUG_LIGHT", DEBUG_LIGHT)
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                //The magenta water probe must paint the water of EVERY pass, or the capture
                //shows the water of the one pass it covers as stripes with holes between.
                .defIf("VOXY_DEBUG_WATER_TINT", Boolean.getBoolean("voxy.debugWaterTint"))
                //-Dvoxy.debugNoChunkBound=true skips the chunk-bound discard in this pass too.
                //The temporal pass uses this pipeline unless its own tint is on.
                .defIf("VOXY_DEBUG_NO_CHUNK_BOUND", Boolean.getBoolean("voxy.debugNoChunkBound"))
                .build());
        opaque.colorFormat = cf;
        opaque.depthFormat = df;
        opaque.stencilFormat = df;
        opaque.depthTest = true;
        opaque.depthWrite = true;
        opaque.depthCompare = VkCmd.closerEqual(this.properties);
        opaque.blend = false;
        opaque.stencilTestEqual1 = true;//only render where vanilla terrain is absent
        opaque.bindings = bindings;
        //-Dvoxy.opaqueNoDepth=true: every opaque fragment passes the depth test, so a depth
        //reject cannot hide a quad that is really there. The pass still writes depth: the
        //composite treats a pixel with no LOD depth as empty, so without it the LOD would
        //vanish. The test stays on with compare ALWAYS because Vulkan writes no depth while
        //the depth test is off.
        if (Boolean.getBoolean("voxy.opaqueNoDepth")) {
            opaque.depthCompare = VK_COMPARE_OP_ALWAYS;
        }
        this.terrainOpaque = new VkShaderPipeline(this.ctx, opaque);
        VoxyDebugPassTint.painted(VoxyDebugPassTint.Pass.OPAQUE);

        //The temporal pass reuses the opaque shader, so it needs its own pipeline
        // to be able to carry its own tint.
        if (this.terrainTemporal != null) {
            this.terrainTemporal.free();
            this.terrainTemporal = null;
        }
        if (VoxyDebugPassTint.enabled(VoxyDebugPassTint.Pass.TEMPORAL)) {
            var temporal = new VkShaderPipeline.GfxDesc();
            temporal.name = "terrain-temporal";
            temporal.vertGlsl = vert;
            temporal.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties)
                    .defIf("VOXY_VULKAN_SAMPLE_MASK_DISCARD", this.ctx.vk().needsSampleMaskDiscard)
                    .def("VOXY_DEBUG_TEMPORAL_TINT")
                    .defIf("VOXY_DEBUG_NO_CHUNK_BOUND", Boolean.getBoolean("voxy.debugNoChunkBound"))
                    .build());
            temporal.colorFormat = cf;
            temporal.depthFormat = df;
            temporal.stencilFormat = df;
            temporal.depthTest = true;
            temporal.depthWrite = true;
            temporal.depthCompare = VkCmd.closerEqual(this.properties);
            temporal.blend = false;
            temporal.stencilTestEqual1 = true;
            temporal.bindings = bindings;
            this.terrainTemporal = new VkShaderPipeline(this.ctx, temporal);
            VoxyDebugPassTint.painted(VoxyDebugPassTint.Pass.TEMPORAL);
        }

        var translucentDefs = VkShaderSource.defs().props(this.properties)
                .defIf("VOXY_VULKAN_SAMPLE_MASK_DISCARD", this.ctx.vk().needsSampleMaskDiscard)
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                //-Dvoxy.waterNoFragmentReject=true: water quads skip the atlas, face and
                //biome rejects and come out flat opaque magenta.
                .defIf("VOXY_WATER_NO_REJECT", Boolean.getBoolean("voxy.waterNoFragmentReject"))
                //-Dvoxy.translucentPaintAll=true: every translucent fragment goes magenta.
                .defIf("VOXY_TRANSLUCENT_PAINT_ALL", Boolean.getBoolean("voxy.translucentPaintAll"))
                .def("TRANSLUCENT");
        if (Boolean.getBoolean("voxy.debugWaterInvisible")) {
            //Draws the water at alpha 0, so the frame shows what is behind it.
            translucentDefs.def("VOXY_DEBUG_WATER_INVISIBLE");
        }
        if (Boolean.getBoolean("voxy.debugNoChunkBound")) {
            //Skips the vanilla chunk-bound discard, in every pass: the opaque and temporal
            //defines above carry the same define.
            translucentDefs.def("VOXY_DEBUG_NO_CHUNK_BOUND");
            Logger.info("Voxy debug: chunk-bound discard off");
        }
        //Water is not discarded by the vanilla chunk bounds. Those bounds hold the depth of
        //the vanilla chunks, and at a grazing angle the box of the vanilla sea covers
        //everything behind it up to the horizon: the LOD water between the edge of the
        //vanilla zone and the horizon was thrown away, which is why only scattered patches
        //survived. The island and the near terrain still hide the LOD behind them through
        //the stencil mask, not through this test. -Dvoxy.waterKeepBound puts the old test
        //back for comparison.
        if (!Boolean.getBoolean("voxy.waterKeepBound")) {
            translucentDefs.def("VOXY_WATER_SKIP_BOUND");
            Logger.info("Voxy water: the chunk-bound discard is off for water");
        }
        if (Boolean.getBoolean("voxy.debugWaterTint")) {
            //Paints every fluid quad magenta, whichever pass draws it.
            translucentDefs.def("VOXY_DEBUG_WATER_TINT");
            Logger.info("Voxy debug: water quads painted magenta");
        }
        if (Boolean.getBoolean("voxy.debugWaterFace")) {
            //Paints the water surface green and every other water face red.
            translucentDefs.def("VOXY_DEBUG_WATER_FACE");
            Logger.info("Voxy debug: translucent pass paints the water face");
        }
        //The water shader reads these two, and the log says which values it got: a
        //switch that is set but never read is worse than no switch.
        //The fragment probe shares the vertex counter buffer, so it needs the same define.
        translucentDefs.defIf("VOXY_DEBUG_FLUID_QUAD_COUNT", FLUID_MARKER && VoxyDebugFluidStats.enabled());
        //-Dvoxy.waterFlatLight=true: a water quad takes no per-cell light.
        translucentDefs.defIf("VOXY_WATER_FLAT_LIGHT", Boolean.getBoolean("voxy.waterFlatLight"));
        //-Dvoxy.waterNoBorder=true: no quad takes the flat vanilla colour.
        translucentDefs.defIf("VOXY_WATER_NO_BORDER", Boolean.getBoolean("voxy.waterNoBorder"));
        //The sheet keeps the sprite colour and the sprite alpha, the way the vanilla water
        //path draws it, with no synthetic alpha, no depth tint and no border colour. The
        //synthetic ramp (0.92 to 0.95) is what made the far water read pale and opaque.
        //-Dvoxy.waterVanilla=false brings the synthetic ramp back for comparison.
        //See docs/WATER_CONTRACT.md.
        boolean waterVanilla = Boolean.parseBoolean(System.getProperty("voxy.waterVanilla", "true"));
        translucentDefs.defIf("VOXY_WATER_VANILLA", waterVanilla);
        if (waterVanilla) {
            Logger.info("Voxy water: sprite colour and sprite alpha, no synthetic alpha");
        }
        //-Dvoxy.waterDirectOut=true: a water fragment returns right after its colour.
        translucentDefs.defIf("VOXY_WATER_DIRECT_OUT", Boolean.getBoolean("voxy.waterDirectOut"));
        translucentDefs.def("WATER_BORDER_BAND", WATER_BORDER_BAND + ".0f");
        if (WATER_TOP_ONLY) {
            translucentDefs.def("VOXY_WATER_TOP_ONLY");
        }
        Logger.info("Voxy water: topOnly=" + WATER_TOP_ONLY + " borderBand=" + WATER_BORDER_BAND);
        if (DEBUG_WATER_NO_CULL) {
            translucentDefs.def("VOXY_DEBUG_NO_CULL");
            if (!debugNoCullLogged) {
                debugNoCullLogged = true;
                Logger.info("Voxy debug: translucent pass drawn with no depth or stencil test");
            }
        }
        //The tint must reach THIS shader, not only the log: the old switch carries
        //its own r,g,b, the shared -Dvoxy.debugPassTint=translucent uses magenta.
        int[] translucentTint = DEBUG_TRANSLUCENT_TINT;
        if (translucentTint == null && VoxyDebugPassTint.enabled(VoxyDebugPassTint.Pass.TRANSLUCENT)) {
            var pass = VoxyDebugPassTint.Pass.TRANSLUCENT;
            translucentTint = new int[] {pass.r, pass.g, pass.b};
        }
        if (translucentTint != null) {
            //The shader builds the colour literal from these three values, so the
            //flag needs no uniform and no extra binding.
            translucentDefs.def("VOXY_DEBUG_TRANSLUCENT_TINT")
                    .def("VOXY_DEBUG_TRANSLUCENT_TINT_RGB",
                            translucentTint[0] + ".0, " + translucentTint[1] + ".0, "
                                    + translucentTint[2] + ".0");
            Logger.info("Voxy debug: translucent pass tinted " + translucentTint[0] + ","
                    + translucentTint[1] + "," + translucentTint[2]);
            if (!debugTintLogged) {
                debugTintLogged = true;
                Logger.info("Voxy debug: translucent pass painted " + translucentTint[0] + ","
                        + translucentTint[1] + "," + translucentTint[2]);
            }
        }
        //Own vertex module for the translucent pass: it also counts the water quads
        //the draw receives, which needs a define and a binding the other passes do
        //not carry.
        var translucentVert = VkShaderSource.load("voxy:lod/gl46/quads3.vert", VkShaderSource.defs().props(this.properties)
                //Drops the translucent faces seen from behind (isDroppedFromBehind in quads3.vert).
                .def("TRANSLUCENT")
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                .defIf("VOXY_DEBUG_FLUID_QUAD_COUNT", FLUID_MARKER && VoxyDebugFluidStats.enabled())
                //-Dvoxy.waterForceCenter=true: far quads land as a fixed square at the centre.
                .defIf("VOXY_WATER_FORCE_CENTER", Boolean.getBoolean("voxy.waterForceCenter"))
                .defIf("VOXY_WATER_SCALE_100", Boolean.getBoolean("voxy.waterScale100"))
                .def("NO_SHADE_FACE_TINT", cardinalLight.up())
                .def("UP_FACE_TINT", cardinalLight.up())
                .def("DOWN_FACE_TINT", cardinalLight.down())
                .def("Z_AXIS_FACE_TINT", cardinalLight.north())
                .def("X_AXIS_FACE_TINT", cardinalLight.east())
                .build());

        var translucent = new VkShaderPipeline.GfxDesc();
        translucent.name = "terrain-translucent";
        translucent.vertGlsl = translucentVert;
        translucent.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", translucentDefs.build());
        translucent.colorFormat = cf;
        translucent.depthFormat = df;
        translucent.stencilFormat = df;
        //One switch per test, so a probe can name the guilty one instead of guessing:
        //-Dvoxy.debugNoDepthTest drops the depth test, -Dvoxy.debugNoStencil drops the
        //stencil test, and -Dvoxy.debugWaterNoCull drops both. They change the translucent
        //pass only (the flat water below copies its depth test); the opaque and temporal
        //passes keep both tests.
        final boolean noDepth = DEBUG_WATER_NO_CULL || Boolean.getBoolean("voxy.debugNoDepthTest");
        final boolean noStencil = DEBUG_WATER_NO_CULL || Boolean.getBoolean("voxy.debugNoStencil");
        translucent.depthTest = !noDepth;
        translucent.depthWrite = !DEBUG_WATER_NO_CULL;
        //The water sheet closes the cracks of a level boundary by growing every quad
        //FLUID_EDGE_EPSILON cells past its own cells, so two quads overlap on that band and
        //sit at exactly the same depth. An "equal" compare lets the second one blend too,
        //and the band reads as two layers of water. A strict "closer" compare drops the
        //second quad at the same depth: one blend per pixel, and the growth still closes
        //the crack. Water quads at a different height (a fall, a lower level) keep both.
        //-Dvoxy.waterDepthEqual=true brings the old compare back.
        //VkCmd.closer, not RenderProperties.closerDepthCompare: the latter returns the
        //OpenGL constants, which are not valid VkCompareOp values.
        translucent.depthCompare = Boolean.getBoolean("voxy.waterDepthEqual")
                ? VkCmd.closerEqual(this.properties) : VkCmd.closer(this.properties);
        //-Dvoxy.debugWaterNoBlend=true draws the translucent pass with blending
        //off, so water turns solid where the pass reaches the screen: if it stays
        //the same, the machine is not drawing this pass at all.
        translucent.blend = !DEBUG_WATER_NO_BLEND;
        if (DEBUG_WATER_NO_BLEND) {
            me.cortex.voxy.common.Logger.info("Voxy debug: translucent pass drawn without blending");
        }
        //One blend per pixel. The water sheet grows every quad past its cells to close the
        //cracks, so two quads overlap on that band. The depth compare cannot separate them:
        //the two quads land within one depth unit of each other, so the second one passes
        //about half the time and the band blends twice, which reads as a grid of tiles.
        //The stencil can: the first fragment of a pixel turns the stencil from 1 to 2, and
        //every later fragment of the pass fails the test. The setup pass rewrites the
        //stencil every frame, so nothing carries over.
        //-Dvoxy.waterOnce=false keeps the plain equal test.
        boolean waterOnce = Boolean.parseBoolean(System.getProperty("voxy.waterOnce", "true"));
        translucent.stencilConsumeOnce = !noStencil && waterOnce;
        translucent.stencilTestEqual1 = !noStencil && !waterOnce;
        if (waterOnce) {
            me.cortex.voxy.common.Logger.info("Voxy water: one blend per pixel (stencil consume)");
        }
        if (noDepth || noStencil) {
            me.cortex.voxy.common.Logger.info("Voxy debug: translucent pass noDepth=" + noDepth
                    + " noStencil=" + noStencil);
        }
        translucent.bindings = bindings;
        this.terrainTranslucent = new VkShaderPipeline(this.ctx, translucent);
        //Flat ocean: a clone of the description just built, so no field can be silently missing.
        //Only the shaders, the name and the bindings differ from the translucent pass.
        if (this.flatWaterPipeline == null && this.flatVertSrc != null) {
            var flat = new VkShaderPipeline.GfxDesc();
            flat.name = "flatwater";
            flat.vertGlsl = this.flatVertSrc;
            flat.fragGlsl = this.flatFragSrc;
            flat.colorFormat = translucent.colorFormat;
            flat.depthFormat = translucent.depthFormat;
            flat.stencilFormat = translucent.stencilFormat;
            flat.depthTest = translucent.depthTest;
            flat.depthWrite = false;
            flat.depthCompare = translucent.depthCompare;
            flat.blend = false;
            flat.stencilTestEqual1 = translucent.stencilTestEqual1;
            flat.stencilWriteAlways1 = false;
            flat.topology = translucent.topology;
            flat.colorWrite = true;
            flat.bindings = java.util.List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1));
            this.flatWaterPipeline = new VkShaderPipeline(this.ctx, flat);
            me.cortex.voxy.common.Logger.info("Voxy flatwater clone: colourFormat=" + flat.colorFormat
                    + " depthFormat=" + flat.depthFormat + " topology=" + flat.topology
                    + " blend=" + flat.blend + " depthTest=" + flat.depthTest
                    + " stencil=" + flat.stencilTestEqual1);
        }
        //Only claim the pass is painted when the define really is in the shader.
        if (translucentTint != null) {
            VoxyDebugPassTint.painted(VoxyDebugPassTint.Pass.TRANSLUCENT);
        }

        this.pipelineColorFormat = cf;
        this.pipelineDepthFormat = df;
    }

    //==================================================================================

    private final Matrix4f uniformScratch = new Matrix4f();
    public void uploadUniform(VkViewport viewport) {
        long ptr = this.uploadStream.upload(this.uniform, 0, 1024);
        var mat = this.uniformScratch.set(viewport.MVP);
        mat.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        mat.getToAddress(ptr); ptr += 4 * 4 * 4;
        viewport.section.getToAddress(ptr); ptr += 4 * 3;
        if (viewport.frameId < 0) {
            Logger.error("Frame ID negative, this will cause things to break, wrapping around");
            viewport.frameId &= 0x7fffffff;
        }
        MemoryUtil.memPutInt(ptr, viewport.frameId & 0x7fffffff); ptr += 4;
        viewport.innerTranslation.getToAddress(ptr);
        this.uploadStream.commit();
    }

    /** Mirrors MDIC buildDrawCalls: prep -> raster cull -> cmdgen -> translucency sort. */
    public void buildDrawCalls(VkViewport viewport) {
        if (this.geometry.getSectionCount() == 0) return;
        var cmd = this.ctx.cmd();
        this.uploadUniform(viewport);

        if (!this.ctx.vk().hasDrawIndirectCount) {
            //Fixed-count fallback (MoltenVK): renderTerrain issues
            // vkCmdDrawIndexedIndirect with maxDrawCount rather than a GPU-sourced
            // count, so trailing slots past the actual command count would be read
            // as stale draw commands from the previous frame. Zero the three
            // drawCallBuffer slices (opaque / temporal / translucent) here so any
            // un-overwritten slot reads as instanceCount=0 (a no-op draw). The
            // cmdgen compute below then writes the real commands on top; the fill
            // completes (with a barrier) before the cmdgen dispatch reads the buffer.
            // Gated to the fallback path only — the tight-count path (desktop Vulkan)
            // never reads past the actual count, so it pays nothing here.
            long stride = 5L * 4;
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, 0L, VkViewport.OPAQUE_DRAW_COUNT * stride, 0);
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, TEMPORAL_OFFSET * stride, VkViewport.TEMPORAL_DRAW_COUNT * stride, 0);
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, TRANSLUCENT_OFFSET * stride, VkViewport.TRANSLUCENT_DRAW_COUNT * stride, 0);
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
        }

        {//prep
            this.prep.bind(cmd);
            try (var b = this.prep.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCountCallBuffer)
                        .ssbo(2, viewport.indirectLookupBuffer)
                        .push(cmd);
            }
            vkCmdDispatch(cmd, 1, 1, 1);
            //prep (compute) wrote drawCountCallBuffer, which has TWO consumers:
            // the raster-cull draw below reads cullDrawIndirectCommand (@24) from
            // DRAW_INDIRECT, and cmdgen atomicAdds opaque/translucent/temporal
            // DrawCount (@12/@16/@20) from COMPUTE. computeToDrawBarrier() scopes
            // the destination to DRAW_INDIRECT|VERTEX only, so prep -> cmdgen had
            // no memory dependency at all: cmdgen's atomics could observe the
            // PREVIOUS frame's counters instead of prep's zeroes, placing draw
            // commands past their pass region with a baseInstance that no longer
            // matches the positionBuffer slot written for that section. Desktop
            // drivers happened to make the writes visible anyway; MoltenVK does
            // not. Include COMPUTE (read+write, the atomics are RMW) in the dst.
            this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                            | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        {//raster occlusion test into the visibility buffer (depth-tested box draw, no writes)
            this.beginRendering(cmd, viewport, null);//depth-only
            this.cullRaster.bind(cmd);
            VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
            try (var b = this.cullRaster.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, this.geometry.metadataBuffer())
                        .ssbo(2, viewport.visibilityBuffer)
                        .ssbo(3, viewport.indirectLookupBuffer)
                        .push(cmd);
            }
            vkCmdBindIndexBuffer(cmd, this.indexBuffer.buffer, 0, VK_INDEX_TYPE_UINT16);
            vkCmdDrawIndexedIndirect(cmd, viewport.drawCountCallBuffer.buffer, 6 * 4, 1, 20);
            this.ctx.passes().end(cmd);
            //The raster-cull draw wrote visibilityData (SSBO) from the fragment
            // shader; the consumer is the cmdgen compute. Scope to those stages
            // instead of the previous fullBarrier (ALL_COMMANDS -> ALL_COMMANDS)
            // which forced a full pipeline stall on every frame.
            this.ctx.barrier(VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        }

        {//command generation (indirect dispatch sized by prep)
            vkCmdFillBuffer(cmd, this.distanceCountBuffer.buffer, 0, 1024L * 4, 0);
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            this.cmdGen.bind(cmd);
            try (var b = this.cmdGen.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCallBuffer)
                        .ssbo(2, viewport.drawCountCallBuffer)
                        .ssbo(3, this.geometry.metadataBuffer())
                        .ssbo(4, viewport.visibilityBuffer)
                        .ssbo(5, viewport.indirectLookupBuffer)
                        .ssbo(6, viewport.positionScratchBuffer)
                        .ssbo(7, this.distanceCountBuffer)
                        .push(cmd);
            }
            vkCmdDispatchIndirect(cmd, viewport.drawCountCallBuffer.buffer, 0);
            //cmdgen -> prefixsum: both compute. The draw that consumes these
            // indirect commands is guarded by renderTerrain's own barrier.
            this.ctx.computeToComputeBarrier();
        }

        {//translucency sorting
            this.prefixSum.bind(cmd);
            try (var b = this.prefixSum.binder()) {
                b.ssbo(0, this.distanceCountBuffer).push(cmd);
            }
            vkCmdDispatch(cmd, 1, 1, 1);
            //prefixsum -> translucentGen: both compute.
            this.ctx.computeToComputeBarrier();

            this.translucentGen.bind(cmd);
            try (var b = this.translucentGen.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCallBuffer)
                        .ssbo(2, viewport.drawCountCallBuffer)
                        .ssbo(3, this.geometry.metadataBuffer())
                        .ssbo(4, viewport.indirectLookupBuffer)
                        .ssbo(5, this.distanceCountBuffer)
                        .push(cmd);
            }
            //The sort reads the list cmdgen wrote this frame, so its launch must cover
            //every possible translucent command. The culling dispatch at offset 0 of
            //drawCountCallBuffer is 6*2*3 groups and says nothing about this list; the
            //shader itself stops at translucentDrawCount.
            vkCmdDispatch(cmd, (VkViewport.TRANSLUCENT_DRAW_COUNT + 127) / 128, 1, 1);
            //No trailing barrier here: the translucent commands written into
            // drawCallBuffer are read by renderTranslucent's renderTerrain, which
            // issues its own COMPUTE|TRANSFER -> DRAW_INDIRECT|VERTEX|FRAGMENT
            // barrier (line ~355) before drawing. The previous computeToAllBarrier
            // here was redundant with that draw barrier and serialised the GPU.
        }

        if (VoxyDebugFluidStats.enabled() && (this.statsFrame++ % 20) == 0) {
            //One readback every 20 frames: how many sections the translucent pass
            //really drew last time. The counts sit at opaque@12, translucent@16,
            //temporal@20 in drawCountCallBuffer.
            this.downloadStream.download(viewport.drawCountCallBuffer, 16, 4, (ptr, size) ->
                    VoxyDebugFluidStats.translucentDraws(MemoryUtil.memGetInt(ptr),
                            VkViewport.TRANSLUCENT_DRAW_COUNT, this.geometry.getSectionCount()));
        }

        if (DEBUG_DRAW_COUNTS && (this.drawCountsFrame++ % 120) == 0) {
            //-Dvoxy.debugDrawCounts=true: one readback every 120 frames of the draw counts
            //the command generation wrote, at opaque@12, translucent@16, temporal@20. On a
            //device with drawIndirectCount nothing else reads the opaque count back.
            final int sections = this.geometry.getSectionCount();
            this.downloadStream.download(viewport.drawCountCallBuffer, 12, 12, (ptr, size) ->
                    Logger.info("Voxy draw counts: opaque=" + MemoryUtil.memGetInt(ptr)
                            + " translucent=" + MemoryUtil.memGetInt(ptr + 4)
                            + " temporal=" + MemoryUtil.memGetInt(ptr + 8)
                            + " sections=" + sections));
        }

        if (!this.ctx.vk().hasDrawIndirectCount) {
            //Read the three real per-pass draw counts back to the CPU so next frame's
            // fixed-count multi-draws track them instead of the worst-case section
            // cap (see fixedCountBudget). The counts live at opaque@12 / translucent@16
            // / temporal@20 in drawCountCallBuffer; download those 12 bytes on the same
            // async, event-retired path the traversal request readback already uses
            // (commit() scopes its own COMPUTE->TRANSFER->HOST barriers). The callback
            // runs on the render thread from pollRetired, so the plain field writes are
            // race-free. Desktop (drawIndirectCount) neither needs nor issues this.
            this.downloadStream.download(viewport.drawCountCallBuffer, 12, 12, (ptr, size) -> {
                this.fbOpaqueDraws = clampCount(MemoryUtil.memGetInt(ptr), VkViewport.OPAQUE_DRAW_COUNT);
                this.fbTranslucentDraws = clampCount(MemoryUtil.memGetInt(ptr + 4), VkViewport.TRANSLUCENT_DRAW_COUNT);
                this.fbTemporalDraws = clampCount(MemoryUtil.memGetInt(ptr + 8), VkViewport.TEMPORAL_DRAW_COUNT);
                this.hasAnyReadback = true;
            });
        }
    }

    private static int clampCount(int value, int cap) {
        return value < 0 ? 0 : Math.min(value, cap);
    }

    /**
     * Draw-count upper bound for one terrain pass. On desktop Vulkan the GPU sources
     * the real count from drawCountCallBuffer (vkCmdDrawIndexedIndirectCount), so the
     * section-derived {@code cap} is only a ceiling and is returned unchanged. On
     * MoltenVK — which lacks drawIndirectCount — the fixed-count multi-draw instead
     * iterates whatever count it is handed, encoding one Metal draw per slot; handing
     * it the section-count ceiling means tens of thousands of no-op draws every frame,
     * invariant to where the camera looks (this is why sky/occlusion culling produced
     * no Mac speed-up). Bounding it to the last-known real count plus headroom lets the
     * culling actually reduce Mac draw cost. The full drawCallBuffer is still zeroed per
     * frame, so every slot within the ceiling reads either a real command or a no-op —
     * a transient under-estimate during fast camera motion only drops a few LOD draws
     * for a frame or two, never reads stale geometry.
     */
    private static final boolean DEBUG_DIRECT_DRAW = Boolean.getBoolean("voxy.directDrawTest");
    //Flat ocean pass: one quad per section at sea level, drawn after the terrain passes.
    private static final boolean FLAT_WATER_PASS =
            Boolean.parseBoolean(System.getProperty("voxy.flatWaterPass", "false"));
    private int flatWaterCalls;
    private int pathCalls;
    private String flatVertSrc;
    private String flatFragSrc;
    /** Set just before the opaque terrain pass: the flat water is drawn inside that pass's scope. */
    private boolean flatWaterPending;
    private VkShaderPipeline flatWaterPipeline;
    private VkBuffer flatWaterBuffer;

    private int fixedCountBudget(int lastKnownCount, int headroom, int cap) {
        if (this.ctx.vk().hasDrawIndirectCount) return cap;
        if (!this.hasAnyReadback) return 0;//first frame: no draw calls generated yet
        int budget = (int) (lastKnownCount * 1.5f) + headroom;
        return Math.min(cap, Math.max(0, budget));
    }

    public void renderOpaque(VkViewport viewport) {
        if ((this.pathCalls++ % 120) == 0) me.cortex.voxy.common.Logger.info("Voxy path: opaque");
        //Build pipelines BEFORE the section-count guard: within a frame geometry is
        // uploaded after this call (nodeManager.tick/buildDrawCalls), so renderTemporal/
        // renderTranslucent can see sectionCount>0 later this same frame. If we skipped
        // ensure here when the count is momentarily 0, those calls would bind a null
        // pipeline. ensureTerrainPipelines is idempotent (no-op once built for the format).
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        this.uploadUniform(viewport);
        int cap = Math.min((int) (this.geometry.getSectionCount() * 4.4 + 128), VkViewport.OPAQUE_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbOpaqueDraws, 1024, cap);
        //The flat water draws inside the terrain pass's own scope: a scope of its own let only
        //3.2% of a full-screen quad through, the terrain scope covers the whole image.
        this.flatWaterPending = false;
        this.renderTerrain(viewport, viewport.colour, this.terrainOpaque, 0, 4 * 3, maxDraw);
    }

    public void renderTemporal(VkViewport viewport) {
        if ((this.pathCalls % 120) == 60) me.cortex.voxy.common.Logger.info("Voxy path: temporal");
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min(this.geometry.getSectionCount(), VkViewport.TEMPORAL_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbTemporalDraws, 256, cap);
        var pipeline = this.terrainTemporal != null ? this.terrainTemporal : this.terrainOpaque;
        this.renderTerrain(viewport, viewport.colour, pipeline, TEMPORAL_OFFSET * 5L * 4, 4 * 5, maxDraw);
    }

    /**
     * Translucents draw onto the SSAO output (mirrors the GL fbSSAO target).
     *
     * <p>Nothing in this renderer writes that target after this call: the SSAO pass
     * wrote it before, and the composite only samples it. So a pixel that this pass
     * paints keeps its colour, and a tint that never shows up on screen means the
     * pass painted no pixel, not that a later pass covered it.
     */
    public void renderTranslucent(VkViewport viewport) {
        if ((this.pathCalls % 120) == 90) me.cortex.voxy.common.Logger.info("Voxy path: translucent");
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min(this.geometry.getSectionCount(), VkViewport.TRANSLUCENT_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbTranslucentDraws, 256, cap);
        boolean countWater = FLUID_MARKER && VoxyDebugFluidStats.enabled();
        if (countWater) {
            //Zero the counter, then draw: the vertex shader adds one per marked quad,
            //so the number is the water quads this draw received after culling.
            vkCmdFillBuffer(this.ctx.cmd(), this.translucentWaterQuadCounter.buffer, 0, 508, 0);
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }
        //The translucent pass writes viewport.colourSSAO again, as it did at first: that is the
        //image the compositor samples. Writing viewport.colour instead put every translucent
        //pixel, and every flat water pixel, into an image nothing composites back to the screen.
        //-Dvoxy.directDrawOpaque=true: same six indices, opaque pipeline, to tell a broken
        //pipeline apart from empty geometry.
        var passPipeline = Boolean.getBoolean("voxy.directDrawOpaque") ? this.terrainOpaque : this.terrainTranslucent;
        this.renderTerrain(viewport, viewport.colourSSAO, passPipeline, TRANSLUCENT_OFFSET * 5L * 4, 4 * 4, maxDraw);
        this.probeTexel(viewport);
        if (countWater) {
            //The copy is queued right after the draw and before next frame's zeroing, so
            //the value read is this frame's count even if the callback lands later.
            this.ctx.barrier(VK_PIPELINE_STAGE_VERTEX_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            if ((this.waterQuadStatsFrame++ % 20) == 0) {
                this.probeSampleW = viewport.width;
                this.probeSampleH = viewport.height;
                this.downloadStream.download(this.translucentWaterQuadCounter, 0, 448,
                        (ptr, size) -> {
                            VoxyDebugFluidStats.waterQuadsDrawn(MemoryUtil.memGetInt(ptr));
                            me.cortex.voxy.common.Logger.info("Voxy waterfar far="
                                    + MemoryUtil.memGetInt(ptr + 296L) + " inframe="
                                    + MemoryUtil.memGetInt(ptr + 300L));
                            for (int l = 0; l < 5; l++) {
                                long b = ptr + 304L + l * 28L;
                                if (MemoryUtil.memGetFloat(b + 24L) == 0.0f) continue;
                                me.cortex.voxy.common.Logger.info("Voxy waterlevel lvl="
                                        + (int) MemoryUtil.memGetFloat(b)
                                        + " rgb=(" + Math.round(MemoryUtil.memGetFloat(b + 4L) * 255f)
                                        + " " + Math.round(MemoryUtil.memGetFloat(b + 8L) * 255f)
                                        + " " + Math.round(MemoryUtil.memGetFloat(b + 12L) * 255f)
                                        + ") a=" + MemoryUtil.memGetFloat(b + 16L)
                                        + " light=" + MemoryUtil.memGetFloat(b + 20L));
                            }
                            if (MemoryUtil.memGetFloat(ptr + 4L + 42L * 4L) != 0.0f) {
                                me.cortex.voxy.common.Logger.info("Voxy waterface: face="
                                        + (int) (MemoryUtil.memGetFloat(ptr + 4L + 42L * 4L) - 1.0f));
                            }
                            for (int i = 0; i < 6; i++) {
                                long b = ptr + 4L + i * 28L;
                                if (i < 3) {
                                    if (MemoryUtil.memGetFloat(b + 24L) == 0.0f) continue;
                                    if (i == 1 && this.probeBox == null
                                            && MemoryUtil.memGetInt(ptr + 200L) != 0) {
                                        //Four normalised corners -> the quad's pixel box.
                                        float nx = 2f, ny = 2f, xx = -2f, xy = -2f;
                                        for (int c = 0; c < 4; c++) {
                                            float cx = MemoryUtil.memGetFloat(ptr + 204L + c * 8L);
                                            float cy = MemoryUtil.memGetFloat(ptr + 208L + c * 8L);
                                            nx = Math.min(nx, cx); xx = Math.max(xx, cx);
                                            ny = Math.min(ny, cy); xy = Math.max(xy, cy);
                                        }
                                        //Vulkan puts y=+1 at the TOP of the frame, so the
                                        //row is (1 - (y/w*0.5+0.5))*height, not the reverse.
                                        this.probeBox = new float[] {
                                                (nx * 0.5f + 0.5f) * this.probeSampleW,
                                                (1f - (xy * 0.5f + 0.5f)) * this.probeSampleH,
                                                (xx * 0.5f + 0.5f) * this.probeSampleW,
                                                (1f - (ny * 0.5f + 0.5f)) * this.probeSampleH};
                                        me.cortex.voxy.common.Logger.info("Voxy waterbox min=("
                                                + Math.round(this.probeBox[0]) + " " + Math.round(this.probeBox[1])
                                                + ") max=(" + Math.round(this.probeBox[2]) + " "
                                                + Math.round(this.probeBox[3]) + ")");
                                    }
                                    me.cortex.voxy.common.Logger.info("Voxy waterprobe slot=" + i
                                            + " lodScale=" + MemoryUtil.memGetFloat(b)
                                            + " base=(" + MemoryUtil.memGetFloat(b + 4L)
                                            + " " + MemoryUtil.memGetFloat(b + 8L)
                                            + " " + MemoryUtil.memGetFloat(b + 12L)
                                            + ") clip=(" + MemoryUtil.memGetFloat(b + 16L)
                                            + " " + MemoryUtil.memGetFloat(b + 20L)
                                            + " " + MemoryUtil.memGetFloat(b + 24L) + ")");
                                    long hy = ptr + 236L + i * 20L;
                                    me.cortex.voxy.common.Logger.info("Voxy waterheight slot=" + i
                                            + " pointY=" + MemoryUtil.memGetFloat(hy)
                                            + " corners=" + (int) MemoryUtil.memGetFloat(hy + 4L)
                                            + "," + (int) MemoryUtil.memGetFloat(hy + 8L)
                                            + "," + (int) MemoryUtil.memGetFloat(hy + 12L)
                                            + "," + (int) MemoryUtil.memGetFloat(hy + 16L));
                                } else {
                                    if (MemoryUtil.memGetFloat(b) == 0.0f
                                            && MemoryUtil.memGetFloat(b + 4L) == 0.0f
                                            && MemoryUtil.memGetFloat(b + 8L) == 0.0f) continue;
                                    me.cortex.voxy.common.Logger.info("Voxy watercolour slot=" + i
                                            + " rgba=(" + MemoryUtil.memGetFloat(b)
                                            + " " + MemoryUtil.memGetFloat(b + 4L)
                                            + " " + MemoryUtil.memGetFloat(b + 8L)
                                            + " " + MemoryUtil.memGetFloat(b + 12L)
                                            + ") uv=(" + MemoryUtil.memGetFloat(b + 16L)
                                            + " " + MemoryUtil.memGetFloat(b + 20L)
                                            + ") atlasA=" + MemoryUtil.memGetFloat(b + 24L));
                                }
                            }
                        });
            }
        }
    }

    /**
     * Copies the one colourSSAO texel the far water probe lands on, once per run, right
     * after the translucent draw. Its alpha is the compositor mask at that pixel.
     */
    private void probeTexel(VkViewport viewport) {
        if (this.probeTexelDone || this.probeBox == null) return;
        this.probeTexelDone = true;
        //Nine pixels inside the quad: 25, 50 and 75 percent along both edges.
        int[][] grid = new int[9][2];
        for (int gy = 0; gy < 3; gy++) {
            for (int gx = 0; gx < 3; gx++) {
                float fx = 0.25f + 0.25f * gx;
                float fy = 0.25f + 0.25f * gy;
                int px = Math.round(this.probeBox[0] + (this.probeBox[2] - this.probeBox[0]) * fx);
                int py = Math.round(this.probeBox[1] + (this.probeBox[3] - this.probeBox[1]) * fy);
                grid[gy * 3 + gx][0] = Math.max(0, Math.min(viewport.colourSSAO.width - 1, px));
                grid[gy * 3 + gx][1] = Math.max(0, Math.min(viewport.colourSSAO.height - 1, py));
            }
        }
        var img = viewport.colourSSAO;
        img.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var region = org.lwjgl.vulkan.VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(0).bufferRowLength(0).bufferImageHeight(0);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.imageOffset().set(0, 0, 0);
            region.imageExtent().set(1, 1, 1);
            for (int i = 0; i < 9; i++) {
                region.bufferOffset(i * 4L);
                region.imageOffset().set(grid[i][0], grid[i][1], 0);
                vkCmdCopyImageToBuffer(this.ctx.cmd(), img.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        this.probeTexelBuffer.buffer, region);
            }
        }
        img.transition(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        this.downloadStream.download(this.probeTexelBuffer, 0, 36, (ptr, size) -> {
            for (int i = 0; i < 9; i++) {
                int v = MemoryUtil.memGetInt(ptr + i * 4L);
                me.cortex.voxy.common.Logger.info("Voxy watergrid i=" + i
                        + " px=" + grid[i][0] + " py=" + grid[i][1]
                        + " rgba=(" + (v & 0xFF) + " " + ((v >> 8) & 0xFF) + " " + ((v >> 16) & 0xFF)
                        + " " + ((v >> 24) & 0xFF) + ")");
            }
        });
    }

    /** Draws the recorded flat ocean quads, one instance of six vertices per quad. */
    /** Called once per frame by the render core, after the translucent pass and before the
     * composite, so no early return inside the passes can skip it. */
    public void renderFlatWaterFinal(VkViewport viewport) {
        //Logged before every guard, so a skip names itself instead of looking like a silent pass.
        int b = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.byteSize();
        if ((this.flatWaterCalls++ % 120) == 0) {
            me.cortex.voxy.common.Logger.info("Voxy flatwater state: bytes=" + b + " quads=" + (b / 24)
                    + " pipeline=" + (this.flatWaterPipeline != null)
                    + " buffer=" + (this.flatWaterBuffer != null)
                    + " passFlag=" + FLAT_WATER_PASS);
        }
        this.renderFlatWater(viewport);
    }

    private void renderFlatWater(VkViewport viewport) {
        if (!FLAT_WATER_PASS || this.flatWaterPipeline == null || this.flatWaterBuffer == null) return;
        int bytes = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.byteSize();
        int quads = bytes / 24;
        if (quads == 0) return;
        if (bytes > this.flatWaterBuffer.sizeBytes()) return;//hard ceiling, never overrun
        //One line every sixty calls: the pass reached, the buffer size it saw, the instances asked.
        if ((this.flatWaterCalls++ % 60) == 0) {
            me.cortex.voxy.common.Logger.info("Voxy flatwater pass: calls=" + this.flatWaterCalls
                    + " bytes=" + bytes + " instances=" + quads);
        }

        long ptr = this.uploadStream.upload(this.flatWaterBuffer, 0, bytes);
        var src = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.data();
        for (int i = 0; i < bytes; i++) {
            MemoryUtil.memPutByte(ptr + i, src.get(i));
        }
        this.uploadStream.commit();

        var cmd = this.ctx.cmd();
        this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
        this.beginRendering(cmd, viewport, viewport.colourSSAO);
        this.drawFlatWater(cmd, viewport, quads);
        this.ctx.passes().end(cmd);
        //Make the attachment writes visible to the compositor's sampled read.
        this.ctx.barrier(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    }

    /** The flat draw alone: pipeline, window, scissor and one instanced draw in the open scope. */
    private void drawFlatWater(VkCommandBuffer cmd, VkViewport viewport, int quads) {
        if ((this.flatWaterCalls++ % 120) == 0) {
            me.cortex.voxy.common.Logger.info("Voxy flatwater window: viewport=" + viewport.width + "x"
                    + viewport.height + " attach=colourSSAO " + viewport.colourSSAO.width + "x"
                    + viewport.colourSSAO.height + " colour=" + viewport.colour.width + "x"
                    + viewport.colour.height);
        }
        this.flatWaterPipeline.bind(cmd);
        VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
        try (var b = this.flatWaterPipeline.binder()) {
            b.ubo(0, this.uniform)
                    .ssbo(1, this.flatWaterBuffer)
                    .push(cmd);
        }
        int fb = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.byteSize();
        me.cortex.voxy.common.Logger.info("Voxy flatwater draw: quads=" + quads + " bytes=" + fb
                + " firstVertex=0 vertices=6 instances=" + quads);
        org.lwjgl.vulkan.VK10.vkCmdDraw(cmd, 6, quads, 0, 0);
    }

    /** Same draw, but inside the terrain pass scope that is already open. */
    private void renderFlatWaterInScope(VkViewport viewport) {
        if (!FLAT_WATER_PASS || this.flatWaterPipeline == null || this.flatWaterBuffer == null) return;
        int bytes = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.byteSize();
        int quads = bytes / 24;
        if (quads == 0 || bytes > this.flatWaterBuffer.sizeBytes()) return;
        long ptr = this.uploadStream.upload(this.flatWaterBuffer, 0, bytes);
        var src = me.cortex.voxy.client.core.rendering.building.FlatWaterQuads.data();
        for (int i = 0; i < bytes; i++) {
            MemoryUtil.memPutByte(ptr + i, src.get(i));
        }
        this.uploadStream.commit();
        var cmd = this.ctx.cmd();
        this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
                VK_ACCESS_SHADER_READ_BIT);
        this.drawFlatWater(cmd, viewport, quads);
    }

    private void renderTerrain(VkViewport viewport, me.cortex.voxy.client.core.vk.VkImage2D color, VkShaderPipeline pipeline,
                               long indirectOffset, long drawCountOffset, int maxDrawCount) {
        var cmd = this.ctx.cmd();
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDEX_READ_BIT);

        //Always LOAD: the compositor's setup pass clears colour and depth at the start of
        //the frame, and every terrain pass draws on what the earlier passes left.
        this.beginRendering(cmd, viewport, color);
        pipeline.bind(cmd);
        VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
        long lightmapView = VkFrameHost.lightmapView();
        try (var b = pipeline.binder()) {
            b.ubo(0, this.uniform)
                    .ssbo(1, this.geometry.geometryBuffer())
                    .ssbo(3, this.modelStore.modelBuffer)
                    .ssbo(4, this.modelStore.modelColourBuffer)
                    .ssbo(5, viewport.positionScratchBuffer)
                    .ssbo(11, this.translucentWaterQuadCounter)
                    .sampler(8, this.modelStore.atlas.view, this.modelStore.atlasSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .sampler(9, lightmapView, this.lightmapSampler, MinecraftVkHost.IMAGE_LAYOUT)
                    .sampler(10, viewport.depthBoundSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .push(cmd);
        }
        vkCmdBindIndexBuffer(cmd, this.indexBuffer.buffer, 0, VK_INDEX_TYPE_UINT16);
        //-Dvoxy.directDrawTest=true: the translucent pass issues one plain draw of six
        //indices, so the indirect mechanism cannot be the reason nothing appears.
        if (DEBUG_DIRECT_DRAW) {
            org.lwjgl.vulkan.VK10.vkCmdDrawIndexed(cmd, 6, 6, 0, 0, 0);
        } else if (this.ctx.vk().hasDrawIndirectCount) {
            //Tight-count path: the GPU reads the actual draw count from the count
            // buffer each frame. Requires the drawIndirectCount Vulkan 1.2 feature
            // to be enabled on the device — desktop Vulkan (NVIDIA/AMD/Intel) enables
            // it; MoltenVK does not (see the else branch).
            vkCmdDrawIndexedIndirectCount(cmd,
                    viewport.drawCallBuffer.buffer, indirectOffset,
                    viewport.drawCountCallBuffer.buffer, drawCountOffset,
                    maxDrawCount, 5 * 4);
        } else {
            //MoltenVK/macOS fixed-count fallback: drawIndirectCount is not enabled
            // on MC's adopted Vulkan device (MC's DeviceFeatures record does not
            // even track it), and calling the function without the feature enabled
            // is invalid usage that MoltenVK degenerates. The drawCallBuffer slice
            // for this pass is zeroed per frame in buildDrawCalls (gated to this
            // fallback path) so trailing slots past the actual command count read
            // instanceCount=0 (no-op draws); a fixed-count multi-draw over the
            // clamped maxDrawCount is therefore correct, just less tight.
            vkCmdDrawIndexedIndirect(cmd, viewport.drawCallBuffer.buffer, indirectOffset, maxDrawCount, 5 * 4);
        }
        if (this.flatWaterPending) {
            this.flatWaterPending = false;
            this.renderFlatWaterInScope(viewport);
        }
        this.ctx.passes().end(cmd);
    }

    /**
     * Begin the offscreen LOD render pass over the offscreen targets (always LOAD; clears
     * happen in the depth-setup pass). {@code colorView} selects the colour
     * attachment (main colour vs SSAO output); 0 = depth-only.
     */
    private void beginRendering(VkCommandBuffer cmd, VkViewport viewport,
                                me.cortex.voxy.client.core.vk.VkImage2D color) {
        this.ctx.passes().begin(cmd, me.cortex.voxy.client.core.vk.VkRenderPasses.LOAD,
                color == null ? 0 : color.view,
                color == null ? VK_FORMAT_UNDEFINED : color.format,
                viewport.depthStencil.view, viewport.depthStencil.format,
                viewport.width, viewport.height,
                0f, 0f, 0f, 0f, 1f, 0);
    }

    public void free() {
        this.prep.free();
        this.cmdGen.free();
        this.prefixSum.free();
        this.translucentGen.free();
        this.cullRaster.free();
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.terrainTranslucent.free();
            if (this.terrainTemporal != null) this.terrainTemporal.free();
        }
        //depthBoundSampler/lightmapSampler come from VkImage2D.createSampler's
        // device-lifetime cache (shared handles); never destroy them per-object
        // (multi-free vkDestroySampler -> SIGSEGV on world unload).
        this.uniform.free();
        this.distanceCountBuffer.free();
        this.translucentWaterQuadCounter.free();
        this.probeTexelBuffer.free();
        this.indexBuffer.free();
    }
}
