package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;


//Has a base index buffer of MAX_QUADS_PER_DRAW quads, and also a 1 cube byte index buffer at the end
public class SharedIndexBuffer {
    //The quad index pattern covers this many quads, so one indexed draw holds no more. VkTerrainRenderer uploads the same
    // pattern, and RenderDataFactory caps each quad bucket at this count. It stays a compile-time constant: the compiler
    // copies the value into the classes that read it, so reading it never loads this GL class
    public static final int MAX_QUADS_PER_DRAW = 0xFFFF;
    // Each quad has four vertices. A 16-bit index cannot address all quads in a 16-bit bucket.
    public static final int CUBE_INDEX_OFFSET = MAX_QUADS_PER_DRAW * 6 * Integer.BYTES;
    //Lazy: creating these does GL work, and this class must never touch the GPU
    // before a context exists (nor load at all when MC is on Vulkan).
    private static SharedIndexBuffer INSTANCE, INSTANCE_BYTE, INSTANCE_BB_BYTE;
    public static SharedIndexBuffer INSTANCE() {
        var i = INSTANCE; if (i == null) i = INSTANCE = new SharedIndexBuffer();
        return i;
    }
    public static SharedIndexBuffer INSTANCE_BYTE() {
        var i = INSTANCE_BYTE; if (i == null) i = INSTANCE_BYTE = new SharedIndexBuffer(true);
        return i;
    }
    public static SharedIndexBuffer INSTANCE_BB_BYTE() {
        var i = INSTANCE_BB_BYTE; if (i == null) i = INSTANCE_BB_BYTE = new SharedIndexBuffer(true, true);
        return i;
    }

    private final GlBuffer indexBuffer;

    public SharedIndexBuffer() {
        this.indexBuffer = new GlBuffer(CUBE_INDEX_OFFSET + 6*2*3);
        var quadIndexBuff = generateQuadIndicesInt(MAX_QUADS_PER_DRAW);
        var cubeBuff = generateCubeIndexBuffer();

        long ptr = AbstractUploadStream.INSTANCE().upload(this.indexBuffer, 0, this.indexBuffer.size());
        quadIndexBuff.cpyTo(ptr);
        cubeBuff.cpyTo(CUBE_INDEX_OFFSET + ptr);

        quadIndexBuff.free();
        cubeBuff.free();
        AbstractUploadStream.INSTANCE().commit();
    }

    private SharedIndexBuffer(boolean type2) {
        this.indexBuffer = new GlBuffer((1<<8)*6 + 6*2*3);
        var quadIndexBuff = generateQuadIndicesByte(63);
        var cubeBuff = generateCubeIndexBuffer();

        long ptr = AbstractUploadStream.INSTANCE().upload(this.indexBuffer, 0, this.indexBuffer.size());
        quadIndexBuff.cpyTo(ptr);
        cubeBuff.cpyTo((1<<8)*6 + ptr);

        quadIndexBuff.free();
        cubeBuff.free();
    }

    private SharedIndexBuffer(boolean type2, boolean type3) {
        this.indexBuffer = new GlBuffer(6*2*3*(256/8));
        var cubeBuff = generateByteCubesIndexBuffer(256/8);

        cubeBuff.cpyTo(AbstractUploadStream.INSTANCE().upload(this.indexBuffer, 0, this.indexBuffer.size()));
        AbstractUploadStream.INSTANCE().commit();
        cubeBuff.free();
    }

