package me.cortex.voxy.client.core.model.bakery;

import net.caffeinemc.mods.sodium.api.util.ColorMixer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;

import java.util.Arrays;

public class SoftwareRasterizer {
    private static final int INTEGER_BITS = 13;//+-512
    private static final int TOTAL_INTEGER_BITS = INTEGER_BITS+1;
    private static final int FIXED_POINT_BITS = 32-TOTAL_INTEGER_BITS;
    private static final long FIXED_POINT_BIT_SCALE = (1<<FIXED_POINT_BITS)-1;

    private final Vector4f scratch = new Vector4f();

    private final Vector3f scratch1 = new Vector3f();
    private final Vector3f scratch2 = new Vector3f();
    private final Vector3f scratch3 = new Vector3f();
    private final Vector3f scratch4 = new Vector3f();
    //quad meta uv
    private final Vector3f qmuv1 = new Vector3f();
    private final Vector3f qmuv2 = new Vector3f();
    private final Vector3f qmuv3 = new Vector3f();
    private final Vector3f qmuv4 = new Vector3f();


    private final Vector3i scratchR1 = new Vector3i();
    private final Vector3i scratchR2 = new Vector3i();
    private final Vector3i scratchR3 = new Vector3i();
    //Attributes (meta, u, v)
    private final Vector3f a1 = new Vector3f();
    private final Vector3f a2 = new Vector3f();
    private final Vector3f a3 = new Vector3f();

    private static final long DEPTH_MASK = ((1L<<24)-1)<<(64-24);
    //The count of quads drawn on a pixel, in a value of getRawFramebuffer. It is package-private so that the bakery
    // classes read that count with the mask of the class that sets the layout of the value
    static final long STENCIL_MASK = 0x7FL<<32;
    private static final long CLEAR_VALUE = DEPTH_MASK;//set the depth to max value and rest of bits to 0

    private final int targetSize;
    private final long[] framebuffer;
    //Depth of the opaque pixels alone, the only depth a translucent pixel is tested against in rasterTranslucentLayers
    private final long[] opaqueDepth;

    private boolean cullBackFace;
    private boolean doTheBlending;
    private boolean rasterUV;
    private boolean includeTransparentUV;
    private boolean localCutoutSampling;
    private boolean drawingTranslucentLayers;

    private int samplerWidth;
    private int samplerHeight;
    private int[] samplerTexture;

    //Pixels that passed the depth test since clear(), so rasterQuad can tell whether a quad drew any
    private int pixelsDrawn;
    //See mostTexelsPerPixel
    private float mostTexelsPerPixel;

    public SoftwareRasterizer(int targetSize) {
        int testExpect = targetSize*targetSize;
        int testGot = fromFixed2Int(toFixed(targetSize*targetSize));
        if (testExpect != testGot) {
            throw new IllegalStateException("Target resolution not supported, not enough precision bits. got: " + testGot + ", expect: "+ testExpect);
        }
        this.targetSize = targetSize;
        this.framebuffer = new long[targetSize*targetSize];
        this.opaqueDepth = new long[targetSize*targetSize];
    }

    public void setFaceCull(boolean isBackFaceCulling) {
        this.cullBackFace = isBackFaceCulling;
    }

    public void setBlending(boolean blending) {
        this.doTheBlending = blending;
    }

    public void setUVRaster(boolean rasterUV) {
        setUVRaster(rasterUV, false);
    }

    void setUVRaster(boolean rasterUV, boolean includeTransparentUV) {
        this.rasterUV = rasterUV;
        this.includeTransparentUV = rasterUV && includeTransparentUV;
    }

    public void setSamplerTexture(int[] texture, int width, int height) {
        if (texture.length != width*height) throw new IllegalArgumentException();
        this.samplerTexture = texture;
        this.samplerWidth = width;
        this.samplerHeight = height;
    }

    void setLocalCutoutSampling(boolean enabled) {
        this.localCutoutSampling = enabled;
    }

    // Interpolating absolute atlas coordinates rounds independently at each sprite position.
    // Keep the fixed-point weights and perform the final texel selection relative to one vertex.
    private static int cutoutTexel(float a, float b, float c, float b1, float b2, int size) {
        double uv = c + ((double)b1 * (a - c) + (double)b2 * (b - c));
        return Math.clamp((int)(uv * size), 0, size - 1);
    }

