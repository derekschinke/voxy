package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Cascaded directional depth maps built from cached sections, including off-camera terrain. */
public final class TerrainShadowMap implements AutoCloseable {
    public static final int SIZE = 512;
    private static final int CASCADES = 6;
    // Separate canopy depth keeps a sunlit leaf from hiding the shadow
    // of a solid wall on the same light ray.
    public static final int LAYERS = CASCADES * 2;
    private static final int CANOPY = 1 << 21;
    private final WorldEngine world;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Voxy terrain shadows").factory());
    private CompletableFuture<Frame> pending;
    private Frame ready;
    private boolean enabled;
    private long firstVisible;
    private float visibility;
    private long retryAfter = System.nanoTime();
    private volatile boolean closed;
    // Only the worker inserts entries. World updates may remove them, including
    // while the worker is reading a section. Never hold a section across builds.
    private static final int[] LOADING = new int[0];
    private static final int[] ABSENT = new int[0];
    private final ConcurrentHashMap<Long, int[]> columns = new ConcurrentHashMap<>();
    // Only the shadow worker reads this table. Classify each 20-bit block
    // state once instead of querying the registry for every cell it visits.
    private final byte[] materials = new byte[1 << 20];
    private volatile boolean changed;

    public void invalidate(long key) {
        if (!columns.isEmpty() && columns.remove(key) != null) changed = true;
    }

    public TerrainShadowMap(WorldEngine world) {
        this.world = world;
    }

    public record Frame(float[] depth, Matrix4f basis, Vector3f light, int x, int y, int z, int distance, long built) {}

    // Render thread. Publish a complete atlas and its matching transform together.
    public Frame update(double x, double y, double z) {
        enabled = false;
        if (closed || Boolean.getBoolean("voxy.disableTerrainShadows")
                || Boolean.getBoolean("voxy.disableDistantShadows")) return null;
        var level = Minecraft.getInstance().level;
        var view = ShadowRenderer.MODELVIEW;
        if (level == null || view == null || !(view.m12() > 0.01f)) return null;
        var light = new Vector3f(view.m02(), view.m12(), view.m22()).normalize();
        long now = System.nanoTime();
        if (pending != null && pending.isDone()) {
            try {
                ready = pending.join();
            } catch (CompletionException failure) {
                Logger.warn("Voxy could not build terrain shadows", failure);
                retryAfter = now + 10_000_000_000L;
            }
            pending = null;
        }
        double displacement = ready == null ? Double.MAX_VALUE : Math.max(Math.abs(ready.x - x), Math.abs(ready.z - z));
        float angleChange = ready == null ? Float.MAX_VALUE : light.distance(ready.light);
        int distance = (int) Math.ceil(VoxyConfig.CONFIG.sectionRenderDistance * 512);
        if (pending == null && now - retryAfter >= 0 && (ready == null || ready.distance != distance
                || displacement >= 96 || angleChange > 0.006f
                || (changed && now - ready.built > 750_000_000L))) {
            int min = level.getMinY(), max = min + level.getHeight();
            int cx = (int) Math.round(x / 64) * 64, cz = (int) Math.round(z / 64) * 64;
            changed = false;
            pending = CompletableFuture.supplyAsync(() -> build(cx, cz, min, max, distance, light), worker);
        }
        enabled = displacement < 256 && angleChange < 0.05f;
        // The first atlas can arrive while the camera is moving. Fade it
        // in once. Refreshes and user toggles keep their original timing.
        if (enabled && visibility < 1.0f) {
            if (firstVisible == 0L) firstVisible = now;
            visibility = Math.min(1.0f, (now - firstVisible) / 500_000_000.0f);
        }
        return enabled ? ready : null;
    }

    public Matrix4f transform(double x, double y, double z) {
        if (!enabled) return new Matrix4f().zero();
        // Only xyz enters the shadow projection. The shader uses w for visibility.
        return new Matrix4f(ready.basis).translate((float) (x - ready.x), (float) (y - ready.y), (float) (z - ready.z))
                .m33(visibility);
    }

    @Override
    public void close() {
        closed = true;
        worker.close();
        columns.clear();
        ready = null;
        pending = null;
    }

