package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.rendering.bounding.IBoundStore;
import me.cortex.voxy.client.core.rendering.bounding.StreamedBoundStore;
import me.cortex.voxy.client.core.rendering.bounding.VisibleSectionSink;
import me.cortex.voxy.common.Logger;
import net.minecraft.core.SectionPos;

import static org.lwjgl.opengl.GL41C.*;

/**
 * Every 4.1 voxel is aligned to one 16³ Sodium section, even at the coarsest LOD.
 * Test its centre in the vertex shader so a partial list only removes geometry in
 * positively identified, built sections. Store one bit per section and batch unloads.
 */
final class Gl41Coverage implements VisibleSectionSink, AutoCloseable {
    private final LongOpenHashSet sections = new LongOpenHashSet();
    private final LongOpenHashSet removed = new LongOpenHashSet();
    private boolean changed, warned;
    private final Gl41LookupTexture lookup = new Gl41LookupTexture(2, false);
    private Grid grid = Grid.EMPTY;
    private float offsetX, offsetY, offsetZ;

    @Override
    public void reset() {
        removed.clear();
        sections.clear();
        changed = true;
    }

    @Override
    public void put(long section) {
        if (!StreamedBoundStore.CULL_COVERED) return;
        long position = IBoundStore.transformBeforeStore(section);
        // A reloaded section is newer than the pending removal of its old column.
        if (removed.contains(position >>> 20)) removeUnloadedSections();
        changed |= sections.add(position);
    }

    @Override
    public void removeColumn(int x, int z) {
        if (!sections.isEmpty()) removed.add(IBoundStore.transformBeforeStore(SectionPos.asLong(x, 0, z)) >>> 20);
    }

    record Grid(int x, int y, int z, int width, int height, int depth, int[] words) {
        static final Grid EMPTY = new Grid(0, 0, 0, 0, 0, 0, new int[1]);

        int bit(int sx, int sy, int sz) {
            return sx - x + width * (sz - z + depth * (sy - y));
        }
    }

    private void removeUnloadedSections() {
        changed |= sections.removeIf((long section) -> removed.contains(section >>> 20));
        removed.clear();
    }

    Grid snapshot(int texelLimit) {
        if (!removed.isEmpty()) removeUnloadedSections();
        if (sections.isEmpty()) return Grid.EMPTY;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var it = sections.iterator(); it.hasNext();) {
            long key = it.nextLong();
            int x = SectionPos.x(key), y = SectionPos.y(key), z = SectionPos.z(key);
            minX = Math.min(minX, x); minY = Math.min(minY, y); minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x); maxY = Math.max(maxY, y); maxZ = Math.max(maxZ, z);
        }
        int w = maxX - minX + 1, h = maxY - minY + 1, d = maxZ - minZ + 1;
        // Bound each axis before multiplication. Disconnected or teleporting cameras
        // must not turn a few visible positions into an unbounded allocation.
        int limit = Math.min(1 << 18, texelLimit);
        if (w > 4096 || h > 4096 || d > 4096 || (long) w * h * d > 32L * limit) {
            if (!warned) {
                Logger.warn("Voxy GL 4.1 coverage exceeds " + limit + " words. Using distance mask for this list.");
                warned = true;
            }
            return Grid.EMPTY;
        }
        var result = new Grid(minX, minY, minZ, w, h, d, new int[(w * h * d + 31) / 32]);
        for (var it = sections.iterator(); it.hasNext();) {
            long key = it.nextLong();
            int bit = result.bit(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
            result.words[bit >>> 5] |= 1 << (bit & 31);
        }
        return result;
    }

    void bind(double x, double y, double z, boolean enabled) {
        boolean update = changed || !removed.isEmpty() || lookup.capacityWords() == 0;
        if (update) {
            // snapshot consumes pending column removals. Keep the update dirty on failure.
            changed = true;
            grid = snapshot(Gl41LookupTexture.MAX_TEXELS);
        }
        lookup.bind(0, update ? grid.words : null);
        changed = false;
        this.enabled = enabled && grid.width > 0;
        offsetX = (float) (x - grid.x * 16.);
        offsetY = (float) (y - grid.y * 16.);
        offsetZ = (float) (z - grid.z * 16.);
    }

    private boolean enabled;
    boolean active() { return enabled; }

    void uniforms(int program) {
        glUniform1i(glGetUniformLocation(program, "vxCoverage"), lookup.unit());
        glUniform3f(glGetUniformLocation(program, "vxCoverageOffset"), offsetX, offsetY, offsetZ);
        glUniform3i(glGetUniformLocation(program, "vxCoverageSize"), enabled ? grid.width : 0, grid.height, grid.depth);
    }

    void unbind() { lookup.unbind(); }

    @Override
    public void close() {
        lookup.close();
        reset();
        grid = Grid.EMPTY;
        enabled = false;
    }
}
