package me.cortex.voxy.commonImpl.importers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HexFormat;

public final class DHColumnReaderTest {
    public static void main(String[] args) throws IOException {
        byte[] data = interior();
        var legacy = new ByteArrayOutputStream();
        var output = new DataOutputStream(legacy);
        long[][] expected = new long[4096][];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = expectedColumn(i);
            output.writeShort(expected[i].length);
            for (long point : expected[i]) {
                output.writeLong(point);
            }
        }
        var input = new ByteArrayInputStream(legacy.toByteArray());
        checkColumns("Format 1", expected, DHColumnReader.readLegacy(input, 43, 384));
        checkColumns("Formats 2 and 3", expected, read(data, 43));
        checkChunkCoverage();
        checkLegacyEmptyPoint();
        checkCorners();

        byte[] truncated = Arrays.copyOf(legacy.toByteArray(), legacy.size() - 1);
        try {
            DHColumnReader.readLegacy(new ByteArrayInputStream(truncated), 43, 384);
            throw new AssertionError("Reader accepted truncated format 1 data");
        } catch (IOException expectedFailure) {
            // No columns should be applied until the whole section has been read.
        }

        expectFailure("missing light byte", Arrays.copyOf(data, data.length - 1), 43);
        expectFailure("trailing bytes", Arrays.copyOf(data, data.length + 1), 43);
        byte[] invalidHeight = data.clone();
        invalidHeight[62 * 62 + 4] = 0;
        expectFailure("zero height", invalidHeight, 43);
        expectFailure("mapping ID 42 outside a 42-entry table", data, 42);
        byte[] overlong = new byte[62 * 62 + 5];
        Arrays.fill(overlong, 0, 5, (byte) 0x80);
        expectFailure("six-byte column count", overlong, 43);
    }

    private static void checkCorners() throws IOException {
        long[][] columns = DHColumnReader.read(new ByteArrayInputStream(new byte[62 * 62]),
                edge(0, 1), edge(63, 2), edge(63, 3), edge(0, 4), 5, 384);
        if (!Arrays.equals(columns[0], new long[]{0x100000004L}) ||
                !Arrays.equals(columns[4095], new long[]{0x100000003L})) {
            throw new AssertionError("East and west must override duplicate corners");
        }
    }

    private static void checkChunkCoverage() {
        long[][] columns = new long[4096][];
        Arrays.fill(columns, new long[0]);
        for (int x = 16; x < 32; x++) {
            Arrays.fill(columns, x * 64 + 32, x * 64 + 48, new long[]{0x100000000L});
        }
        if (DHColumnReader.countColumns(columns, 1, 2) != 256 ||
                DHColumnReader.countColumns(columns, 2, 1) != 0) {
            throw new AssertionError("Expected one complete chunk and an empty neighbor");
        }
        columns[31 * 64 + 47] = new long[0];
        if (DHColumnReader.countColumns(columns, 1, 2) != 255) {
            throw new AssertionError("Missing last column of chunk went undetected");
        }
    }

    private static void checkLegacyEmptyPoint() throws IOException {
        byte[] data = new byte[4096 * 2 + 8];
        data[1] = 1;
        long[][] columns = DHColumnReader.readLegacy(new ByteArrayInputStream(data), 0, 384);
        if (columns[0].length != 0) {
            throw new AssertionError("Expected empty legacy column");
        }
    }

    private static void checkColumns(String format, long[][] expected, long[][] columns) {
        if (columns.length != 4096) {
            throw new AssertionError(format + " expected 4096 columns, got " + columns.length);
        }
        for (int i = 0; i < columns.length; i++) {
            if (!Arrays.equals(expected[i], columns[i])) {
                throw new AssertionError(format + " column (" + i / 64 + ", " + i % 64 + ") expected "
                        + Arrays.toString(expected[i]) + ", got " + Arrays.toString(columns[i]));
            }
        }
    }

    private static long[] expectedColumn(int index) {
        return switch (index) {
            case 2 * 64 + 4 -> new long[]{0xB7_0C8_082_0000002AL, 0x00_0C5_003_00000001L};
            case 3 * 64 + 1 -> new long[]{0x3F_005_002_00000000L};
            case 8 * 64 -> new long[]{0x100000002L};
            case 9 * 64 + 63 -> new long[]{0x100000003L};
            case 63 * 64 + 10 -> new long[]{0x100000004L};
            case 11 -> new long[]{0x100000005L};
            default -> new long[0];
        };
    }

    private static long[][] read(byte[] data, int mappingSize) throws IOException {
        return DHColumnReader.read(new ByteArrayInputStream(data),
                edge(8, 2), edge(9, 3), edge(10, 4), edge(11, 5), mappingSize, 384);
    }

    private static byte[] interior() {
        // DH formats 2 and 3 group fields by type. The second column continues
        // from Y=197 in the first, even across empty columns.
        byte[] fields = HexFormat.ofDelimiter(" ").parseHex(
                "ab 01 04 03"  // IDs 42, 1, 0 with flags
                + " 82 01 03 02"  // heights 130, 3, 2
                + " 94 05 fb 02"  // zigzag offsets +330, -190
                + " b7 3f");  // block and sky light
        byte[] data = new byte[62 * 62 + fields.length];
        data[62 + 3] = 2;
        data[2 * 62] = 1;
        System.arraycopy(fields, 0, data, 62 * 62, fields.length);
        return data;
    }

    private static ByteArrayInputStream edge(int offset, int id) {
        byte[] data = new byte[64 + 3];
        data[offset] = 1;
        data[64] = (byte) ((id << 2) | 1);
        data[65] = 1;
        data[66] = 2;
        return new ByteArrayInputStream(data);
    }

    private static void expectFailure(String reason, byte[] data, int mappingSize) {
        try {
            read(data, mappingSize);
            throw new AssertionError("Reader accepted " + reason);
        } catch (IOException expected) {
            // The importer can skip the corrupt section.
        }
    }
}
