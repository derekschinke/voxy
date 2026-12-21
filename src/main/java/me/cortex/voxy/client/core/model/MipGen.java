package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.bytes.ByteArrayFIFOQueue;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

import static me.cortex.voxy.client.core.model.ModelFactory.LAYERS;
import static me.cortex.voxy.client.core.model.ModelFactory.MODEL_TEXTURE_SIZE;

public class MipGen {
    static {
        if (MODEL_TEXTURE_SIZE>16) throw new IllegalStateException("TODO: THIS MUST BE UPDATED, IT CURRENTLY ASSUMES 16 OR SMALLER SIZE");
    }
    private record Cache(short[] SCRATCH, ByteArrayFIFOQueue QUEUE) {
        private Cache() {
            this(new short[MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE], new ByteArrayFIFOQueue(MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE));
        }
    }

    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private static long getOffset(int bx, int by, int i) {
        bx += i&(MODEL_TEXTURE_SIZE-1);
        by += i/MODEL_TEXTURE_SIZE;
        return bx+by*MODEL_TEXTURE_SIZE*3;
    }

    private static void solidify(long baseAddr, byte msk, short[] SCRATCH, ByteArrayFIFOQueue QUEUE) {
        for (int idx = 0; idx < 6; idx++) {
            if (((msk>>idx)&1)==0) continue;
            int bx = (idx>>1)*MODEL_TEXTURE_SIZE;
            int by = (idx&1)*MODEL_TEXTURE_SIZE;
            long cAddr = baseAddr + (long)(bx+by*MODEL_TEXTURE_SIZE*3)*4;
            Arrays.fill(SCRATCH, (short) -1);
            for (int y = 0; y<MODEL_TEXTURE_SIZE;y++) {
                for (int x = 0; x<MODEL_TEXTURE_SIZE;x++) {
                    int colour = MemoryUtil.memGetInt(cAddr+(x+y*MODEL_TEXTURE_SIZE*3)*4);
                    if ((colour&0xFF000000)!=0) {
                        int pos = x+y*MODEL_TEXTURE_SIZE;
                        SCRATCH[pos] = ((short)pos);
                        QUEUE.enqueue((byte) pos);
                    }
                }
            }

            while (!QUEUE.isEmpty()) {
                int pos = Byte.toUnsignedInt(QUEUE.dequeueByte());
                int x = pos&(MODEL_TEXTURE_SIZE-1);
                int y = pos/MODEL_TEXTURE_SIZE;//this better be turned into a bitshift
                short newVal = (short) (SCRATCH[pos]+(short) 0x0100);
                for (int D = 3; D!=-1; D--) {
                    int d = 2*(D&1)-1;
                    int x2 = x+(((D&2)==2)?d:0);
                    int y2 = y+(((D&2)==0)?d:0);
                    if (x2<0||x2>=MODEL_TEXTURE_SIZE||y2<0||y2>=MODEL_TEXTURE_SIZE) continue;
                    int pos2 = x2+y2*MODEL_TEXTURE_SIZE;
                    if ((newVal&0xFF00)<(SCRATCH[pos2]&0xFF00)) {
                        SCRATCH[pos2] = newVal;
                        QUEUE.enqueue((byte) pos2);
                    }
                }
            }

            for (int i = 0; i < MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE; i++) {
                int d = Short.toUnsignedInt(SCRATCH[i]);
                if ((d&0xFF00)!=0) {
                    int c = MemoryUtil.memGetInt(baseAddr+getOffset(bx, by, d&0xFF)*4)&0x00FFFFFF;
                    MemoryUtil.memPutInt(baseAddr+getOffset(bx, by, i)*4, c);
                }
            }
        }
    }

    /** Legacy callers do not supply sprite mip images or alpha-coverage metadata. */
    public static void putTextures(boolean darkened, ColourDepthTextureData[] textures,
                                   int tintBitInjectionMask, MemoryBuffer into) {
        putTextures(darkened, textures, null, tintBitInjectionMask, AlphaTestedFaces.NONE, into);
    }

    public static void putTexturesNoMip(ColourDepthTextureData[] textures, MemoryBuffer into) {
        if (textures.length != 6 || into.size < 6L * MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE * Integer.BYTES) {
            throw new IllegalArgumentException("Expected six complete atlas faces");
        }
        writeBaseLevel(textures, into.address);
    }

