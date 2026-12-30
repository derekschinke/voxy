package me.cortex.voxy.client.core.model.bakery;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import java.util.Arrays;

/** A sprite moving within the atlas must preserve a projected tint mask. */
public final class ProjectedCutoutTest {
    private static void checkMateriallessQuads() {
        var quad = new BakedQuad(new Vector3f(0, 0, 1), new Vector3f(1, 0, 1),
                new Vector3f(1, .5f, 1), new Vector3f(0, .5f, 1),
                UVPair.pack(0, 1), UVPair.pack(1, 1), UVPair.pack(1, .5f), UVPair.pack(0, .5f),
                Direction.SOUTH, null);
        var v = new ReuseVertexConsumer(2);
        try {
            for (int flags : new int[]{5, 4, 1, 0}) {
                v.reset().setDefaultMeta(flags);
                v.quad(quad).fluidQuad(quad, -.25f, .5f, .75f);
                if (v.quadCount() != 2 || v.anyDiscard != ((flags & 1) != 0) || v.anyShaded || v.anyDarkendTex)
                    throw new AssertionError("materialless quad flags " + flags);
                for (int i = 0; i < 8; ++i) {
                    long p = v.getAddress() + i * ReuseVertexConsumer.VERTEX_FORMAT_SIZE;
                    int face = i / 4;
                    var pos = quad.position(i % 4);
                    var uv = quad.packedUV(i % 4);
                    if (MemoryUtil.memGetFloat(p) != pos.x() - .25f * face
                            || MemoryUtil.memGetFloat(p + 4) != pos.y() + .5f * face
                            || MemoryUtil.memGetFloat(p + 8) != pos.z() + .75f * face
                            || MemoryUtil.memGetInt(p + 12) != (flags | 2)
                            || MemoryUtil.memGetFloat(p + 16) != UVPair.unpackU(uv)
                            || MemoryUtil.memGetFloat(p + 20) != UVPair.unpackV(uv))
                        throw new AssertionError("incorrect vertex " + i + " for default flags " + flags);
                }
            }
        } finally {
            v.free();
        }
        System.out.println("PASS materialless quad defaults, fluid offsets, UV and metadata");
    }

    public static void main(String[] args) {
        checkMateriallessQuads();
        var r = new SoftwareRasterizer(16);
        r.setFaceCull(false);
        var atlas = new int[2048 * 16];
        Arrays.setAll(atlas, i -> (i & 1) != 0 ? 0xff000000 | (i & 15) : 0);
        r.setSamplerTexture(atlas, 2048, 16);
        var v = new ReuseVertexConsumer();
        var m = new Matrix4f();
        try {
            for (int mode = 0; mode < 5; mode++) {
                long[] reference = null;
                boolean changed = false;
                for (int x = 0; x < 2048; x += 16) {
                    v.reset().setDefaultMeta(mode == 1 ? 1 : 5);
                    float u = x / 2048f;
                    float end = (x + 16) / 2048f;
                    float z = mode == 2 ? 0 : 0.8f;
                    v.addVertex(-0.9f, 1, -z).setUv(u, 0);
                    v.addVertex(-0.9f, -1, -z).setUv(u, 1);
                    v.addVertex(0.9f, -1, z).setUv(end, 1);
                    v.addVertex(0.9f, 1, z).setUv(end, 0);
                    r.clear();
                    r.setBlending(mode == 3);
                    r.setUVRaster(mode == 4);
                    r.setLocalCutoutSampling(false);
                    r.raster(m, v);
                    var original = r.getRawFramebuffer().clone();
                    r.clear();
                    r.setLocalCutoutSampling(true);
                    r.raster(m, v);
                    var actual = r.getRawFramebuffer();
                    changed |= !Arrays.equals(original, actual);
                    if (mode == 0) {
                        if (reference == null) reference = actual.clone();
                        if (!Arrays.equals(reference, actual)) throw new AssertionError("Tint mask moved at " + x);
                    }
                }
                if (changed != (mode == 0)) throw new AssertionError("Unexpected sampling change for mode " + mode);
            }
        } finally {
            v.free();
        }
        System.out.println("PASS 128 atlas placements, unchanged untinted, flat, blended and UV-only samples");
    }
}
