package me.cortex.voxy.common;

/**
 * Resolve the 26.3 comparisons consistently on both sides of the client/server split.
 * Individual switches override the group. Read once, before creating a world or renderer.
 * The lighting choice affects only newly generated reductions, never existing cache entries.
 */
public final class RenderingPolicy {
    private RenderingPolicy() {}

    private static final boolean UPSTREAM = Boolean.getBoolean("voxy.upstreamRendering");
    private static final String DEFAULT = Boolean.toString(UPSTREAM);
    private static final boolean MIP_LIGHT = Boolean.parseBoolean(System.getProperty("voxy.upstreamMipLight", DEFAULT));
    private static final boolean CUTOUT = Boolean.parseBoolean(System.getProperty("voxy.upstreamCutout", DEFAULT));
    private static final boolean AO = Boolean.parseBoolean(System.getProperty("voxy.upstreamAO", DEFAULT));
    private static final boolean FOG = Boolean.parseBoolean(System.getProperty("voxy.debugFogUnstretched", DEFAULT));

    public static boolean upstreamFluidFaces() { return UPSTREAM; }
    public static boolean upstreamMipLight() { return MIP_LIGHT; }
    public static boolean upstreamCutout() { return CUTOUT; }
    public static boolean upstreamAmbientOcclusion() { return AO; }
    public static boolean unstretchedFog() { return FOG; }
}
