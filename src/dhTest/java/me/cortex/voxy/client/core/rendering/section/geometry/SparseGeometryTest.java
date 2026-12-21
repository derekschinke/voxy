package me.cortex.voxy.client.core.rendering.section.geometry;

import static me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData.sparseEnd;

public class SparseGeometryTest {
    public static void main(String[] args) {
        long mib = 1L << 20;
        for (int page : new int[]{4096, 65536, 131072}) {
            for (long size : new long[]{128*mib, 512*mib, (4096*mib) - 1024}) {
                long end = sparseEnd(0, size, page);
                if (end != 0) throw new AssertionError("Empty commitment");
                while (end < size) {
                    long next = sparseEnd(end + 8, size, page);
                    if (next <= end || next > size || (next != size && next % page != 0))
                        throw new AssertionError("Invalid page commitment " + next);
                    end = next;
                }
                if (sparseEnd(size, size, page) != size) throw new AssertionError("Last page");
                try {
                    sparseEnd(size + 8, size, page);
                    throw new AssertionError("Overflow accepted");
                } catch (IllegalArgumentException expected) {
                    // No GL call should follow a rejected range.
                }
            }
        }
    }
}
