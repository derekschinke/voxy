package me.cortex.voxy.client.core.model.bakery;

import org.joml.Matrix4f;
import java.util.Arrays;

/** A sprite moving within the atlas must preserve a projected tint mask. */
public final class ProjectedCutoutTest {
    public static void main(String[] args) {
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
