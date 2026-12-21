package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

/** One worker's water colours. Adjacent faces sample the same horizontal window at each shared corner. */
final class WaterBiomeBlend {
    private final ModelFactory models;
    private final WorldEngine world;
    private final WorldSection[] neighbours = new WorldSection[9];
    private final int[][] corners = new int[32][];
    private final int[] weights;
    private final LongArrayList records = new LongArrayList();
    private int[] recordByQuad = new int[512];

    private int sampledNeighbours;
    private int cachedLayers;
    private int reach;
    private int[] palette;

    WaterBiomeBlend(WorldEngine world, ModelFactory models) {
        this.world = world;
        this.models = models;
        this.weights = new int[models.waterBlendRadius + 1];
    }

    void begin(WorldSection section) {
        this.records.clear();
        this.cachedLayers = 0;
        this.neighbours[4] = section;
        this.sampledNeighbours = 1 << 4;

        // Measure in half blocks. A corner splits vanilla's (2r + 1) square equally between
        // the cells on either side. A coarse cell contributes only the area inside the square.
        int diameter = 2 * this.models.waterBlendRadius + 1;
        int cell = 2 << section.lvl;
        this.reach = Math.ceilDiv(diameter, cell);
        for (int i = 0; i < this.reach; i++) {
            this.weights[i] = Math.min(cell, diameter - i * cell);
        }
    }

    // A nonzero record number in the temporary low bits keeps the greedy mesher from
    // merging across a gradient. Uniform faces keep their original merge key.
    long blend(long data, int axis, int layer, int cell) {
        int[] colours = this.models.getWaterTints((int) (data >>> 26) & 0xffff);
        if (colours == null) return data;

        int x = axis == 2 ? layer : cell & 31;
        int y = axis == 0 ? layer : cell >> 5;
        int z = axis == 0 ? cell >> 5 : axis == 1 ? layer : cell & 31;
        int biome = Mapper.getBiomeId(this.neighbours[4]._unsafeGetRawDataArray()[y * 1024 + z * 32 + x]);
        if (biome >= colours.length) return data;
        if (this.palette != colours) {
            this.cachedLayers = 0;
            this.palette = colours;
        }

        int side = (int) (data & 1);
        if (axis == 2) x += side;
        if (axis == 1) z += side;
        int right = axis == 2 ? x : x + 1;
        int far = axis == 1 ? z : z + 1;
        int a = this.corner(x, y, z);
        int b = this.corner(x, y, far);
        int c = this.corner(right, y, z);
        int d = this.corner(right, y, far);
        if (a == 0 || b == 0 || c == 0 || d == 0) return data;
        if (a == colours[biome] && b == a && c == a && d == a) return data;

        // quads3.vert reads the original quad followed by two pairs of ARGB colours.
        int record = this.records.size() + 1;
        this.records.add(0L);
        this.records.add(Integer.toUnsignedLong(a) | ((long) b << 32));
        this.records.add(Integer.toUnsignedLong(c) | ((long) d << 32));
        return data | ((long) record << 3);
    }

    void releaseNeighbours() {
        for (int i = 0; i < this.neighbours.length; i++) {
            if (i != 4 && this.neighbours[i] != null) {
                this.neighbours[i].release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
            }
            this.neighbours[i] = null;
        }
    }

    void recordQuad(int index, int record, long forwardQuad) {
        if (index >= this.recordByQuad.length) {
            this.recordByQuad = Arrays.copyOf(this.recordByQuad,
                    Math.min(SharedIndexBuffer.MAX_QUADS_PER_DRAW, this.recordByQuad.length * 2));
        }
        this.recordByQuad[index] = record;
        if (record != 0) this.records.set(record - 1, forwardQuad);
    }

    void writePrefix(long address) {
        for (int i = 0; i < this.records.size(); i++) {
            MemoryUtil.memPutLong(address + i * 8L, this.records.getLong(i));
        }
    }

    int prefixSize() {
        return this.records.size();
    }

    long sortedQuad(int source, int destination, long quad) {
        int record = this.recordByQuad[source];
        if (record == 0) return quad;
        // Bit 43 is free once sorting has consumed the request for an inward copy.
        // The offset is relative to the sorted quad so the whole section can move.
        return (1L << 43) | (this.records.size() + destination - (record - 1));
    }

    private int corner(int x, int y, int z) {
        int[] layer = this.corners[y];
        if ((this.cachedLayers & (1 << y)) == 0) {
            if (layer == null) this.corners[y] = layer = new int[33 * 33];
            else Arrays.fill(layer, 0);
            this.cachedLayers |= 1 << y;
        }
        int index = z * 33 + x;
        if (layer[index] == 0) layer[index] = this.average(x, y, z);
        return layer[index];
    }

    private int average(int x, int y, int z) {
        int red = 0, green = 0, blue = 0, total = 0;
        for (int dz = -this.reach; dz < this.reach; dz++) {
            int wz = this.weights[dz < 0 ? -dz - 1 : dz];
            for (int dx = -this.reach; dx < this.reach; dx++) {
                long block = this.block(x + dx, y, z + dz);
                // Air has no biome in Voxy. Biome zero on a solid or water cell is valid.
                if (Mapper.isAir(block)) continue;
                int biome = Mapper.getBiomeId(block);
                if (biome >= this.palette.length) continue;
                int colour = this.palette[biome];
                int weight = wz * this.weights[dx < 0 ? -dx - 1 : dx];
                red += ((colour >> 16) & 255) * weight;
                green += ((colour >> 8) & 255) * weight;
                blue += (colour & 255) * weight;
                total += weight;
            }
        }
        if (total == 0) return 0;
        return 0xff000000 | (red / total << 16) | (green / total << 8) | blue / total;
    }

    private long block(int x, int y, int z) {
        int dx = x >> 5;
        int dz = z >> 5;
        int slot = 4 + dz * 3 + dx;
        if ((this.sampledNeighbours & (1 << slot)) == 0) {
            WorldSection centre = this.neighbours[4];
            this.neighbours[slot] = this.world.acquireIfExists(centre.lvl, centre.x + dx, centre.y, centre.z + dz);
            this.sampledNeighbours |= 1 << slot;
        }
        WorldSection section = this.neighbours[slot];
        return section == null ? 0 : section._unsafeGetRawDataArray()[y * 1024 + (z & 31) * 32 + (x & 31)];
    }
}