    private int sampleTexture(float u, float v) {
        int pu = Math.clamp(Math.round(u*this.samplerWidth-0.5f), 0, this.samplerWidth-1);
        int pv = Math.clamp(Math.round(v*this.samplerHeight-0.5f), 0, this.samplerHeight-1);
        return this.samplerTexture[this.samplerWidth*pv+pu];
    }

    public void clear() {
        Arrays.fill(this.framebuffer, CLEAR_VALUE);
        this.pixelsDrawn = 0;
        this.mostTexelsPerPixel = 0;
    }

    //The most sampler texels that one framebuffer pixel spans along an edge of a quad, over the quads that drew at
    // least one pixel since clear(). Above 1 the sampler texture is denser than the framebuffer on some drawn quad
    public float mostTexelsPerPixel() {
        return this.mostTexelsPerPixel;
    }

    public void raster(Matrix4f mvp, ReuseVertexConsumer vertices) {
        this.raster(mvp, vertices.getAddress(), vertices.quadCount());
    }

    public void raster(Matrix4f mvp, long verticesAddr, int quadCount) {
        if (quadCount == 0) return;

        if (this.doTheBlending&&this.rasterUV) {
            throw new IllegalStateException("Blending and UV raster both enabled");
        }

        for (int i = 0; i < quadCount; i++) {
            this.rasterQuad(mvp, verticesAddr+ReuseVertexConsumer.VERTEX_FORMAT_SIZE*4L*i);
        }
        //Arrays.fill(this.framebuffer, -1);
    }

    //Draws translucent quads so that every translucent layer in front of the opaque parts shows, like a model with a
    // translucent shell around a translucent inner part (slime, honey) does in loaded chunks. Call it after the opaque
    // quads of the same view. A translucent pixel is tested only against the opaque depth, the quads are drawn far to
    // near and blended with the "over" rule, and each pixel keeps the nearest depth, so the face depth stays at the
    // front layer.
    //Returns the number of translucent pixels drawn that no opaque pixel of the model hides.
    public int rasterTranslucentLayers(Matrix4f mvp, ReuseVertexConsumer vertices) {
        int quadCount = vertices.quadCount();
        if (quadCount == 0) return 0;

        if (this.doTheBlending&&this.rasterUV) {
            throw new IllegalStateException("Blending and UV raster both enabled");
        }

        for (int i = 0; i < this.framebuffer.length; i++) {
            this.opaqueDepth[i] = this.framebuffer[i]&DEPTH_MASK;
        }

        long verticesAddr = vertices.getAddress();
        float[] meanDepth = new float[quadCount];
        Integer[] farToNear = new Integer[quadCount];
        for (int i = 0; i < quadCount; i++) {
            meanDepth[i] = this.meanTransformedDepth(mvp, verticesAddr+ReuseVertexConsumer.VERTEX_FORMAT_SIZE*4L*i);
            farToNear[i] = i;
        }
        //A larger depth is farther away. The sort is stable, so quads at equal depth keep the order of the model.
        Arrays.sort(farToNear, (a, b) -> Float.compare(meanDepth[b], meanDepth[a]));

        int pixelsDrawnBefore = this.pixelsDrawn;
        this.drawingTranslucentLayers = true;
        try {
            for (int quad : farToNear) {
                this.rasterQuad(mvp, verticesAddr+ReuseVertexConsumer.VERTEX_FORMAT_SIZE*4L*quad);
            }
        } finally {
            this.drawingTranslucentLayers = false;
        }
        return this.pixelsDrawn - pixelsDrawnBefore;
    }

    private float meanTransformedDepth(Matrix4f transform, long quadAddr) {
        float depthSum = 0;
        for (int vert = 0; vert < 4; vert++) {
            this.scratch.setFromAddress(quadAddr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE);
            this.scratch.w = 1.0f;
            depthSum += transform.transformProject(this.scratch).z;
        }
        return depthSum/4;
    }

