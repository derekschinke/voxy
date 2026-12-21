package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.util.Arrays;

//TODO: also have an AABB size stored
public final class BuiltSection {
    public static final boolean VERIFY_BUILT_SECTION_OFFSETS = VoxyCommon.isVerificationFlagOn("verifyBuiltSectionOffsets");
    // Directional counts use one 16-bit word. Double-sided and translucent counts
    // also use spare bits in the GPU section metadata, with the same 32-byte stride.
    static int bucketLimit(int bucket) {
        return switch (bucket) {
            case 0 -> SharedIndexBuffer.MAX_QUADS_PER_DRAW;
            case 1 -> (1 << 18) - 1;
            default -> (1 << 16) - 1;
        };
    }

    public final long position;
    public final byte childExistence;
    public final int aabb;
    public final MemoryBuffer geometryBuffer;
    public final int[] offsets;
    public final MemoryBuffer occupancy;
    public final boolean hasFluidQuads;

    private BuiltSection(long position, byte children) {
        this(position, children, -1, null, null, null);
    }

    public static BuiltSection empty(long position) {
        return new BuiltSection(position, (byte) 0);
    }
    public static BuiltSection emptyWithChildren(long position, byte children) {
        return new BuiltSection(position, children);
    }

    public BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer, int[] offsets, MemoryBuffer occupancy) {
        this(position, childExistence, aabb, geometryBuffer, offsets, occupancy, false);
    }

    BuiltSection(long position, byte childExistence, int aabb, MemoryBuffer geometryBuffer, int[] offsets,
                 MemoryBuffer occupancy, boolean hasFluidQuads) {
        this.hasFluidQuads = hasFluidQuads;
        this.position = position;
        this.childExistence = childExistence;
        this.aabb = aabb;
        this.geometryBuffer = geometryBuffer;
        this.offsets = offsets;
        if (offsets != null && VERIFY_BUILT_SECTION_OFFSETS) {
            if (offsets.length != 8 || offsets[0] < 0 || geometryBuffer == null || geometryBuffer.size % 8 != 0) {
                throw new IllegalArgumentException("Invalid geometry layout");
            }
            for (int i = 0; i < offsets.length; i++) {
                long end = i < 7 ? offsets[i + 1] : geometryBuffer.size / 8;
                long delta = end - offsets[i];
                if (delta < 0 || delta > bucketLimit(i)) {
                    throw new IllegalArgumentException("Invalid geometry count " + delta + " in group " + i);
                }
            }
        }
        this.occupancy = occupancy;
    }

    public BuiltSection clone() {
        return new BuiltSection(this.position, this.childExistence, this.aabb, this.geometryBuffer!=null?this.geometryBuffer.copy():null, this.offsets!=null?Arrays.copyOf(this.offsets, this.offsets.length):null, this.occupancy!=null?this.occupancy.copy():null, this.hasFluidQuads);
    }

    public void free() {
        if (this.geometryBuffer != null) {
            this.geometryBuffer.free();
        }
        if (this.occupancy != null) {
            this.occupancy.free();
        }
    }

    public boolean isEmpty() {
        return this.geometryBuffer == null;
    }
}