    private static byte writeBaseLevel(ColourDepthTextureData[] textures, long addr) {
        final int LENGTH_B = MODEL_TEXTURE_SIZE*3;
        byte solidMsk = 0;
        for (int i = 0; i < 6; i++) {
            if (textures[i].colour().length != MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE) {
                throw new IllegalArgumentException("Invalid atlas face size");
            }
            int x = (i>>1)*MODEL_TEXTURE_SIZE;
            int y = (i&1)*MODEL_TEXTURE_SIZE;
            int j = 0;
            boolean anyTransparent = false;
            for (int t : textures[i].colour()) {
                int o = ((y+(j>>LAYERS))*LENGTH_B + ((j&(MODEL_TEXTURE_SIZE-1))+x))*4; j++;//LAYERS here is just cause faster
                //t = ((t&0xFF000000)==0)?0x00_FF_00_FF:t;//great for testing
                MemoryUtil.memPutInt(addr+o, t);
                anyTransparent |= ((t&0xFF000000)==0);
            }
            solidMsk |= (anyTransparent?1:0)<<i;
        }
        return solidMsk;
    }

    //spriteMipColours holds per face what each pixel shows at mip levels 1 and up (see
    // SoftwareModelTextureBakery.getSpriteMipColours), or null for a face without them. A null array means no face has
    // them.
    //tintBitInjectionMask has bit i set for each face i that is only partly tinted; on those faces the lowest alpha bit
    // of each level 0 texel says whether the texel takes the tint (read by isTintedFromTexture in lod/gl46/quads.frag)
    //The alpha of the faces in alphaTestedFaces is scaled at each mip level so that the share of the face that passes
    // the alpha test stays as it is at level 0, see scaleAlphaToCoverage. Ignored for darkened textures
    public static void putTextures(boolean darkened, ColourDepthTextureData[] textures, int[][] spriteMipColours,
                                   int tintBitInjectionMask, AlphaTestedFaces alphaTestedFaces, MemoryBuffer into) {
        final int LENGTH_B = MODEL_TEXTURE_SIZE * 3;
        int bytes = 0;
        for (int i = 0; i < LAYERS; i++) bytes += (6 * MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE * Integer.BYTES) >> (2 * i);
        if (textures.length != 6 || into.size < bytes) throw new IllegalArgumentException("Short mip atlas");
        for (int face = 0; face < 6; face++) {
            if ((tintBitInjectionMask & (1 << face)) != 0 && textures[face].depth().length != MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE) {
                throw new IllegalArgumentException("Invalid tint mask size");
            }
        }
        final long addr = into.address;
        byte solidMsk = writeBaseLevel(textures, addr);

        if (!darkened) {
            var cache = CACHE.get();
            solidify(addr, solidMsk, cache.SCRATCH, cache.QUEUE);
        }

        //Only a face with transparent texels can lose coverage when mipped
        int alphaTestedFaceMask = darkened?0:(alphaTestedFaces.faceMask()&solidMsk);
        float coverageCutoff = alphaTestedFaces.coverageCutoff();
        float[] levelZeroCoverage = new float[6];
        for (int face = 0; face < 6; face++) {
            if ((alphaTestedFaceMask&(1<<face)) != 0) {
                levelZeroCoverage[face] = alphaTestCoverage(addr, 0, face, coverageCutoff, 1.0f);
            }
        }


        //Mip the scratch
        long dAddr = addr;
        for (int i = 0; i < LAYERS-1; i++) {
            long sAddr = dAddr;
            dAddr += (MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*3*2*4)>>(i<<1);//is.. i*2 because shrink both MODEL_TEXTURE_SIZE by >>i so is 2*i total shift
            int width = (MODEL_TEXTURE_SIZE*3)>>(i+1);
            int sWidth = (MODEL_TEXTURE_SIZE*3)>>i;
            int height = (MODEL_TEXTURE_SIZE*2)>>(i+1);
            //TODO: OPTIMZIE THIS
            for (int px = 0; px < width; px++) {
                for (int py = 0; py < height; py++) {
                    long bp = sAddr + (px*2 + py*2*sWidth)*4;
                    int C00 = MemoryUtil.memGetInt(bp);
                    int C01 = MemoryUtil.memGetInt(bp+sWidth*4);
                    int C10 = MemoryUtil.memGetInt(bp+4);
                    int C11 = MemoryUtil.memGetInt(bp+sWidth*4+4);
                    int colour = TextureUtils.mipColours(darkened, C00, C01, C10, C11);
                    if (darkened && alphaTestedFaces.cutoutLeaves()) {
                        // Keep the dark-cutout RGB. Its gamma curve turns one covered pixel
                        // out of four into alpha 0.54, closing even the largest leaf gaps.
                        colour = withLeafCoverage(colour, C00, C01, C10, C11);
                    }
                    MemoryUtil.memPutInt(dAddr + (px+py*width) * 4L, colour);
                }
            }
            //Scaled before the next level is made from this one, as vanilla does
            for (int face = 0; face < 6; face++) {
                if ((alphaTestedFaceMask&(1<<face)) != 0) {
                    scaleAlphaToCoverage(dAddr, i+1, face, levelZeroCoverage[face], coverageCutoff,
                            alphaTestedFaces.alphaBias());
                }
            }
        }

        if (spriteMipColours != null) {
            for (int i = 0; i < 6; i++) {
                if (spriteMipColours[i] != null && isOpaqueWhereDrawn(textures[i], spriteMipColours[i])) {
                    putSpriteMipColours(addr, i, textures[i], spriteMipColours[i]);
                }
            }
        }

        //Done after the mips are built, so the tint bit does not change the mipped colours. Only level 0 carries the bit
        //TODO: somehow mip the tint bit, probably on like the global average of the texture
        if (tintBitInjectionMask != 0) {
            for (int i = 0; i < 6; i++) {
                if ((tintBitInjectionMask&(1<<i))==0) continue;

                int x = (i>>1)*MODEL_TEXTURE_SIZE;
                int y = (i&1)*MODEL_TEXTURE_SIZE;
                int j = 0;
                for (int depthStencil : textures[i].depth()) {
                    int o = ((y+(j>>LAYERS))*LENGTH_B + ((j&(MODEL_TEXTURE_SIZE-1))+x))*4; j++;
                    int colour = MemoryUtil.memGetInt(addr+o);
                    //The lowest alpha bit is where the tint bit goes
                    colour &= ~(1<<24);
                    //A black or fully transparent pixel is never tinted, the same rule as TextureUtils.computeFaceTint
                    //TODO: FIXME dont use ternary operator, make it into pure int math cause java JIT struggles optimize ternary in a loop
                    int pixelTinted = ((colour & 0xFFFFFF) == 0 || (colour >>> 24) == 0)?0:1;
                    //Bit 7 of the depth value is set where the pixel was drawn by a tinted quad
                    pixelTinted *= (depthStencil>>7)&1;
                    colour |= pixelTinted<<24;

                    MemoryUtil.memPutInt(addr+o, colour);
                }
            }
        }

        /*
         */
    }

