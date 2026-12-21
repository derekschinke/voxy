package me.cortex.voxy.client.core.model;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Transparency;
import me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer;
import me.cortex.voxy.client.core.model.bakery.SoftwareRasterizer;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.util.MemoryBuffer;
import net.minecraft.client.renderer.texture.MipmapGenerator;
import net.minecraft.client.renderer.texture.MipmapStrategy;
import net.minecraft.client.resources.metadata.animation.AnimationFrame;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/** Independently check extension and edge cases that exceed the upstream differential fixture. */
final class ModelSamplingTest {
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }

    private static void sparsePlanes() {
        long[] plane = new long[1024], result = new long[1024];
        var mesher = new ScanMesher2D() {
            @Override protected void emitQuad(int x, int y, int w, int h, long data) {
                check(w > 0 && w <= 16 && h > 0 && h <= 16 && data != 0, "quad");
                for (int j = y-h+1; j <= y; j++) for (int i = x-w+1; i <= x; i++) {
                    check(i >= 0 && i < 32 && result[32*j+i] == 0, "overlap");
                    result[32*j+i] = data;
                }
            }
        };
        var rng = new Random(504);
        for (int n = 0; n < 1024; n++) {
            Arrays.fill(result, 0L);
            Arrays.fill(plane, 0L);
            if (n == 0) {
                plane[0] = 11;
                plane[101] = 22;
            } else {
                for (int i = 0; i < 1024; i++) {
                    if (rng.nextInt(1 + n%128) == 0) plane[i] = 1 + rng.nextInt(4);
                }
            }
            for (int i = 0; i < 1024;) {
                if (plane[i] != 0) mesher.putNext(plane[i++]);
                else {
                    int start = i;
                    while (i < 1024 && plane[i] == 0) i++;
                    mesher.skip(i-start);
                }
            }
            mesher.finish();
            check(Arrays.equals(plane, result), "misplaced sparse geometry at " + n);
        }
    }

    private static void quad(ReuseVertexConsumer v, float z, float u) {
        v.addVertex(-1,-1,z).setUv(u,0);
        v.addVertex(1,-1,z).setUv(u,0);
        v.addVertex(1,1,z).setUv(u,0);
        v.addVertex(-1,1,z).setUv(u,0);
    }

    private static void layeredModels() {
        var r = new SoftwareRasterizer(16);
        var matrix = new Matrix4f();
        var v = new ReuseVertexConsumer();
        try {
            r.setSamplerTexture(new int[]{0xff331144},1,1);
            for (int tint : new int[]{0,4}) for (float z : new float[]{0,1}) {
                r.clear();
                quad(v.reset().setDefaultMeta(tint), z, 0);
                for (int layer = 1; layer <= 256; layer++) {
                    r.raster(matrix, v);
                    long pixel = r.getRawFramebuffer()[16*5+7];
                    check(((pixel >>> 32) & 127) == Math.min(layer,127), "stencil count");
                    check(((pixel >>> 39) & 1) == (tint >>> 2), "tint");
                    check((pixel >>> 40) == (z == 1 ? 0xfffffe : 0x7fffff), "depth");
                    check((int)pixel == 0xff331144, "colour");
                }
            }
            r.setSamplerTexture(new int[]{0x800000ff, 0x80ff0000, 0xff00ff00}, 3,1);
            r.setBlending(true);
            for (int reverse = 0; reverse <= 1; reverse++) {
                r.clear();
                v.reset();
                for (int i = 0; i < 2; i++) {
                    boolean far = (reverse ^ i) != 0;
                    quad(v, far ? 0.5f : -0.5f, far ? 0.5f : 0.125f);
                }
                check(r.rasterTranslucentLayers(matrix, v) > 0, "empty translucent shell");
                check((int)r.getRawFramebuffer()[16*5+7] == 0xc05500aa, "front over back");
                r.clear();
                var opaque = new ReuseVertexConsumer();
                try {
                    quad(opaque, -0.75f, 0.875f);
                    r.raster(matrix, opaque);
                    check(r.rasterTranslucentLayers(matrix, v) == 0, "layers behind opaque");
                    check((int)r.getRawFramebuffer()[16*5+7] == 0xff00ff00, "opaque protection");
                } finally {
                    opaque.free();
                }
            }
        } finally {
            v.free();
        }
    }

    private static void textures() {
        for (int w = 1; w <= 17; w++) for (int h = 1; h <= 17; h++) {
            int n = w * h;
            int[] colours = new int[n], depths = new int[n];
            Arrays.fill(depths, 0xffffff00);
            depths[n-1] = 1;
            colours[n-1] = -1;
            var tex = new ColourDepthTextureData(colours, depths, w, h);
            for (int mode = 1; mode <= 3; mode++) {
                check(Arrays.equals(TextureUtils.computeBounds(tex, mode), new int[]{w-1,w-1,h-1,h-1}), "bounds");
                long[] bits = TextureUtils.generateMask(tex, mode);
                check(bits.length == (n+63)/64 && bits[bits.length-1] == (1L << ((n-1)&63)), "last pixel");
            }
        }
        for (int bits = 0; bits < 16; bits++) {
            int colour = MipGen.withLeafCoverage(0xff113355, (bits&1)*0xff000000,
                    ((bits>>1)&1)*0xff000000, ((bits>>2)&1)*0xff000000, ((bits>>3)&1)*0xff000000);
            check((colour >>> 24) == Math.round(255f*Integer.bitCount(bits)/4), "leaf alpha");
            check((colour & 0xffffff) == 0x113355, "leaf RGB");
        }
    }

    private static void cutoutAlpha() {
        var rng = new Random(724);
        var id = Identifier.fromNamespaceAndPath("voxy","block/test");
        var atlas = new MemoryBuffer(8160);
        var faces = new ColourDepthTextureData[6];
        try {
            for (var strategy : List.of(MipmapStrategy.CUTOUT, MipmapStrategy.STRICT_CUTOUT)) {
                float threshold = strategy == MipmapStrategy.CUTOUT ? 0.5f : 0.3f;
                for (int i = 0; i < 72; i++) {
                    int[] colours = new int[256];
                    Arrays.setAll(colours, j -> rng.nextBoolean() ? 0xff554433 : 0);
                    float bias = i%2 == 0 ? 0f : 0.1f;
                    Arrays.fill(faces,new ColourDepthTextureData(colours,new int[256],16,16));
                    var cutout = new MipGen.AlphaTestedFaces(63, threshold, bias, false);
                    MipGen.putTextures(false,faces,null,0,cutout,atlas);

                    var texture = new NativeImage(16,16,false);
                    var vanilla = new NativeImage[]{texture};
                    try {
                        for (int j = 0; j < 256; j++) texture.setPixel(j%16,j/16,colours[j]);
                        vanilla = MipmapGenerator.generateMipLevels(id, vanilla, 3, strategy, bias, Transparency.TRANSPARENT);
                        long ptr = atlas.address + 16*16*6*4;
                        for (int level = 1; level <= 3; level++) {
                            int n = 16 >> level;
                            for (int y = 0; y < n*2; y++) for (int x = 0; x < n*3; x++) {
                                int alpha = MemoryUtil.memGetInt(ptr+(y*3*n+x)*4L) >>> 24;
                                check(alpha == (vanilla[level].getPixel(x%n,y%n) >>> 24), "cutout alpha");
                            }
                            ptr += n*n*6*4;
                        }
                    } finally {
                        for (var image : vanilla) image.close();
                    }
                }
            }
        } finally {
            atlas.free();
        }
    }

    private static void animation() {
        var id = Identifier.fromNamespaceAndPath("voxy", "animation_test");
        int[] sheet = new int[6*4];
        Arrays.setAll(sheet, i -> 0xff000000 | (i+1));
        var metadata = new AnimationMetadataSection(Optional.empty(),Optional.of(2),Optional.empty(),2,false);
        var animation = FluidAnimation.fromSheet(id,metadata,sheet,6,4,2,4,3,2,8,8);
        check(animation != null && animation.frameAt(-1) == 2 && animation.frameAt(6) == 0, "animation wrap");
        for (int frame = 0; frame < 3; frame++) {
            int[] atlas = new int[64];
            animation.writeFrame(animation.frameAt(2L*frame), atlas);
            for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
                int expected = x >= 3 && x < 5 && y >= 2 && y < 6 ? sheet[(y-2)*6+x-3+frame*2] : 0;
                check(atlas[y*8+x] == expected, "animation bounds");
            }
        }
        metadata = new AnimationMetadataSection(Optional.of(List.of(new AnimationFrame(1),
                new AnimationFrame(0, Optional.of(4)))),Optional.empty(),Optional.of(2),3,false);
        animation = FluidAnimation.fromSheet(id,metadata,sheet,6,4,6,2,0,0,8,8);
        check(animation != null && animation.frameAt(2) == 1 && animation.frameAt(3) == 0
                && animation.frameAt(6) == 0 && animation.frameAt(7) == 1, "per-frame times");
        check(FluidAnimation.fromSheet(id,metadata,sheet,6,4,2,2,0,0,8,8) == null, "mismatched sprite");
    }

    public static void main(String[] args) {
        sparsePlanes();
        layeredModels();
        textures();
        cutoutAlpha();
        animation();
        System.out.println("PASS 1024 sparse planes, far depth, 256-layer stencil, translucent sort and occlusion, "
                + "289 texture sizes, leaf alpha, 72576 vanilla cutout alphas and rectangular fluid animations");
    }
}
