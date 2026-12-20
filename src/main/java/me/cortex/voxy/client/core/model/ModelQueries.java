package me.cortex.voxy.client.core.model;

public abstract class ModelQueries {
    static final long CUTOUT_LEAVES = 1L << 63;
    private static final long CULLS_SAME = 1L << (48 + 5);

    public static long withLeafLayers(long metadata) {
        return isCutoutLeaf(metadata) ? metadata & ~CULLS_SAME : metadata;
    }

    public static boolean isCutoutLeaf(long metadata) {
        return (metadata & CUTOUT_LEAVES) != 0;
    }

    public static boolean faceExists(long metadata, int face) {
        return ((metadata>>(8*face))&0xFF)!=0xFF;
    }

    public static boolean faceCanBeOccluded(long metadata, int face) {
        return ((metadata>>(8*face))&0b100)==0b100;
    }

    public static boolean faceOccludes(long metadata, int face) {
        return faceExists(metadata, face) && ((metadata>>(8*face))&0b1)==0b1;
    }

    public static boolean faceUsesSelfLighting(long metadata, int face) {
        return ((metadata>>(8*face))&0b1000) != 0;
    }

    //Sodium draws some of the face's quads even next to an equal block: the glass sheet that a connected pane shows to
    // its neighbour, or the top and bottom edges of stacked panes and iron bars that connect on all four sides (see
    // ModelFactory.processModelResult)
    public static boolean faceShowsNextToEqualBlock(long metadata, int face) {
        return faceExists(metadata, face) && ((metadata>>(8*face))&0b10000) != 0;
    }

    public static boolean isDoubleSided(long metadata) {
        return ((metadata>>(8*6))&4) != 0;
    }

    public static long _isDoubleSided(long metadata) {
        return ((metadata>>(8*6+2))&1L);
    }

    public static boolean isTranslucent(long metadata) {
        return ((metadata>>(8*6))&2) != 0;
    }

    public static long _isTranslucent(long metadata) {
        return ((metadata>>(8*6+1))&1L);
    }

    public static boolean containsFluid(long metadata) {
        return ((metadata>>(8*6))&8) != 0;
    }

    public static long _containsFluid(long metadata) {
        return ((metadata>>(8*6+3))&1L);
    }

    public static boolean isFluid(long metadata) {
        return ((metadata>>(8*6))&16) != 0;
    }

    public static long _isFluid(long metadata) {
        return ((metadata>>(8*6+4))&1L);
    }

    public static boolean isBiomeColoured(long metadata) {
        return ((metadata>>(8*6))&1L) != 0;
    }

    public static long _isBiomeColoured(long metadata) {
        return ((metadata>>(8*6))&1L);
    }

    public static long _notIsBiomeColoured(long metadata) {
        return (((~metadata)>>(8*6))&1L);
    }

    //NOTE: this might need to be moved to per face
    public static boolean cullsSame(long metadata) {
        return (metadata & CULLS_SAME) != 0;
    }

    public static boolean isFullyOpaque(long metadata) {
        return ((metadata>>(8*6))&64) != 0;
    }

    public static long _isFullyOpaque(long metadata) {
        return ((metadata>>(8*6+6))&1L);
    }

    public static long lightEmission(long meta) {
        return (meta>>(8*6+7))&0xFL;
    }

    //With smooth lighting, Sodium darkens a face that looks into this block by the block's shade brightness (ice,
    // slime). Only blocks that are not fully opaque set it: a face that looks into an opaque block is culled
    public static long _darkensAdjacentFaces(long metadata) {
        return ((metadata>>(8*6+11))&1L);
    }

    //What BlockBehaviour.getShadeBrightness gives a block with a full collision shape (ice, slime, leaves, stone).
    // Smooth lighting darkens a face that looks into such a block by it (computeAdjacentBlockShade in
    // lod/quad_util.glsl); both renderers define ADJACENT_BLOCK_SHADE with it
    public static final float SHADE_BRIGHTNESS_OF_FULL_BLOCK = 0.2f;

    //The block's own shade brightness is below 1, whatever its opacity. Leaves have it, though Voxy draws them fully
    // opaque, so the faces behind their holes are darkened (RenderDataFactory.generateOpaqueFacesBehindHoles)
    public static long _hasShadeBrightnessBelowOne(long metadata) {
        return ((metadata>>(8*6+14))&1L);
    }

    //A fluid face that looks into this block shows the fluid overlay texture, and Sodium gives it no inward copy
    public static boolean showsFluidOverlay(long metadata) {
        return ((metadata>>(8*6+12))&1L) != 0;
    }

    //Voxy draws this block fully opaque, but loaded chunks leave some of its pixels see-through (leaves with Cutout Leaves on)
    public static boolean hasHolesDrawnOpaque(long metadata) {
        return ((metadata>>(8*6+13))&1L) != 0;
    }

    public static long _hasHolesDrawnOpaque(long metadata) {
        return ((metadata>>(8*6+13))&1L);
    }
}