    //The alpha below which quads.frag drops a pixel of an alpha tested face, the cutout value of vanilla and Sodium
    public static final float ALPHA_CUTOFF = 0.5f;
    //The alpha at which vanilla measures the share of a strict_cutout sprite that passes (poppy and other flowers).
    // Below ALPHA_CUTOFF, so those sprites thin out with distance, as in loaded chunks
    public static final float STRICT_COVERAGE_CUTOFF = 0.3f;

    //The faces of a model whose pixels quads.frag drops where the mipped alpha is below ALPHA_CUTOFF, one bit per face,
    // and vanilla's mip rules for the model's sprites (MipmapGenerator.generateMipLevels, 26.4): coverageCutoff is the
    // alpha at which the share of a face that passes is measured, STRICT_COVERAGE_CUTOFF when a sprite asks for
    // strict_cutout and ALPHA_CUTOFF otherwise. alphaBias is the sprite's alpha_cutoff_bias (0.1 for kelp, cactus and
    // tripwire), added to every scaled alpha
    public record AlphaTestedFaces(int faceMask, float coverageCutoff, float alphaBias, boolean cutoutLeaves) {
        public static final AlphaTestedFaces NONE = new AlphaTestedFaces(0, ALPHA_CUTOFF, 0, false);
    }

    public static int withLeafCoverage(int colour, int a, int b, int c, int d) {
        // Round to nearest so an even split stays above the 0.5 cutout threshold.
        int alpha = ((a >>> 24) + (b >>> 24) + (c >>> 24) + (d >>> 24) + 2) / 4;
        return (colour & 0x00FFFFFF) | (alpha << 24);
    }

