package me.cortex.voxy.client.core;

/** Read once, without loading the compute-GL renderer or allocating any GL objects. */
public final class TerrainDiagnostics {
    public static final boolean LABELS = Boolean.getBoolean("voxy.glDebug");
    public static final boolean HIERARCHY = Boolean.getBoolean("voxy.hierarchicalShaderDebug");
    public static final boolean PRINTF = Boolean.getBoolean("voxy.enableShaderDebugPrintf");

    private TerrainDiagnostics() {}
}
