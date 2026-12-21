package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.bounding.VisibleSectionSink;
import net.minecraft.core.SectionPos;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Independent point tests against the clip-space contract of the instanced terrain vertex program. */
final class Gl41TerrainClipTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void checkReload() {
        var cpu = new Gl41Coverage();
        var streamed = new StreamedBoundStore(size -> null);
        for (int i = 0; i < 2048; i++) {
            int x = i * 13 - 13312, z = 12288 - 12 * i;
            for (var sink : new VisibleSectionSink[]{cpu, streamed}) {
                sink.reset();
                sink.put(SectionPos.asLong(x, -2, z));
                sink.put(SectionPos.asLong(x, 4, z));
                sink.put(SectionPos.asLong(x + 1, 0, z));
                sink.removeColumn(x, z);
                sink.put(SectionPos.asLong(x, 1, z));
            }
            var grid = cpu.snapshot(1);
            check(grid.x() == x && grid.y() == 0 && grid.z() == z && grid.width() == 2 && grid.height() == 2
                    && grid.words()[0] == 6, "reloaded section vanished or stale CPU coverage survived");
            check(streamed.getCount() == 2, "reloaded streamed section lost or stale column survived");
        }
        System.out.println("PASS 2048 unload/reload sequences in CPU and streamed terrain masks");
    }

    static void verify() throws Exception {
        checkReload();
        var rng = new Random(0x4a11);
        int visible = 0, misses = 0, culled = 0;
        for (int i = 0; i < 50000; i++) {
            boolean shifted = (i & 1) != 0;
            int size = 32 << (i % 5);
            float fov = rng.nextFloat(.6f, 2.1f);
            var m = new Matrix4f().perspective(fov, 1.5f, 16, 48000, (i & 2) != 0);
            // Ordinary terrain uses the game's near plane rather than the pack's.
            float z = -rng.nextFloat(.125f, size * 5f);
            float nearEdge = -z / m.m00();
            float x = (i % 4 == 0 ? -size : 0) + rng.nextFloat(-2.2f, 2.2f) * nearEdge;
            float y = rng.nextFloat(-size, 0);
            float range = (i & 4) == 0 ? .003f : .35f;
            float sx = shifted ? rng.nextFloat(-range, range) : 0;
            float sy = shifted ? rng.nextFloat(-range, range) : 0;
            float pad = size == 32 ? 1.996f : 0;
            var legacy = new FrustumIntersection(m);
            var current = Gl41TerrainRenderer.clipPlanes(m, shifted);
            boolean draw = Gl41TerrainRenderer.drawSection(current, x, y, z, size, 0);
            if (!draw) culled++;
            boolean inside = false;
            for (int j = 0; j < 12; j++) {
                float ax = x + (j < 2 ? (j == 0 ? -1 : size + pad) : rng.nextFloat(-1, size + pad));
                float ay = y + rng.nextFloat(0, size), az = z + (j < 2 ? 0 : rng.nextFloat(0, size));
                if (size > 32 && ax < x) ax = x;
                var p = m.transform(new Vector4f(ax, ay, az, 1));
                if (p.w > (shifted ? 16f : .1f) && Math.abs(p.x + sx * p.w) < p.w && Math.abs(p.y + sy * p.w) < p.w) {
                    inside = true;
                    break;
                }
            }
            if (!inside) continue;
            visible++;
            if (!legacy.testAab(x, y, z, x + size, y + size, z + size)) misses++;
            check(draw, "false terrain cull at section " + i);
        }
        check(visible > 10000 && culled > 1000 && misses > 100, "weak visibility controls");
        System.out.println("PASS 50000 clip cases, " + visible + " visible controls, " + misses
                + " legacy false culls, zero new false culls, " + culled + " rejected boxes");

        long limit = 32L << 20;
        var budget = new Gl41MeshBudget(limit);
        var queue = new ArrayBlockingQueue<Long>(64);
        var worker = CompletableFuture.runAsync(() -> {
            try {
                for (int i = 0; i < 10000; i++) {
                    long bytes = i % 103 == 0 ? 2 * limit : (i % 11) * (limit / 16);
                    if (!budget.reserve(bytes, 500)) return;
                    queue.put(bytes);
                }
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
        });
        long last = 0;
        try {
            for (int i = 0; i < 10000; i++) {
                Long bytes = queue.poll(5, TimeUnit.SECONDS);
                check(bytes != null, "mesh queue stalled");
                budget.release(bytes);
                budget.uploaded(bytes, last);
                budget.deleted(last);
                last = bytes;
                if (i % 48 == 0) budget.nextFrame();
            }
            worker.get(5, TimeUnit.SECONDS);
        } finally {
            budget.stop();
        }
        budget.deleted(last);
        check(budget.report().contains("ready=0 ") && budget.report().contains("resident=0 ")
                && budget.report().contains("peakReady=" + (2 * limit) + " "), "unbalanced " + budget.report());
        System.out.println("PASS 10000 weighted mesh handoffs, " + budget.report());
    }
}