    //Vanilla's MipmapGenerator.alphaTestCoverage (26.4) for one face of one mip level of the model texture: the share
    // of the face whose alpha, multiplied by alphaScale, is above cutoff. Each square of 2x2 neighbouring texels is
    // sampled at 4x4 points with bilinear interpolation, as a texture filter would blend the alpha.
    //levelAddr is the start of the level, whose rows hold 3 faces side by side
    private static float alphaTestCoverage(long levelAddr, int level, int face, float cutoff, float alphaScale) {
        int faceSize = MODEL_TEXTURE_SIZE>>level;
        int rowLength = (MODEL_TEXTURE_SIZE*3)>>level;
        long faceAddr = levelAddr + (((face>>1)*faceSize) + ((face&1)*faceSize)*(long)rowLength)*4L;
        float coverage = 0;
        for (int y = 0; y < faceSize-1; y++) {
            for (int x = 0; x < faceSize-1; x++) {
                float alpha00 = scaledAlpha(faceAddr, rowLength, x, y, alphaScale);
                float alpha10 = scaledAlpha(faceAddr, rowLength, x+1, y, alphaScale);
                float alpha01 = scaledAlpha(faceAddr, rowLength, x, y+1, alphaScale);
                float alpha11 = scaledAlpha(faceAddr, rowLength, x+1, y+1, alphaScale);
                int samplesPassing = 0;
                for (int sy = 0; sy < 4; sy++) {
                    float fy = (sy+0.5f)/4;
                    for (int sx = 0; sx < 4; sx++) {
                        float fx = (sx+0.5f)/4;
                        float alpha = alpha00*(1-fx)*(1-fy) + alpha10*fx*(1-fy) + alpha01*(1-fx)*fy + alpha11*fx*fy;
                        if (alpha > cutoff) {
                            samplesPassing++;
                        }
                    }
                }
                coverage += samplesPassing/16f;
            }
        }
        return coverage/((faceSize-1)*(faceSize-1));
    }

    private static float scaledAlpha(long faceAddr, int rowLength, int x, int y, float alphaScale) {
        int colour = MemoryUtil.memGetInt(faceAddr + (x + y*(long)rowLength)*4L);
        return Math.clamp((colour>>>24)/255f*alphaScale, 0, 1);
    }

    //Vanilla's MipmapGenerator.scaleAlphaToCoverage (26.4), which keeps cutout textures (iron bars, plants, rails) from
    // thinning out or vanishing with distance: the plain mean of the alpha falls below the cutoff wherever a texel of
    // the smaller level covers more transparent than opaque texels. Five steps of a binary search for the alpha scale
    // whose coverage at cutoff comes closest to targetCoverage, then every texel of the face is scaled by it, plus
    // alphaBias and vanilla's fixed 0.025.
    //Vanilla scales each sprite; Voxy scales each face, which may hold parts of several sprites
    private static void scaleAlphaToCoverage(long levelAddr, int level, int face, float targetCoverage, float cutoff,
                                             float alphaBias) {
        float lowestScale = 0;
        float highestScale = 4;
        float scale = 1;
        float bestScale = 1;
        float bestDistance = Float.MAX_VALUE;
        for (int step = 0; step < 5; step++) {
            float coverage = alphaTestCoverage(levelAddr, level, face, cutoff, scale);
            float distance = Math.abs(coverage-targetCoverage);
            if (distance < bestDistance) {
                bestDistance = distance;
                bestScale = scale;
            }
            if (coverage < targetCoverage) {
                lowestScale = scale;
            } else if (coverage > targetCoverage) {
                highestScale = scale;
            } else {
                break;
            }
            scale = (lowestScale+highestScale)*0.5f;
        }

        int faceSize = MODEL_TEXTURE_SIZE>>level;
        int rowLength = (MODEL_TEXTURE_SIZE*3)>>level;
        long faceAddr = levelAddr + (((face>>1)*faceSize) + ((face&1)*faceSize)*(long)rowLength)*4L;
        for (int y = 0; y < faceSize; y++) {
            for (int x = 0; x < faceSize; x++) {
                long texelAddr = faceAddr + (x + y*(long)rowLength)*4L;
                int colour = MemoryUtil.memGetInt(texelAddr);
                float alpha = Math.clamp((colour>>>24)/255f*bestScale + alphaBias + 0.025f, 0, 1);
                MemoryUtil.memPutInt(texelAddr, (colour&0x00FFFFFF)|(((int) Math.floor(alpha*255))<<24));
            }
        }
    }

