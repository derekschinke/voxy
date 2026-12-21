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
    private int unit, previous, texture, buffer;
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
        if (StreamedBoundStore.CULL_COVERED) changed |= sections.add(IBoundStore.transformBeforeStore(section));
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

    Grid snapshot(int texelLimit) {
        if (!removed.isEmpty()) {
            sections.removeIf((long section) -> removed.contains(section >>> 20));
            removed.clear();
        }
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
        if (texture == 0) {
            unit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 2;
            texture = glGenTextures();
            buffer = glGenBuffers();
            changed = true;
        }
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        previous = glGetInteger(GL_TEXTURE_BINDING_BUFFER);
        glBindTexture(GL_TEXTURE_BUFFER, texture);
        try {
            if (changed || !removed.isEmpty()) {
                grid = snapshot(glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE));
                int oldBuffer = glGetInteger(GL_TEXTURE_BUFFER);
                try {
                    glBindBuffer(GL_TEXTURE_BUFFER, buffer);
                    glBufferData(GL_TEXTURE_BUFFER, grid.words, GL_STREAM_DRAW);
                    glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, buffer);
                    changed = false;
                } finally {
                    glBindBuffer(GL_TEXTURE_BUFFER, oldBuffer);
                }
            }
            this.enabled = enabled && grid.width > 0;
            offsetX = (float) (x - grid.x * 16.);
            offsetY = (float) (y - grid.y * 16.);
            offsetZ = (float) (z - grid.z * 16.);
        } catch (RuntimeException failure) {
            glBindTexture(GL_TEXTURE_BUFFER, previous);
            throw failure;
        } finally {
            glActiveTexture(active);
        }
    }

    private boolean enabled;
    boolean active() { return enabled; }

    void uniforms(int program) {
        glUniform1i(glGetUniformLocation(program, "vxCoverage"), unit);
        glUniform3f(glGetUniformLocation(program, "vxCoverageOffset"), offsetX, offsetY, offsetZ);
        glUniform3i(glGetUniformLocation(program, "vxCoverageSize"), enabled ? grid.width : 0, grid.height, grid.depth);
    }

    void unbind() {
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_BUFFER, previous);
        glActiveTexture(active);
    }

    @Override
    public void close() {
        if (texture != 0) glDeleteTextures(texture);
        if (buffer != 0) glDeleteBuffers(buffer);
        texture = buffer = 0;
        reset();
        grid = Grid.EMPTY;
        enabled = false;
    }
}
