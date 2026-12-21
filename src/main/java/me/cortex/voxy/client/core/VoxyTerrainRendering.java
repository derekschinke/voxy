package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.backend.VoxyGraphicsBackend;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.MinecraftVkHostAdapter;
import me.cortex.voxy.client.core.vk.render.VkIrisTerrain;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

/**
 * Keeps the world camera until Minecraft or Iris finishes drawing the scene.
 */
public final class VoxyTerrainRendering {
    private static ChunkRenderMatrices matrices;
    private static CameraTransform camera;
    private static boolean opaqueAttempted;

    private static boolean waitForIris;

    // Count each recording point separately to detect duplicate frames.
    private static final int REPORT_EVERY = 600;
    private static long images;
    private static long recordedAtCutout;
    private static long recordedAtPass;
    private static long recordedAfterIris;
    private static long recordedBeforeDeferred;
    private static long frames;
    private static long skipped;
    private static long passOpenAtHook;
    private static boolean callerLogged;

    /** Called once by {@code VkRenderCore.renderFrame}: counts every frame Voxy records. */
    public static void onFrameRecorded() {
        frames++;
        if (!callerLogged) {
            callerLogged = true;
            var trace = new Throwable().getStackTrace();
            var sb = new StringBuilder("first Voxy frame recorded by:");
            for (int i = 1; i < Math.min(trace.length, 9); i++) {
                sb.append("\n    ").append(trace[i]);
            }
            System.out.println("[Voxy] " + sb);
        }
    }

    public static void capture(ChunkRenderMatrices matrices, double x, double y, double z) {
        waitForIris = IrisUtil.irisPipelineActive();
        VoxyTerrainRendering.matrices = matrices;
        camera = new CameraTransform(x, y, z);
        opaqueAttempted = false;
        images++;
        if (images == 1) {
            //Proves the counter starts from zero on every launch: the fields are static and
            //a new JVM always begins at 0, this line is the receipt in the log.
            System.out.println("[Voxy] Voxy frames: counter started at 0 images, 0 frames rendered");
        }
        if (images % REPORT_EVERY == 0) {
            report();
        }
    }

    public static boolean needsSeparateTerrainPass() {
        // Iris owns transparency until it finishes the scene. Splitting its pass
        // would draw water into Minecraft's target instead of the pack's target.
        return matrices != null && !waitForIris && !IrisUtil.irisShadowActive()
                && VoxyGraphicsBackend.usesNativeVulkanRenderer();
    }

    /**
     * Records the frame from the end of the CUTOUT layer, but only if Minecraft's main pass is
     * closed there. With Sodium 0.9.4 it is still open, so this defers every frame.
     */
    public static void renderOpaqueFromCutout() {
        if (!waitForIris) renderOpaque(true, null);
    }

    public static void beforeDeferred(VkIrisTerrain.Targets targets) {
        if (waitForIris) renderOpaque(false, targets);
    }

    public static void finishTerrainPass() {
        if (!waitForIris) finishFrame();
    }

    public static void finishIrisPass() {
        if (waitForIris) finishFrame();
    }

    private static void finishFrame() {
        try {
            renderOpaque(false, null);
        } finally {
            matrices = null;
            camera = null;
            opaqueAttempted = false;
            waitForIris = false;
        }
    }

    private static void renderOpaque(boolean fromCutout, @Nullable VkIrisTerrain.Targets targets) {
        if (matrices == null || opaqueAttempted || IrisUtil.irisShadowActive()) return;
        if (!VoxyGraphicsBackend.usesNativeVulkanRenderer()) return;
        var adapter = adapter();
        if (adapter == null) return;
        //Only take the frame when the pass is really closed: recording our own passes inside
        //Minecraft's open pass gave a black sea. The attempt must NOT mark the frame as done,
        //or the later hook finds nothing left to record and no frame is drawn at all.
        if (adapter.minecraftRenderPassOpen()) {
            passOpenAtHook++;
            return;
        }
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (renderer != null && renderer.vkCore != null) {
            var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            long before = frames;
            if (targets != null) {
                if (!renderer.vkCore.prepareIris(targets, target)) return;
                renderer.vkCore.renderBeforeDeferred(target, adapter, matrices, camera.x, camera.y, camera.z, targets);
            } else {
                renderer.vkCore.renderFrame(target, adapter, matrices, camera.x, camera.y, camera.z);
            }
            // Never retry a timed-out GPU submission in a second hook on this image.
            opaqueAttempted = true;
            if (frames == before) {
                skipped++;
                return;
            }
            if (targets != null) {
                recordedBeforeDeferred++;
                return;
            }
            if (waitForIris) {
                recordedAfterIris++;
            } else if (fromCutout) {
                recordedAtCutout++;
            } else {
                recordedAtPass++;
            }
        }
    }

    static boolean consistent(long images, long frames, long recorded, long skipped) {
        return skipped == 0 && (frames == images || frames == images - 1) && recorded == frames;
    }

    private static void report() {
        long recorded = recordedAtCutout + recordedAtPass + recordedAfterIris + recordedBeforeDeferred;
        //The first image can run before the render core exists, so it may have no frame.
        String verdict = consistent(images, frames, recorded, skipped)
                ? "one frame per image (atCutout=" + recordedAtCutout + ")"
                : "NOT one frame per image";
        System.out.println("[Voxy] Voxy frames: images=" + images
                + " rendered=" + frames
                + " recorded=" + recorded
                + " atCutout=" + recordedAtCutout
                + " atPass=" + recordedAtPass
                + " afterIris=" + recordedAfterIris
                + " beforeDeferred=" + recordedBeforeDeferred
                + " passOpenAtHook=" + passOpenAtHook
                + " skipped=" + skipped
                + " -> " + verdict);
    }

    @Nullable
    private static MinecraftVkHostAdapter adapter() {
        return MinecraftVkHost.get() instanceof MinecraftVkHostAdapter adapter ? adapter : null;
    }

    private VoxyTerrainRendering() {}
}
