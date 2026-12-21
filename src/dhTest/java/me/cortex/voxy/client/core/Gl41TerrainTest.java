package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.world.WorldEngine;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.minecraft.client.model.geom.builders.UVPair;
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
        for (int chunks = 20; chunks <= 512; chunks += 2) {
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
        System.out.println("GL 4.1: verified 247 distances, 126464 boundary points and two missed tiles");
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