    private void rasterQuad(Matrix4f transform, long addr) {
        loadTransformPos(transform, addr, 0, this.scratch1, this.qmuv1);
        loadTransformPos(transform, addr, 1, this.scratch2, this.qmuv2);
        loadTransformPos(transform, addr, 2, this.scratch3, this.qmuv3);
        loadTransformPos(transform, addr, 3, this.scratch4, this.qmuv4);
        int pixelsDrawnBefore = this.pixelsDrawn;


        //0,1,2 | 2,3,0
        toFixed(this.scratchR1,this.scratch1);
        toFixed(this.scratchR2,this.scratch2);
        toFixed(this.scratchR3,this.scratch3);
        this.a1.set(this.qmuv1);
        this.a2.set(this.qmuv2);
        this.a3.set(this.qmuv3);
        this.rasterTriangle(false);
        toFixed(this.scratchR1,this.scratch3);
        toFixed(this.scratchR2,this.scratch4);
        toFixed(this.scratchR3,this.scratch1);
        this.a1.set(this.qmuv3);
        this.a2.set(this.qmuv4);
        this.a3.set(this.qmuv1);
        this.rasterTriangle(true);

        if (this.pixelsDrawn != pixelsDrawnBefore) {
            float texelsPerPixel = Math.max(
                    this.texelsPerPixelAlongEdge(this.scratch1, this.qmuv1, this.scratch2, this.qmuv2),
                    this.texelsPerPixelAlongEdge(this.scratch1, this.qmuv1, this.scratch4, this.qmuv4));
            this.mostTexelsPerPixel = Math.max(this.mostTexelsPerPixel, texelsPerPixel);
        }
    }

    //The edge's length in sampler texels over its length in framebuffer pixels. The positions are in framebuffer
    // pixels, the attributes hold (meta, u, v)
    private float texelsPerPixelAlongEdge(Vector3f fromPos, Vector3f fromAttributes, Vector3f toPos, Vector3f toAttributes) {
        float dx = toPos.x-fromPos.x;
        float dy = toPos.y-fromPos.y;
        float du = (toAttributes.y-fromAttributes.y)*this.samplerWidth;
        float dv = (toAttributes.z-fromAttributes.z)*this.samplerHeight;
        float pixels = (float) Math.sqrt(dx*dx + dy*dy);
        float texels = (float) Math.sqrt(du*du + dv*dv);
        //Only an edge seen end-on has no length in pixels, and its quad has no area to draw, so this only avoids a
        // division by zero
        if (pixels < 1e-6f) return 0;
        return texels/pixels;
    }

    private void rasterTriangle(boolean orZero) {
        Vector3i v1 = this.scratchR1;
        Vector3i v2 = this.scratchR2;
        Vector3i v3 = this.scratchR3;

        //THIS IS BREAKING FOR SOME REASON
        int area = edge(v1, v2, v3);
        //fromFixed(area)~==edge(this.scratch3, this.scratch4, this.scratch1)

        //Pretty sure this is how you check for winding order aswell (if area is negative its counterclockwise)
        if (area<0 == this.cullBackFace) {
            return;
        }

        if (Math.abs(fromFixed(area))<0.001) {
            return;//Degenerate triangle
        }

        //TODO: check this is right?
        /*
        if (area < 0) {
            var t = v1;
            v1 = v2;
            v2 = t;
            area = -area;
        }*/

        int minX = fromFixed2Int(Math.max(Math.min(Math.min(v1.x, v2.x), v3.x), 0));
        int maxX = fromFixed2Int(Math.min(Math.max(Math.max(v1.x, v2.x), v3.x), toFixed(this.targetSize-1)));
        int minY = fromFixed2Int(Math.max(Math.min(Math.min(v1.y, v2.y), v3.y), 0));
        int maxY = fromFixed2Int(Math.min(Math.max(Math.max(v1.y, v2.y), v3.y), toFixed(this.targetSize-1)));

        //float invArea = 1.0f/area;
        for (int py = minY; py<=maxY; py++) {
            for (int px = minX; px<=maxX; px++) {
                int cx = toFixed(px)+toFixed(0.5f);
                int cy = toFixed(py)+toFixed(0.5f);
                int w1 = fixedDiv(edge(v2, v3, cx, cy), area);
                int w2 = fixedDiv(edge(v3, v1, cx, cy), area);
                int w3 = toFixed(1.0f)-w1-w2;
                if ((w1>0&&w2>0&&w3>0)||(orZero&&w1>=0&&w2>=0&&w3>=0)) {
                    //Dont need to worry about perspective correction afak as it should already be all correct

                    //pixel is inside the triangle
                    float b1 = fromFixed(w1);
                    float b2 = fromFixed(w2);
                    float b3 = fromFixed(w3);
                    float z = Math.fma(b1, fromFixed(this.scratchR1.z), Math.fma(b2, fromFixed(this.scratchR2.z), b3 * fromFixed(this.scratchR3.z)));
                    this.rasterPixel(px+py*this.targetSize, b1, b2, b3, z);
                }
            }
        }
    }