    public static MemoryBuffer generateCubeIndexBuffer() {
        var buffer = new MemoryBuffer(6*2*3);
        long ptr = buffer.address;
        MemoryUtil.memSet(ptr, 0, 6*2*3 );

        //Bottom face
        MemoryUtil.memPutByte(ptr++, (byte) 0);
        MemoryUtil.memPutByte(ptr++, (byte) 1);
        MemoryUtil.memPutByte(ptr++, (byte) 2);
        MemoryUtil.memPutByte(ptr++, (byte) 3);
        MemoryUtil.memPutByte(ptr++, (byte) 2);
        MemoryUtil.memPutByte(ptr++, (byte) 1);

        //top face
        MemoryUtil.memPutByte(ptr++, (byte) 6);
        MemoryUtil.memPutByte(ptr++, (byte) 5);
        MemoryUtil.memPutByte(ptr++, (byte) 4);
        MemoryUtil.memPutByte(ptr++, (byte) 5);
        MemoryUtil.memPutByte(ptr++, (byte) 6);
        MemoryUtil.memPutByte(ptr++, (byte) 7);

        //north face
        MemoryUtil.memPutByte(ptr++, (byte) 0);
        MemoryUtil.memPutByte(ptr++, (byte) 4);
        MemoryUtil.memPutByte(ptr++, (byte) 1);
        MemoryUtil.memPutByte(ptr++, (byte) 5);
        MemoryUtil.memPutByte(ptr++, (byte) 1);
        MemoryUtil.memPutByte(ptr++, (byte) 4);

        //south face
        MemoryUtil.memPutByte(ptr++, (byte) 3);
        MemoryUtil.memPutByte(ptr++, (byte) 6);
        MemoryUtil.memPutByte(ptr++, (byte) 2);
        MemoryUtil.memPutByte(ptr++, (byte) 6);
        MemoryUtil.memPutByte(ptr++, (byte) 3);
        MemoryUtil.memPutByte(ptr++, (byte) 7);

        //west face
        MemoryUtil.memPutByte(ptr++, (byte) 2);
        MemoryUtil.memPutByte(ptr++, (byte) 4);
        MemoryUtil.memPutByte(ptr++, (byte) 0);
        MemoryUtil.memPutByte(ptr++, (byte) 4);
        MemoryUtil.memPutByte(ptr++, (byte) 2);
        MemoryUtil.memPutByte(ptr++, (byte) 6);

        //east face
        MemoryUtil.memPutByte(ptr++, (byte) 1);
        MemoryUtil.memPutByte(ptr++, (byte) 5);
        MemoryUtil.memPutByte(ptr++, (byte) 3);
        MemoryUtil.memPutByte(ptr++, (byte) 7);
        MemoryUtil.memPutByte(ptr++, (byte) 3);
        MemoryUtil.memPutByte(ptr++, (byte) 5);

        return buffer;
    }

    private static MemoryBuffer generateByteCubesIndexBuffer(int cnt) {
        var buffer = new MemoryBuffer((long) cnt *6*2*3);
        long ptr = buffer.address;
        MemoryUtil.memSet(ptr, 0, buffer.size);

        for (int i = 0; i < cnt; i++) {
            int j = i*8;

            //Bottom face
            MemoryUtil.memPutByte(ptr++, (byte) (0+j));
            MemoryUtil.memPutByte(ptr++, (byte) (1+j));
            MemoryUtil.memPutByte(ptr++, (byte) (2+j));
            MemoryUtil.memPutByte(ptr++, (byte) (3+j));
            MemoryUtil.memPutByte(ptr++, (byte) (2+j));
            MemoryUtil.memPutByte(ptr++, (byte) (1+j));

            //top face
            MemoryUtil.memPutByte(ptr++, (byte) (6+j));
            MemoryUtil.memPutByte(ptr++, (byte) (5+j));
            MemoryUtil.memPutByte(ptr++, (byte) (4+j));
            MemoryUtil.memPutByte(ptr++, (byte) (5+j));
            MemoryUtil.memPutByte(ptr++, (byte) (6+j));
            MemoryUtil.memPutByte(ptr++, (byte) (7+j));

            //north face
            MemoryUtil.memPutByte(ptr++, (byte) (0+j));
            MemoryUtil.memPutByte(ptr++, (byte) (4+j));
            MemoryUtil.memPutByte(ptr++, (byte) (1+j));
            MemoryUtil.memPutByte(ptr++, (byte) (5+j));
            MemoryUtil.memPutByte(ptr++, (byte) (1+j));
            MemoryUtil.memPutByte(ptr++, (byte) (4+j));

            //south face
            MemoryUtil.memPutByte(ptr++, (byte) (3+j));
            MemoryUtil.memPutByte(ptr++, (byte) (6+j));
            MemoryUtil.memPutByte(ptr++, (byte) (2+j));
            MemoryUtil.memPutByte(ptr++, (byte) (6+j));
            MemoryUtil.memPutByte(ptr++, (byte) (3+j));
            MemoryUtil.memPutByte(ptr++, (byte) (7+j));

            //west face
            MemoryUtil.memPutByte(ptr++, (byte) (2+j));
            MemoryUtil.memPutByte(ptr++, (byte) (4+j));
            MemoryUtil.memPutByte(ptr++, (byte) (0+j));
            MemoryUtil.memPutByte(ptr++, (byte) (4+j));
            MemoryUtil.memPutByte(ptr++, (byte) (2+j));
            MemoryUtil.memPutByte(ptr++, (byte) (6+j));

            //east face
            MemoryUtil.memPutByte(ptr++, (byte) (1+j));
            MemoryUtil.memPutByte(ptr++, (byte) (5+j));
            MemoryUtil.memPutByte(ptr++, (byte) (3+j));
            MemoryUtil.memPutByte(ptr++, (byte) (7+j));
            MemoryUtil.memPutByte(ptr++, (byte) (3+j));
            MemoryUtil.memPutByte(ptr++, (byte) (5+j));
        }

        return buffer;
    }

