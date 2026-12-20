package me.cortex.voxy.commonImpl.importers;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Decodes decompressed DH streams into format 1 points. */
final class DHColumnReader {
    private static final long[] EMPTY = new long[0];

    private DHColumnReader() {}

    static int countColumns(long[][] columns, int chunkX, int chunkZ) {
        int count = 0;
        for (int x = 0; x < 16; x++) {
            int start = (chunkX * 16 + x) * 64 + chunkZ * 16;
            for (int z = 0; z < 16; z++) {
                if (columns[start + z].length != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Returns columns indexed by x * 64 + z. The caller owns all five streams. */
    static long[][] read(InputStream data, InputStream north, InputStream south,
                         InputStream east, InputStream west, int mappingSize, int worldHeight) throws IOException {
        long[][] columns = new long[64 * 64][];
        readRegion(data, columns, 1, 1, 62, 62, mappingSize, worldHeight);
        readRegion(north, columns, 0, 0, 64, 1, mappingSize, worldHeight);
        readRegion(south, columns, 0, 63, 64, 1, mappingSize, worldHeight);
        // DH stores each corner twice. East and west take precedence.
        readRegion(east, columns, 63, 0, 1, 64, mappingSize, worldHeight);
        readRegion(west, columns, 0, 0, 1, 64, mappingSize, worldHeight);
        return columns;
    }

    static long[][] readLegacy(InputStream data, int mappingSize, int worldHeight) throws IOException {
        if (data == null) {
            throw new IOException("Missing legacy DH column stream");
        }
        DataInputStream input = new DataInputStream(data);
        long[][] columns = new long[64 * 64][];
        for (int index = 0; index < columns.length; index++) {
            long[] column = allocateColumn(input.readUnsignedShort(), worldHeight);
            for (int i = 0; i < column.length; i++) {
                long point = input.readLong();
                if (point == 0 && column.length == 1) {
                    // DH uses a single EMPTY_DATA_POINT for an unrecorded column.
                    column = EMPTY;
                    break;
                }
                validateId((int) point, mappingSize);
                validateRange((int) (point >>> 44) & 4095, (int) (point >>> 32) & 4095, worldHeight);
                column[i] = point;
            }
            columns[index] = column;
        }
        requireEnd(input);
        return columns;
    }

    private static void readRegion(InputStream stream, long[][] columns, int startX, int startZ,
                                   int width, int depth, int mappingSize, int worldHeight) throws IOException {
        if (stream == null) {
            throw new IOException("Missing DH column stream at x=" + startX + ", z=" + startZ);
        }
        DataInputStream input = new DataInputStream(stream);
        long[][] region = new long[width * depth][];
        for (int i = 0; i < region.length; i++) {
            int index = (startX + i / depth) * 64 + startZ + i % depth;
            region[i] = allocateColumn(readVarInt(input), worldHeight);
            columns[index] = region[i];
        }

        // DH groups fields across the whole region. Keep the flags with the ID until the last pass.
        for (long[] column : region) {
            for (int i = 0; i < column.length; i++) {
                int encoded = readVarInt(input);
                validateId(encoded >>> 2, mappingSize);
                column[i] = encoded;
            }
        }
        for (long[] column : region) {
            for (int i = 0; i < column.length; i++) {
                int height = readVarInt(input);
                if (height == 0 || height > 4095) {
                    throw new IOException("Invalid DH point height: " + height);
                }
                column[i] |= (long) height << 32;
            }
        }

        // The prediction carries across columns, including empty ones, until the next stream.
        int bottom = 0;
        for (long[] column : region) {
            for (int i = 0; i < column.length; i++) {
                int height = (int) (column[i] >>> 32);
                bottom -= height;
                if ((column[i] & 1) != 0) {
                    int delta = readVarInt(input);
                    bottom += (delta >>> 1) ^ -(delta & 1);
                }
                validateRange(bottom, height, worldHeight);
                column[i] |= (long) bottom << 44;
            }
        }
        for (long[] column : region) {
            for (int i = 0; i < column.length; i++) {
                long point = column[i];
                int light = (point & 2) == 0 ? 0 : input.readUnsignedByte();
                int id = (int) point >>> 2;
                column[i] = (point & 0xffffffff00000000L) | id | ((long) light << 56);
            }
        }
        requireEnd(input);
    }

    private static long[] allocateColumn(int count, int worldHeight) throws IOException {
        if (count > Math.min(worldHeight, 4095) + 1) {
            throw new IOException("Too many DH points in one column: " + count);
        }
        return count == 0 ? EMPTY : new long[count];
    }

    private static void validateId(int id, int mappingSize) throws IOException {
        if (id < 0 || id >= mappingSize) {
            throw new IOException("DH point refers to missing mapping " + id);
        }
    }

    private static void validateRange(int bottom, int height, int worldHeight) throws IOException {
        // The importer clips the extra top block present in some DH columns.
        if (height == 0 || bottom < 0 || bottom > 4095 || bottom + height - 1 > worldHeight) {
            throw new IOException("DH point outside world at relative Y=" + bottom + ", height=" + height);
        }
    }

    private static void requireEnd(InputStream input) throws IOException {
        if (input.read() != -1) {
            throw new IOException("Unexpected trailing data in DH column stream");
        }
    }

    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        for (int shift = 0; ; shift += 7) {
            int next = input.readUnsignedByte();
            if (shift == 28 && next > 7) {
                throw new IOException("DH varint exceeds 31 bits");
            }
            if (shift > 0 && next == 0) {
                throw new IOException("Overlong DH varint");
            }
            value |= (next & 127) << shift;
            if (next < 128) {
                return value;
            }
        }
    }
}