    private void rasterPixel(int index, float b1, float b2, float b3, float z) {//Barry coords
        z = Math.fma(z,0.5f,0.5f);
        if (z<0.0f && -0.000001f<=z) z = 0;//Clamp to 0 if its really small negative
        if (z<0.0f||z>1.0f)
            return;//TODO: check this



        int meta = Float.floatToRawIntBits(this.a1.x);
        float u = Math.fma(b1, this.a1.y, Math.fma(b2, this.a2.y, b3 * this.a3.y));
        float v = Math.fma(b1, this.a1.z, Math.fma(b2, this.a2.z, b3 * this.a3.z));

        int colour;
        // The tint mask and coverage must agree on a projected cutout. Keep flat faces,
        // translucent layers and UV-only passes on their original sampling path.
        if (this.localCutoutSampling && (meta & 5) == 5 && !this.doTheBlending && !this.rasterUV
                && (this.scratchR1.z != this.scratchR2.z || this.scratchR1.z != this.scratchR3.z)) {
            int x = cutoutTexel(this.a1.y, this.a2.y, this.a3.y, b1, b2, this.samplerWidth);
            int y = cutoutTexel(this.a1.z, this.a2.z, this.a3.z, b1, b2, this.samplerHeight);
            colour = this.samplerTexture[this.samplerWidth * y + x];
        } else {
            colour = this.sampleTexture(u,v);
        }

        final int ALPHA_CUTOFF_THRESHOLD = 0;
        //TODO: meta&1 OR if we are blending
        if (!this.includeTransparentUV && (meta&1)!=0 && (colour>>>24)<=ALPHA_CUTOFF_THRESHOLD) {//Discard on small alpha
            return;
        }

        if (this.rasterUV && !this.doTheBlending) {
            final int MSK = ((1<<16)-1);
            colour = ((int) (Math.clamp(u,0,1)*MSK))|(((int) (Math.clamp(v,0,1)*MSK))<<16);
        }

        // A model with many overlapping parts must not wrap the count into the tint bit.
        if ((this.framebuffer[index] & STENCIL_MASK) != STENCIL_MASK) {
            this.framebuffer[index] += 1L << 32;
        }

        // Reserve the clear depth. Subtract one unit in the depth field, preserving stencil and colour.
        long depthVal = ((long) (((double)z)*((1<<24)-1)))<<(64-24);
        if (depthVal == DEPTH_MASK) depthVal -= 1L << 40;
        if (this.drawingTranslucentLayers) {
            //Only a nearer opaque pixel hides it. A pixel at the same depth passes, as it does in the test below.
            if (Long.compareUnsigned(this.opaqueDepth[index],depthVal)<0) {
                return;
            }
            if (Long.compareUnsigned(this.framebuffer[index]&DEPTH_MASK,depthVal)>0) {
                this.framebuffer[index] &= ~DEPTH_MASK;
                this.framebuffer[index] |= depthVal;
            }
        } else {
            if (Long.compareUnsigned(this.framebuffer[index],depthVal)<=0) {
                return;//Depth test failed. The stencil count in the lower bits of the stored value makes a pixel at the same depth pass
            }
            //Set the pixels depth value
            this.framebuffer[index] &= ~DEPTH_MASK;
            this.framebuffer[index] |= depthVal;
        }
        this.pixelsDrawn++;

        //set the metadata bit
        this.framebuffer[index] &= ~(1L<<39);
        this.framebuffer[index] |= ((long)(meta&4))<<37;

        int srcColour = (int) this.framebuffer[index];
        this.framebuffer[index] &= ~Integer.toUnsignedLong(-1);

        if (this.doTheBlending && !this.rasterUV) {//Blending
            //mutate colour var
            colour = this.drawingTranslucentLayers?blendOver(srcColour, colour):doBlending(srcColour, colour);
        }


        //Remember ABGR FORMAT
        this.framebuffer[index] |= Integer.toUnsignedLong(colour);
    }


    // ARBDrawBuffersBlend.glBlendFuncSeparateiARB(0, GL_ONE_MINUS_DST_ALPHA, GL_DST_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    private static int doBlending(int scr, int dst) {
        int srcAlpha = (scr>>>24)&0xFF;
        if (srcAlpha == 0) {
            return dst;
        }
        int dstAlpha = (dst>>>24)&0xFF;
        scr &= ~(0xFF<<24);
        dst &= ~(0xFF<<24);
        int blendAlpha = Math.min(0xFF,srcAlpha+((dstAlpha*(255-srcAlpha))>>8));
        //how much did we actually get