    private Frame build(int cx, int cz, int minY, int maxY, int distance, Vector3f light) {
        long start = System.nanoTime();
        int cy = (minY + maxY) / 2;
        float h = (float) Math.hypot(light.x, light.z);
        float ax = h > 0 ? light.x / h : 1, az = h > 0 ? light.z / h : 0;
        Matrix4f basis = new Matrix4f()
                .setRow(0, new Vector4f(az, 0, -ax, 0))
                .setRow(1, new Vector4f(-ax * light.y, h, -az * light.y, 0))
                .setRow(2, new Vector4f(light, 0));
        float[] depth = new float[SIZE * SIZE * LAYERS];
        Arrays.fill(depth, -1e8f);
        long[] blocks = new long[32768];
        int sections = 0, cachedRuns = 0;
        var used = new HashSet<Long>();
        var runs = new IntArrayList();
        for (int layer = 0; layer < CASCADES; layer++) {
            int pixel = 1 << layer;
            int lod = Math.min(layer, WorldEngine.MAX_LOD_LAYER);
            int width = 32 << lod;
            int extent = pixel * SIZE / 2;
            if (layer != 0 && distance < extent * 0.36f) break;
            int radius = Math.min(distance, extent + Math.min(extent, maxY - minY));
            var raster = new Raster(depth, layer * SIZE * SIZE, pixel, ax, az, h, light.y);
            for (int sz = Math.floorDiv(cz - radius, width); sz <= Math.floorDiv(cz + radius, width); sz++) {
                for (int sx = Math.floorDiv(cx - radius, width); sx <= Math.floorDiv(cx + radius, width); sx++) {
                    int x = sx * width - cx, z = sz * width - cz;
                    float centerX = x + width * .5f, centerZ = z + width * .5f;
                    float horizontal = (Math.abs(ax) + Math.abs(az)) * width * .5f;
                    if (Math.abs(az * centerX - ax * centerZ) > extent + horizontal) continue;
                    float projected = light.y * (ax * centerX + az * centerZ);
                    float vertical = h * width * .5f + light.y * horizontal;
                    for (int sy = Math.floorDiv(minY, width); sy <= Math.floorDiv(maxY - 1, width); sy++) {
                        if (closed) return null;
                        // Reject the section only when its entire box misses
                        // the cascade. An off-camera caster may still land in it.
                        if (Math.abs(h * (sy * width - cy + width * .5f) - projected) > extent + vertical) continue;
                        long key = WorldEngine.getWorldSectionId(lod, sx, sy, sz);
                        int[] solids = columns.putIfAbsent(key, LOADING);
                        if (solids == null || solids == LOADING) {
                            solids = readColumns(key, blocks, runs);
                            columns.replace(key, LOADING, solids);
                        }
                        // Bound column data to 32 MiB. Keep a marker even for
                        // evicted runs so edits still invalidate the active map.
                        if (used.add(key)) {
                            if (cachedRuns + solids.length <= 8 * 1024 * 1024) cachedRuns += solids.length;
                            else columns.replace(key, solids, LOADING);
                        }
                        if (solids == ABSENT) continue;
                        raster.section(solids, x, sy * width - cy, z, 1 << lod);
                        sections++;
                    }
                }
            }
        }
        columns.keySet().retainAll(used);
        long end = System.nanoTime();
        if (Boolean.getBoolean("voxy.debug") || ready == null) {
            Logger.info("Voxy terrain shadow map center=" + cx + "," + cy + "," + cz
                    + " direction=" + light.x + "," + light.y + "," + light.z
                    + " sections=" + sections + " buildMs=" + (end - start) / 1_000_000);
        }
        return new Frame(depth, basis, light, cx, cy, cz, distance, end);
    }

    private int[] readColumns(long key, long[] blocks, IntArrayList runs) {
        var section = world.acquireIfExists(key);
        if (section == null) return ABSENT;
        try {
            section.copyDataTo(blocks);
        } finally {
            section.release();
        }
        var mapper = world.getMapper();
        runs.clear();
        for (int i = 0; i < 1024; i++) {
            int bottom = 0, material = 0;
            for (int j = 0; j <= 32; j++) {
                long block = j == 32 ? 0 : blocks[i + j * 1024];
                int next = Mapper.isAir(block) ? 0 : shadowMaterial(mapper, block);
                if (next == material) continue;
                // Five bits each for local x, z and bottom, six for the
                // exclusive top (1 to 32), then one for the material.
                if (material != 0) runs.add(i | bottom << 10 | j << 15 | (material == 2 ? CANOPY : 0));
                bottom = j;
                material = next;
            }
        }
        return runs.toIntArray();
    }

    private int shadowMaterial(Mapper mapper, long block) {
        int id = Mapper.getBlockId(block);
        byte kind = materials[id];
        if (kind == 0) {
            // A waterlogged leaf still filters light through its canopy.
            if (mapper.getBlockStateFromBlockId(id).is(net.minecraft.tags.BlockTags.LEAVES)) kind = 2;
            else if (mapper.getBlockStateOpacity(id) == 0 || mapper.isFluidBlock(block)) kind = -1;
            else kind = 1;
            materials[id] = kind;
        }
        return Math.max(0, kind);
    }

