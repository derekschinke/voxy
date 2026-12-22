package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.world.WorldEngine;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

import static me.cortex.voxy.client.core.Gl41SectionEdges.*;

/** Pure CPU checks by default. Pass a directory to export the actual GLSL for offline linking. */
public final class Gl41TerrainTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        checkEdges();
        checkModels();
        checkProjection();
        checkAmbientLayers();
        checkLayerMips();
        checkCoverage();
        checkSorting();
        checkPriority();
        checkSelection();
        Gl41TransitionTest.verify();
        Gl41TerrainClipTest.verify();
        check(Gl41TerrainMesh.averageHeight(7, 0, 0, 0) == 7, "isolated surface");
        check(Gl41TerrainMesh.averageHeight(7, 3, 2, 4) == 4, "flowing edge");
        check(Gl41TerrainMesh.averageHeight(7, 3, 2, 8) == 8, "waterfall corner");
        check(DimensionFog.airScale(1024, 128, 8192) == 64, "clear air");
        check(DimensionFog.airScale(96, 128, 8192) == 1, "dense fog");
        check(DimensionFog.airScale(1024, 512, 320) == 1, "short LOD distance");
        check(DimensionFog.airScale(768, 0, 8192) == 1, "unavailable vanilla distance");
        for (String name : new String[]{"depthtex", "gdepthtex", "depthtex0", "depthtex1", "depthtex2"}) {
            check(Gl41PackLighting.depthBinding(name, true).equals("vxLoadedDepth"), "current scene " + name);
        }
        for (String name : new String[]{"vxDepthTexOpaque", "vxDepthTexTrans"}) {
            check(Gl41PackLighting.depthBinding(name, false).equals("vxLoadedDepth"), "opaque depth feedback");
            check(Gl41PackLighting.depthBinding(name, true).equals("vxDepthTexOpaque"), "water depth feedback");
        }
        check(Gl41PackLighting.depthBinding("shadowtex0", true).equals("shadowtex0"), "shadow alias");
        var shadow = Gl41PackLighting.binding("vxShadow0", null, false);
        check(shadow.equals(Gl41PackLighting.binding("shadowtex0", "sampler2DShadow", true))
                && !shadow.equals(Gl41PackLighting.binding("shadowtex0", "sampler2D", true)),
                "share only compatible shadow units");
        check(Gl41PackLighting.binding("depthtex", "sampler2D", false)
                .equals(Gl41PackLighting.binding("vxLoadedDepth", null, false)), "depth aliases reuse one unit");
        for (var raw : new GlSampler[]{GlSampler.NEAREST, GlSampler.LINEAR, GlSampler.MIPPED_NEAREST, GlSampler.MIPPED_LINEAR}) {
            var comparison = Gl41PackTextures.samplerFor(raw, "sampler2DShadow");
            check(comparison.description().hardwareShadow() && !raw.description().hardwareShadow()
                    && Gl41PackTextures.samplerFor(comparison, "sampler2D") == raw, "mixed shadow filters");
        }
        check(Gl41PackTextures.samplerFor(null, "sampler2DShadow") == GlSampler.NEAREST_HW
                && Gl41PackTextures.samplerFor(null, "sampler2D") == null, "optional sampler settings");
        String opaque = fragment(false);
        String translucent = fragment(true);
        for (String pack : new String[]{opaque, translucent}) {
            check(pack.contains("uint face;") && pack.contains("uint axis = p.face >> 1u;"), "unsigned face ABI");
            check(pack.contains("(p.face & 1u) == 0u"), "GL 4.1 signed face mask");
            check(pack.contains("(p.face & 1U) == 0U"), "already unsigned face mask");
            check(pack.contains("(p.modelId & 1u) == 0u"), "model ID mask");
            check(pack.contains("(other.face & 1) == 0"), "unrelated signed face");
            check(pack.contains("ivec2(gl_FragCoord.xy)") && pack.contains("gl_FragCoord . yx")
                    && pack.contains("gl_FragCoord.w"), "leave depth-independent coordinates alone");
            check(pack.contains("gl_FragCoord.rg") && pack.contains("gl_FragCoord.st"), "non-depth swizzle aliases");
            check(!pack.contains("float depth = gl_FragCoord.z") && !pack.contains("float blue = gl_FragCoord.b")
                    && !pack.contains("float layer = gl_FragCoord.p"), "convert all depth aliases");
            check(!pack.contains("vec4 full = gl_FragCoord;") && !pack.contains("float z = gl_FragCoord.zyx")
                    && !pack.contains("float indexed = gl_FragCoord[2]"), "preserve vector and indexed depth conversion");
        }
        String wrapped = Gl41PackShader.fragment("""
                void vxPackOutputFragment(VoxyFragmentParameters parameters) {
                    if ((parameters.face & 1) == 0) discard;
                }
                void voxy_emitFragment(VoxyFragmentParameters p) { vxPackOutputFragment(p); }
                """, "{ mat4 vxModelView; }", false, false, Map.of());
        check(wrapped.contains("(parameters.face & 1u) == 0u"), "wrapped pack face mask");
        if (args.length != 0) {
            var out = Files.createDirectories(Path.of(args[0]));
            Files.writeString(out.resolve("terrain.vert"), source(Gl41TerrainRenderer.class, "VERTEX"));
            Files.writeString(out.resolve("terrain.frag"), source(Gl41TerrainRenderer.class, "FRAGMENT"));
            Files.writeString(out.resolve("ambient.frag"), source(Gl41AmbientOcclusion.class, "FRAGMENT"));
            Files.writeString(out.resolve("opaque.frag"), opaque);
            Files.writeString(out.resolve("translucent.frag"), translucent);
        }
        System.out.println("GL 4.1: verified 196608 face neighbors, 6144 border cells, model packing, shader inputs and fog scaling");
    }

    private static void checkSelection() {
        // Camera (320.5, 0.5) can see x=-1, across the boundary of a 512-block root.
        var boundary = new Gl41TerrainRenderer.Selection(352, 32, 352, 128, 2, -64, 319);
        checkOwner(new LongOpenHashSet(boundary.keys()), -1, 0, 0);
        // A tile corner can be within reach even though the tile centre is outside.
        var diagonal = new Gl41TerrainRenderer.Selection(32, 32, 384, 128, 2, -64, 319);
        checkOwner(new LongOpenHashSet(diagonal.keys()), -321, 0, -193);

        // Exercise every GL 4.1 distance slider step, with both signs and all
        // camera cell corners. The query uses the real camera, not the snapped centre.
        for (int chunks = 20; chunks <= 2048; chunks += 2) {
            int radius = chunks * 16;
            int cx = 32 + (chunks % 16 - 8) * 64;
            int cz = 32 - (chunks % 14 - 7) * 64;
            var selection = new Gl41TerrainRenderer.Selection(cx, cz, radius, 128,
                    (chunks & 2) == 0 ? 1f : 4.5f, -64, 319);
            var keys = selection.keys();
            var unique = new LongOpenHashSet(keys);
            check(unique.size() == keys.size(), "duplicate terrain key");
            for (int corner = 0; corner < 4; corner++) {
                double x = cx + ((corner & 1) == 0 ? -31.5 : 31.5);
                double z = cz + ((corner & 2) == 0 ? -31.5 : 31.5);
                for (int ray = 0; ray < 64; ray++) {
                    double angle = ray * Math.PI / 32;
                    int bx = (int) Math.floor(x + (radius - .25) * Math.cos(angle));
                    int bz = (int) Math.floor(z + (radius - .25) * Math.sin(angle));
                    checkOwner(unique, bx, -64, bz);
                    checkOwner(unique, bx, 319, bz);
                }
            }
        }
        checkOuterRing();
        System.out.println("GL 4.1: verified 1015 distances, 519680 boundary points and two missed tiles");
    }

    private static void checkOuterRing() {
        check(Gl41OuterRing.capacity("") == (256L << 20)
                && Gl41OuterRing.capacity(null) == (256L << 20)
                && Gl41OuterRing.capacity("-1") == (256L << 20)
                && Gl41OuterRing.capacity("1") == (128L << 20)
                && Gl41OuterRing.capacity("2048") == (1024L << 20)
                && Gl41OuterRing.capacity("invalid") == (256L << 20), "outer capacity");
        var selection = new Gl41TerrainRenderer.Selection(32, -32, 32768, 128, 2, -64, 319);
        var keys = selection.keys();
        var all = new LongOpenHashSet(keys);
        var payload = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
        final long limit = 8L << 20;
        class Fixture {
            final Gl41OuterRing ring = new Gl41OuterRing(limit, payload::get, this::evict);
            void evict(long key) { ring.deleted(payload.remove(key)); }
            boolean upload(long key, long size) {
                if (!ring.admit(key, size, false)) return false;
                long old = payload.put(key, size);
                ring.uploaded(size, old);
                ring.deleted(old);
                return true;
            }
        }
        var fixture = new Fixture();
        var ring = fixture.ring;
        ring.select(selection, keys);
        var base = new Gl41TerrainRenderer.Selection(32, -32, 8192, 128, 2, -64, 319).keys();
        check(new LongOpenHashSet(base).equals(new LongOpenHashSet(keys)), "near selection changed");
        var roots = java.util.List.copyOf(ring.work());
        check(roots.size() > 20000 && keys.size() + roots.size() == all.size(), "missing outer roots");
        long previousGap = (long) Gl41OuterRing.BASE * Gl41OuterRing.BASE;
        for (long key : roots) {
            long gap = selection.gapSquared(512, WorldEngine.getX(key), WorldEngine.getZ(key));
            check(WorldEngine.getLevel(key) == 4 && gap >= previousGap && all.remove(key), "outer order");
            previousGap = gap;
            check(fixture.upload(key, 200), "sparse outer coverage missing");
        }
        check(ring.radius() == 32768 && ring.resident() == roots.size() * 200L, "outer range");
        checkOwner(new LongOpenHashSet(payload.keySet()), 32799, 319, -32);
        // A flat, full ring of opaque L4 top faces. Model the real payload of
        // 32 x 32 quads per horizontal tile without allocating simulated stores.
        var flat = new Gl41OuterRing(Gl41OuterRing.capacity(""), k -> 0,
                k -> { throw new AssertionError("flat ring eviction"); });
        flat.select(selection, new java.util.ArrayList<>(roots));
        for (long key : roots) {
            int bytes = WorldEngine.getY(key) == 0 ? 32 * 32 * Gl41TerrainMesh.WORDS * Integer.BYTES : 0;
            check(flat.admit(key, bytes, false), "flat outer coverage missing");
            flat.uploaded(bytes, 0);
        }
        check(flat.radius() == 32768 && flat.resident() == roots.size() / 2L * 1024 * 20, "flat coverage size");
        System.out.println("PASS GL 4.1 2048-chunk flat outer payload " + flat.resident() + " bytes");

        // A nearer dirty section grows. Trim whole layers, never evict a near sibling first.
        long first = roots.getFirst();
        // A future oversized replacement could fit after freeing its predecessor,
        // but need more than the transient overlap allowance. No fence can resolve it.
        long huge = 64L << 20;
        class Oversized {
            final Gl41OuterRing ring = new Gl41OuterRing(huge, k -> huge, this::evict);
            void evict(long key) { ring.deleted(huge); }
        }
        var oversized = new Oversized().ring;
        oversized.select(selection, new java.util.ArrayList<>(java.util.List.of(first)));
        check(!oversized.admit(first, huge, false) && !oversized.waiting() && oversized.work().isEmpty() && oversized.resident() == 0,
                "impossible overlap left a permanent wait");
        check(fixture.upload(first, limit / 2) && ring.limited(), "no pressure response");
        int cutoff = ring.work().size();
        check(cutoff > 0 && cutoff < roots.size() && ring.radius() >= 8192 && ring.radius() < 32768,
                "unsafe fallback radius");
        check(ring.resident() == payload.values().longStream().sum() && ring.resident() <= limit, "over budget");
        check(new LongOpenHashSet(payload.keySet()).equals(new LongOpenHashSet(ring.work())), "holes in prefix");
        for (int i = 0; i < 1000; i++)
            check(!fixture.upload(roots.get(cutoff), 200) && ring.work().size() == cutoff, "repeated pressure retry");
        check(fixture.upload(first, 200) && !ring.limited(), "did not recover when a mesh shrank");
        for (int i = cutoff; i < roots.size(); ++i)
            check(fixture.upload(roots.get(i), 200), "recovered root missing");
        check(ring.radius() == 32768 && ring.resident() == roots.size() * 200L, "failed to refill");
        ring.allocationFailed(first);
        check(ring.limited() && ring.work().isEmpty() && ring.resident() == 0 && payload.isEmpty(),
                "driver rejection must preserve only the original range");
        // A new camera cell must reconsider the range, including both extremes in a tall world.
        var moved = new Gl41TerrainRenderer.Selection(29960032, -29960032, 32768, 128, 2, -2032, 2031);
        ring.select(moved, moved.keys());
        var outer = new LongOpenHashSet(ring.work());
        check(!ring.limited() && ring.radius() == 32768, "camera recovery");
        checkOwner(outer, moved.centerX() + 32767, -2032, moved.centerZ());
        checkOwner(outer, moved.centerX() - 32767, 2031, moved.centerZ());
        System.out.println("PASS GL 4.1 outer roots " + roots.size() + ", pressure prefix " + cutoff
                + ", 1000 deferred attempts, shrink, driver rejection and 2048-chunk recovery");
    }

    private static void checkOwner(LongOpenHashSet selected, int x, int y, int z) {
        int owners = 0;
        for (int level = 1; level <= 4; level++) {
            int shift = 5 + level;
            if (selected.contains(WorldEngine.getWorldSectionId(level, x >> shift, y >> shift, z >> shift))) owners++;
        }
        if (owners != 1) throw new AssertionError("Terrain owners=" + owners + " at " + x + "," + y + "," + z);
    }

    private static void checkPriority() {
        double near = priority(1, -1, 2, 0);
        double first = priority(0, -2, 4, 0);
        double outer = priority(1, -1, 2, 4);
        double low = priority(0, -2, -2, 0);
        check(near < first && first < outer && outer < low, "coarse coverage and near detail priority");
        double away = priority(1, -1, 2, -5);
        check(outer < away && away < priority(1, -1, 2, 12), "bounded offscreen delay");
        check(outer < priority(1, -1, -1, 4), "elevation weighting");
        var reverse = new FrustumIntersection(projection());
        double front = Gl41TerrainRenderer.meshPriority(WorldEngine.getWorldSectionId(1, -1, 2, -5),
                .5, 195, .5, 32, reverse);
        double back = Gl41TerrainRenderer.meshPriority(WorldEngine.getWorldSectionId(1, -1, 2, 4),
                .5, 195, .5, 32, reverse);
        check(front < back && front < away && back > outer, "reverse priority after camera turn");
        for (int i = 1; i < 8; i++) {
            check(priority(0, -2 + (i & 1), 4 + ((i >> 1) & 1), i >> 2) == first, "siblings must advance together");
        }
    }

    private static Matrix4f projection() {
        return new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 8, 48000);
    }

    private static double priority(int level, int x, int y, int z) {
        var frustum = new FrustumIntersection(projection().rotateY((float) Math.PI));
        return Gl41TerrainRenderer.meshPriority(WorldEngine.getWorldSectionId(level, x, y, z), .5, 195, .5, 32, frustum);
    }

    private static void checkSorting() {
        var sort = new Gl41Translucency();
        var opaque = new IntArrayList(new int[]{1, 2, 3, 4, 5});
        var blend = new IntArrayList();
        for (int i = 0; i < 7; i++) {
            for (int word = 0; word < 5; word++) blend.add(10 * i + word);
        }
        sort.add(2, 1, 4);
        sort.add(2, 1, 3);
        sort.add(2, 1, 3);
        sort.add(5, 1, 0);
        sort.add(1, 0, 0);
        sort.add(6, 0, 0);
        sort.add(1, 3, 4);
        var result = sort.combine(opaque, blend);
        int[] order = {5, 4, 1, 2, 0, 3, 6};
        for (int i = 0; i < order.length; i++) {
            for (int j = 0; j < 5; j++) check(result[(i + 1) * 5 + j] == order[i] * 10 + j, "stable plane order");
        }
        sort.clear();
        check(java.util.Arrays.equals(sort.combine(opaque, new IntArrayList()), opaque.toIntArray()), "opaque-only batch");
    }

    private static void checkCoverage() {
        var coverage = new Gl41Coverage();
        check(coverage.snapshot(1).width() == 0, "empty section list");
        coverage.put(SectionPos.asLong(-7, -4, 3));
        coverage.put(SectionPos.asLong(-7, 28, 3));
        coverage.put(SectionPos.asLong(2, 3, 4));
        var grid = coverage.snapshot(1024);
        check(grid.width() == 10 && grid.height() == 33 && grid.depth() == 2, "section range");
        for (int y = -4; y <= 28; y++) {
            for (int z = 3; z <= 4; z++) {
                for (int x = -7; x <= 2; x++) {
                    int bit = grid.bit(x, y, z);
                    boolean covered = (grid.words()[bit / 32] & (1 << (bit & 31))) != 0;
                    boolean expected = (x == -7 && z == 3 && (y == -4 || y == 28))
                            || (x == 2 && z == 4 && y == 3);
                    check(covered == expected, "partial section list");
                }
            }
        }
        coverage.removeColumn(-7, 3);
        check(coverage.snapshot(1).words()[0] == 1, "column unload");
        coverage.put(SectionPos.asLong(-100000, -32, 31000));
        check(coverage.snapshot(65536).width() == 0, "teleport allocation guard");
        coverage.reset();
        check(coverage.snapshot(65536).width() == 0, "list reset");
    }

    private static void checkEdges() {
        int[] strides = {1, 1024, 32};
        int[] bits = {4, 8, 1, 2, 16, 32};
        long key = WorldEngine.getWorldSectionId(3, -101, -2, 127);
        for (int side = 0; side < 6; side++) {
            var changed = new HashSet<Long>();
            changed(key, bits[side], changed::add);
            int sign = (side & 1) == 0 ? -1 : 1;
            check(changed.size() == 2 && changed.contains(key) && changed.contains(WorldEngine.getWorldSectionId(3,
                    -101 + (side < 2 ? sign : 0), -2 + (side / 2 == 1 ? sign : 0), 127 + (side >= 4 ? sign : 0))),
                    "dirty mask ordering");
            var seen = new HashSet<Integer>();
            int stride = strides[side / 2];
            for (int i = 0; i < VOLUME; i++) {
                int other = neighbor(i, side);
                if (((i / stride) & 31) == (sign == 1 ? 31 : 0)) {
                    check(other >= VOLUME && other < SIZE && (other - VOLUME) / 1024 == side, "edge bounds");
                    check(sourceIndex(side, other & 1023) == i - sign * 31 * stride, "opposite plane");
                    check(seen.add(other), "aliased edge");
                    for (int axis = 0; axis < 3; axis++) {
                        int moved = offset(other, axis, true);
                        check((moved - VOLUME) / 1024 == side, "corner escaped its plane");
                        int expected = axis == side / 2 || ((i / strides[axis]) & 31) == 31 ? 0 : strides[axis];
                        check(sourceIndex(side, moved & 1023) - sourceIndex(side, other & 1023) == expected, "corner axis");
                    }
                } else {
                    check(other == i + sign * stride, "interior neighbor");
                }
            }
            check(seen.size() == 1024, "border size");
        }
    }

    static BakedQuad slab() {
        return new BakedQuad(new Vector3f(0, 0, 1), new Vector3f(1, 0, 1),
                new Vector3f(1, .5f, 1), new Vector3f(0, .5f, 1),
                UVPair.pack(0, 1), UVPair.pack(1, 1), UVPair.pack(1, .5f), UVPair.pack(0, .5f),
                Direction.SOUTH, null);
    }

    private static void checkLayerMips() {
        int[] image = new int[512];
        for (int i = 0; i < 16; i++) java.util.Arrays.fill(image, i * 32, i * 32 + 16, 0xff0000ff);
        int[] result = Gl41LayerAtlas.composite(image, 32, 0, 16);
        check(result.length == 84 && java.util.Arrays.stream(result).allMatch(t -> t == 0xff0000ff), "clear overlay");
        image[16] = 0xff00ff00;
        result = Gl41LayerAtlas.composite(image, 32, 0, 16);
        check(result[0] != 0xff0000ff && result[1] == 0xff0000ff && result[64] != 0xff0000ff, "mip propagation");
        image[16] = 0x8000ff00;
        check(Gl41LayerAtlas.composite(image, 32, 0, 16) == null, "blended overlay");
        var table = new Gl41ModelTable(34);
        int base = table.append(4, false, slab()), top = table.append(5, false, slab());
        int pair = table.appendPair(base, top, result);
        check(pair == 6 && table.append(6, false, null) == 33, "layered descriptor length");
        table.remap(id -> id * 17);
        int[] words = table.pendingWords();
        check(words[25] == 68 && words[37] == 85 && words[133] == 102 && words[27] == 12 && words[39] == 12,
                "layered remap");
        check(java.util.Arrays.equals(result, 0, 84, words, 48, 132), "remap changed colors");
        check(table.appendPair(base, top, result) == -1 && table.pendingWords().length == 136, "layer limit");
    }

    private static void checkAmbientLayers() {
        var group = new Gl41TerrainMesh.AmbientLayers();
        group.add(slab(), 5, 2, ChunkSectionLayer.CUTOUT);
        group.add(slab(), 5, 3, ChunkSectionLayer.CUTOUT);
        check(!group.covered(0) && !group.covered(1), "two cutouts need independent coverage");
        group.add(slab(), -1, 4, ChunkSectionLayer.SOLID);
        group.add(slab(), 5, Integer.MIN_VALUE, ChunkSectionLayer.SOLID);
        group.add(slab(), 5, 5, ChunkSectionLayer.TRANSLUCENT);
        var s = slab();
        var half = new BakedQuad(new Vector3f(0, .25f, 1), s.position(1), s.position(2), s.position(3),
                0, 0, 0, 0, Direction.SOUTH, null);
        group.add(half, 5, 6, ChunkSectionLayer.SOLID);
        check(!group.covered(0), "different culling, shape, direct or translucent face became owner");
        group.add(slab(), 5, 7, ChunkSectionLayer.SOLID);
        group.add(slab(), 5, 8, ChunkSectionLayer.SOLID);
        check(group.covered(0) && group.covered(1) && group.covered(7), "duplicate ambient modulation");
        for (int i = 2; i <= 6; i++) check(!group.covered(i), "lost independent face " + i);
    }

    private static void checkProjection() {
        check(Gl41TerrainMesh.project(null) == null, "missing state");
        var layers = new java.util.ArrayList<>(java.util.List.of(-1, 1, 2, -3, 3, 4, -2));
        Gl41TerrainMesh.reverseOpaque(layers, i -> i < 0);
        check(layers.equals(java.util.List.of(-1, 4, 3, -3, 2, 1, -2)), "opaque order and stable translucent layers");
        var faces = java.util.EnumSet.noneOf(Direction.class);
        for (boolean rotate : new boolean[]{false, true}) {
            for (boolean flip : new boolean[]{false, true}) {
                float x = flip ? 1 : 0, z = rotate ? 1 - x : x;
                var card = new BakedQuad(new Vector3f(x, 0, z), new Vector3f(1 - x, 0, 1 - z),
                        new Vector3f(1 - x, 1, 1 - z), new Vector3f(x, 1, z),
                        UVPair.pack(0, 1), UVPair.pack(1, 1), UVPair.pack(1, 0), UVPair.pack(0, 0), Direction.NORTH, null);
                var projected = Gl41TerrainMesh.projectCard(card, 6 / 64f);
                Direction face = projected.direction();
                check(faces.add(face), "unique projected side");
                for (int i = 0; i < 4; i++) {
                    var point = projected.position(i);
                    float depth = face.getStepX() != 0 ? point.x() : point.z();
                    check(depth == (face.getStepX() + face.getStepZ() < 0 ? 6 / 64f : 58 / 64f), "cutout inset");
                    check(projected.packedUV(i) == card.packedUV(i) && point.y() == card.position(i).y(), "card UV and height");
                }
                var origin = projected.position(0);
                var normal = new Vector3f(projected.position(1)).sub(origin).cross(new Vector3f(projected.position(3)).sub(origin));
                check(normal.x * face.getStepX() + normal.z * face.getStepZ() > 0, "projected winding");
            }
        }
    }

    private static void checkModels() {
        var table = new Gl41ModelTable(4);
        table.remap(model -> model == 423 ? -17 : 32321);
        check(table.append(423, true, slab()) == 0, "quad offset");
        check(table.append(1204, false, null) == 3, "ordinary surface offset");
        int[] words = table.pendingWords();
        check(words.length == 16 && words[0] == 423 && words[1] == -17 && words[2] == 3, "translucent quad");
        check(words[12] == 1204 && words[13] == 32321 && words[14] == 0, "opaque model");
        for (int i = 0; i < 4; i++) {
            int p = words[4 + i];
            check((p & 1023) == 256 + (i & 1) * 256 && ((p >> 10) & 1023) == 256 + (i >> 1) * 128
                    && (p >> 20) == 512, "triangle strip vertex");
            check((words[8 + i] & 65535) == (i & 1) * 65535 && (words[8 + i] >>> 16) == (i < 2 ? 65535 : 32768),
                    "triangle strip UV");
        }
        table.remap(model -> model + 9);
        int[] remapped = table.pendingWords();
        check(remapped[1] == 432 && remapped[13] == 1213, "pack material remap");
        check(java.util.Arrays.equals(words, 4, 12, remapped, 4, 12), "remap preserves shape and UV");
        check(Gl41ModelTable.component(-1) == 0 && Gl41ModelTable.component(2) == 768, "extended bounds");
        check(table.append(42, true, slab()) == (0xc0000000 | 42) && table.pendingWords().length == 16, "capacity");
    }

    static String source(Class<?> owner, String field) throws ReflectiveOperationException {
        var value = owner.getDeclaredField(field);
        value.setAccessible(true);
        return (String) value.get(null);
    }

    static String fragment(boolean translucent) {
        String source = """
                layout(location = 0) out vec4 testOutput;
                struct Other { int face; };
                ivec2 pixel = ivec2(gl_FragCoord.xy);
                void voxy_emitFragment(VoxyFragmentParameters p) {
                    uint axis = p.face >> 1u;
                    Other other = Other(1);
                    if ((other.face & 1) == 0) discard;
                    if ((p . face&1)==0 && (p.face & 1U) == 0U && (p.modelId & 1u) == 0u) discard;
                    float z = gl_FragCoord.zyx.x;
                    float depth = gl_FragCoord.z;
                    float blue = gl_FragCoord.b;
                    float layer = gl_FragCoord.p;
                    float indexed = gl_FragCoord[2];
                    vec4 full = gl_FragCoord;
                    vec2 xy = gl_FragCoord . yx + gl_FragCoord.rg + gl_FragCoord.st;
                    if (depth != z || blue != z || layer != z || full.z != z || indexed != z) discard;
                    testOutput = vec4(float(p.modelId)/512., p.uv, z);
                }
                """;
        return Gl41PackShader.fragment(source, "{ mat4 vxModelView; }", translucent, false, Map.of());
    }
}
