package me.cortex.voxy.test;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.importers.DHImporter;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.storage.LevelResource;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only Fabric entry point. Never package it in the Voxy mod. */
public final class OverlappingImports implements ClientModInitializer {
    private final AtomicInteger visited = new AtomicInteger();
    private final int[] expected = {Integer.getInteger("voxy.testChunksA", 0), Integer.getInteger("voxy.testChunksB", 0)};
    private int round;
    private int waitTicks = 60;
    private int originalDistance;
    private float originalVoxyDistance;
    private long[][] previous;
    private long[][] firstResult;
    private volatile int written = -1;
    private volatile boolean changed;
    private long deadline;
    private DHImporter importer;

    @Override
    public void onInitializeClient() {
        if (expected[0] <= 0 || expected[1] <= 0 || !Boolean.getBoolean("voxy.verifyNodeManager")) {
            throw new IllegalArgumentException("Set voxy.testChunksA, voxy.testChunksB and voxy.verifyNodeManager=true");
        }
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft game) {
        if (round == 4 || game.level == null || game.player == null || game.gui.screen() != null) return;
        if (waitTicks > 0) {
            waitTicks--;
            return;
        }
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (renderer == null) throw new AssertionError("Voxy renderer is missing");
        if (importer == null) {
            start(game, renderer);
        } else if (written >= 0) {
            finish(game, renderer);
        } else if (System.nanoTime() > deadline) {
            throw new AssertionError("Import timed out in round " + round);
        } else if (!changed && visited.get() > 0) {
            if (!importer.isRunning()) throw new AssertionError("Import finished before the distance change");
            int distance = round % 2 == 0 ? 2 : 8;
            setDistance(game, renderer, distance, distance == 2 ? 1 : 16);
            System.out.println("[ImportTest] Round " + round + " changed distance to " + distance
                    + " chunks during import after visiting " + visited.get() + " chunks");
            changed = true;
        }
    }

    private void start(Minecraft game, VoxyRenderSystem renderer) {
        var server = game.getSingleplayerServer();
        Path testWorld = Path.of("saves", "voxy-import-test").toAbsolutePath().normalize();
        if (server == null || !server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().equals(testWorld)
                || VoxyConfig.CONFIG.ingestEnabled) {
            throw new AssertionError("Use a disposable voxy-import-test world with terrain capture disabled");
        }
        if (round == 0) {
            if (Boolean.getBoolean("voxy.testReload")) {
                var saved = readOrigin(renderer.getEngine(), game.level.getMinY(), game.level.getHeight());
                System.out.println("[ImportTest] Reloaded terrain hash " + Arrays.deepHashCode(saved));
                round = 4;
                return;
            }
            originalDistance = game.options.renderDistance().get();
            originalVoxyDistance = VoxyConfig.CONFIG.sectionRenderDistance;
        }
        var instance = VoxyCommon.getInstance();
        var file = new File(round % 2 == 0 ? "a.sqlite" : "b.sqlite");
        visited.set(0);
        written = -1;
        changed = false;
        deadline = System.nanoTime() + 120_000_000_000L;
        // Keep work queued until the client has changed both distances. Never block worker threads.
        importer = new DHImporter(file, renderer.getEngine(), game.level, instance.getServiceManager(),
                () -> (changed || visited.get() == 0 || System.nanoTime() > deadline)
                        && instance.savingServiceRateLimiter.getAsBoolean());
        importer.runImport((done, total) -> visited.accumulateAndGet(done, Math::max), count -> written = count);
    }

    private void finish(Minecraft game, VoxyRenderSystem renderer) {
        if (!changed || written != expected[round % 2]) {
            throw new AssertionError("Round " + round + " wrote " + written + " chunks, expected "
                    + expected[round % 2] + ", changed distance during import=" + changed);
        }
        var current = readOrigin(renderer.getEngine(), game.level.getMinY(), game.level.getHeight());
        if (Arrays.deepEquals(current, previous)) {
            throw new AssertionError("Alternating the imports did not change terrain at the origin");
        }
        // After B overwrites A twice, the same blocks, biomes and light must remain.
        if (round == 1) firstResult = current;
        if (round == 3 && !Arrays.deepEquals(firstResult, current)) {
            throw new AssertionError("The repeated import changed the final terrain");
        }
        previous = current;
        importer = null;
        waitTicks = 30;
        if (++round == 4) {
            setDistance(game, renderer, originalDistance, originalVoxyDistance);
            System.out.println("[ImportTest] Final terrain hash " + Arrays.deepHashCode(current));
            System.out.println("[ImportTest] PASS: four overlapping imports and four distance changes");
        }
    }

    private static long[][] readOrigin(WorldEngine engine, int minY, int height) {
        // The 64 by 64 DH section at the origin spans four Voxy sections per layer.
        long[][] data = new long[4 * ((height + 31) / 32)][];
        for (int i = 0; i < data.length; i++) {
            var section = engine.acquire(0, i & 1, (minY >> 5) + i / 4, (i >> 1) & 1);
            try {
                data[i] = section.copyData();
            } finally {
                section.release();
            }
        }
        return data;
    }

    private static void setDistance(Minecraft game, VoxyRenderSystem renderer, int chunks, float sections) {
        game.options.renderDistance().set(chunks);
        game.options.broadcastOptions();
        if (game.options.renderDistance().get() != chunks) throw new AssertionError("Render distance did not change");
        VoxyConfig.CONFIG.sectionRenderDistance = sections;
        renderer.setRenderDistance(sections);
    }
}
