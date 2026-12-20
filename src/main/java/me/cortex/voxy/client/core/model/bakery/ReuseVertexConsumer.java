package me.cortex.voxy.client.core.model.bakery;


import com.mojang.blaze3d.vertex.VertexConsumer;
import me.cortex.voxy.common.util.MemoryBuffer;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.MipmapStrategy;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import org.lwjgl.system.MemoryUtil;

public final class ReuseVertexConsumer implements VertexConsumer {
    public static final int VERTEX_FORMAT_SIZE = 24;
    private MemoryBuffer buffer = new MemoryBuffer(8192);
    private long ptr;
    private int count;
    private int defaultMeta;

    public boolean anyShaded;
    public boolean anyDarkendTex;
    public boolean anyDiscard;
    //Vanilla's mip rules of the sprites drawn: whether one asks for strict_cutout, and the largest alpha_cutoff_bias
    // (see MipGen.AlphaTestedFaces)
    public boolean anyStrictCutoutTex;
    public float largestAlphaCutoffBias;

    private final int globalOrMetadata;
    public ReuseVertexConsumer() {
        this(0);
    }
    public ReuseVertexConsumer(int globalOrMetadata) {
        this.reset();
        this.globalOrMetadata = globalOrMetadata;
    }

    public ReuseVertexConsumer setDefaultMeta(int meta) {
        this.defaultMeta = meta;
        return this;
    }

    public int getDefaultMeta() {
        return this.defaultMeta;
    }

    @Override
    public ReuseVertexConsumer addVertex(float x, float y, float z) {
        this.ensureCanPut();
        this.ptr += VERTEX_FORMAT_SIZE; this.count++; //Goto next vertex
        this.meta(this.defaultMeta|this.globalOrMetadata);
        MemoryUtil.memPutFloat(this.ptr, x);
        MemoryUtil.memPutFloat(this.ptr + 4, y);
        MemoryUtil.memPutFloat(this.ptr + 8, z);
        return this;
    }

    public ReuseVertexConsumer meta(int metadata) {
        this.anyDiscard |= (metadata&1)!=0;
        MemoryUtil.memPutInt(this.ptr + 12, metadata);
        return this;
    }

    @Override
    public ReuseVertexConsumer setColor(int red, int green, int blue, int alpha) {
        return this;
    }

    @Override
    public VertexConsumer setColor(int i) {
        return this;
    }

    @Override
    public ReuseVertexConsumer setUv(float u, float v) {
        MemoryUtil.memPutFloat(this.ptr + 16, u);
        MemoryUtil.memPutFloat(this.ptr + 20, v);
        return this;
    }

    @Override
    public ReuseVertexConsumer setUv1(int u, int v) {
        return this;
    }

    @Override
    public ReuseVertexConsumer setUv2(int u, int v) {
        return this;
    }

    @Override
    public ReuseVertexConsumer setUv3(float u, float v) { return this; }

    @Override
    public ReuseVertexConsumer setNormal(float x, float y, float z) {
        return this;
    }

    @Override
    public ReuseVertexConsumer setLineWidth(float f) {
        return this;
    }

    public ReuseVertexConsumer quad(BakedQuad quad) {
        return this.quad(quad, false);
    }

    public ReuseVertexConsumer quad(BakedQuad quad, boolean forceSolid) {
        int meta = 0;
        var materialInfo = quad.materialInfo();
        if (materialInfo != null) {
            meta |= forceSolid?0:(materialInfo.layer()!=ChunkSectionLayer.SOLID?1:0);//has discard
            meta |= materialInfo.isTinted()?4:0;//has tinting
        }
        return this.quad(quad, meta);
    }

    public ReuseVertexConsumer quad(BakedQuad quad, int metadata) {
        //26.4 emits fluid quads without a material info, so null-check it instead of
        // letting the bakery thread throw.
        var materialInfo = quad.materialInfo();
        if (materialInfo != null) {
            //TODO: FIXME: this is wrong, e.g. stuff becomes conditionally shaded, e.g. the shade comes from the override pretty sure
            this.anyShaded |= materialInfo.shadeDirectionOverride() == null;
            var sprite = materialInfo.sprite();
            this.anyDarkendTex |= sprite != null && sprite.contents().mipmapStrategy == MipmapStrategy.DARK_CUTOUT;
            if (sprite != null) {
                this.anyStrictCutoutTex |= sprite.contents().mipmapStrategy == MipmapStrategy.STRICT_CUTOUT;
                this.largestAlphaCutoffBias = Math.max(this.largestAlphaCutoffBias, sprite.contents().alphaCutoffBias);
            }
        }
        this.ensureCanPut();
        for (int i = 0; i < 4; i++) {
            var pos = quad.position(i);
            this.addVertex(pos.x(), pos.y(), pos.z());
            long puv = quad.packedUV(i);
            this.setUv(UVPair.unpackU(puv),UVPair.unpackV(puv));

            this.meta(metadata|this.globalOrMetadata);
        }
        return this;
    }

    //Fluid quads have no material info, so their flags come from the default meta that the fluid bake sets (tint and
    // discard). The tint colour of the fluid is not used as flags
    public ReuseVertexConsumer fluidQuad(BakedQuad quad, float offsetX, float offsetY, float offsetZ) {
        for (int i = 0; i < 4; i++) {
            var pos = quad.position(i);
            this.addVertex(pos.x() + offsetX, pos.y() + offsetY, pos.z() + offsetZ);
            long puv = quad.packedUV(i);
            this.setUv(UVPair.unpackU(puv),UVPair.unpackV(puv));
        }
        return this;
    }

    private void ensureCanPut() {
        if ((long) (this.count + 5) * VERTEX_FORMAT_SIZE < this.buffer.size) {
            return;
        }
        long offset = this.ptr-this.buffer.address;
        //1.5x the size
        var newBuffer = new MemoryBuffer((((int)(this.buffer.size*2)+VERTEX_FORMAT_SIZE-1)/VERTEX_FORMAT_SIZE)*VERTEX_FORMAT_SIZE);
        this.buffer.cpyTo(newBuffer.address);
        this.buffer.free();
        this.buffer = newBuffer;
        this.ptr = offset + newBuffer.address;
    }

    public ReuseVertexConsumer reset() {
        this.anyShaded = false;
        this.anyDarkendTex = false;
        this.anyDiscard = false;
        this.anyStrictCutoutTex = false;
        this.largestAlphaCutoffBias = 0;
        this.defaultMeta = 0;//RESET THE DEFAULT META
        this.count = 0;
        this.ptr = this.buffer.address - VERTEX_FORMAT_SIZE;//the thing is first time this gets incremented by FORMAT_STRIDE
        return this;
    }

    public void free() {
        this.ptr = 0;
        this.count = 0;
        this.buffer.free();
        this.buffer = null;
    }

    public boolean isEmpty() {
        return this.count == 0;
    }

    public int quadCount() {
        if (this.count%4 != 0) throw new IllegalStateException();
        return this.count/4;
    }

    public long getAddress() {
        return this.buffer.address;
    }
}