        int blend = ColorMixer.mix(dst, scr, dstAlpha);//addRGB(ColorABGR.mulRGB(scr, 255-dstAlpha),ColorABGR.mulRGB(dst, dstAlpha));
        return blend|(blendAlpha<<24);
    }

    //Straight-alpha "over" rule: the new pixel lies in front of the stored one, and each colour counts by how much of
    // it shows. Alpha: a = an + ao*(1-an). Colour: C = (Cn*an + Co*ao*(1-an)) / a.
    private static int blendOver(int stored, int front) {
        int storedAlpha = stored>>>24;
        if (storedAlpha == 0) {
            return front;
        }
        int frontAlpha = front>>>24;
        int frontWeight = frontAlpha*255;
        int storedWeight = storedAlpha*(255-frontAlpha);
        int totalWeight = frontWeight+storedWeight;
        int blend = ((totalWeight+127)/255)<<24;
        for (int shift = 0; shift < 24; shift += 8) {
            int channel = ((front>>>shift)&0xFF)*frontWeight + ((stored>>>shift)&0xFF)*storedWeight;
            blend |= ((channel+totalWeight/2)/totalWeight)<<shift;
        }
        return blend;
    }

    private static int addRGB(int a, int b) {
        return Math.min(0xFF,(a&0xFF)+(b&0xFF))|
                Math.min((0xFF<<8),(a&(0xFF<<8))+(b&(0xFF<<8)))|
                Math.min((0xFF<<16),(a&(0xFF<<16))+(b&(0xFF<<16)));
    }

    private static float edge(Vector3f a, Vector3f b, Vector3f c) {
        return (c.x-a.x)*(b.y-a.y) - (c.y-a.y) * (b.x-a.x);
    }

    private static float edge(Vector3f a, Vector3f b, float cx, float cy) {
        return (cx-a.x)*(b.y-a.y) - (cy-a.y) * (b.x-a.x);
    }



    private static int edge(Vector3i a, Vector3i b, Vector3i c) {
        return fixedMul(c.x-a.x,b.y-a.y) - fixedMul(c.y-a.y, b.x-a.x);
    }

    private static int edge(Vector3i a, Vector3i b, int cx, int cy) {
        return fixedMul(cx-a.x,b.y-a.y) - fixedMul(cy-a.y, b.x-a.x);
    }



    private static int toFixed(float a) {
        return (int) (((double)a)*(double) FIXED_POINT_BIT_SCALE);
    }

    private static int toFixed(int a) {
        return (int) (a*FIXED_POINT_BIT_SCALE);
    }

    private static void toFixed(Vector3i dst, Vector3f src) {
        dst.set(toFixed(src.x), toFixed(src.y), toFixed(src.z));
    }

    private static float fromFixed(int a) {
        return (float) (((double)a)/(double)FIXED_POINT_BIT_SCALE);
    }

    private static int fromFixed2Int(int a) {
        return (int) (a/FIXED_POINT_BIT_SCALE);
    }

    private static void fromFixed(Vector3f dst, Vector3i src) {
        dst.set(fromFixed(src.x), fromFixed(src.y), fromFixed(src.z));
    }

    private static int fixedMul(int a, int b) {
        //return (int)((Integer.toUnsignedLong(a) * Integer.toUnsignedLong(b)) >>> (64-(FIXED_POINT_BITS*2)));
        return (int)((((long)a) * ((long)b))/FIXED_POINT_BIT_SCALE);
    }

    private static int fixedDiv(int a, int b) {
        //return (int)((Integer.toUnsignedLong(a) * Integer.toUnsignedLong(b)) >>> (64-(FIXED_POINT_BITS*2)));
        return (int)((((long)a)*FIXED_POINT_BIT_SCALE)/(b));
    }


    private void loadTransformPos(Matrix4f transform, long addr, int vert, Vector3f out, Vector3f otherAttributesOut) {
        this.scratch.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE);
        otherAttributesOut.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE+3*4);
        this.scratch.w = 1.0f;
        var vec = transform.transformProject(this.scratch);
        if (Math.abs(this.scratch.w-1.0f)>0.000001f)
            throw new IllegalStateException();
        out.set(maintainPrecision(Math.fma(vec.x, 0.5f, 0.5f)*this.targetSize), maintainPrecision(Math.fma(vec.y, 0.5f, 0.5f)*this.targetSize), vec.z);//TODO: dont know if z transform is correct
    }


    private static float maintainPrecision(float x) {
        return x;//TODO: value snapping in screenspace if needed
    }


    public long[] getRawFramebuffer() {
        return this.framebuffer;
    }
}
