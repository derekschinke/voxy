package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;

import java.util.Arrays;
import java.util.function.IntUnaryOperator;

import static org.lwjgl.opengl.GL41C.*;

/**
 * One RGBA32UI header per model surface plus two texels for a baked quad.
 * The worker appends immutable entries. The render thread uploads the new range
 * before drawing a batch, leaving the per-instance record at five words.
 */
final class Gl41ModelTable implements AutoCloseable {
    private static final int MAX_TEXELS = 1 << 20; // 16 MiB per side
    private final IntArrayList words = new IntArrayList();
    private final int limit;
    private boolean exhausted;
    private int buffer, texture, allocated, uploaded;
    private int unit, previous;
    private IntUnaryOperator materials = id -> 0;

    Gl41ModelTable(int deviceLimit) {
        limit = Math.min(MAX_TEXELS, deviceLimit);
    }

    // Iris can replace its material map without replacing the world or its meshes.
    // Rewrite only headers. Newly queued models see the same mapping under this lock.
    synchronized void remap(IntUnaryOperator next) {
        for (int i = 0; i < words.size(); i += (words.getInt(i + 2) & 2) != 0 ? 12 : 4) {
            words.set(i + 1, next.applyAsInt(words.getInt(i)));
        }
        materials = next;
        uploaded = 0;
    }

    synchronized int append(int model, boolean translucent, BakedQuad quad) {
        int slot = words.size() / 4;
        if (slot + (quad == null ? 1 : 3) > limit) {
            if (!exhausted) {
                exhausted = true;
                Logger.warn("Voxy GL 4.1 model table reached " + limit
                        + " texels. Further surfaces use their sprite without custom shape or Iris material.");
            }
            return Integer.MIN_VALUE | (translucent ? 1 << 30 : 0) | (model & 0x3fffffff);
        }
        int material = materials.applyAsInt(model);
        words.add(model);
        words.add(material);
        words.add((translucent ? 1 : 0) | (quad == null ? 0 : 2));
        words.add(0);
        if (quad != null) {
            // Baked quads walk the perimeter. A triangle strip swaps the last two vertices.
            for (int i = 0; i < 4; i++) {
                var p = quad.position(i ^ (i >> 1));
                words.add(component(p.x()) | (component(p.y()) << 10) | (component(p.z()) << 20));
            }
            for (int i = 0; i < 4; i++) {
                long uv = quad.packedUV(i ^ (i >> 1));
                words.add(uv(UVPair.unpackU(uv), UVPair.unpackV(uv)));
            }
        }
        return slot;
    }

    static int uv(float u, float v) {
        return Math.clamp(Math.round(u * 65535f), 0, 65535) | (Math.clamp(Math.round(v * 65535f), 0, 65535) << 16);
    }

    // 1/256 of a block, covering Minecraft's extended model range [-1, 2].
    static int component(float value) {
        return Math.clamp(Math.round(value * 256f) + 256, 0, 1023);
    }

    synchronized int[] pendingWords() {
        if (uploaded == words.size()) return null;
        // Reallocate geometrically. A new store needs the complete prefix.
        return Arrays.copyOfRange(words.elements(), words.size() > allocated ? 0 : uploaded, words.size());
    }

    void bind() {
        if (texture == 0) {
            // Keep fragment sampler units available to the pack.
            unit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 1;
            texture = glGenTextures();
            buffer = glGenBuffers();
        }
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        previous = glGetInteger(GL_TEXTURE_BINDING_BUFFER);
        glBindTexture(GL_TEXTURE_BUFFER, texture);
        try {
            int[] delta = pendingWords();
            if (delta == null) return;
            int oldBuffer = glGetInteger(GL_TEXTURE_BUFFER);
            try {
                glBindBuffer(GL_TEXTURE_BUFFER, buffer);
                if (uploaded + delta.length > allocated) {
                    allocated = Math.min(limit * 4, Math.max(4096, Integer.highestOneBit(delta.length - 1) << 1));
                    glBufferData(GL_TEXTURE_BUFFER, (long) allocated * Integer.BYTES, GL_DYNAMIC_DRAW);
                    glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32UI, buffer);
                    uploaded = 0;
                }
                glBufferSubData(GL_TEXTURE_BUFFER, (long) uploaded * Integer.BYTES, delta);
                uploaded += delta.length;
            } finally {
                glBindBuffer(GL_TEXTURE_BUFFER, oldBuffer);
            }
        } catch (RuntimeException failure) {
            glBindTexture(GL_TEXTURE_BUFFER, previous);
            throw failure;
        } finally {
            glActiveTexture(active);
        }
    }

    int unit() { return unit; }
    long gpuBytes() { return (long) allocated * Integer.BYTES; }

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
        texture = buffer = allocated = uploaded = 0;
    }
}
