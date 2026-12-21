package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.rendering.util.AbstractUploadStream;
import me.cortex.voxy.client.core.rendering.util.IDeviceBuffer;

public final class TransferRangeTest {
    public static void main(String[] args) {
        if (IDeviceBuffer.transferSize(1024, 1020, 4) != 4
                || IDeviceBuffer.transferSize(Long.MAX_VALUE, Long.MAX_VALUE - 1, 1) != 1)
            throw new AssertionError("Exact-end transfers rejected");
        invalid(() -> IDeviceBuffer.transferSize(1024, 1021, 4));
        invalid(() -> IDeviceBuffer.transferSize(1024, -1, 1));
        invalid(() -> IDeviceBuffer.transferSize(1024, 0, 0));
        invalid(() -> IDeviceBuffer.transferSize(Long.MAX_VALUE, Long.MAX_VALUE, 4));
        invalid(() -> IDeviceBuffer.transferSize(Long.MAX_VALUE, 0, (1L << 32) + 1));
        for (int a : new int[]{1, 3, 16, 256, 512}) {
            for (int n = 0; n < 65536; n++) {
                int aligned = AbstractUploadStream.alignUp(n, a);
                if (aligned % a != 0 || aligned < n || aligned - n >= a) throw new AssertionError();
            }
        }
        invalid(() -> AbstractUploadStream.alignUp(Integer.MAX_VALUE, 16));
        invalid(() -> AbstractUploadStream.alignUp(Long.MAX_VALUE, 256L));
        invalid(() -> AbstractUploadStream.alignUp(1, 0));
    }

    private static void invalid(Runnable op) {
        try {
            op.run();
            throw new AssertionError("Invalid transfer was accepted");
        } catch (ArithmeticException | IllegalArgumentException expected) {
            // No allocation should occur.
        }
    }
}
