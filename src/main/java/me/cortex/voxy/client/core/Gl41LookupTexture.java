package me.cortex.voxy.client.core;

import static org.lwjgl.opengl.GL41C.*;

/**
 * Render-thread integer lookup table. Apple's GL 4.1 driver can crash while
 * reallocating GL_TEXTURE_BUFFER storage. Use ordinary level-zero 2D images
 * for both vertex tables. One index is one texel, independent of its format.
 */
final class Gl41LookupTexture implements AutoCloseable {
    static final int WIDTH = 1024;
    static final int MAX_TEXELS = WIDTH * WIDTH;
    static final int RESERVED_UNITS = Gl41HiZ.ENABLED ? 3 : 2;
    private final int fromEnd, components, format, internalFormat;
    private int texture, unit, previousTexture, previousSampler, rows;
    private boolean bound;

    Gl41LookupTexture(int fromEnd, boolean rgba) {
        this.fromEnd = fromEnd;
        components = rgba ? 4 : 1;
        format = rgba ? GL_RGBA_INTEGER : GL_RED_INTEGER;
        internalFormat = rgba ? GL_RGBA32UI : GL_R32UI;
    }

    int unit() { return unit; }
    int capacityWords() { return rows * WIDTH * components; }

    // Partial updates start on a row boundary. Reallocation requires the full prefix.
    void bind(int firstWord, int[] words) {
        if (bound) throw new IllegalStateException("Vertex table already bound");
        if (texture == 0) {
            if (glGetInteger(GL_MAX_TEXTURE_SIZE) < WIDTH)
                throw new IllegalStateException("GL 4.1 vertex lookup needs 1024-wide textures");
            unit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - fromEnd;
            texture = glGenTextures();
            if (texture == 0) throw new IllegalStateException("Could not allocate vertex lookup texture");
        }
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        try {
            previousTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
            previousSampler = glGetInteger(GL_SAMPLER_BINDING);
            bound = true;
            glBindSampler(unit, 0);
            glBindTexture(GL_TEXTURE_2D, texture);
            if (rows == 0) {
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
            }
            if (words != null || rows == 0) upload(firstWord, words);
        } catch (RuntimeException | Error failure) {
            restore();
            throw failure;
        } finally {
            glActiveTexture(active);
        }
    }

    private void upload(int firstWord, int[] words) {
        int length = words == null ? 0 : words.length;
        int stride = WIDTH * components;
        if (firstWord < 0 || firstWord % stride != 0 || length % components != 0 ||
                firstWord > MAX_TEXELS * components - length)
            throw new IllegalArgumentException("Invalid vertex table extent");
        int y = firstWord / stride;
        int required = Math.max(1, y + Math.ceilDiv(length, stride));
        if (required > rows && firstWord != 0) throw new IllegalArgumentException("Missing table prefix");

        // Sodium and Iris may leave a PBO, offsets or byte swapping active. Client
        // array uploads and the null pointer in glTexImage2D both need a zero PBO.
        int pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
        int rowLength = glGetInteger(GL_UNPACK_ROW_LENGTH);
        int pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
        int skipRows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        int swap = glGetInteger(GL_UNPACK_SWAP_BYTES);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, Integer.BYTES);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, WIDTH);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_FALSE);
            if (required > rows) {
                int next = Integer.highestOneBit(required * 2 - 1);
                glTexImage2D(GL_TEXTURE_2D, 0, internalFormat, WIDTH, next, 0, format, GL_UNSIGNED_INT, 0L);
                if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) != next)
                    throw new IllegalStateException("Vertex lookup texture allocation failed");
                rows = next;
            }
            int fullRows = length / stride;
            if (fullRows != 0)
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, y, WIDTH, fullRows, format, GL_UNSIGNED_INT, words);
            int tail = length % stride / components;
            if (tail != 0) {
                glPixelStorei(GL_UNPACK_SKIP_ROWS, fullRows);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, y + fullRows, tail, 1, format, GL_UNSIGNED_INT, words);
            }
        } finally {
            glPixelStorei(GL_UNPACK_SWAP_BYTES, swap);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, skipRows);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, pixels);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, rowLength);
            glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
        }
    }

    private void restore() {
        if (bound) {
            glBindTexture(GL_TEXTURE_2D, previousTexture);
            glBindSampler(unit, previousSampler);
            bound = false;
        }
    }

    void unbind() {
        if (!bound) return;
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + unit);
        try {
            restore();
        } finally {
            glActiveTexture(active);
        }
    }

    @Override
    public void close() {
        unbind();
        if (texture != 0) glDeleteTextures(texture);
        texture = rows = 0;
    }
}
