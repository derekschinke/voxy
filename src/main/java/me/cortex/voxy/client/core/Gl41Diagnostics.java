package me.cortex.voxy.client.core;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.opengl.EXTDebugLabel;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.KHRDebug;

import java.util.Arrays;
import java.util.Collection;

final class Gl41Diagnostics {
    // Labels belong to the program. Leave the game's global callback and filters alone.
    static void name(int program, String label) {
        if (!TerrainDiagnostics.LABELS) return;
        var caps = GL.getCapabilities();
        if (caps.OpenGL43 || caps.GL_KHR_debug) {
            KHRDebug.glObjectLabel(KHRDebug.GL_PROGRAM, program, label);
        } else if (caps.GL_EXT_debug_label) {
            EXTDebugLabel.glLabelObjectEXT(EXTDebugLabel.GL_PROGRAM_OBJECT_EXT, program, label);
        } else {
            Logger.info("GL object labels unavailable, program " + program + " = " + label);
        }
    }

    static void startup() {
        if (TerrainDiagnostics.PRINTF) {
            Logger.warn("voxy.enableShaderDebugPrintf unavailable on the OpenGL 4.1 CPU terrain path"
                    + " (no shader storage). Use voxy.hierarchicalShaderDebug for CPU traversal counts.");
        }
    }

    static void hierarchy(Collection<Long> selected, Collection<Long> active, int refined, int pending, int draws) {
        if (!TerrainDiagnostics.HIERARCHY) return;
        Logger.info("GL 4.1 hierarchy L0-L" + WorldEngine.MAX_LOD_LAYER + " selected=" + counts(selected)
                + " active=" + counts(active) + " refined=" + refined + " pending=" + pending + " draws=" + draws);
    }

    private static String counts(Collection<Long> keys) {
        int[] counts = new int[WorldEngine.MAX_LOD_LAYER + 1];
        for (long key : keys) counts[WorldEngine.getLevel(key)]++;
        return Arrays.toString(counts);
    }

    private Gl41Diagnostics() {}
}
