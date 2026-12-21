package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.TerrainShadowMap;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.VkDynamicRendering;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.building.VoxyDebugFluidStats;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkCmd;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkRenderPasses;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.common.Logger;
import net.minecraft.world.level.CardinalLighting;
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
    //The stencil bits of the translucent passes. The setup pass writes the first one where the LOD may draw; the
    // translucent passes add the other two, and the setup pass clears them again next frame.
    private static final int STENCIL_LOD_ALLOWED = 1;
    private static final int STENCIL_WATER_IN_FRONT = 2;//a water fragment lies in front of the opaque LOD terrain
    private static final int STENCIL_WATER_BLENDED = 4;//the nearest water has blended at this pixel
    //quads.frag reads the copy of the opaque depth here (TRANSLUCENT_BEHIND_WATER).
    private static final int OPAQUE_DEPTH_COPY_BINDING = 12;
    //Water quads grow past their cells (FLUID_EDGE_EPSILON), so neighbouring quads of one sheet overlap in one plane,
    // and each keeps its own light. Rounding gives the overlapping faces slightly different depths. The nearest-water
    // pass moves its fragments this much closer before it compares them with the stored water depth, so every face of
    // that plane passes and the first one drawn takes the blend, as in the earlier order. Without it the rounding
    // picks the face, and the shading of the water changed where the faces differ in light (the shadow of the test
    // field platform). The constant part counts last-bit steps, the slope part the depth change across one pixel.
    // -Dvoxy.waterDepthBias and -Dvoxy.waterDepthBiasSlope set them; 0 turns a part off.
    private static final float WATER_DEPTH_BIAS = Float.parseFloat(System.getProperty("voxy.waterDepthBias", "16"));
    private static final float WATER_DEPTH_BIAS_SLOPE = Float.parseFloat(System.getProperty("voxy.waterDepthBiasSlope", "1"));

    //Draw-command offsets shared with the cmdgen/translucent shader defines.
    private static final int TRANSLUCENT_OFFSET = VkViewport.OPAQUE_DRAW_COUNT;
    private static final int TEMPORAL_OFFSET = TRANSLUCENT_OFFSET + VkViewport.TRANSLUCENT_DRAW_COUNT;

    private final VkFrameCtx ctx;
    private final VkUploadStream uploadStream;
    private final VkDownloadStream downloadStream;
    private final RenderProperties properties;
    private final VkSectionGeometryData geometry;
    private final VkModelStore modelStore;
    private final VkGpuTimer gpuTimer;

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
    private final VkPackLighting packLighting;
    private VkShaderPipeline terrainTemporal;//only built when the temporal tint is asked for
    //The translucent quads are drawn five times over the same draws, see renderTranslucent: the nearest water depth,
    // the other translucent quads behind that water, the nearest water colour, the other translucent quads in front
    // of it, and the depth of the other translucent quads.
    private VkShaderPipeline terrainTranslucentFluidDepth;
    private VkShaderPipeline terrainTranslucentOtherBehindWater;
    private VkShaderPipeline terrainTranslucentFluidNearest;
    private VkShaderPipeline terrainTranslucentOther;
    private VkShaderPipeline terrainTranslucentOtherDepth;
    //-Dvoxy.translucentBehindWater=false, the order before it, for comparison: fluid quads, then the other
    // translucent quads, both blending without depth writes, then every translucent quad again for depth only. Read
    // every frame, so a test can switch it while the game runs.
    private VkShaderPipeline terrainTranslucentFluid;
    private VkShaderPipeline terrainTranslucentDepth;
    private boolean lastTranslucentBehindWater = true;
    //Copies the opaque LOD depth before the translucent passes; the pass that draws behind the water reads the copy.
    private final VkShaderPipeline copyOpaqueDepth;
    //-Dvoxy.translucentDepthPass=false, for comparison: the fluid and other passes write depth as they blend, and the
    // depth-only pass is left out. Read every frame, so a test can switch it while the game runs.
    private VkShaderPipeline terrainTranslucentFluidWritingDepth;
    private VkShaderPipeline terrainTranslucentOtherWritingDepth;
    private boolean lastTranslucentDepthPass = true;
    //False when a debug switch takes the depth test that splits the other translucent quads between the passes behind
    // and in front of the water (see ensureTerrainPipelines); the earlier order is drawn then.
    private boolean behindWaterOrderAllowed = true;
    private int pipelineColorFormat = -1, pipelineDepthFormat = -1;
    //The -Dvoxy.translucentSkipBound value the terrain pipelines were built with; a new value rebuilds them.
    private String pipelineTranslucentSkipBound;
    //Whether the terrain pipelines were built with smooth lighting on (see addAdjacentBlockShade); a change rebuilds them.
    // Changing the option also re-creates the whole render system (MixinLevelExtractor), so this is a second guard
    private boolean pipelineSmoothLighting;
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

    public VkTerrainRenderer(TerrainShadowMap shadows, VkFrameCtx ctx, VkUploadStream uploadStream, VkDownloadStream downloadStream,
                             RenderProperties properties, VkSectionGeometryData geometry, VkModelStore modelStore,
                             VkGpuTimer gpuTimer) {
        this.packLighting = new VkPackLighting(shadows);
        this.ctx = ctx;
        this.uploadStream = uploadStream;
        this.downloadStream = downloadStream;
        this.properties = properties;
        this.geometry = geometry;
        this.modelStore = modelStore;
        this.gpuTimer = gpuTimer;

        this.uniform = new VkBuffer(ctx, 1024).zero();
        this.distanceCountBuffer = new VkBuffer(ctx, 1024L * 4 + VkViewport.TRANSLUCENT_DRAW_COUNT * 4L).zero();
        //4 bytes for the quad count, then 21 floats: three water probe slots (lodScale,
        //base xy,z, clip x,z,w), read back with the count.
        this.translucentWaterQuadCounter = new VkBuffer(ctx, 512).zero();
        this.probeTexelBuffer = new VkBuffer(ctx, 64, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);

        //Shared index buffer: u16 quad pattern + u16 cube indices at CUBE_INDEX_OFFSET
        this.indexBuffer = new VkBuffer(ctx, SharedIndexBuffer.CUBE_INDEX_OFFSET + 6 * 2 * 3 * 2L);
        {
            var quads = SharedIndexBuffer.generateQuadIndicesShort(SharedIndexBuffer.MAX_QUADS_PER_DRAW);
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
        //Only with -Dvoxy.flatWaterPass=true: built without the pass, the buffer and the pipeline
        //cost 4.8 MB and a pipeline compile per renderer, and were never freed.
        this.flatWaterBuffer = FLAT_WATER_PASS ? new VkBuffer(this.ctx, 24L * 200_000) : null;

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

        this.copyOpaqueDepth = new VkShaderPipeline(ctx, "copy_opaque_depth.comp",
                VkShaderSource.load("voxy:lod/vulkan/copy_opaque_depth.comp", VkShaderSource.defs().build()),
                0, List.of(VkShaderPipeline.sampler(0), VkShaderPipeline.image(1)));

        //================= raster cull pipeline (depth-only, no writes) =================
        var cullDesc = new VkShaderPipeline.GfxDesc();
        cullDesc.name = "cullraster";
        boolean coverage = StreamedBoundStore.CULL_COVERED && !Boolean.getBoolean("voxy.debugNoChunkBound");
        var cullDefines = VkShaderSource.defs().props(properties).defIf("SODIUM_COVERAGE", coverage).build();
        cullDesc.vertGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.vert", cullDefines);
        cullDesc.fragGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.frag", cullDefines);
        cullDesc.colorFormat = VK_FORMAT_UNDEFINED;
        cullDesc.depthFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.stencilFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.depthTest = true;
        cullDesc.depthWrite = false;
        cullDesc.colorWrite = false;
        cullDesc.depthCompare = VkCmd.closerEqual(this.properties);
        cullDesc.bindings = new java.util.ArrayList<>(List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1),
                VkShaderPipeline.ssbo(2), VkShaderPipeline.ssbo(3)));
        if (coverage) cullDesc.bindings.add(VkShaderPipeline.sampler(4));
        this.cullRaster = new VkShaderPipeline(ctx, cullDesc);
    }

    private void ensureTerrainPipelines(VkViewport viewport, boolean reload) {
        int cf = viewport.colour.format;
        int df = viewport.depthStencil.format;
        String translucentSkipBound = translucentSkipBound();
        boolean smoothLighting = smoothLightingIsOn();
        if (!reload && this.terrainOpaque != null && cf == this.pipelineColorFormat && df == this.pipelineDepthFormat
                && translucentSkipBound.equals(this.pipelineTranslucentSkipBound)
                && smoothLighting == this.pipelineSmoothLighting) return;
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.freeTranslucentPipelines();
        }
        if (this.flatWaterPipeline != null) {
            //Built for the old formats too; the clone below builds it again.
            this.flatWaterPipeline.free();
            this.flatWaterPipeline = null;
        }
        var cardinalLight = net.minecraft.client.Minecraft.getInstance().level.cardinalLighting();
        String vert = VkShaderSource.load("voxy:lod/gl46/quads3.vert", addAdjacentBlockShade(VkShaderSource.defs().props(this.properties)
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                //-Dvoxy.waterForceCenter=true: far quads land as a fixed square at the centre.
                .defIf("VOXY_WATER_FORCE_CENTER", Boolean.getBoolean("voxy.waterForceCenter"))
                .defIf("VOXY_WATER_SCALE_100", Boolean.getBoolean("voxy.waterScale100"))
                .def("NO_SHADE_FACE_TINT", cardinalLight.up())
                .def("UP_FACE_TINT", cardinalLight.up())
                .def("DOWN_FACE_TINT", cardinalLight.down())
                .def("Z_AXIS_FACE_TINT", cardinalLight.north())
                .def("X_AXIS_FACE_TINT", cardinalLight.east()), smoothLighting)
                .build());

        //Binding 11 carries the debug water-quad counter. Only the translucent vertex
        //module declares it, so the other passes leave the slot unused.
        var bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(3),
                VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5), VkShaderPipeline.ssbo(11),
                VkShaderPipeline.sampler(8), VkShaderPipeline.sampler(9), VkShaderPipeline.sampler(10));
        //The pass that draws behind the water also reads the copy of the opaque depth.
        var bindingsBehindWater = new java.util.ArrayList<>(bindings);
        bindingsBehindWater.add(VkShaderPipeline.sampler(OPAQUE_DEPTH_COPY_BINDING));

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
                .defIf("VOXY_DEBUG_WATER_TINT_BY_LEVEL", Boolean.getBoolean("voxy.debugWaterTintByLevel"))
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
        this.terrainOpaque = this.packLighting.opaque(this.ctx, opaque);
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
        //Every translucent quad takes the chunk-bound discard, as the opaque quads do and as on the OpenGL port: a LOD
        //fragment inside the loaded chunk sections is dropped, because Minecraft draws that place itself. The water
        //once skipped it (commit a8cca2a2), which drew the LOD water under Minecraft's water wherever the LOD may
        //draw, and that made the light band on the water along the edge of the loaded chunks. Glass did the same:
        //the LOD copy of a loaded glass panel blended under Minecraft's panel. See docs/WATER_CONTRACT.md, "The chunk
        //bound". -Dvoxy.translucentSkipBound=water brings back the skip for fluid quads only, =all for every
        //translucent quad (the rule before), for comparison.
        translucentDefs.defIf("VOXY_TRANSLUCENT_SKIP_BOUND_FLUID", translucentSkipBound.equals("water"));
        translucentDefs.defIf("VOXY_TRANSLUCENT_SKIP_BOUND_ALL", translucentSkipBound.equals("all"));
        Logger.info("Voxy translucent: chunk-bound discard skipped for " + translucentSkipBound
                + " (-Dvoxy.translucentSkipBound)");
        if (Boolean.getBoolean("voxy.debugWaterTint")) {
            //Paints every fluid quad magenta, whichever pass draws it.
            translucentDefs.def("VOXY_DEBUG_WATER_TINT");
            //-Dvoxy.debugWaterTintByLevel=true paints them by LOD level instead, see quads.frag
            translucentDefs.defIf("VOXY_DEBUG_WATER_TINT_BY_LEVEL", Boolean.getBoolean("voxy.debugWaterTintByLevel"));
            Logger.info("Voxy debug: water quads painted magenta"
                    + (Boolean.getBoolean("voxy.debugWaterTintByLevel") ? ", coloured by LOD level" : ""));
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
        //The translucent passes share the fragment module; each has its own vertex module, which picks the quads
        //that pass draws (see renderTranslucent).
        var fluidPass = new VkShaderPipeline.GfxDesc();
        fluidPass.name = "terrain-translucent-fluid";
        fluidPass.vertGlsl = this.translucentVertexSource(cardinalLight, "TRANSLUCENT_FLUID_QUADS_ONLY", true, smoothLighting);
        fluidPass.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", translucentDefs.build());
        fluidPass.colorFormat = cf;
        fluidPass.depthFormat = df;
        fluidPass.stencilFormat = df;
        //One switch per test, so a probe can name the guilty one instead of guessing:
        //-Dvoxy.debugNoDepthTest drops the depth test, -Dvoxy.debugNoStencil drops the
        //stencil test, and -Dvoxy.debugWaterNoCull drops both. They change every translucent
        //pass, since each copies this description (the flat water below copies its depth test);
        //the opaque and temporal passes keep both tests.
        final boolean noDepth = DEBUG_WATER_NO_CULL || Boolean.getBoolean("voxy.debugNoDepthTest");
        final boolean noStencil = DEBUG_WATER_NO_CULL || Boolean.getBoolean("voxy.debugNoStencil");
        final boolean waterDepthEqual = Boolean.getBoolean("voxy.waterDepthEqual");
        //The default order splits the other translucent quads by the depth test: the pass behind the water keeps the
        //faces at or behind the water depth, the pass in front keeps the faces strictly in front of it. With no depth
        //test both passes keep every face, and with -Dvoxy.waterDepthEqual the pass in front copies the "closer or
        //equal" compare below, so both keep a face at the water depth. Either way that face blends twice. These
        //switches therefore draw the earlier order (-Dvoxy.translucentBehindWater=false), which draws each face once.
        //-Dvoxy.debugNoStencil keeps the split: the depth test alone separates the two passes.
        this.behindWaterOrderAllowed = !noDepth && !waterDepthEqual;
        if (!this.behindWaterOrderAllowed) {
            Logger.info("Voxy translucent: noDepth=" + noDepth + " waterDepthEqual=" + waterDepthEqual
                    + ", so the translucent faces behind water are not drawn before it");
        }
        fluidPass.depthTest = !noDepth;
        //No depth writes while blending. Quads are sorted far to near only within one face direction, so a nearer
        //face of another direction can be drawn first; with depth writes on, the farther face then failed the depth
        //test and was lost. Without them it still blends. The depth-only pass below writes the translucent depth
        //afterwards, which the composite needs: it drops every pixel where Voxy has no depth.
        fluidPass.depthWrite = false;
        //The strict "closer" compare once dropped the second of two overlapping water quads at the same depth. That
        //needed this pass to write depth; now the compare tests against the opaque LOD terrain only, and the stencil
        //below keeps the overlap band to one blend. -Dvoxy.waterDepthEqual=true uses the "closer or equal" compare.
        //VkCmd.closer, not RenderProperties.closerDepthCompare: the latter returns the
        //OpenGL constants, which are not valid VkCompareOp values.
        fluidPass.depthCompare = waterDepthEqual ? VkCmd.closerEqual(this.properties) : VkCmd.closer(this.properties);
        //-Dvoxy.debugWaterNoBlend=true draws the translucent pass with blending
        //off, so water turns solid where the pass reaches the screen: if it stays
        //the same, the machine is not drawing this pass at all.
        fluidPass.blend = !DEBUG_WATER_NO_BLEND;
        if (DEBUG_WATER_NO_BLEND) {
            me.cortex.voxy.common.Logger.info("Voxy debug: translucent pass drawn without blending");
        }
        //One blend per pixel among the fluid quads. The water sheet grows every quad past its
        //cells to close the cracks, so two quads overlap on that band. The depth compare cannot
        //separate them: the two quads land within one depth unit of each other, so the second
        //one passes about half the time and the band blends twice, which reads as a grid of tiles.
        //The stencil can: the first fragment of a pixel turns the stencil from 1 to 2, and
        //every later fragment of the fluid pass fails the test. The setup pass rewrites the
        //stencil every frame, so nothing carries over.
        //-Dvoxy.waterOnce=false keeps the plain equal test: every water layer blends and the
        //grid of tiles shows, for comparison. It does not change the other translucent quads.
        boolean waterOnce = Boolean.parseBoolean(System.getProperty("voxy.waterOnce", "true"));
        fluidPass.stencilConsumeOnce = !noStencil && waterOnce;
        fluidPass.stencilTestEqual1 = !noStencil && !waterOnce;
        if (waterOnce) {
            me.cortex.voxy.common.Logger.info("Voxy water: one blend per pixel (stencil consume)");
        }
        if (noDepth || noStencil) {
            me.cortex.voxy.common.Logger.info("Voxy debug: translucent pass noDepth=" + noDepth
                    + " noStencil=" + noStencil);
        }
        fluidPass.bindings = bindings;
        // Match desktop Voxy. The pack handles all translucent materials in one draw.
        if (this.terrainOpaque.packOutputs) {
            fluidPass.vertGlsl = this.translucentVertexSource(cardinalLight, null, false, smoothLighting);
            fluidPass.depthWrite = true;
            fluidPass.stencilConsumeOnce = false;
            fluidPass.stencilTestEqual1 = !noStencil;
            this.irisTranslucent = this.packLighting.translucent(this.ctx, fluidPass);
            this.pipelineColorFormat = cf;
            this.pipelineDepthFormat = df;
            this.pipelineTranslucentSkipBound = translucentSkipBound;
            this.pipelineSmoothLighting = smoothLighting;
            return;
        }
        this.terrainTranslucentFluid = this.packLighting.translucent(this.ctx, fluidPass);

        //The other translucent quads (ice, glass, slime and the rest) blend on every layer, as
        //in loaded chunks: RenderDataFactory sorts them far to near. Their stencil test passes on
        //1 and on the 2 the fluid pass leaves, so they still draw over water.
        var otherPass = fluidPass.copy();
        otherPass.name = "terrain-translucent-other";
        otherPass.vertGlsl = this.translucentVertexSource(cardinalLight, "TRANSLUCENT_OTHER_QUADS_ONLY", false, smoothLighting);
        otherPass.stencilConsumeOnce = false;
        otherPass.stencilTestEqual1 = false;
        otherPass.stencilTestAtLeast1 = !noStencil;
        this.terrainTranslucentOther = this.packLighting.translucent(this.ctx, otherPass);

        //Depth only, after both colour passes: every translucent quad again, so the depth buffer ends with the nearest
        //translucent depth. The vertex module has no quad-kind define, so it keeps fluid and other quads alike; the
        //fragment module is the colour passes' own, so a fragment they discarded writes no depth here either.
        //The stencil test passes on 1 or more and writes nothing. An equal-1 test would skip the pixels where the
        //fluid pass turned the stencil to 2, so water with only sky behind it would get no depth and the composite
        //would drop it.
        var depthPass = otherPass.copy();
        depthPass.name = "terrain-translucent-depth";
        depthPass.vertGlsl = this.translucentVertexSource(cardinalLight, null, false, smoothLighting);
        depthPass.colorWrite = false;
        depthPass.blend = false;
        depthPass.depthWrite = !DEBUG_WATER_NO_CULL;
        depthPass.depthCompare = VkCmd.closerEqual(this.properties);
        this.terrainTranslucentDepth = new VkShaderPipeline(this.ctx, depthPass);

        //-Dvoxy.translucentDepthPass=false: the same two colour passes, each writing depth as it blends.
        var fluidPassWritingDepth = fluidPass.copy();
        fluidPassWritingDepth.name = "terrain-translucent-fluid-writing-depth";
        fluidPassWritingDepth.depthWrite = !DEBUG_WATER_NO_CULL;
        this.terrainTranslucentFluidWritingDepth = this.packLighting.translucent(this.ctx, fluidPassWritingDepth);
        var otherPassWritingDepth = otherPass.copy();
        otherPassWritingDepth.name = "terrain-translucent-other-writing-depth";
        otherPassWritingDepth.depthWrite = !DEBUG_WATER_NO_CULL;
        this.terrainTranslucentOtherWritingDepth = this.packLighting.translucent(this.ctx, otherPassWritingDepth);
        //The fluid depth pass of the default order draws the same water quads as the nearest water pass, so only the
        // nearest water pass counts them
        String fluidVertexWithoutCount = this.translucentVertexSource(cardinalLight, "TRANSLUCENT_FLUID_QUADS_ONLY",
                false, smoothLighting);
        this.buildBehindWaterPipelines(fluidPass, fluidVertexWithoutCount, otherPass, waterOnce, noStencil,
                translucentDefs.build(), bindingsBehindWater);
        me.cortex.voxy.common.Logger.info("Voxy translucent: water depth, the other translucent quads behind the water,"
                + " the nearest water, the other translucent quads in front of it, their depth"
                + " (-Dvoxy.translucentBehindWater=false: fluid quads, then the other translucent quads, then the depth"
                + " of both)");

        //Flat ocean: a clone of the fluid pass description, so no field can be silently missing.
        //Only the shaders, the name and the bindings differ from the fluid pass.
        if (FLAT_WATER_PASS && this.flatWaterPipeline == null && this.flatVertSrc != null) {
            var flat = new VkShaderPipeline.GfxDesc();
            flat.name = "flatwater";
            flat.vertGlsl = this.flatVertSrc;
            flat.fragGlsl = this.flatFragSrc;
            flat.colorFormat = fluidPass.colorFormat;
            flat.depthFormat = fluidPass.depthFormat;
            flat.stencilFormat = fluidPass.stencilFormat;
            flat.depthTest = fluidPass.depthTest;
            flat.depthWrite = false;
            flat.depthCompare = fluidPass.depthCompare;
            flat.blend = false;
            flat.stencilTestEqual1 = fluidPass.stencilTestEqual1;
            flat.stencilWriteAlways1 = false;
            flat.topology = fluidPass.topology;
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
        this.pipelineTranslucentSkipBound = translucentSkipBound;
        this.pipelineSmoothLighting = smoothLighting;
    }

    //The Smooth Lighting video option (Options.ambientOcclusion). Only smooth lighting darkens a face by the block in front
    private static boolean smoothLightingIsOn() {
        return net.minecraft.client.Minecraft.getInstance().options.ambientOcclusion().get();
    }

    //Defines ADJACENT_BLOCK_SHADE for the terrain vertex shader while smooth lighting is on, see
    // computeAdjacentBlockShade in lod/quad_util.glsl. The quads carry the darkening flag either way, so a change of
    // the option needs new pipelines only, no new meshes
    private static VkShaderSource.DefineBuilder addAdjacentBlockShade(VkShaderSource.DefineBuilder defines, boolean smoothLighting) {
        if (smoothLighting) {
            defines.def("ADJACENT_BLOCK_SHADE", ModelQueries.SHADE_BRIGHTNESS_OF_FULL_BLOCK);
        }
        return defines;
    }

    /**
     * Which translucent quads skip the chunk-bound discard: -Dvoxy.translucentSkipBound, "none" (the default),
     * "water" (fluid quads) or "all" (every translucent quad, the rule before). Read every frame, so a test can compare
     * the values while the game runs; a new value rebuilds the terrain pipelines. An unknown value counts as "none".
     */
    private static String translucentSkipBound() {
        String value = System.getProperty("voxy.translucentSkipBound", "none");
        if (value.equals("none") || value.equals("water") || value.equals("all")) {
            return value;
        }
        if (!unknownSkipBoundLogged) {
            unknownSkipBoundLogged = true;
            Logger.error("Voxy: -Dvoxy.translucentSkipBound takes none, water or all; got a value of "
                    + value.length() + " characters, so none is used");
        }
        return "none";
    }
    private static boolean unknownSkipBoundLogged = false;

    /**
     * Builds the pipelines of the default translucent order, which draws the non-fluid translucent faces behind a water
     * surface before the water, as loaded chunks do. They copy the descriptions of the colour passes of the earlier
     * order (-Dvoxy.translucentBehindWater=false), so every debug switch those take applies here too. See
     * renderTranslucent for the order and docs/WATER_CONTRACT.md for the reasons.
     */
    private void buildBehindWaterPipelines(VkShaderPipeline.GfxDesc fluidPass, String fluidVertexWithoutCount,
                                           VkShaderPipeline.GfxDesc otherPass, boolean waterOnce, boolean noStencil,
                                           java.util.Map<String, String> translucentDefines,
                                           List<VkShaderPipeline.Binding> bindingsBehindWater) {
        //1. The nearest water depth, with no colour. Same depth and stencil tests as the earlier fluid pass, so it keeps
        // the water in front of the opaque LOD terrain where the LOD may draw; it marks those pixels.
        var fluidDepth = fluidPass.copy();
        fluidDepth.name = "terrain-translucent-fluid-depth";
        fluidDepth.vertGlsl = fluidVertexWithoutCount;
        fluidDepth.colorWrite = false;
        fluidDepth.blend = false;
        fluidDepth.depthWrite = !DEBUG_WATER_NO_CULL;
        fluidDepth.stencilConsumeOnce = false;
        fluidDepth.stencilTestEqual1 = false;
        fluidDepth.stencilRule = noStencil ? null : new VkShaderPipeline.StencilRule(VK_COMPARE_OP_EQUAL,
                STENCIL_LOD_ALLOWED | STENCIL_WATER_IN_FRONT, STENCIL_LOD_ALLOWED, STENCIL_WATER_IN_FRONT,
                VK_STENCIL_OP_REPLACE);
        this.terrainTranslucentFluidDepth = new VkShaderPipeline(this.ctx, fluidDepth);

        //2. The other translucent quads behind that water, blended before it. The depth test keeps the faces at or
        // behind the water depth; the fragment shader drops those the opaque terrain hides, from the copy of the opaque
        // depth (TRANSLUCENT_BEHIND_WATER in quads.frag). The stencil skips the pixels without water.
        var behindDefines = new java.util.LinkedHashMap<>(translucentDefines);
        behindDefines.put("TRANSLUCENT_BEHIND_WATER", "");
        var otherBehindWater = otherPass.copy();
        otherBehindWater.name = "terrain-translucent-other-behind-water";
        otherBehindWater.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", behindDefines);
        otherBehindWater.depthCompare = VkCmd.fartherEqual(this.properties);
        otherBehindWater.stencilTestAtLeast1 = false;
        otherBehindWater.stencilRule = noStencil ? null : new VkShaderPipeline.StencilRule(VK_COMPARE_OP_EQUAL,
                STENCIL_WATER_IN_FRONT, STENCIL_WATER_IN_FRONT, 0, VK_STENCIL_OP_KEEP);
        otherBehindWater.bindings = bindingsBehindWater;
        this.terrainTranslucentOtherBehindWater = this.packLighting.translucent(this.ctx, otherBehindWater);

        //3. The nearest water, blended once per pixel. Only its fragments reach the stored depth, so a deeper water
        // layer drawn first cannot take the pixel's one blend. The first fragment sets STENCIL_WATER_BLENDED and every
        // later one fails the test. -Dvoxy.waterOnce=false leaves that bit out: water quads that overlap at the nearest
        // depth, such as the overlap band of the sheet, blend more than once.
        var fluidNearest = fluidPass.copy();
        fluidNearest.name = "terrain-translucent-fluid-nearest";
        fluidNearest.depthCompare = VkCmd.closerEqual(this.properties);
        fluidNearest.stencilConsumeOnce = false;
        fluidNearest.stencilTestEqual1 = false;
        int waterMarked = STENCIL_LOD_ALLOWED | STENCIL_WATER_IN_FRONT;
        fluidNearest.stencilRule = noStencil ? null : waterOnce
                ? new VkShaderPipeline.StencilRule(VK_COMPARE_OP_EQUAL, waterMarked,
                        waterMarked | STENCIL_WATER_BLENDED, STENCIL_WATER_BLENDED, VK_STENCIL_OP_INVERT)
                : new VkShaderPipeline.StencilRule(VK_COMPARE_OP_EQUAL, waterMarked, waterMarked, 0,
                        VK_STENCIL_OP_KEEP);
        //The bias moves only this pass's fragments, so the water depth stored by pass 1, and the tests against it in
        // the passes for the other translucent quads, stay exact.
        fluidNearest.depthBiasConstant = WATER_DEPTH_BIAS * VkCmd.closerBiasSign(this.properties);
        fluidNearest.depthBiasSlope = WATER_DEPTH_BIAS_SLOPE * VkCmd.closerBiasSign(this.properties);
        this.terrainTranslucentFluidNearest = this.packLighting.translucent(this.ctx, fluidNearest);

        //4 is the earlier pass for the other translucent quads: its strict depth test now keeps the faces in front of
        // the water. 5. Their depth, with no colour; pass 1 already wrote the water depth.
        var otherDepth = otherPass.copy();
        otherDepth.name = "terrain-translucent-other-depth";
        otherDepth.colorWrite = false;
        otherDepth.blend = false;
        otherDepth.depthWrite = !DEBUG_WATER_NO_CULL;
        otherDepth.depthCompare = VkCmd.closerEqual(this.properties);
        this.terrainTranslucentOtherDepth = new VkShaderPipeline(this.ctx, otherDepth);
    }

    /**
     * The vertex module of one translucent pass. quadKindDefine names the quads the pass
     * draws (TRANSLUCENT_FLUID_QUADS_ONLY or TRANSLUCENT_OTHER_QUADS_ONLY, see
     * isDrawnByTheOtherPass in quads3.vert); null draws every translucent quad. countsFluidQuads
     * is true for one pass of each translucent order only, the one that blends the water: that
     * pass counts the water quads the draw receives (a debug counter on binding 11), so the
     * count is not doubled. In the default order the fluid depth pass draws the same water
     * quads, so it takes a module built with countsFluidQuads false (buildBehindWaterPipelines).
     */
    //smoothLighting is the value ensureTerrainPipelines stores with the pipelines, so the shaders and the rebuild check
    // agree
    private String translucentVertexSource(CardinalLighting cardinalLight, String quadKindDefine, boolean countsFluidQuads,
                                           boolean smoothLighting) {
        var defines = VkShaderSource.defs().props(this.properties)
                //Drops the translucent faces seen from behind (isDroppedFromBehind in quads3.vert).
                .def("TRANSLUCENT");
        if (quadKindDefine != null) {
            defines.def(quadKindDefine);
        }
        //The chunk-bound test of a fluid top face needs the height of the sea's surface block (vanillaSurfaceForChunkBound
        // in quads3.vert). A new level re-creates the render system and with it these pipelines
        int seaSurfaceBlockY = net.minecraft.client.Minecraft.getInstance().level.getSeaLevel() - 1;
        defines.def("SEA_SURFACE_BLOCK_Y", seaSurfaceBlockY);
        return VkShaderSource.load("voxy:lod/gl46/quads3.vert", addAdjacentBlockShade(defines
                .defIf("VOXY_DEBUG_FLUID_MARKER", FLUID_MARKER)
                .defIf("VOXY_DEBUG_FLUID_QUAD_COUNT", countsFluidQuads && FLUID_MARKER && VoxyDebugFluidStats.enabled())
                //-Dvoxy.waterForceCenter=true: far quads land as a fixed square at the centre.
                .defIf("VOXY_WATER_FORCE_CENTER", Boolean.getBoolean("voxy.waterForceCenter"))
                .defIf("VOXY_WATER_SCALE_100", Boolean.getBoolean("voxy.waterScale100"))
                .def("NO_SHADE_FACE_TINT", cardinalLight.up())
                .def("UP_FACE_TINT", cardinalLight.up())
                .def("DOWN_FACE_TINT", cardinalLight.down())
                .def("Z_AXIS_FACE_TINT", cardinalLight.north())
                .def("X_AXIS_FACE_TINT", cardinalLight.east()), smoothLighting)
                .build());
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
                if (this.cullRaster.hasBinding(4)) {
                    b.sampler(4, viewport.depthBoundSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                }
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
            // async, frame-retired path the traversal request readback already uses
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
    private VkShaderPipeline flatWaterPipeline;
    private VkBuffer flatWaterBuffer;

    private int fixedCountBudget(int lastKnownCount, int headroom, int cap) {
        if (this.ctx.vk().hasDrawIndirectCount) return cap;
        if (!this.hasAnyReadback) return 0;//first frame: no draw calls generated yet
        int budget = (int) (lastKnownCount * 1.5f) + headroom;
        return Math.min(cap, Math.max(0, budget));
    }

    public boolean hasPackLighting() {
        return this.terrainOpaque != null && this.terrainOpaque.hasBinding(13);
    }

    private VkShaderPipeline irisTranslucent;
    private VkIrisTerrain.Targets frameTargets;
    private long irisOpaqueDepth;

    boolean prepareIris(VkViewport viewport, VkIrisTerrain.Targets targets, long opaqueDepth) {
        this.ensureTerrainPipelines(viewport, this.packLighting.refresh(true));
        if (!this.terrainOpaque.packOutputs) return false;
        if (targets.blended().length > 0 && !irisTranslucent.packOutputs) return false;
        frameTargets = targets;
        irisOpaqueDepth = opaqueDepth;
        return true;
    }

    void finishIris() {
        frameTargets = null;
        irisOpaqueDepth = 0;
    }

    public void renderOpaque(VkViewport viewport, boolean beforeDeferred) {
        if ((this.pathCalls++ % 120) == 0) me.cortex.voxy.common.Logger.info("Voxy path: opaque");
        //Build pipelines BEFORE the section-count guard: within a frame geometry is
        // uploaded after this call (nodeManager.tick/buildDrawCalls), so renderTemporal/
        // renderTranslucent can see sectionCount>0 later this same frame. If we skipped
        // ensure here when the count is momentarily 0, those calls would bind a null
        // pipeline. ensureTerrainPipelines is idempotent (no-op once built for the format).
        if (!beforeDeferred) this.ensureTerrainPipelines(viewport, this.packLighting.refresh(false));
        this.packLighting.upload(this.uploadStream, viewport);
        if (this.geometry.getSectionCount() == 0) return;
        this.uploadUniform(viewport);
        int cap = Math.min((int) (this.geometry.getSectionCount() * 4.4 + 128), VkViewport.OPAQUE_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbOpaqueDraws, 1024, cap);
        this.renderTerrain(viewport, viewport.colour, 0, 4 * 3, maxDraw, this.terrainOpaque);
    }

    public void renderTemporal(VkViewport viewport) {
        if ((this.pathCalls % 120) == 60) me.cortex.voxy.common.Logger.info("Voxy path: temporal");
        this.ensureTerrainPipelines(viewport, false);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min(this.geometry.getSectionCount(), VkViewport.TEMPORAL_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbTemporalDraws, 256, cap);
        var pipeline = this.terrainTemporal != null ? this.terrainTemporal : this.terrainOpaque;
        this.renderTerrain(viewport, viewport.colour, TEMPORAL_OFFSET * 5L * 4, 4 * 5, maxDraw, pipeline);
    }

    /**
     * Translucents draw onto the SSAO output (mirrors the GL fbSSAO target).
     *
     * <p>Five passes draw the same commands, in one render pass, so that a non-fluid translucent
     * face behind a water surface (glass on the sea floor, the submerged edge of sea ice, glass
     * above the surface seen from under water) shows dimly through the water, as in loaded
     * chunks. Before the render pass, a compute pass copies the opaque LOD depth
     * (copyOpaqueDepth). Then:
     * <ol>
     * <li>The fluid quads write the nearest water depth, with no colour, and mark the pixels
     * where water lies in front of the opaque LOD terrain (STENCIL_WATER_IN_FRONT).</li>
     * <li>On those pixels, the other translucent quads at or behind that water blend. The
     * fragment shader drops the faces behind the opaque terrain, using the copy.</li>
     * <li>The nearest water blends, once per pixel: only fragments at the stored depth pass, and
     * the first one sets STENCIL_WATER_BLENDED. The water sheet grows every quad past its cells, so two
     * quads overlap on that band; without the bit, the band blends twice and reads as a grid
     * of tiles.</li>
     * <li>The other translucent quads in front of the water (or of the opaque terrain where
     * there is no water) blend on every layer, sorted far to near (RenderDataFactory): ice on
     * water, glass in front of water and stacked glass floors all show each layer.</li>
     * <li>The other translucent quads write their depth, with no colour, so the depth buffer
     * ends with the nearest translucent depth. The composite needs it: it drops every pixel
     * where Voxy has no depth.</li>
     * </ol>
     * No colour pass writes depth: quads are sorted only within one face direction, so a nearer
     * face of another direction can be drawn first, and a depth write would then hide the
     * farther face. Sea ice seen from under the water shows: the water surface under it has no
     * inward copy (RenderDataFactory.inwardCopyOfFace), so no water lies in front of it.
     *
     * <p>-Dvoxy.translucentBehindWater=false draws the earlier order, for comparison: fluid
     * quads once per pixel, then the other translucent quads, then every translucent quad for
     * depth only. A non-fluid face behind a water surface then blends over the water.
     * -Dvoxy.translucentDepthPass=false draws the earlier order without the depth-only pass:
     * both colour passes write depth as they blend, so a face drawn after a nearer one is lost,
     * and a non-fluid surface behind water is hidden. Both are read every frame.
     * -Dvoxy.debugNoDepthTest, -Dvoxy.debugWaterNoCull and -Dvoxy.waterDepthEqual also draw the
     * earlier order: without the strict depth test, passes 2 and 4 would both blend some faces.
     *
     * <p>Every pass drops a fragment inside the loaded chunk sections (the chunk-bound test in
     * quads.frag), with the same depth in every pass, so no pass keeps a fragment another drops.
     *
     * <p>Nothing in this renderer writes that target after this call: the SSAO pass
     * wrote it before, and the composite only samples it. So a pixel that this pass
     * paints keeps its colour, and a tint that never shows up on screen means the
     * pass painted no pixel, not that a later pass covered it.
     */
    public void renderTranslucent(VkViewport viewport) {
        if ((this.pathCalls % 120) == 90) me.cortex.voxy.common.Logger.info("Voxy path: translucent");
        this.ensureTerrainPipelines(viewport, false);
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
        VkShaderPipeline[] passPipelines = Boolean.getBoolean("voxy.directDrawOpaque")
                ? new VkShaderPipeline[] {this.terrainOpaque}
                : this.translucentPassPipelines();
        this.gpuTimer.mark(VkGpuTimer.Mark.TRANSLUCENT_START);
        for (var pipeline : passPipelines) {
            if (frameTargets == null && pipeline.hasBinding(OPAQUE_DEPTH_COPY_BINDING)) {
                this.copyOpaqueDepth(viewport);
                break;
            }
        }
        this.renderTerrain(viewport, viewport.colourSSAO, TRANSLUCENT_OFFSET * 5L * 4, 4 * 4, maxDraw, passPipelines);
        this.gpuTimer.mark(VkGpuTimer.Mark.TRANSLUCENT_END);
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
     * The translucent pipelines in draw order, as -Dvoxy.translucentDepthPass and
     * -Dvoxy.translucentBehindWater ask for this frame (see renderTranslucent), and names the order for the GPU
     * timer's log.
     */
    private VkShaderPipeline[] translucentPassPipelines() {
        if (frameTargets != null) return new VkShaderPipeline[] {this.irisTranslucent};
        boolean depthPass = Boolean.parseBoolean(System.getProperty("voxy.translucentDepthPass", "true"));
        boolean behindWater = this.behindWaterOrderAllowed
                && Boolean.parseBoolean(System.getProperty("voxy.translucentBehindWater", "true"));
        if (depthPass != this.lastTranslucentDepthPass) {
            this.lastTranslucentDepthPass = depthPass;
            Logger.info("Voxy translucent: separate depth-only pass " + (depthPass ? "on" : "off"));
        }
        if (behindWater != this.lastTranslucentBehindWater) {
            this.lastTranslucentBehindWater = behindWater;
            Logger.info("Voxy translucent: translucent faces behind water drawn before it "
                    + (behindWater ? "on" : "off"));
        }
        if (!depthPass) {
            this.gpuTimer.translucentOrder("translucentDepthPass=false");
            return new VkShaderPipeline[] {
                    this.terrainTranslucentFluidWritingDepth, this.terrainTranslucentOtherWritingDepth};
        }
        if (!behindWater) {
            this.gpuTimer.translucentOrder("translucentBehindWater=false");
            return new VkShaderPipeline[] {
                    this.terrainTranslucentFluid, this.terrainTranslucentOther, this.terrainTranslucentDepth};
        }
        this.gpuTimer.translucentOrder("translucentBehindWater=true");
        return new VkShaderPipeline[] {
                this.terrainTranslucentFluidDepth, this.terrainTranslucentOtherBehindWater,
                this.terrainTranslucentFluidNearest, this.terrainTranslucentOther, this.terrainTranslucentOtherDepth};
    }

    /**
     * Copies the opaque LOD depth into viewport.opaqueDepthCopy(), outside any rendering scope. The depth image is
     * sampled through its depth-aspect view, so it leaves the attachment layout for the copy and comes back to it.
     */
    private void copyOpaqueDepth(VkViewport viewport) {
        var copy = viewport.opaqueDepthCopy();
        VkImage2D.transitionBatch(List.of(
                        new VkImage2D.BatchEntry(viewport.depthStencil, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
                        //Last frame's pass behind the water read the copy; this frame overwrites it.
                        new VkImage2D.BatchEntry(copy, VK_IMAGE_LAYOUT_GENERAL,
                                VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT)),
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                        | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        var cmd = this.ctx.cmd();
        this.copyOpaqueDepth.bind(cmd);
        try (var b = this.copyOpaqueDepth.binder()) {
            b.sampler(0, viewport.depthSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .image(1, copy.view)
                    .push(cmd);
        }
        vkCmdDispatch(cmd, (viewport.width + 7) / 8, (viewport.height + 7) / 8, 1);
        VkImage2D.transitionBatch(List.of(
                        new VkImage2D.BatchEntry(copy, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
                        new VkImage2D.BatchEntry(viewport.depthStencil, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                                VK_ACCESS_SHADER_READ_BIT,
                                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)),
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                        | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT);
    }

    private void freeTranslucentPipelines() {
        if (this.irisTranslucent != null) {
            this.irisTranslucent.free();
            this.irisTranslucent = null;
            return;
        }
        this.terrainTranslucentFluidDepth.free();
        this.terrainTranslucentOtherBehindWater.free();
        this.terrainTranslucentFluidNearest.free();
        this.terrainTranslucentOther.free();
        this.terrainTranslucentOtherDepth.free();
        this.terrainTranslucentFluid.free();
        this.terrainTranslucentDepth.free();
        this.terrainTranslucentFluidWritingDepth.free();
        this.terrainTranslucentOtherWritingDepth.free();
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

    //Each pipeline draws the same commands, in the given order, inside one render pass. A later
    // pipeline's depth, stencil and blend see what an earlier one wrote without a barrier, because
    // draws of one render pass keep their order for these.
    private void renderTerrain(VkViewport viewport, me.cortex.voxy.client.core.vk.VkImage2D color,
                               long indirectOffset, long drawCountOffset, int maxDrawCount,
                               VkShaderPipeline... pipelines) {
        var cmd = this.ctx.cmd();
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDEX_READ_BIT);

        if (frameTargets != null) {
            boolean water = color == viewport.colourSSAO;
            long[] views = frameTargets.views(water);
            if (views.length == 0) return;
            this.ctx.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
            this.ctx.passes().begin(cmd, VkRenderPasses.PACK, views, viewport.depthStencil.view, viewport.depthStencil.format,
                    viewport.width, viewport.height, 0, 0, 0, 0, 1, 0);
        } else {
            this.beginRendering(cmd, viewport, color);
        }
        for (var pipeline : pipelines) {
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
                        .sampler(10, viewport.depthBoundSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                if (pipeline.hasBinding(13)) this.packLighting.bind(b, viewport, this.depthBoundSampler, pipeline.hasBinding(OPAQUE_DEPTH_COPY_BINDING));
                if (pipeline.hasBinding(OPAQUE_DEPTH_COPY_BINDING)) {
                    // The exported Iris snapshot clears Minecraft's stencil sentinel to empty sky.
                    b.sampler(OPAQUE_DEPTH_COPY_BINDING, frameTargets == null ? viewport.opaqueDepthCopy().view : irisOpaqueDepth,
                            this.depthBoundSampler, frameTargets == null ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL);
                }
                b.push(cmd);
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
        }
        this.ctx.passes().end(cmd);
    }

    private void beginRendering(VkCommandBuffer cmd, VkViewport viewport, VkImage2D color) {
        this.ctx.passes().begin(cmd, VkRenderPasses.LOAD,
                color == null ? 0 : color.view, color == null ? VK_FORMAT_UNDEFINED : color.format,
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
        this.copyOpaqueDepth.free();
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.freeTranslucentPipelines();
            if (this.terrainTemporal != null) this.terrainTemporal.free();
        }
        if (this.flatWaterPipeline != null) this.flatWaterPipeline.free();
        if (this.flatWaterBuffer != null) this.flatWaterBuffer.free();
        //depthBoundSampler/lightmapSampler come from VkImage2D.createSampler's
        // device-lifetime cache (shared handles); never destroy them per-object
        // (multi-free vkDestroySampler -> SIGSEGV on world unload).
        this.packLighting.free();
        this.uniform.free();
        this.distanceCountBuffer.free();
        this.translucentWaterQuadCounter.free();
        this.probeTexelBuffer.free();
        this.indexBuffer.free();
    }
}
