package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;

import java.nio.ByteBuffer;
import java.util.concurrent.FutureTask;

/** Geometry admissions, replacements and evictions without a Vulkan device. */
public final class FlatWaterRegressionTest {
    private static BuiltSection mesh(int level, int x, int y, boolean water) {
        return new BuiltSection(WorldEngine.getWorldSectionId(level, x, y, -2), (byte) 0,
                0, new MemoryBuffer(8), new int[8], null, water);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        String oldPass = System.clearProperty("voxy.flatWaterPass");
        String oldWater = System.clearProperty("voxy.flatWater");
        try {
            check(!FlatWaterQuads.enabled());
            System.setProperty("voxy.flatWaterPass", "true");
            check(FlatWaterQuads.enabled());
            System.setProperty("voxy.flatWater", "false");
            check(!FlatWaterQuads.enabled());
        } finally {
            if (oldPass == null) System.clearProperty("voxy.flatWaterPass");
            else System.setProperty("voxy.flatWaterPass", oldPass);
            if (oldWater == null) System.clearProperty("voxy.flatWater");
            else System.setProperty("voxy.flatWater", oldWater);
        }

        long initial = MemoryBuffer.getTotalSize();
        var disabled = new BasicAsyncGeometryManager(1, 1024);
        int disabledId = -1;
        for (int i = 0; i < 100_000; i++) {
            disabledId = disabled.uploadReplaceSection(disabledId, mesh(1, 1, 0, true));
        }
        disabled.removeSection(disabledId);
        check(initial == MemoryBuffer.getTotalSize());
        var overlay = new FlatWaterQuads();
        var geometry = new BasicAsyncGeometryManager(1024, 1 << 22, overlay);
        int id = -1;
        long start = System.nanoTime();
        for (int i = 0; i < 100_000; i++) {
            id = geometry.uploadReplaceSection(id, mesh(1, 1, 0, true));
            check(overlay.byteSize() == 96);
        }
        System.out.println("100000 wet replacements in " + (System.nanoTime() - start) / 1_000_000
                + " ms, disabled overlay = 0 bytes, enabled payload = " + overlay.byteSize());
        var data = ByteBuffer.allocate(96);
        check(overlay.writeTo(0, 0, 0, bytes -> {
            check(bytes == 96);
            return data;
        }) == 4);
        data.flip();
        for (int q = 0; q < 4; q++) {
            check(data.getInt() == 64 && data.getInt() == -128 && data.getInt() == 2);
            check(data.getInt() == (4 | q) && data.getFloat() == 63 && data.getInt() == 0);
        }

        data.clear();
        check(overlay.writeTo(3, -1, -5, bytes -> data) == 4);
        check(data.getInt(0) == -32 && data.getInt(4) == 32 && data.getFloat(16) == 95);
        // The X, Y and Z mesh paths all convert containing states through this helper.
        int[] types = {4, 0, 2};
        for (int i = 0; i < types.length; i++) {
            for (int biome = 0; biome < 512; biome++) {
                long parent = 0xfedcba9876543210L;
                long fluid = RenderDataFactory.containedFluidQuad(parent, 1234, (long) i << 49, (long) biome << 47);
                check(((fluid >>> 46) & 511) == biome && ((fluid >>> 26) & 65535) == 1234);
                check((fluid & 6) == types[i]);
                check(((fluid ^ parent) & ~((511L << 46) | (65535L << 26) | 6)) == 0);
            }
        }

        var cached = mesh(1, 1, 2, true);
        int upper = geometry.uploadSection(cached.clone());
        cached.free();
        check(overlay.byteSize() == 96);
        id = geometry.uploadReplaceSection(id, mesh(1, 1, 0, false));
        check(overlay.byteSize() == 96);
        geometry.removeSection(upper);
        check(overlay.byteSize() == 0);
        id = geometry.uploadReplaceSection(id, mesh(0, 1, 0, true));
        check(overlay.byteSize() == 0);
        geometry.removeSection(id);

        var reader = new FutureTask<>(() -> {
            ByteBuffer dst = ByteBuffer.allocate(96 * 1024);
            for (int i = 0; i < 2500; i++) {
                dst.clear();
                int instances = overlay.writeTo(0, 0, 0, bytes -> dst.limit(bytes));
                check(instances * 24 == dst.position() && instances % 4 == 0);
            }
            return null;
        });
        Thread.ofPlatform().start(reader);
        for (int pass = 0; pass < 20; pass++) {
            int[] ids = new int[pass % 2 == 0 ? 64 : 1024];
            for (int i = 0; i < ids.length; i++) ids[i] = geometry.uploadSection(mesh(2, i, 0, true));
            check(overlay.byteSize() == ids.length * 96);
            for (int i : ids) geometry.removeSection(i);
            check(geometry.getGeometryUsedBytes() == 0 && overlay.byteSize() == 0);
        }
        reader.get();
        check(initial == MemoryBuffer.getTotalSize());
        for (int i = 0; i < FlatWaterQuads.MAX_COLUMNS; i++) {
            check(overlay.retain(WorldEngine.getWorldSectionId(1, i, 0, 0)));
        }
        check(!overlay.retain(WorldEngine.getWorldSectionId(1, -1, 0, 0)));
        check(overlay.byteSize() == FlatWaterQuads.MAX_BYTES);
        check(overlay.writeTo(0, 0, 0, ByteBuffer::allocate) == 200_000);
        var anotherWorld = new FlatWaterQuads();
        check(anotherWorld.byteSize() == 0);
        overlay.clear();
        check(overlay.writeTo(0, 0, 0, bytes -> { throw new AssertionError("empty upload"); }) == 0);
        System.out.println("20 distance cycles, concurrent snapshots, cap = " + FlatWaterQuads.MAX_BYTES
                + ", shutdown = " + overlay.byteSize() + ", native geometry delta = " + (MemoryBuffer.getTotalSize() - initial));
    }
}
