package me.cortex.voxy.client.core;

import com.mojang.renderpearl.backend.opengl.GlTextureView;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.RenderingPolicy;
import me.cortex.voxy.common.world.WorldEngine;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.block.Block;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.resources.Identifier;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.util.*;
import java.util.concurrent.*;

import static org.lwjgl.opengl.GL41C.*;

/** OpenGL 4.1 uses one instanced quad per exposed voxel face, without compute or indirect draws. */
public final class Gl41TerrainRenderer implements AutoCloseable {
    private final WorldEngine world;
    private final Gl41TerrainMesh mesher;
    final Gl41Coverage coverage = new Gl41Coverage();
    private final Gl41ModelTable modelTable = new Gl41ModelTable(Gl41LookupTexture.MAX_TEXELS);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .daemon().name("Voxy GL 4.1 terrain").factory());
    private final BlockingQueue<Result> ready = new LinkedBlockingQueue<>();
    private final Gl41MeshBudget budget = new Gl41MeshBudget(32L << 20);
    private final Set<Long> dirty = ConcurrentHashMap.newKeySet();
    private final Set<Long> pending = new HashSet<>();
    private final Map<Long, Long> retryAfter = new HashMap<>();
    private final Map<Long, Mesh> meshes = new HashMap<>();
    private final Gl41OuterRing outer = new Gl41OuterRing(
            Gl41OuterRing.capacity(System.getProperty("voxy.geometryBufferSizeOverrideMB", "")),
            key -> {
                Mesh mesh = meshes.get(key);
                return mesh == null ? 0 : mesh.bytes();
            }, key -> {
                Mesh mesh = meshes.remove(key);
                if (mesh != null) free(key, mesh);
            });
    private final Set<Long> visible = new LinkedHashSet<>();
    private final Set<Long> activeTerrain = new HashSet<>();
    private final Map<Long, Replacement> replacements = new HashMap<>();
    private record Replacement(List<Long> previous, List<Long> next) {}
    private static final int CELL = 64;
    private static final int CANOPY_RANGE = 352;
    private static final int EXTRA_CHILD_LIMIT = 768;
    private final Set<Long> canopyCandidates = new LinkedHashSet<>();
    private final Set<Long> extraChildren = new LinkedHashSet<>();
    private final List<Long> nearby = new ArrayList<>();
    private final org.joml.Vector3f lastView = new org.joml.Vector3f();
    private double lastHeight;
    private final List<Long> distant = new ArrayList<>();
    private final Set<Long> detailed = new HashSet<>();
    private final Set<Long> refined = new HashSet<>();
    private int vanillaDistance;
    private float refinementDistance;
    private boolean capture;
    private float fogStretch = 1;
    private float seaLevelFromCamera;
    private boolean transition;
    private final int program = createProgram(Gl41TerrainRenderer.FRAGMENT);
    private final int vao = glGenVertexArrays();
    private final int atlasFilter = glGenSamplers();
    private final int minY, maxY;
    private int centerX, centerZ, radius, drawn;
    private boolean firstDraw = true;
    private boolean warnedUpload;
    private int hierarchyFrame;
    private int sampleQuery = Boolean.getBoolean("voxy.debug") ? glGenQueries() : 0;
    private boolean queryPending;
    private Object materialMap;
    private final Gl41Timer gpuTimer = new Gl41Timer();
    private volatile boolean closed;

    private record Result(long key, Gl41TerrainMesh.Data data) {
        long bytes() { return data == null ? 0 : (long) data.faces().length * Integer.BYTES; }
    }
    private record Mesh(int buffer, int faces, int opaqueCount, int children, boolean canopy, boolean present) {
        boolean needsDetail() {
            return canopy || (!IrisUtil.IRIS_INSTALLED && faces > opaqueCount);
        }

        long bytes() { return (long) faces * Gl41TerrainMesh.WORDS * Integer.BYTES; }
    }

    private void free(long key, Mesh mesh) {
        if (mesh.buffer != 0) {
            glDeleteBuffers(mesh.buffer);
            budget.deleted(mesh.bytes());
            if (outer.outer(key)) outer.deleted(mesh.bytes());
        }
    }

    Gl41TerrainRenderer(WorldEngine world) {
        this.world = world;
        Gl41Diagnostics.startup();
        Gl41Diagnostics.name(program, "Voxy GL 4.1 terrain");
        glSamplerParameteri(atlasFilter, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(atlasFilter, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_LINEAR);
        this.pack = new Gl41PackLighting(world);
        this.mesher = new Gl41TerrainMesh(world, modelTable);
        var level = Minecraft.getInstance().level;
        this.minY = level.getMinY();
        this.maxY = minY + level.getHeight() - 1;
        world.acquireRef();
        world.setDirtyCallback((section, flags, neighbors) -> {
            pack.shadows.invalidate(section.key);
            if (!closed) Gl41SectionEdges.changed(section.key, neighbors, dirty::add);
        });
    }

    private final Gl41PackLighting pack;
    private final Gl41AmbientOcclusion ambient = new Gl41AmbientOcclusion();
    private final Gl41HiZ hiZ = Gl41HiZ.ENABLED ? new Gl41HiZ() : null;
    private final List<Draw> draws = new ArrayList<>();
    private int loadedDepth;
    private int copyWidth, copyHeight;
    private int waterFaces;
    private record Draw(Mesh mesh, float x, float y, float z, int size) {
        double distanceSquared() {
            double dx = x + size * .5, dy = y + size * .5, dz = z + size * .5;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    public void stretchClearAirFog(FogData fog, boolean clearAir) {
        fogStretch = DimensionFog.stretchClearAir(fog, clearAir);
    }

    public void render(ChunkRenderMatrices matrices, CameraTransform camera, FogParameters fog) {
        int[] viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        if (viewport[2] <= 0 || viewport[3] <= 0) return;
        budget.nextFrame();
        outer.nextFrame(VoxyClient.isFrexActive());
        transition = !Boolean.getBoolean("voxy.disableTransition");
        updateSelection(camera, matrices, viewport[3]);
        int oldArray = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        boolean cull = glIsEnabled(GL_CULL_FACE);
        boolean blend = glIsEnabledi(GL_BLEND, 0);
        boolean depth = glIsEnabled(GL_DEPTH_TEST);
        boolean mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        int compare = glGetInteger(GL_DEPTH_FUNC);
        int srcRGB = glGetIntegeri(GL_BLEND_SRC_RGB, 0);
        int dstRGB = glGetIntegeri(GL_BLEND_DST_RGB, 0);
        int srcAlpha = glGetIntegeri(GL_BLEND_SRC_ALPHA, 0);
        int dstAlpha = glGetIntegeri(GL_BLEND_DST_ALPHA, 0);
        int eqRGB = glGetIntegeri(GL_BLEND_EQUATION_RGB, 0);
        int eqAlpha = glGetIntegeri(GL_BLEND_EQUATION_ALPHA, 0);
        glActiveTexture(GL_TEXTURE1);
        int oldAtlas = glGetInteger(GL_TEXTURE_BINDING_2D);
        int atlasSampler = glGetInteger(GL_SAMPLER_BINDING);
        glActiveTexture(GL_TEXTURE0);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int sampler = glGetInteger(GL_SAMPLER_BINDING);
        int[] drawBuffers = null;
        boolean modelsBound = false;
        boolean coverageBound = false;
        try {
            glBindVertexArray(vao);
            updateMeshes();
            coverage.bind(camera.x, camera.y, camera.z, !VoxyClient.disableSodiumChunkRender());
            coverageBound = true;
            collectDraws(camera, matrices);
            if (draws.isEmpty()) return;
            var currentMaterials = IrisUtil.irisPipelineActive() ? WorldRenderingSettings.INSTANCE.getBlockStateIds() : null;
            if (materialMap != currentMaterials) {
                modelTable.remap(currentMaterials == null ? id -> 0
                        : id -> currentMaterials.getOrDefault(Block.stateById(id), 0));
                materialMap = currentMaterials;
            }
            modelTable.bind();
            modelsBound = true;
            glDisable(GL_CULL_FACE);
            glDisablei(GL_BLEND, 0);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            // If Sodium has no cutouts, the previous pass can leave GL_LESS or
            // GL_LEQUAL set while Minecraft's scene depth still uses reverse Z.
            // The saved function is only for restoring the caller's state.
            boolean reversed = RenderProperties.getRenderProperties().isReverseZ();
            glDepthFunc(reversed ? GL_GREATER : GL_LESS);
            boolean iris = IrisUtil.irisPipelineActive();
            pack.refresh(matrices, camera);
            var client = Minecraft.getInstance();
            seaLevelFromCamera = (float) (client.level.getSeaLevel() - camera.y);
            var lightmap = (GlTextureView) client.gameRenderer.levelLightmap();
            glBindSampler(0, 0);
            glBindTexture(GL_TEXTURE_2D, lightmap.glId());
            glActiveTexture(GL_TEXTURE1);
            glBindSampler(1, atlasFilter);
            var atlas = client.getTextureManager().getTexture(Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png")).textureView();
            glBindTexture(GL_TEXTURE_2D, ((GlTextureView) atlas).glId());
            glActiveTexture(GL_TEXTURE0);
            glEnableVertexAttribArray(0);
            glVertexAttribDivisor(0, 1);
            glEnableVertexAttribArray(1);
            glVertexAttribDivisor(1, 1);
            boolean buildHiZ = hiZ != null && hiZ.canBuild(viewport);
            if (pack.active() || buildHiZ) copyLoadedDepth();
            if (buildHiZ) hiZ.bind(loadedDepth, viewport, reversed);
            if (pack.active()) pack.begin(copyWidth, copyHeight, loadedDepth);
            if (!pack.active() && iris && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != 0) {
                drawBuffers = new int[glGetInteger(GL_MAX_DRAW_BUFFERS)];
                for (int i = 0; i < drawBuffers.length; i++) {
                    drawBuffers[i] = glGetInteger(GL_DRAW_BUFFER0 + i);
                }
                glDrawBuffer(drawBuffers[0]);
            }
            var clip = pack.active() ? pack.projection() : matrices.projection();
            var matrix = new Matrix4f(clip).mul(matrices.modelView()).get(new float[16]);
            boolean countSamples = beginSampleCheck();
            boolean timed = RenderStatistics.enabled && gpuTimer.begin();
            try {
                renderPass(false, matrix, reversed, fog, iris);
                if (!iris && ambient.available()) {
                    copyLoadedDepth();
                    ambient.draw(matrix, loadedDepth,
                            () -> drawPass(ambient.program(), false, matrix, reversed, fog, false));
                }
                if (waterFaces != 0) {
                    glDepthFunc(reversed ? GL_GREATER : GL_LESS);
                    if (!Boolean.getBoolean("voxy.opaqueWater")) {
                        glEnablei(GL_BLEND, 0);
                        glBlendEquationSeparatei(0, GL_FUNC_ADD, GL_FUNC_ADD);
                        glBlendFuncSeparatei(0, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                    }
                    if (pack.active()) pack.beginWater();
                    renderPass(true, matrix, reversed, fog, iris);
                }
            } finally {
                if (timed) gpuTimer.end();
                if (countSamples) glEndQuery(GL_SAMPLES_PASSED);
            }
            if (pack.active()) pack.finish(matrices.projection());
        } finally {
            if (hiZ != null) hiZ.unbind();
            if (modelsBound) modelTable.unbind();
            if (coverageBound) coverage.unbind();
            pack.end();
            if (drawBuffers != null) glDrawBuffers(drawBuffers);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, oldAtlas);
            glBindSampler(1, atlasSampler);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindSampler(0, sampler);
            glActiveTexture(active);
            glBindVertexArray(oldVao);
            glBindBuffer(GL_ARRAY_BUFFER, oldArray);
            glUseProgram(oldProgram);
            glDepthFunc(compare);
            glDepthMask(mask);
            if (!depth) glDisable(GL_DEPTH_TEST);
            if (cull) glEnable(GL_CULL_FACE);
            glBlendFuncSeparatei(0, srcRGB, dstRGB, srcAlpha, dstAlpha);
            glBlendEquationSeparatei(0, eqRGB, eqAlpha);
            if (blend) glEnablei(GL_BLEND, 0);
            else glDisablei(GL_BLEND, 0);
        }
    }

    private void renderPass(boolean water, float[] matrix, boolean reversed, FogParameters fog, boolean iris) {
        int id = pack.active() ? pack.bind(water, loadedDepth) : 0;
        // An opaque-only pack still draws built-in translucency into an independent
        // framebuffer. Protect loaded chunks just as the patched fragment path does.
        boolean mask = id == 0 && pack.active();
        int texture = 0, sampler = 0;
        if (mask) {
            glActiveTexture(GL_TEXTURE2);
            texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            sampler = glGetInteger(GL_SAMPLER_BINDING);
            glBindTexture(GL_TEXTURE_2D, loadedDepth);
            glBindSampler(2, 0);
            glActiveTexture(GL_TEXTURE0);
        }
        try {
            drawPass(id == 0 ? program : id, water, matrix, reversed, fog, iris);
        } finally {
            if (mask) {
                glActiveTexture(GL_TEXTURE2);
                glBindTexture(GL_TEXTURE_2D, texture);
                glBindSampler(2, sampler);
                glActiveTexture(GL_TEXTURE0);
            }
            if (id != 0) pack.unbind();
        }
    }

    private void drawPass(int id, boolean water, float[] matrix, boolean reversed, FogParameters fog, boolean iris) {
        glUseProgram(id);
        glUniform1i(glGetUniformLocation(id, "lightmap"), 0);
        glUniform1i(glGetUniformLocation(id, "vxAtlas"), 1);
        glUniform1i(glGetUniformLocation(id, "vxModelTable"), modelTable.unit());
        coverage.uniforms(id);
        if (hiZ != null) hiZ.uniforms(id);
        glUniform1i(glGetUniformLocation(id, "vxZeroToOne"), Gl41VoxyFrame.zeroToOne() ? 1 : 0);
        glUniform1i(glGetUniformLocation(id, "vxTransition"), transition ? 1 : 0);
        glUniform1i(glGetUniformLocation(id, "vxUpstreamCutout"), RenderingPolicy.upstreamCutout() ? 1 : 0);
        // Iris owns its own AO pass. Keep its corner lighting across pack switches.
        boolean upstreamAO = !iris && RenderingPolicy.upstreamAmbientOcclusion();
        glUniform1i(glGetUniformLocation(id, "vxUpstreamAO"), upstreamAO ? 1 : 0);
        if (upstreamAO && id == program) {
            var light = Minecraft.getInstance().level.cardinalLighting();
            glUniform4f(glGetUniformLocation(id, "vxCardinalLight"), light.east(), light.north(), light.up(), light.down());
        }
        glUniform1i(glGetUniformLocation(id, "vxAlignSea"), water && !iris ? 1 : 0);
        glUniform1f(glGetUniformLocation(id, "vxSeaLevel"), seaLevelFromCamera);
        glUniform1f(glGetUniformLocation(id, "depthSign"), reversed ? -1 : 1);
        glUniformMatrix4fv(glGetUniformLocation(id, "viewProjection"), false, matrix);
        int drawRadius = outer.radius();
        glUniform2f(glGetUniformLocation(id, "distanceRange"), innerRadius(), drawRadius);
        if (id == program) {
            glUniform1i(glGetUniformLocation(id, "vxLoadedDepth"), 2);
            glUniform1i(glGetUniformLocation(id, "vxMaskLoaded"), pack.active() ? 1 : 0);
            if (pack.active()) glUniform2f(glGetUniformLocation(id, "vxDepthExtent"), pack.width(), pack.height());
            var mode = VoxyConfig.CONFIG.getFogMode();
            float haze = !iris && mode.hasFog ? 1f : 0f;
            float fadeEnd = Math.max(vanillaDistance, drawRadius - 32);
            float fadeStart = Math.max(vanillaDistance, fadeEnd * .9f);
            glUniform2f(glGetUniformLocation(id, "fadeRange"), fadeStart,
                    !iris && mode.hasFade ? fadeEnd : 0);
            glUniform4f(glGetUniformLocation(id, "fogColor"), fog.red(), fog.green(), fog.blue(), haze);
            float inverse = 1f / Math.max(0.001f, fog.environmentalEnd() - fog.environmentalStart());
            float cap = fogStretch > 1 ? DimensionFog.maxOpacity(Minecraft.getInstance().level, inverse,
                    -fog.environmentalStart() * inverse, fogStretch) : 1;
            glUniform3f(glGetUniformLocation(id, "fogRange"), fog.environmentalStart(), fog.environmentalEnd(), cap);
        }
        int origin = glGetUniformLocation(id, "origin");
        // Sort the water surfaces back to front. Opaque geometry draws front to back.
        for (int i = 0; i < draws.size(); i++) {
            Draw draw = draws.get(water ? draws.size() - i - 1 : i);
            if (id == ambient.program() && draw.size == 32 && !upstreamAO) continue;
            Mesh mesh = draw.mesh;
            int count = water ? mesh.faces - mesh.opaqueCount : mesh.opaqueCount;
            if (count == 0) continue;
            glUniform4f(origin, draw.x, draw.y, draw.z, draw.size / 32f);
            glBindBuffer(GL_ARRAY_BUFFER, mesh.buffer);
            int stride = Gl41TerrainMesh.WORDS * Integer.BYTES;
            long offset = water ? (long) mesh.opaqueCount * stride : 0L;
            glVertexAttribIPointer(0, 4, GL_UNSIGNED_INT, stride, offset);
            glVertexAttribIPointer(1, 1, GL_UNSIGNED_INT, stride, offset + 4L * Integer.BYTES);
            glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count);
        }
    }

    private void copyLoadedDepth() {
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int previousTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING));
        try {
            int[] viewport = new int[4];
            glGetIntegerv(GL_VIEWPORT, viewport);
            int w = viewport[2], h = viewport[3];
            if (w != copyWidth || h != copyHeight) {
                int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                try {
                    if (loadedDepth != 0) glDeleteTextures(loadedDepth);
                    loadedDepth = Gl41PackTargets.allocate(w, h);
                    copyWidth = w;
                    copyHeight = h;
                } finally {
                    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                }
            }
            glBindTexture(GL_TEXTURE_2D, loadedDepth);
            glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, viewport[0], viewport[1], w, h);
        } finally {
            glBindTexture(GL_TEXTURE_2D, previousTexture);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        }
    }

    // A draw call can submit faces while every fragment fails the depth test.
    // In debug runs, report the first frame with visible terrain without stalling the GPU.
    private boolean beginSampleCheck() {
        if (sampleQuery == 0) return false;
        if (queryPending) {
            if (glGetQueryObjecti(sampleQuery, GL_QUERY_RESULT_AVAILABLE) == 0) return false;
            int samples = glGetQueryObjectui(sampleQuery, GL_QUERY_RESULT);
            if (samples != 0) {
                Logger.info("Voxy OpenGL 4.1 terrain passed " + samples + " depth samples");
                glDeleteQueries(sampleQuery);
                sampleQuery = 0;
                return false;
            }
            queryPending = false;
        }
        if (glGetQueryi(GL_SAMPLES_PASSED, GL_CURRENT_QUERY) != 0) return false;
        glBeginQuery(GL_SAMPLES_PASSED, sampleQuery);
        queryPending = true;
        return true;
    }

    private int innerRadius() {
        // A teleport can reach a captured frame before Sodium receives the new chunks.
        // Keep the cached terrain beneath the camera until actual world depth covers it.
        return capture || coverage.active() ? 0 : Math.max(8, vanillaDistance - 24);
    }

    static FrustumIntersection clipPlanes(Matrix4f matrix, boolean shifted) {
        // The vertex shader clamps distant Z and the ordinary draw uses the
        // game's much closer near plane. Let the GPU test actual depth. The
        // remaining planes still reject boxes wholly behind the camera.
        var clip = new Matrix4f(matrix).m02(0).m12(0).m22(0).m32(0);
        // A pack can compute an arbitrary screen-space displacement in GLSL.
        // Without a displacement bound, CPU side planes are not conservative.
        if (shifted) {
            clip.m00(0).m10(0).m20(0).m30(0);
            clip.m01(0).m11(0).m21(0).m31(0);
        }
        return new FrustumIntersection(clip, false);
    }

    static boolean drawSection(FrustumIntersection planes, float x, float y, float z, int size, int inner) {
        // A packed baked vertex spans [-1, 3) in its block's coordinates.
        // Coarse cube and sea vertices stay inside their original section.
        float pad = size == 32 ? 2 : 0;
        if (!planes.testAab(x - pad, y - pad, z - pad, x + size + pad, y + size + pad, z + size + pad))
            return false;
        if (inner == 0) return true;
        float farX = Math.max(Math.abs(x), Math.abs(x + size)) + pad;
        float farZ = Math.max(Math.abs(z), Math.abs(z + size)) + pad;
        return farX * farX + farZ * farZ >= (float) inner * inner;
    }

    private void collectDraws(CameraTransform camera, ChunkRenderMatrices matrices) {
        boolean shifted = false;
        if (IrisUtil.terrainPatchPipeline() instanceof me.cortex.voxy.client.iris.IGetVoxyPatchData data) {
            String shift = data.voxy$getPatchData().getTAAShift();
            shifted = shift != null && !shift.isBlank();
        }
        var frustum = clipPlanes(new Matrix4f(matrices.projection()).mul(matrices.modelView()), shifted);
        draws.clear();
        waterFaces = 0;
        drawn = 0;
        // Both 4.1 fragment shaders discard everything inside this circle.
        // Leave a block of slack for interpolation at its edge.
        int inner = StreamedBoundStore.CULL_COVERED ? Math.max(0, innerRadius() - 1) : 0;
        // Replace a whole section at once. A per-pixel mix of surfaces at
        // different depths can discard both layers along tree silhouettes.
        refined.clear();
        if (transition) {
            for (long parent : detailed) {
                if (activeTerrain.contains(parent) && childrenReady(parent)) refined.add(parent);
            }
        }
        for (var entry : meshes.entrySet()) {
            Mesh mesh = entry.getValue();
            if (mesh.faces == 0) continue;
            long key = entry.getKey();
            if (WorldEngine.getLevel(key) == 0) {
                long parent = WorldEngine.getWorldSectionId(1, WorldEngine.getX(key) >> 1,
                        WorldEngine.getY(key) >> 1, WorldEngine.getZ(key) >> 1);
                if (!refined.contains(parent)) continue;
            } else if (!activeTerrain.contains(key) || refined.contains(key)) {
                continue;
            }
            int size = 32 << WorldEngine.getLevel(key);
            float x = (float) (WorldEngine.getX(key) * size - camera.x);
            float y = (float) (WorldEngine.getY(key) * size - camera.y);
            float z = (float) (WorldEngine.getZ(key) * size - camera.z);
            if (!drawSection(frustum, x, y, z, size, inner)) continue;
            draws.add(new Draw(mesh, x, y, z, size));
            waterFaces += mesh.faces - mesh.opaqueCount;
            drawn += mesh.faces;
        }
        draws.sort(Comparator.comparingDouble(Draw::distanceSquared));
        if (TerrainDiagnostics.HIERARCHY && drawn > 0 && hierarchyFrame++ % 120 == 0) {
            Gl41Diagnostics.hierarchy(visible, activeTerrain, refined.size(), pending.size(), draws.size());
        }
        if (firstDraw && drawn > 0) {
            Logger.info("Voxy OpenGL 4.1 submitted " + drawn + " terrain faces");
            firstDraw = false;
        }
    }

    private static long child(long parent, int index) {
        return WorldEngine.getWorldSectionId(0, WorldEngine.getX(parent) * 2 + (index & 1),
                WorldEngine.getY(parent) * 2 + (index >> 2),
                WorldEngine.getZ(parent) * 2 + ((index >> 1) & 1));
    }

    private boolean childrenReady(long parent) {
        Mesh coarse = meshes.get(parent);
        if (coarse == null) return false;
        boolean any = false;
        for (int i = 0; i < 8; i++) {
            if ((coarse.children & (1 << i)) == 0 && coarse.children != 0) continue;
            Mesh mesh = meshes.get(child(parent, i));
            if (mesh == null || (!mesh.present && coarse.children != 0)) return false;
            any |= mesh.faces != 0;
        }
        return any;
    }

    private void updateSelection(CameraTransform camera, ChunkRenderMatrices matrices, int viewportHeight) {
        int x = (int) Math.floor(camera.x / CELL) * CELL + CELL / 2;
        int z = (int) Math.floor(camera.z / CELL) * CELL + CELL / 2;
        int distance = (int) (VoxyConfig.CONFIG.renderSections() * 512);
        // Project a section edge into pixels. CPU meshes cover the entire ring, so
        // keep the default budget near two section lengths at 960p and 70 degrees.
        float pixels = Math.abs(matrices.projection().m11()) * viewportHeight * .5f;
        float detail = Math.clamp(pixels / VoxyConfig.CONFIG.subDivisionSize * (2f * 64 / 686), 1f, 4.5f);
        detail = Math.round(detail * 8) / 8f;
        int vanilla = (int) VoxyRenderSystem.getVanillaRenderDistance();
        boolean recording = VoxyClient.isFrexActive();
        if (x == centerX && z == centerZ && radius == distance && vanillaDistance == vanilla
                && refinementDistance == detail && recording == capture) {
            // Reorder without invalidating any meshes or work already submitted.
            var view = matrices.modelView();
            if (Math.abs(camera.y - lastHeight) >= 32
                    || lastView.distanceSquared(view.m02(), view.m12(), view.m22()) >= .25f) {
                orderNearby(camera, matrices);
            }
            return;
        }
        capture = recording;
        refinementDistance = detail;
        centerX = x;
        centerZ = z;
        radius = distance;
        vanillaDistance = vanilla;
        detailed.clear();
        canopyCandidates.clear();
        extraChildren.clear();
        var selection = new Selection(x, z, radius, vanilla, detail, minY, maxY);
        List<Long> keys = selection.keys();
        keys.sort(Comparator.comparingDouble(key -> {
            int size = 32 << WorldEngine.getLevel(key);
            return Math.hypot((WorldEngine.getX(key) + .5) * size - x, (WorldEngine.getZ(key) + .5) * size - z);
        }));
        visible.clear();
        // Submit coarse coverage around the camera before the many child
        // meshes. Otherwise a cold cache can leave a ring of sky behind them.
        for (long key : keys) {
            int size = 32 << WorldEngine.getLevel(key);
            if (Math.hypot((WorldEngine.getX(key) + .5) * size - x, (WorldEngine.getZ(key) + .5) * size - z)
                    > vanilla + 640) break;
            visible.add(key);
        }
        for (long key : keys) {
            if (WorldEngine.getLevel(key) != 1) continue;
            double d = Math.hypot((WorldEngine.getX(key) + .5) * 64 - x, (WorldEngine.getZ(key) + .5) * 64 - z);
            if ((!capture && d < vanilla - 112) || d > vanilla + CANOPY_RANGE) continue;
            if (d > vanilla + 144) {
                canopyCandidates.add(key);
                continue;
            }
            detailed.add(key);
            for (int i = 0; i < 8; i++) visible.add(child(key, i));
        }
        nearby.clear();
        nearby.addAll(visible);
        orderNearby(camera, matrices);
        updateCanopies();
        distant.clear();
        for (long key : keys) if (visible.add(key)) distant.add(key);
        retryAfter.keySet().retainAll(visible);
        planReplacements(keys);
        meshes.entrySet().removeIf(entry -> {
            if (visible.contains(entry.getKey()) || activeTerrain.contains(entry.getKey())) return false;
            free(entry.getKey(), entry.getValue());
            return true;
        });
        outer.select(selection, distant);
    }

    private void orderNearby(CameraTransform camera, ChunkRenderMatrices matrices) {
        var view = matrices.modelView();
        lastView.set(view.m02(), view.m12(), view.m22());
        lastHeight = camera.y;
        var projection = VoxyRenderSystem.computeProjectionMat(RenderProperties.getRenderProperties(), matrices.projection());
        var frustum = new FrustumIntersection(projection.mul(view));
        var priorities = new Long2DoubleOpenHashMap(nearby.size());
        for (long key : nearby) {
            priorities.put(key, meshPriority(key, camera.x, camera.y, camera.z, vanillaDistance, frustum));
        }
        nearby.sort(Comparator.comparingDouble(key -> priorities.get(key.longValue())));
    }

    // A bounded penalty lets the visible ridge arrive before buried or
    // offscreen refinement, while keeping nearby meshes for camera turns.
    // Siblings swap as one unit and share their parent's box and priority.
    static double meshPriority(long key, double x, double y, double z, int vanilla, FrustumIntersection frustum) {
        int level = WorldEngine.getLevel(key);
        int shift = level == 0 ? 1 : 0;
        int size = 32 << Math.max(1, level);
        float dx = (float) ((WorldEngine.getX(key) >> shift) * size - x);
        float dy = (float) ((WorldEngine.getY(key) >> shift) * size - y);
        float dz = (float) ((WorldEngine.getZ(key) >> shift) * size - z);
        int delay = frustum.testAab(dx, dy, dz, dx + size, dy + size, dz + size) ? 0 : 384;
        double horizontal = Math.hypot(dx + size * .5, dz + size * .5);
        double height = dy + size * .5;
        if (level != 0) return delay + Math.hypot(horizontal, height * 2);
        double edge = Math.hypot(horizontal - vanilla, height);
        return delay + vanilla + (edge <= 96 ? 96 : 640) + edge;
    }

    // A camera step can replace one coarse tile with many smaller tiles or
    // merge them again. Keep the last complete coverage until its replacement
    // is ready. Water and opaque terrain switch together, without overlapping.
    private void planReplacements(List<Long> keys) {
        replacements.clear();
        for (long key : activeTerrain) {
            if (visible.contains(key) || !meshes.containsKey(key)) continue;
            replacements.computeIfAbsent(root(key), ignored -> new Replacement(new ArrayList<>(), new ArrayList<>()))
                    .previous.add(key);
        }
        activeTerrain.retainAll(visible);
        for (long key : keys) {
            if (activeTerrain.contains(key)) continue;
            Replacement swap = replacements.get(root(key));
            if (swap == null) activeTerrain.add(key);
            else swap.next.add(key);
        }
        replacements.values().removeIf(swap -> swap.next.isEmpty());
        for (var swap : replacements.values()) activeTerrain.addAll(swap.previous);
    }

    private static long root(long key) {
        int shift = 4 - WorldEngine.getLevel(key);
        return WorldEngine.getWorldSectionId(4, WorldEngine.getX(key) >> shift,
                WorldEngine.getY(key) >> shift, WorldEngine.getZ(key) >> shift);
    }

    private void finishReplacements() {
        replacements.values().removeIf(swap -> {
            // A teleport can move old near geometry into a pressure-limited layer.
            // The clipped replacement will never be scheduled there. Release the old children.
            for (long key : swap.next) if (!meshes.containsKey(key) && !outer.excluded(key)) return false;
            for (long key : swap.previous) {
                activeTerrain.remove(key);
                free(key, meshes.remove(key));
            }
            activeTerrain.addAll(swap.next);
            return true;
        });
    }

    // The renderer reuses these columns until the camera leaves its 64-block cell.
    record Selection(int centerX, int centerZ, int radius, int vanillaDistance,
                     float refinementDistance, int minY, int maxY) {
        List<Long> keys() {
            List<Long> keys = new ArrayList<>();
            int reach = radius + CELL / 2;
            // Include roots touching either edge, even on a negative coordinate boundary.
            for (int tx = (centerX - reach - 1) >> 9; tx <= (centerX + reach) >> 9; tx++) {
                for (int tz = (centerZ - reach - 1) >> 9; tz <= (centerZ + reach) >> 9; tz++) {
                    select(keys, 4, tx, tz);
                }
            }
            return keys;
        }

        long gapSquared(int size, int x, int z) {
            // Reject only if the closest points of the tile and camera cell are
            // too far apart. The fragment shader still clips to the actual camera.
            int dx = Math.abs(x * size + size / 2 - centerX);
            int dz = Math.abs(z * size + size / 2 - centerZ);
            int halfSpan = (size + CELL) / 2;
            int gapX = Math.max(0, dx - halfSpan);
            int gapZ = Math.max(0, dz - halfSpan);
            return (long) gapX * gapX + (long) gapZ * gapZ;
        }

        private void select(List<Long> keys, int level, int x, int z) {
            int size = 32 << level;
            long gap = gapSquared(size, x, z);
            if (gap > (long) radius * radius) return;
            // Measure from the closest edge, including camera movement inside this cell.
            // Pad each coarser split radius by the entire next-smaller tile so
            // two face neighbours cannot skip a level at a quadtree boundary.
            double split = Math.max(refinementDistance * size, vanillaDistance + CANOPY_RANGE + size - 128);
            if (level > 1 && gap < split * split) {
                for (int i = 0; i < 4; i++) select(keys, level - 1, x * 2 + (i & 1), z * 2 + (i >> 1));
                return;
            }
            for (int y = minY >> (5 + level); y <= maxY >> (5 + level); y++) {
                long key = WorldEngine.getWorldSectionId(level, x, y, z);
                keys.add(key);
            }
        }
    }

    // Visit the closest tree sections first. Only load occupied octants,
    // and keep the outer ring bounded even at high vanilla view distances.
    private void updateCanopies() {
        detailed.removeAll(canopyCandidates);
        Set<Long> selected = new LinkedHashSet<>();
        selectDetail(selected, true);
        // Water can reveal the entire bed switching resolution under a flat
        // surface. Use the remaining child budget for those sections.
        if (!IrisUtil.IRIS_INSTALLED) selectDetail(selected, false);
        for (long key : extraChildren) {
            if (selected.contains(key)) continue;
            visible.remove(key);
            Mesh mesh = meshes.remove(key);
            if (mesh != null) free(key, mesh);
        }
        extraChildren.clear();
        extraChildren.addAll(selected);
        visible.addAll(selected);
    }

    private void selectDetail(Set<Long> selected, boolean canopy) {
        for (long key : canopyCandidates) {
            Mesh mesh = meshes.get(key);
            if (mesh == null || mesh.canopy != canopy || !mesh.needsDetail() || mesh.children == 0) continue;
            if (selected.size() + Integer.bitCount(mesh.children) > EXTRA_CHILD_LIMIT) break;
            detailed.add(key);
            for (int i = 0; i < 8; i++) {
                if ((mesh.children & (1 << i)) != 0) selected.add(child(key, i));
            }
        }
    }

    private void updateMeshes() {
        if (!VoxyClient.isFrexActive()) {
            uploadBatch(null);
            return;
        }
        // Finish one snapshot of the selected terrain before a replay captures it.
        // Changes arriving during capture remain dirty for the following frame.
        Set<Long> scheduled = new HashSet<>();
        do {
            uploadBatch(scheduled);
        } while (!pending.isEmpty() && !closed && VoxyClient.isFrexActive() && !Thread.currentThread().isInterrupted());
    }

    // GL reports allocation failure through its error state. A newly created
    // buffer with insufficient storage must never displace a resident mesh.
    static int uploadFaces(int[] faces) {
        if (faces.length == 0) return 0;
        int buffer = glGenBuffers();
        if (buffer == 0) return 0;
        boolean complete = false;
        try {
            glBindBuffer(GL_ARRAY_BUFFER, buffer);
            glBufferData(GL_ARRAY_BUFFER, faces, GL_STATIC_DRAW);
            complete = glGetBufferParameteri64(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) == (long) faces.length * Integer.BYTES;
            return complete ? buffer : 0;
        } finally {
            if (!complete) glDeleteBuffers(buffer);
        }
    }

    private void uploadBatch(Set<Long> scheduled) {
        boolean canopyChanged = false;
        for (int i = 0; i < 48; i++) {
            Result result;
            try {
                result = scheduled != null && !pending.isEmpty() ? ready.take() : ready.poll();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (result == null) break;
            budget.release(result.bytes());
            pending.remove(result.key);
            if (!visible.contains(result.key)) continue;
            // A failed job says nothing about whether the section is empty.
            // Keep the last good mesh and avoid retrying on every frame.
            if (result.data == null) {
                retryAfter.put(result.key, System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
                dirty.add(result.key);
                continue;
            }
            var data = result.data;
            boolean extended = outer.outer(result.key);
            if (extended && !outer.admit(result.key, result.bytes(), scheduled != null)) {
                if (outer.waiting()) dirty.add(result.key);
                continue;
            }
            int buffer = uploadFaces(data.faces());
            if (buffer == 0 && data.faces().length != 0) {
                if (!warnedUpload) {
                    Logger.warn("GL 4.1 terrain allocation failed. Reducing outer coverage or retrying ordinary meshes later.");
                    warnedUpload = true;
                }
                if (extended) {
                    outer.allocationFailed(result.key);
                    continue;
                }
                retryAfter.put(result.key, System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
                dirty.add(result.key);
                continue;
            }
            Mesh mesh = new Mesh(buffer, data.faces().length / Gl41TerrainMesh.WORDS,
                    data.opaqueCount(), data.children(), data.canopy(), data != Gl41TerrainMesh.Data.EMPTY);
            Mesh old = meshes.put(result.key, mesh);
            budget.uploaded(result.bytes(), old == null ? 0 : old.bytes());
            if (WorldEngine.getLevel(result.key) == 1 && (mesh.needsDetail() || (old != null && old.needsDetail()))) {
                canopyChanged = true;
            }
            if (extended) outer.uploaded(result.bytes(), old == null ? 0 : old.bytes());
            if (old != null) free(result.key, old);
        }
        if (canopyChanged) updateCanopies();
        if (!replacements.isEmpty()) finishReplacements();
        dirty.retainAll(visible);
        schedule(nearby, scheduled);
        schedule(extraChildren, scheduled);
        schedule(distant, scheduled);
        schedule(outer.work(), scheduled);
    }

    private void schedule(Collection<Long> keys, Set<Long> scheduled) {
        for (Long key : keys) {
            if (pending.size() >= 64) break;
            if (pending.contains(key) || (meshes.containsKey(key) && !dirty.contains(key))) continue;
            Long retry = retryAfter.get(key);
            if (retry != null) {
                if (System.nanoTime() - retry < 0) continue;
                retryAfter.remove(key);
            }
            if (scheduled != null && !scheduled.add(key)) continue;
            dirty.remove(key);
            pending.add(key);
            worker.execute(() -> {
                Gl41TerrainMesh.Data data = null;
                try {
                    if (!closed) data = mesher.build(key);
                } catch (RuntimeException ex) {
                    Logger.error("Could not mesh section " + WorldEngine.pprintPos(key), ex);
                } finally {
                    Result result = new Result(key, data);
                    try {
                        if (budget.reserve(result.bytes(), mesher.scratchBytes())) ready.add(result);
                    } catch (InterruptedException interrupted) {
                        // Wake a synchronous consumer even if a worker was interrupted.
                        if (!closed) ready.add(new Result(key, null));
                        Thread.currentThread().interrupt();
                    }
                }
            });
        }
    }

    public String status() {
        return "Voxy OpenGL 4.1: " + drawn + " faces, " + meshes.size() + "/" + visible.size() + " sections checked";
    }

    public void addDebugInfo(List<String> debug) {
        debug.add(status());
        long bytes = 0;
        for (var mesh : meshes.values()) bytes += (long) mesh.faces * Gl41TerrainMesh.WORDS * Integer.BYTES;
        debug.add("GL 4.1 geometry " + bytes / 1024 + " KiB, models " + modelTable.gpuBytes() / 1024
                + " KiB, pending " + pending.size() + ", ready " + ready.size() + ", retries " + retryAfter.size());
        if (radius > Gl41OuterRing.BASE) {
            debug.add("GL 4.1 outer geometry " + outer.resident() / 1024 + " KiB, retiring "
                    + outer.retired() / 1024 + " KiB, radius " + outer.radius() / 16 + "/" + radius / 16
                    + " chunks" + (outer.limited() ? " (memory limited)" : ""));
        }
        if (!RenderStatistics.enabled) return;
        debug.add("GL 4.1 " + budget.report());
        int[] sections = new int[WorldEngine.MAX_LOD_LAYER + 1];
        long[] faces = new long[sections.length];
        for (var draw : draws) {
            int level = Integer.numberOfTrailingZeros(draw.size) - 5;
            sections[level]++;
            faces[level] += draw.mesh.faces;
        }
        debug.add("GL 4.1 submitted sections L0-L4 " + Arrays.toString(sections));
        debug.add("GL 4.1 submitted faces L0-L4 " + Arrays.toString(faces));
        debug.add("GL 4.1 translucent faces " + waterFaces + ", terrain GPU " + gpuTimer.status());
    }

    @Override
    public void close() {
        closed = true;
        world.setDirtyCallback(null);
        budget.stop();
        worker.close();
        for (Result result : ready) budget.release(result.bytes());
        ready.clear();
        if (Boolean.getBoolean("voxy.debug")) Logger.info("Voxy GL 4.1 " + budget.report());
        gpuTimer.close();
        coverage.close();
        modelTable.close();
        ambient.close();
        if (hiZ != null) hiZ.close();
        pack.close();
        world.releaseRef();
        meshes.forEach(this::free);
        outer.close();
        if (sampleQuery != 0) glDeleteQueries(sampleQuery);
        glDeleteTextures(loadedDepth);
        glDeleteSamplers(atlasFilter);
        glDeleteVertexArrays(vao);
        glDeleteProgram(program);
    }

    static int createProgram(String fragment) {
        return createProgram(fragment, null);
    }

    static int createProgram(String fragment, String jitter) {
        String vertex = jitter == null ? VERTEX : VERTEX.replace("vec2 vxShift() { return vec2(0.0); }", jitter);
        if (Gl41HiZ.ENABLED) {
            try {
                return linkProgram(vertex.replace("#version 410 core", "#version 410 core\n#define VX_GL41_HIZ"), fragment);
            } catch (IllegalStateException failure) {
                Logger.warn("GL 4.1 hierarchical terrain program unavailable. Retrying without occlusion.", failure);
            }
        }
        return linkProgram(vertex, fragment);
    }

    static int linkProgram(String vertex, String fragment) {
        int program = glCreateProgram();
        try {
            attach(program, GL_VERTEX_SHADER, vertex);
            attach(program, GL_FRAGMENT_SHADER, fragment);
            glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
                throw new IllegalStateException("Voxy GL 4.1 link failure: " + glGetProgramInfoLog(program));
            }
            return program;
        } catch (RuntimeException exception) {
            glDeleteProgram(program);
            throw exception;
        }
    }

    private static void attach(int program, int type, String source) {
        int shader = glCreateShader(type);
        try {
            // Expanded shader packs can exceed LWJGL's temporary stack.
            var text = MemoryUtil.memUTF8(source);
            try (var stack = MemoryStack.stackPush()) {
                nglShaderSource(shader, 1, stack.pointers(text).address(), 0L);
            } finally {
                MemoryUtil.memFree(text);
            }
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
                throw new IllegalStateException("Voxy GL 4.1 compile failure: " + glGetShaderInfoLog(shader));
            }
            glAttachShader(program, shader);
        } finally {
            glDeleteShader(shader);
        }
    }

    private static final String VERTEX = """
            #version 410 core
            vec2 vxShift() { return vec2(0.0); }
            layout(location = 0) in uvec4 face;
            layout(location = 1) in uint cornerLight;
            uniform mat4 viewProjection;
            uniform vec4 origin;
            uniform bool vxAlignSea;
            uniform bool vxUpstreamAO;
            uniform vec4 vxCardinalLight;
            uniform float vxSeaLevel;
            uniform float depthSign;
            uniform sampler2D lightmap;
            uniform usampler2D vxModelTable;
            uniform usampler2D vxCoverage;
            ivec2 vxLookup(int slot) {
                return ivec2(slot & 1023, slot >> 10);
            }
            uniform vec3 vxCoverageOffset;
            uniform ivec3 vxCoverageSize;
            uniform bool vxZeroToOne;
            #ifdef VX_GL41_HIZ
            """ + Gl41HiZ.VISIBILITY + """
            #endif
            bool vxCovered(vec3 cell) {
                ivec3 section = ivec3(floor((origin.xyz + vxCoverageOffset + (cell + .5) * origin.w) / 16.));
                if (any(lessThan(section, ivec3(0))) || any(greaterThanEqual(section, vxCoverageSize))) return false;
                int bit = section.x + vxCoverageSize.x * (section.z + vxCoverageSize.z * section.y);
                return (texelFetch(vxCoverage, vxLookup(bit >> 5), 0).x & (1u << uint(bit & 31))) != 0u;
            }
            flat out uint vxModelId;
            flat out uint vxLayerMip;
            flat out uint vxSurfaceFlags;
            out vec2 vxExactUV;
            vec3 vxOffset(uint packedPosition) {
                return (vec3((uvec3(packedPosition) >> uvec3(0,10,20)) & 1023u) - 256.) / 256.;
            }
            uniform sampler2D vxAtlas;
            out vec3 position;
            out vec3 localPosition;
            out vec3 color;
            out float vxShade;
            out vec2 vxPlantUV;
            flat out vec4 vxBase;
            flat out vec3 vxSprite;
            flat out uint vxFlags;
            flat out float vxVoxelSize;
            flat out vec3 vxTint;
            out vec2 vxLight;
            flat out uint vxFace;
            flat out int vxMaterial;
            void main() {
                int i = int(face.x & 0x7ffffu);
                int side = (i >> 15) & 7;
                bool liquid = (i & (1 << 18)) != 0;
                int axis = side / 2;
                vec3 p = vec3(i & 31, (i >> 10) & 31, (i >> 5) & 31);
                #ifdef VX_GL41_HIZ
                vec2 vxJitter = vxShift();
                if (vxCovered(p) || vxHidden(p, vxJitter)) {
                #else
                if (vxCovered(p)) {
                #endif
                    gl_Position = vec4(2., 2., 2., 1.);
                    return;
                }
                float u = float(gl_VertexID & 1);
                float v = float(gl_VertexID >> 1);
                vxPlantUV = vec2(u, 1. - v);
                bool direct = (face.z & 0x80000000u) != 0u;
                int slot = int(face.z & 0xfffffu);
                uvec4 info = direct
                        ? uvec4(face.z & 0x3fffffffu, 0u, (face.z >> 30u) & 1u, 0u)
                        : texelFetch(vxModelTable, vxLookup(slot), 0);
                bool water = liquid && (info.z & 1u) != 0u;
                vxModelId = info.x;
                vxLayerMip = info.w;
                vxMaterial = int(info.y);
                bool unshaded = !direct && (face.z & 0x1000000u) != 0u;
                bool coveredAO = !direct && (face.z & 0x2000000u) != 0u;
                vxSurfaceFlags = info.z | (unshaded ? 4u : 0u) | (coveredAO ? 8u : 0u);
                vxExactUV = vec2(0.);
                bool exact = (info.z & 2u) != 0u;
                int corner = gl_VertexID;
                bool back = false;
                if (exact) {
                    uvec4 offsets = texelFetch(vxModelTable, vxLookup(slot + 1), 0);
                    uint coord = texelFetch(vxModelTable, vxLookup(slot + 2), 0)[gl_VertexID];
                    vxExactUV = vec2(coord & 65535u, coord >> 16u) / 65535.;
                    vec3 base = vxOffset(offsets.x);
                    vec3 normal = cross(vxOffset(offsets.y) - base, vxOffset(offsets.z) - base);
                    // Use the same plane for all four vertices, including sloped faces.
                    back = dot(normal, origin.xyz + (p + base) * origin.w) >= 0.;
                    vec3 point = vxOffset(offsets[gl_VertexID]);
                    corner = int(point[(axis + 1) % 3] >= .5) + 2 * int(point[(axis + 2) % 3] >= .5);
                    p += point;
                } else if (side >= 6) {
                    p += vec3(u, v, side == 6 ? u : 1. - u);
                } else {
                    p[axis] += float(side & 1);
                    p[(axis + 1) % 3] += u;
                    p[(axis + 2) % 3] += v;
                }
                int lighting = int(cornerLight >> (corner * 8)) & 255;
                bool surfaceEdge = liquid && p.y > float((i >> 10) & 31) && (lighting >> 4) < 8;
                localPosition = origin.w * p;
                position = origin.xyz + localPosition;
                // A coarse cell can end above the last block of the ocean.
                // Match the one-block water plane on both sides of a mesh
                // change. Keep lakes outside that cell at their own height.
                if (surfaceEdge) {
                    float seaBlockCenter = vxSeaLevel - .5;
                    bool sea = water && position.y - origin.w < seaBlockCenter && seaBlockCenter < position.y;
                    // Unshaded water uses a flush seam. The pack's block-scale
                    // ocean uses level 7/8. A fixed coarse drop only matches it
                    // when the top of this cell is one block above sea level.
                    if (sea && vxAlignSea) position.y = vxSeaLevel;
                    else if (sea && origin.w > 1.) position.y = vxSeaLevel - .125;
                    else position.y -= origin.w == 1. ? 1. - float(lighting >> 4) / 8. : 1.125;
                }
                gl_Position = viewProjection * vec4(position, 1);
                #ifdef VX_GL41_HIZ
                gl_Position.xy += vxJitter * gl_Position.w;
                #else
                gl_Position.xy += vxShift() * gl_Position.w;
                #endif
                // Loaded blocks win opaque ties. The sea already blends into
                // the bed here. Keep its depth so the later translucent pass
                // cannot tint the same surface a second time.
                if (!(water && vxAlignSea && position.y == vxSeaLevel))
                    gl_Position.z += depthSign * min(0.001, gl_Position.w * 0.000001);
                // Preserve Minecraft's depth inside the frustum. Outside it, keep
                // a small inverse-distance range for distant terrain and water.
                if (vxZeroToOne && depthSign < 0.) gl_Position.z = max(gl_Position.z, .006);
                else gl_Position.z = depthSign * min(depthSign * gl_Position.z, gl_Position.w - (vxZeroToOne ? .006 : .012));
                // Two leaf blocks can share a plane. Draw the outward face
                // toward the camera so its light comes from the visible side.
                if (!exact && side < 6) back = (side & 1) == 0 ? position[axis] <= 0. : position[axis] >= 0.;
                if (back && !water) {
                    gl_Position = vec4(2., 2., 2., 1.);
                }
                int c = int(face.y);
                vxTint = vec3((c >> 16) & 255, (c >> 8) & 255, c & 255) / 255.;
                bool leaf = (face.x & 0x80000000u) != 0u;
                vxShade = liquid ? 1. : float(lighting >> 4) / 15.;
                float sky = float(lighting & 15);
                if (leaf) {
                    int highBit = (c >> (24 + corner)) & 1;
                    vxShade = float((highBit << 2) | (lighting >> 6)) / 5.;
                    sky = float(lighting & 63) * .25;
                }
                if (vxUpstreamAO && !direct) {
                    // The reference uses one light sample per face, followed by SSAO.
                    // Applying both the baked corner shade and SSAO would darken edges twice.
                    sky = float((face.z >> 20u) & 15u);
                    vxShade = 1.;
                }
                vec2 uv = vec2((c >> 28) & 15, sky);
                vxLight = (uv + .5) / 16.;
                vxFace = side >= 6 ? 1u : uint((side + 4) % 6);
                if (water && back) vxFace ^= 1u;
                vec2 sprite = vec2(face.w & 65535u, face.w >> 16u) / 65535.;
                vxSprite = vec3(sprite, float((face.x >> 19u) & 2047u));
                vxFlags = face.x;
                vxVoxelSize = origin.w;
                // The centre of a 2x2 mip selects only one quadrant with
                // nearest filtering. Use the whole leaf sprite when unresolved.
                vxBase = textureLod(vxAtlas, sprite, leaf ? log2(max(1., vxSprite.z)) : 3.);
                vxBase.a = water ? clamp(vxBase.a, .25, .72) : (info.z & 1u) != 0u ? vxBase.a : 1.;
                float shade = side >= 6 ? 1. : axis == 0 ? .72 : axis == 2 ? .86 : side == 2 ? .55 : 1.;
                if (vxUpstreamAO && !direct) {
                    shade = unshaded || side >= 6 || side == 3 ? vxCardinalLight.z :
                            axis == 0 ? vxCardinalLight.x : axis == 2 ? vxCardinalLight.y : vxCardinalLight.w;
                }
                color = vxTint * shade * texelFetch(lightmap, ivec2(uv + .5), 0).rgb;
            }
            """;

    // Both lighting paths use the same atlas footprint and leaf cutout.
    static final String SURFACE = """
            in float vxShade;
            in vec2 vxPlantUV;
            in vec2 vxExactUV;
            flat in uint vxModelId;
            flat in uint vxSurfaceFlags;
            vec2 vxAtlasUV, vxTile;
            flat in vec3 vxSprite;
            flat in uint vxFlags;
            flat in float vxVoxelSize;
            uniform sampler2D vxAtlas;
            uniform bool vxTransition;
            uniform bool vxUpstreamCutout;
            // 26.3 bakes leaves as solid. Other cutouts test coverage at the
            // original texel while retaining the filtered RGB.
            // Use the same atlas coordinates for bare terrain and the pack callback.
            bool vxRejectCutout(vec2 atlasUV, bool filtered) {
                if (!vxUpstreamCutout) return filtered;
                return (vxFlags & 0x80000000u) == 0u && textureLod(vxAtlas, atlasUV, 0.).a <= .1;
            }
            void vxSelectMesh(float distanceXZ) {
                if (distanceXZ < distanceRange.x || distanceXZ > distanceRange.y) discard;
            }
            vec4 vxSurfaceSample() {
                bool plant = ((vxFlags >> 15u) & 7u) >= 6u;
                bool cutout = (vxFlags & 0x40000000u) != 0u;
                bool blend = (vxSurfaceFlags & 1u) != 0u;
                bool water = (vxFlags & 0x40000u) != 0u;
                if ((vxSurfaceFlags & 2u) != 0u) {
                    // A baked quad contains one tile. Its original UVs already refer to the live atlas.
                    vxAtlasUV = vxExactUV;
                    vxTile = vec2(0.);
                    vec4 texel = texture(vxAtlas, vxAtlasUV);
                    if ((cutout && vxRejectCutout(vxAtlasUV, texel.a < .5)) || (blend && texel.a < .01)) discard;
                    return vec4(texel.rgb, blend ? texel.a : 1.);
                }
                // Project the sprite along the face, repeating once per block.
                // Measure derivatives before wrapping at the block edge.
                vec2 uv = vxFace < 2u ? localPosition.xz :
                          vxFace < 4u ? vec2(localPosition.x, -localPosition.y) :
                                        vec2(localPosition.z, -localPosition.y);
                if (vxFace == 2u || vxFace == 5u) uv.x = -uv.x;
                if (vxFace == 0u) uv.y = -uv.y;
                if (plant) uv = vxPlantUV;
                vec2 dx = dFdx(uv), dy = dFdy(uv);
                float size = vxSprite.z;
                vec2 offset = clamp((fract(uv) - .5) * size, .5 - .5 * size, .5 * size - .5);
                vxAtlasUV = vxSprite.xy + offset / vec2(textureSize(vxAtlas, 0));
                vxTile = plant || water ? vec2(0.) : mod(floor(uv), vxVoxelSize);
                if (!vxTransition && !plant && !cutout && !blend) return vxBase;
                float footprint = max(length(dx), length(dy));
                bool leaf = (vxFlags & 0x80000000u) != 0u;
                if (leaf && vxVoxelSize == 1.) {
                    // Recover the integer sprite center before applying the
                    // atlas inset. Differentiate before wrapping at a block.
                    vec2 atlas = vec2(textureSize(vxAtlas, 0));
                    vec2 center = round(vxSprite.xy * atlas);
                    float extent = vxSprite.z - .125;
                    vxAtlasUV = (center + (fract(uv) - .5) * extent) / atlas;
                    vec4 sampleColor = textureGrad(vxAtlas, vxAtlasUV, dx * extent / atlas, dy * extent / atlas);
                    // Interior faces are present at this scale. Use the same
                    // cutout for every leaf layer so genuine openings stay open.
                    if (vxRejectCutout(vxAtlasUV, sampleColor.a <= .5)) discard;
                    return vec4(sampleColor.rgb, 1.);
                }
                float detail = plant || (cutout && !leaf) || (blend && !water) ? 1. : 1. - smoothstep(leaf ? .5 : .25, 1., footprint);
                if (detail <= 0.) return vxBase;
                float lod = log2(max(1., min(footprint, 1.) * size));
                // Nearest texels within each mip preserve the whole sprite.
                // Shrinking UVs by the footprint cuts off the outer leaves.
                vec4 texel = textureLod(vxAtlas, vxAtlasUV, lod);
                if (blend && !water) {
                    if (texel.a < .01) discard;
                    return texel;
                }
                if (leaf) {
                    // Use the shorter axis for pattern detail and keep the
                    // wider sample for coverage. Coarse shells have no
                    // internal leaf layers behind their cutouts.
                    float area = abs(dx.x * dy.y - dx.y * dy.x);
                    float minor = area / max(footprint, .0001);
                    float width = max(.25 * footprint, min(minor, sqrt(.5 * area)));
                    if (vxFace == 1u) width = max(width, .5 * footprint);
                    float patternLod = log2(max(1., width * size));
                    vec4 pattern = textureLod(vxAtlas, vxAtlasUV, patternLod);
                    float coverage = 1. - smoothstep(.25, .5, footprint);
                    if (vxRejectCutout(vxAtlasUV, mix(1., texel.a, coverage) < .5)) discard;
                    vec3 base = mix(vxBase.rgb, texel.rgb, min(1., 2. * texel.a));
                    // The mip already averages covered texels. Preserve that
                    // color where part of the pixel still sees the leaf.
                    texel.rgb = mix(base, pattern.rgb, vxFace == 1u ? pattern.a : sqrt(pattern.a));
                } else if ((plant || cutout) && vxRejectCutout(vxAtlasUV, texel.a < .5)) discard;
                return vec4(mix(vxBase.rgb, texel.rgb, detail), vxBase.a);
            }
            """;

    private static final String FRAGMENT = """
            #version 410 core
            in vec3 position;
            in vec3 localPosition;
            in vec3 color;
            flat in vec4 vxBase;
            flat in uint vxFace;
            uniform vec2 distanceRange;
            uniform sampler2D vxLoadedDepth;
            uniform vec2 vxDepthExtent;
            uniform bool vxMaskLoaded;
            uniform float depthSign;
            uniform vec4 fogColor;
            uniform vec3 fogRange;
            uniform vec2 fadeRange;
            layout(location = 0) out vec4 result;
            """ + SURFACE + """
            flat in uint vxLayerMip;
            uniform usampler2D vxModelTable;
            vec3 vxLayerLevel(int level, vec2 uv) {
                if (level == 0) return textureLod(vxAtlas, vxExactUV, 0.).rgb;
                int size = 16 >> level;
                ivec2 p = clamp(ivec2(uv * float(size)), ivec2(0), ivec2(size - 1));
                int index = (level == 1 ? 0 : level == 2 ? 64 : 80) + p.y * size + p.x;
                int slot = int(vxLayerMip) + (index >> 2);
                uint rgba = texelFetch(vxModelTable, ivec2(slot & 1023, slot >> 10), 0)[index & 3];
                return vec3((uvec3(rgba) >> uvec3(0, 8, 16)) & 255u) / 255.;
            }
            vec3 vxLayerColour() {
                vec2 size = vec2(textureSize(vxAtlas, 0));
                vec2 uv = (vxExactUV * size - round(vxSprite.xy * size)) / 16. + .5;
                float rho = max(length(dFdx(uv)), length(dFdy(uv))) * 16.;
                float lod = clamp(log2(max(1., rho)), 0., 3.);
                return mix(vxLayerLevel(int(lod), uv), vxLayerLevel(min(3, int(lod) + 1), uv), fract(lod));
            }
            void main() {
                vec3 merged = vxLayerMip != 0u ? vxLayerColour() : vec3(0.);
                vec4 surface = vxSurfaceSample();
                if (vxLayerMip != 0u) surface.rgb = merged;
                float distanceXZ = length(position.xz);
                vxSelectMesh(distanceXZ);
                if (vxMaskLoaded) {
                    float depth = textureLod(vxLoadedDepth, gl_FragCoord.xy / vxDepthExtent, 0.).r;
                    if (depthSign < 0. ? depth > 0. : depth < 1.) discard;
                }
                // Sodium and distant terrain share the environmental fog curve.
                float span = max(fogRange.y - fogRange.x, 0.001);
                float air = clamp((length(position) - fogRange.x) / span, 0., fogRange.z);
                float fade = fadeRange.y > fadeRange.x ? smoothstep(fadeRange.x, fadeRange.y, distanceXZ) : 0.;
                float haze = max(fogColor.a * air, fade);
                result = vec4(mix(color * vxShade * surface.rgb, fogColor.rgb, haze), surface.a);
            }
            """;
}
