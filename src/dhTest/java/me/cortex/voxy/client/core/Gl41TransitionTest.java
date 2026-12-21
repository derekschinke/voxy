package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static me.cortex.voxy.client.core.Gl41SectionEdges.*;

final class Gl41TransitionTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void verify() throws Exception {
        check(VoxyTerrainRendering.consistent(600,599,599,0), "open image");
        check(!VoxyTerrainRendering.consistent(600,599,599,1), "skipped submission reported as complete");
        check(!VoxyTerrainRendering.consistent(600,600,599,0), "missing hook");
        long[] blocks = new long[SIZE];
        // Hidden outer faces should be retained beside a step, never in a buried plane.
        Arrays.fill(blocks, Mapper.withBlock(0, 1));
        for (int side = 0; side < 6; side++) {
            for (int cell = 0; cell < 1024; cell++) {
                int center = sourceIndex(side ^ 1, cell);
                int other = neighbor(center, side);
                check(Gl41TerrainMesh.seamLight(blocks, center, side, other) < 0, "buried");
                int along = (side / 2 + 1) % 3;
                int open = offset(other, along, (cell & 31) != 31);
                blocks[open] = Mapper.airWithLight(13);
                check(Gl41TerrainMesh.seamLight(blocks, center, side, other) == open, "missing seam");
                blocks[open] = Mapper.withBlock(0, 1);
            }
        }
        for (int step = -16; step < 16; step++) {
            int x = step * 64 + 32, z = -step * 128 + 32;
            var keys = new Gl41TerrainRenderer.Selection(x, z, 8192, (step & 1) == 0 ? 32 : 128,
                    1 + (step & 7) * .5f, -2032, 2031).keys();
            var set = new LongOpenHashSet(keys);
            check(set.size() == keys.size(), "duplicate key in tall world");
            for (long k : keys) {
                int level = WorldEngine.getLevel(k);
                if (WorldEngine.getY(k) != 0) continue;
                int height = 32 << level;
                for (int bound : new int[]{-2032,2031})
                    check(set.contains(WorldEngine.getWorldSectionId(level, WorldEngine.getX(k),
                            Math.floorDiv(bound,height), WorldEngine.getZ(k))), "clipped vertical coverage");
                for (int face : new int[]{0,1,4,5}) {
                    long next = adjacent(k, face);
                    for (int shift = 2; shift + level <= 4; shift++)
                        check(!set.contains(WorldEngine.getWorldSectionId(level + shift, WorldEngine.getX(next) >> shift,
                                0, WorldEngine.getZ(next) >> shift)), "skipped detail level");
                }
            }
        }
        var budget = new Gl41MeshBudget(1024);
        check(budget.reserve(1024, 99), "initial reservation");
        var producer = CompletableFuture.supplyAsync(() -> {
            try { return budget.reserve(2048, 120); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        });
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (budget.largestResult() != 2048 && System.nanoTime() < end) Thread.yield();
        check(budget.largestResult() == 2048 && !producer.isDone() && budget.report().contains("ready=1024 "), "premature second reservation");
        budget.release(1024);
        check(producer.get(5, TimeUnit.SECONDS), "large section starved");
        budget.uploaded(100, 0);
        budget.uploaded(200, 100);
        budget.deleted(100);
        budget.nextFrame();
        budget.deleted(200);
        budget.release(2048);
        budget.stop();
        check(!budget.reserve(8, 8) && budget.report().contains("peakReplacementPair=300")
                && budget.report().contains("resident=0 "), "unbalanced retirement");
        System.out.println("PASS 6144 edge steps, 32 tall-world selections at 512 chunks and queue pressure");
    }
}
