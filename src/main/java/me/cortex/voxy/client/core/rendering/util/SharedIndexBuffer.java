package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;


//Has a base index buffer of MAX_QUADS_PER_DRAW quads, and also a 1 cube byte index buffer at the end
public class SharedIndexBuffer {
    // At most six block faces per voxel, plus one fluid face per grid interface
    // and its inward copy. Every axis includes both outer section planes.
    public static final int MAX_QUADS_PER_DRAW = 6 * 32 * 32 * 32 + 2 * 3 * 33 * 32 * 32;
    // The original field uses 16-bit quads, including an inlined cube byte
    // offset in existing client binaries. The wider renderer uses INSTANCE().
    public static final int CUBE_INDEX_OFFSET = (1 << 16) * 6 * Short.BYTES;
    public static final int TERRAIN_CUBE_INDEX_OFFSET = MAX_QUADS_PER_DRAW * 6 * Integer.BYTES;
    public static final SharedIndexBuffer INSTANCE = new SharedIndexBuffer();
    public static final SharedIndexBuffer INSTANCE_BYTE = new SharedIndexBuffer(Layout.BYTE);
    public static final SharedIndexBuffer INSTANCE_BB_BYTE = new SharedIndexBuffer(Layout.BOXES);
    private static final SharedIndexBuffer TERRAIN = new SharedIndexBuffer(Layout.TERRAIN);

    public static SharedIndexBuffer INSTANCE() { return TERRAIN; }
    public static SharedIndexBuffer INSTANCE_BYTE() { return INSTANCE_BYTE; }
    public static SharedIndexBuffer INSTANCE_BB_BYTE() { return INSTANCE_BB_BYTE; }

    private enum Layout { SHORT, TERRAIN, BYTE, BOXES }
    private final Layout layout;
    private GlBuffer indexBuffer;
    private org.lwjgl.opengl.GLCapabilities owner;

    public SharedIndexBuffer() {
        this(Layout.SHORT);
    }

    private SharedIndexBuffer(Layout layout) {
        this.layout = layout;
    }

    private MemoryBuffer indices() {
        return switch (this.layout) {
            case SHORT -> withCube(generateQuadIndicesShort(16_380), CUBE_INDEX_OFFSET);
            case TERRAIN -> withCube(generateQuadIndicesInt(MAX_QUADS_PER_DRAW), TERRAIN_CUBE_INDEX_OFFSET);
            case BYTE -> withCube(generateQuadIndicesByte(63), (1 << 8) * 6);
            case BOXES -> generateByteCubesIndexBuffer(256 / 8);
        };
    }

    private static MemoryBuffer withCube(MemoryBuffer quads, int offset) {
        try {
            var cube = generateCubeIndexBuffer();
            try {
                var joined = new MemoryBuffer(offset + cube.size).zero();
                quads.cpyTo(joined.address);
                cube.cpyTo(joined.address + offset);
                return joined;
            } finally {
                cube.free();
            }
        } finally {
            quads.free();
        }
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
        var context = GlStreamContext.require(this.owner);
        if (this.indexBuffer == null) {
            // Upload immutable data directly. Resolving an index field must
            // never commit a caller's unfinished staging allocations.
            var data = indices();
            try {
                this.indexBuffer = new GlBuffer(data);
                this.owner = context;
            } finally {
                data.free();
            }
        }
        return this.indexBuffer.id;
    }

    public void free() {
        if (this.indexBuffer == null) return;
        GlStreamContext.require(this.owner);
        this.indexBuffer.free();
        this.indexBuffer = null;
        this.owner = null;
    }
}