    private record Raster(float[] depth, int offset, int pixel, float ax, float az, float h, float ly) {
        void section(int[] solids, int x, int y, int z, int step) {
            Raster foliage = new Raster(depth, offset + CASCADES * SIZE * SIZE, pixel, ax, az, h, ly);
            for (int run : solids) {
                Raster target = (run & CANOPY) == 0 ? this : foliage;
                target.column(x + (run & 31) * step, z + ((run >> 5) & 31) * step, step,
                        y + ((run >> 10) & 31) * step, y + ((run >> 15) & 63) * step);
            }
        }

        // For each horizontal light-space coordinate u, clip the horizontal ray
        // (x,z) = (az,-ax)*u + (ax,az)*t to one solid run. Its top and front
        // faces bound the nearest depth along the light ray at each vertical pixel.
        void column(int x, int z, int step, int low, int high) {
            float center = az * (x + step * 0.5f) - ax * (z + step * 0.5f);
            float radius = (Math.abs(ax) + Math.abs(az)) * step * 0.5f;
            int last = Math.min(SIZE, first(center + radius));
            for (int i = Math.max(0, first(center - radius)); i < last; i++) {
                float u = (i + 0.5f - SIZE / 2) * pixel;
                float t0 = -1e8f, t1 = 1e8f;
                if (ax != 0) {
                    float a = (x - az * u) / ax, b = a + step / ax;
                    t0 = Math.min(a, b);
                    t1 = Math.max(a, b);
                }
                if (az != 0) {
                    float a = (z + ax * u) / az, b = a + step / az;
                    t0 = Math.max(t0, Math.min(a, b));
                    t1 = Math.min(t1, Math.max(a, b));
                }
                if (t0 >= t1) continue;
                int end = Math.min(SIZE, first(h * high - ly * t0));
                for (int j = Math.max(0, first(h * low - ly * t1)); j < end; j++) {
                    float v = (j + 0.5f - SIZE / 2) * pixel;
                    float top = (high - h * v) / ly;
                    float d = h == 0 ? top : Math.min(top, (t1 + ly * v) / h);
                    int index = offset + j * SIZE + i;
                    depth[index] = Math.max(depth[index], d);
                }
            }
        }

        int first(float coordinate) {
            return SIZE / 2 + (int) Math.ceil(coordinate / pixel - 0.5f);
        }
    }

    public static final String GLSL = """
            const int vxSize = %d;
            const int vxLayers = %d;
            float vxCascade(vec3 q, vec3 n, int layer) {
                float stepSize = float(1 << layer);
                vec2 uv = (q.xy / stepSize) + float(vxSize / 2) - 0.5;
                vec2 slope = -n.xy / max(0.18, n.z);
                float blocked = 0.0;
                for (int y = 0; y <= 1; ++y) for (int x = 0; x <= 1; ++x) {
                    vec2 delta = vec2(x,y) - fract(uv);
                    ivec2 coord = clamp(ivec2(floor(uv)) + ivec2(x,y), ivec2(0), ivec2(vxSize - 1));
                    coord.y += layer * vxSize;
                    #ifdef VOXY_VULKAN
                    float caster = vxDepths[coord.y * vxSize + coord.x];
                    float canopy = vxDepths[(coord.y + vxLayers * vxSize) * vxSize + coord.x];
                    #else
                    float caster = texelFetch(vxTerrainDepth, coord, 0).r;
                    float canopy = texelFetch(vxTerrainDepth, coord + ivec2(0, vxLayers * vxSize), 0).r;
                    #endif
                    float dz = (caster - q.z) / stepSize - dot(delta, slope);
                    float leaves = (canopy - q.z) / stepSize - dot(delta, slope);
                    vec2 weight = 1.0 - abs(delta);
                    float solidShadow = smoothstep(0.55, 1.35, dz * max(n.z, 0.18));
                    float leafShadow = 0.22 * smoothstep(0.75, 2.0, leaves * max(n.z, 0.18));
                    blocked += weight.x * weight.y * max(solidShadow, leafShadow);
                }
                return 1.0 - 0.95 * blocked;
            }
            float vxTerrainShadow(vec3 pos, vec3 normal) {
                if (vxTerrainTransform[3][3] == 0.0) return 1.0;
                vec3 q = (vxTerrainTransform * vec4(pos, 1.0)).xyz;
                vec3 n = mat3(vxTerrainTransform) * normal;
                float extent = max(length(pos.xz), max(abs(q.x), abs(q.y))) / float(vxSize / 2);
                int layer = clamp(int(ceil(log2(max(extent, 1.0)))), 0, vxLayers - 1);
                float fade = smoothstep(0.76, 0.99, extent / float(1 << layer));
                float direct = vxCascade(q, n, layer);
                if (fade > 0.0) {
                    float next = layer + 1 < vxLayers ? vxCascade(q, n, layer + 1) : 1.0;
                    direct = mix(direct, next, fade);
                }
                return mix(1.0, direct, smoothstep(0.0, 1.0, vxTerrainTransform[3][3]));
            }
            """.formatted(SIZE, CASCADES);
}
