package me.cortex.voxy.client.core;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import me.cortex.voxy.client.core.model.TextureUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL41C.*;

/** Opt-in RGB mips for static, congruent, opaque-base/cutout pairs.
 * The original quads still supply base-level coverage, tint and pack inputs. */
final class Gl41LayerAtlas {
    private static final int MAX_PIXELS = 2048 * 2048;
    private final int width, height;
    private final int[] pixels;
    private final Map<Long, Integer> pairs = new HashMap<>();

    Gl41LayerAtlas(int width, int height, int[] pixels) {
        this.width = width;
        this.height = height;
        this.pixels = pixels;
    }

    static Gl41LayerAtlas capture() {
        var atlas = Minecraft.getInstance().getTextureManager()
                .getTexture(Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png")).textureView();
        if (!(atlas instanceof GlTextureView view) || atlas.texture().getFormat() != GpuFormat.RGBA8_UNORM
                || view.mipLevels() < 4) return null;
        return read(view.glId(), view.getWidth(0), view.getHeight(0));
    }

    // Snapshot the live base level once on the render thread. Never access
    // GL, native sprite storage or the render context from the worker.
    static Gl41LayerAtlas read(int texture, int width, int height) {
        if (width < 16 || height < 16 || (long) width * height > MAX_PIXELS) return null;
        int[] rgba = new int[width * height];
        int previous = glGetInteger(GL_TEXTURE_BINDING_2D);
        int pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int row = glGetInteger(GL_PACK_ROW_LENGTH);
        int skipRows = glGetInteger(GL_PACK_SKIP_ROWS);
        int skipPixels = glGetInteger(GL_PACK_SKIP_PIXELS);
        int alignment = glGetInteger(GL_PACK_ALIGNMENT);
        try {
            glBindTexture(GL_TEXTURE_2D, texture);
            if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) != width
                    || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) != height) return null;
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 4);
            glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            return new Gl41LayerAtlas(width, height, rgba);
        } finally {
            glPixelStorei(GL_PACK_ALIGNMENT, alignment);
            glPixelStorei(GL_PACK_ROW_LENGTH, row);
            glPixelStorei(GL_PACK_SKIP_ROWS, skipRows);
            glPixelStorei(GL_PACK_SKIP_PIXELS, skipPixels);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
            glBindTexture(GL_TEXTURE_2D, previous);
        }
    }

    int pair(Gl41ModelTable table, int a, int b, BakedQuad base, BakedQuad overlay) {
        if (a < 0 || b < 0) return -1;
        long key = ((long) a << 32) | b;
        Integer existing = pairs.get(key);
        if (existing != null) return existing;
        if (pairs.size() >= 128) return -1;
        int[] mips = bake(base, overlay);
        int slot = mips == null ? -1 : table.appendPair(a, b, mips);
        pairs.put(key, slot);
        return slot;
    }

    private boolean eligible(TextureAtlasSprite sprite) {
        var s = sprite.contents();
        return !s.isAnimated() && s.width() == 16 && s.height() == 16
                && sprite.getU0() >= 0 && sprite.getV0() >= 0
                && Math.round(sprite.getU0() * width) + 16 <= width
                && Math.round(sprite.getV0() * height) + 16 <= height
                && Math.abs((sprite.getU1() - sprite.getU0()) * width - 16) < .001f
                && Math.abs((sprite.getV1() - sprite.getV0()) * height - 16) < .001f;
    }

    int[] bake(BakedQuad base, BakedQuad overlay) {
        var a = base.materialInfo().sprite();
        var b = overlay.materialInfo().sprite();
        if (!eligible(a) || !eligible(b)) return null;
        for (int i = 0; i < 4; i++) {
            float du = (UVPair.unpackU(base.packedUV(i)) - a.getU0()) - (UVPair.unpackU(overlay.packedUV(i)) - b.getU0());
            float dv = (UVPair.unpackV(base.packedUV(i)) - a.getV0()) - (UVPair.unpackV(overlay.packedUV(i)) - b.getV0());
            if (Math.abs(du * width) > .001f || Math.abs(dv * height) > .001f) return null;
        }
        return composite(pixels, width, Math.round(a.getU0() * width) + Math.round(a.getV0() * height) * width,
                Math.round(b.getU0() * width) + Math.round(b.getV0() * height) * width);
    }

    static int[] composite(int[] pixels, int stride, int base, int overlay) {
        int[] image = new int[256];
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            int k = y * stride + x;
            int a = pixels[k + base], b = pixels[k + overlay];
            if ((a >>> 24) != 255 || ((b >>> 24) != 0 && (b >>> 24) != 255)) return null;
            image[y * 16 + x] = (b >>> 24) == 0 ? a : b;
        }
        int[] mips = new int[84];
        int index = 0;
        for (int size = 16; size >= 4; size /= 2) {
            int out = 0;
            for (int y = 0; y < size; y += 2) for (int x = 0; x < size; x += 2) {
                int i = y * size + x;
                mips[index++] = image[out++] = TextureUtils.mipColours(false, image[i], image[i + size],
                        image[i + 1], image[i + size + 1]);
            }
        }
        return mips;
    }
}