    public static MemoryBuffer generateQuadIndicesByte(int quadCount) {
        if (quadCount < 0 || quadCount >= 1 << 6) {
            throw new IllegalArgumentException("Invalid quad count");
        }
        MemoryBuffer buffer = new MemoryBuffer(quadCount * 6L);
        long ptr = buffer.address;
        for(int i = 0; i < quadCount*4; i += 4) {
            MemoryUtil.memPutByte(ptr + (0), (byte) (i + 1));
            MemoryUtil.memPutByte(ptr + (1), (byte) (i + 2));
            MemoryUtil.memPutByte(ptr + (2), (byte) (i + 0));
            MemoryUtil.memPutByte(ptr + (3), (byte) (i + 1));
            MemoryUtil.memPutByte(ptr + (4), (byte) (i + 3));
            MemoryUtil.memPutByte(ptr + (5), (byte) (i + 2));

            ptr += 6;
        }

        return buffer;
    }
    public static MemoryBuffer generateQuadIndicesShort(int quadCount) {
        if (quadCount < 0 || quadCount >= 1 << 14) {
            throw new IllegalArgumentException("Invalid quad count");
        }
        MemoryBuffer buffer = new MemoryBuffer(quadCount * 6L * 2);
        long ptr = buffer.address;
        for(int i = 0; i < quadCount*4; i += 4) {
            MemoryUtil.memPutShort(ptr + (0*2), (short) (i + 1));
            MemoryUtil.memPutShort(ptr + (1*2), (short) (i + 2));
            MemoryUtil.memPutShort(ptr + (2*2), (short) (i + 0));
            MemoryUtil.memPutShort(ptr + (3*2), (short) (i + 1));
            MemoryUtil.memPutShort(ptr + (4*2), (short) (i + 3));
            MemoryUtil.memPutShort(ptr + (5*2), (short) (i + 2));

            ptr += 6 * 2;
        }

        return buffer;
    }

    public static MemoryBuffer generateQuadIndicesInt(int quadCount) {
        if (quadCount < 0 || quadCount > MAX_QUADS_PER_DRAW) {
            throw new IllegalArgumentException("Invalid terrain quad count " + quadCount);
        }
        MemoryBuffer buffer = new MemoryBuffer(quadCount * 6L * Integer.BYTES);
        long ptr = buffer.address;
        // Match both the winding and the provoking vertex of the 16-bit pattern.
        for (int i = 0; i < quadCount * 4; i += 4) {
            MemoryUtil.memPutInt(ptr, i + 1);
            MemoryUtil.memPutInt(ptr + 4, i + 2);
            MemoryUtil.memPutInt(ptr + 8, i);
            MemoryUtil.memPutInt(ptr + 12, i + 1);
            MemoryUtil.memPutInt(ptr + 16, i + 3);
            MemoryUtil.memPutInt(ptr + 20, i + 2);
            ptr += 6 * Integer.BYTES;
        }
        return buffer;
    }

    public int id() {
        return this.indexBuffer.id;
    }
}
