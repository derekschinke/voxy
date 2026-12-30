package me.cortex.voxy.commonImpl.importers;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Streams Anvil sectors in physical order for both files and compressed ZIP entries. */
final class RegionReader {
    private static final int SECTOR_SIZE = 4096;
    private static final int MAX_EXTERNAL_BYTES = 64 << 20;
    // Level zero has signed 24-bit X/Z coordinates. Each region spans 32 chunks or 16 sections.
    private static final int REGION_LIMIT = (1 << 23) / 16;
    private record Location(int slot, int start, int count) {}
    record Chunk(int x, int z, int codec, byte[] bytes) {}
    interface ExternalStream {
        InputStream open(String name) throws IOException;
    }

    private RegionReader() {}

    static void read(InputStream input, long size, int rx, int rz, ExternalStream external,
                     BooleanSupplier running, Consumer<Chunk> submit, Consumer<String> reject) throws IOException {
        if (rx < -REGION_LIMIT || rx >= REGION_LIMIT || rz < -REGION_LIMIT || rz >= REGION_LIMIT) {
            throw new IOException("Region coordinates exceed Voxy storage range: " + rx + ", " + rz);
        }
        if (size < 2L * SECTOR_SIZE) throw new IOException("Missing region header");
        var stream = new DataInputStream(new BufferedInputStream(input, 64 << 10));
        var locations = new ArrayList<Location>();
        for (int i = 0; i < 1024; i++) {
            int descriptor = stream.readInt();
            if (descriptor == 0) continue;
            int start = descriptor >>> 8;
            int count = descriptor & 255;
            // Open vanilla regions can omit the padding after the last payload.
            // Require every declared sector to start in the file and a complete header.
            if (start < 2 || count == 0 || (long) (start + count - 1) * SECTOR_SIZE >= size
                    || (long) start * SECTOR_SIZE + 5 > size) {
                reject.accept("Invalid sector allocation at slot " + i);
                continue;
            }
            locations.add(new Location(i, start, count));
        }
        locations.sort(Comparator.comparingInt(Location::start));
        long position = SECTOR_SIZE;
        int nextFree = 2;
        for (var location : locations) {
            if (!running.getAsBoolean()) return;
            if (location.start < nextFree) {
                reject.accept("Overlapping sectors at slot " + location.slot);
                continue;
            }
            nextFree = location.start + location.count;
            long offset = (long) location.start * SECTOR_SIZE;
            stream.skipNBytes(offset - position);
            int length = stream.readInt();
            int codec = stream.readUnsignedByte();
            position = offset + 5;
            if (length <= 0 || length > location.count * SECTOR_SIZE - 4 || offset + 4L + length > size) {
                reject.accept("Invalid chunk size at slot " + location.slot);
                continue;
            }
            int x = Math.addExact(Math.multiplyExact(rx, 32), location.slot & 31);
            int z = Math.addExact(Math.multiplyExact(rz, 32), location.slot >>> 5);
            if ((codec & 128) != 0) {
                if (length != 1) {
                    reject.accept("External chunk also contains inline data at slot " + location.slot);
                    continue;
                }
                String name = "c." + x + "." + z + ".mcc";
                try (var data = external.open(name)) {
                    byte[] bytes = data.readNBytes(MAX_EXTERNAL_BYTES + 1);
                    if (bytes.length == 0 || bytes.length > MAX_EXTERNAL_BYTES) {
                        reject.accept("Invalid external chunk size for " + name);
                        continue;
                    }
                    submit.accept(new Chunk(x, z, codec & 127, bytes));
                } catch (IOException e) {
                    reject.accept("Cannot read " + name + " (" + e.getMessage() + ")");
                }
            } else {
                if (length == 1) {
                    reject.accept("Empty chunk at slot " + location.slot);
                    continue;
                }
                byte[] bytes = new byte[length - 1];
                stream.readFully(bytes);
                position += bytes.length;
                submit.accept(new Chunk(x, z, codec, bytes));
            }
        }
    }
}