    //A sprite with transparent texels gets its mip levels from vanilla's cutout rules, which change alpha and coverage, so
    // only faces drawn from fully opaque texels at every mip level take the colours per mip level
    private static boolean isOpaqueWhereDrawn(ColourDepthTextureData face, int[] spriteMipColours) {
        final int FACE_PIXELS = MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE;
        int[] colour = face.colour();
        for (int pixel = 0; pixel < FACE_PIXELS; pixel++) {
            int alpha = colour[pixel]>>>24;
            if (alpha == 0) continue;
            if (alpha != 0xFF) return false;
            for (int level = 0; level*FACE_PIXELS < spriteMipColours.length; level++) {
                if ((spriteMipColours[level*FACE_PIXELS + pixel]>>>24) != 0xFF) return false;
            }
        }
        return true;
    }

    //Sets the colour of each texel of the face at mip levels 1 and up to the plain mean of what its drawn pixels show at
    // that level, as the screen mixes them. Pixels with alpha 0 at level 0 are left out of the mean. The alpha of the
    // texel stays as mipped above
    private static void putSpriteMipColours(long baseAddr, int face, ColourDepthTextureData faceTexture, int[] spriteMipColours) {
        final int FACE_PIXELS = MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE;
        int[] colour = faceTexture.colour();
        long levelAddr = baseAddr;
        for (int level = 1; level < LAYERS && (level-1)*FACE_PIXELS < spriteMipColours.length; level++) {
            levelAddr += (MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*3*2*4)>>((level-1)<<1);
            int levelRowLength = (MODEL_TEXTURE_SIZE*3)>>level;
            int faceX = ((face>>1)*MODEL_TEXTURE_SIZE)>>level;
            int faceY = ((face&1)*MODEL_TEXTURE_SIZE)>>level;
            int texelSize = 1<<level;
            for (int ty = 0; ty < MODEL_TEXTURE_SIZE>>level; ty++) {
                for (int tx = 0; tx < MODEL_TEXTURE_SIZE>>level; tx++) {
                    int r = 0, g = 0, b = 0, drawn = 0;
                    int firstShown = 0;
                    boolean allShowOneColour = true;
                    for (int y = ty*texelSize; y < (ty+1)*texelSize; y++) {
                        for (int x = tx*texelSize; x < (tx+1)*texelSize; x++) {
                            int pixel = x+y*MODEL_TEXTURE_SIZE;
                            if ((colour[pixel]>>>24) == 0) continue;
                            int c = spriteMipColours[(level-1)*FACE_PIXELS + pixel];
                            if (drawn == 0) firstShown = c;
                            allShowOneColour &= c == firstShown;
                            r += c&0xFF;
                            g += (c>>>8)&0xFF;
                            b += (c>>>16)&0xFF;
                            drawn++;
                        }
                    }
                    //A texel that lies on a single sprite texel at this level, as every texel of a plain full block does,
                    // keeps the mean mipped above: both are the linear mean of the same sprite texels
                    if (drawn == 0 || allShowOneColour) continue;
                    long texelAddr = levelAddr + ((faceX+tx) + (faceY+ty)*levelRowLength)*4L;
                    int alpha = MemoryUtil.memGetInt(texelAddr)&0xFF000000;
                    int mean = ((r+drawn/2)/drawn) | (((g+drawn/2)/drawn)<<8) | (((b+drawn/2)/drawn)<<16);
                    MemoryUtil.memPutInt(texelAddr, alpha|mean);
                }
            }
        }
    }

    public static void generateMipmaps(long[] textures, int size) {

    }
}
