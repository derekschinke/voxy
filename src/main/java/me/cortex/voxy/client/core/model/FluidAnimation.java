package me.cortex.voxy.client.core.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.serialization.JsonOps;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationFrame;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.jetbrains.annotations.Nullable;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One animated block sprite (water, lava) read from its own files, so the baked
 * LOD texture can show the frame the near water shows.
 *
 * <p>Minecraft keeps only the current frame of an animated sprite in the block
 * atlas, and Voxy bakes that atlas once. The sprite sheet and its {@code .mcmeta}
 * are small, so they are read here instead: the frame list with its per-frame
 * times, and the frame pixels. The frame for a tick is found the way vanilla
 * does it, one step per client tick, so the LOD water animates at the same speed
 * as the water next to it.
 *
 * <p>The atlas rectangle of the sprite comes from its UV mapping, so the frame
 * can be written straight into Voxy's CPU copy of the atlas before the model is
 * baked again.
 *
 * <p>An animation belongs to the atlas it was loaded for: its atlas rectangle and
 * its uploaded frame are only right for that atlas copy. ModelFactory keeps one per
 * sprite and starts afresh with every new factory, which a resource reload (F3+T or a
 * pack change) creates.
 */
public final class FluidAnimation {
    private final Identifier sprite;
    //The whole sprite sheet in the byte order of the atlas copy: one int per texel,
    //ABGR, red in the low byte (see writeFrame).
    private final int[] sheetABGR;
    private final int sheetWidth;
    private final int frameWidth;
    private final int frameHeight;
    private final int columns;
    private final int[] frames;
    private final int[] times;
    private final long loopTicks;

    //Atlas rectangle of the sprite content, in texels of the block atlas.
    private final int atlasX;
    private final int atlasY;
    private final int atlasWidth;
    private final int atlasHeight;

    private int uploadedFrame = -1;

    private FluidAnimation(Identifier sprite, int[] sheetABGR, int sheetWidth, int frameWidth, int frameHeight,
                           int[] frames, int[] times, int atlasX, int atlasY, int atlasWidth, int atlasHeight) {
        this.sprite = sprite;
        this.sheetABGR = sheetABGR;
        this.sheetWidth = sheetWidth;
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
        this.columns = sheetWidth / frameWidth;
        this.frames = frames;
        this.times = times;
        this.atlasX = atlasX;
        this.atlasY = atlasY;
        this.atlasWidth = atlasWidth;
        this.atlasHeight = atlasHeight;
        long loop = 0;
        for (int time : times) loop += time;
        this.loopTicks = Math.max(1, loop);
    }

    /**
     * Reads the animation of this sprite from its own files, or returns null when it
     * is a single static frame or cannot be read. {@code atlasWidth}/{@code atlasHeight}
     * are the texel size of the block atlas this sprite is stitched into.
     */
    public static @Nullable FluidAnimation load(TextureAtlasSprite sprite, int atlasWidth, int atlasHeight) {
        Identifier id = sprite.contents().name();
        Identifier file = Identifier.fromNamespaceAndPath(id.getNamespace(), "textures/" + id.getPath() + ".png");
        Identifier meta = Identifier.fromNamespaceAndPath(id.getNamespace(), "textures/" + id.getPath() + ".png.mcmeta");
        try {
            var resources = Minecraft.getInstance().getResourceManager();
            Optional<Resource> resource = resources.getResource(file);
            if (resource.isEmpty()) return null;

            try (var in = resource.get().open();
                 NativeImage image = NativeImage.read(in)) {
                Optional<AnimationMetadataSection> animation = readMetadata(resources, meta);
                if (animation.isEmpty()) {
                    Logger.warn("Animated texture " + id + " has no animation metadata, the LOD copy stays on one frame");
                    return null;
                }
                int x = Math.round(sprite.getU0() * atlasWidth);
                int y = Math.round(sprite.getV0() * atlasHeight);
                // The CPU atlas and source sheet both use little-endian RGBA bytes.
                return fromSheet(id, animation.get(), image.getPixelsABGR(), image.getWidth(), image.getHeight(),
                        sprite.contents().width(), sprite.contents().height(), x, y, atlasWidth, atlasHeight);
            }
        } catch (Exception e) {
            Logger.warn("Could not read the animation of " + id + ", the LOD copy stays on one frame", e);
            return null;
        }
    }

    static @Nullable FluidAnimation fromSheet(Identifier id, AnimationMetadataSection section, int[] pixels,
                                               int sheetWidth, int sheetHeight, int spriteWidth, int spriteHeight,
                                               int x, int y, int atlasWidth, int atlasHeight) {
        // Width-only or height-only metadata uses the full other dimension of the sheet.
        var size = section.calculateFrameSize(sheetWidth, sheetHeight);
        int frameWidth = size.width(), frameHeight = size.height();
        if (frameWidth <= 0 || frameHeight <= 0 || sheetWidth % frameWidth != 0 || sheetHeight % frameHeight != 0
                || frameWidth != spriteWidth || frameHeight != spriteHeight || x < 0 || y < 0
                || x > atlasWidth - frameWidth || y > atlasHeight - frameHeight) {
            Logger.warn("Animated texture " + id + " does not match its atlas rectangle, the LOD copy stays on one frame");
            return null;
        }
        int[] frames;
        int[] times;
        int count = (sheetWidth / frameWidth) * (sheetHeight / frameHeight);
        List<AnimationFrame> list = section.frames().orElse(null);
        if (list == null || list.isEmpty()) {
            //No frame list: every frame of the sheet once, in order.
            frames = new int[count];
            times = new int[count];
            for (int i = 0; i < count; i++) {
                frames[i] = i;
                times[i] = section.defaultFrameTime();
            }
        } else {
            List<AnimationFrame> valid = new ArrayList<>(list.size());
            for (AnimationFrame frame : list) {
                if (frame.index() >= 0 && frame.index() < count) valid.add(frame);
            }
            if (valid.size() <= 1) return null;
            frames = new int[valid.size()];
            times = new int[valid.size()];
            for (int i = 0; i < valid.size(); i++) {
                frames[i] = valid.get(i).index();
                times[i] = Math.max(1, valid.get(i).timeOr(section.defaultFrameTime()));
            }
        }
        if (frames.length <= 1) return null;

        return new FluidAnimation(id, pixels, sheetWidth, frameWidth, frameHeight, frames, times, x, y,
                atlasWidth, atlasHeight);
    }

    private static Optional<AnimationMetadataSection> readMetadata(net.minecraft.server.packs.resources.ResourceManager resources, Identifier meta) {
        Optional<Resource> resource = resources.getResource(meta);
        if (resource.isEmpty()) return Optional.empty();
        try (var in = resource.get().open();
             var reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
            JsonObject animation = json.has("animation") ? json.getAsJsonObject("animation") : json;
            return AnimationMetadataSection.CODEC.parse(JsonOps.INSTANCE, animation).result();
        } catch (Exception e) {
            Logger.warn("Could not parse " + meta + ": " + e.getMessage());
            return Optional.empty();
        }
    }

    /** The frame of the sheet that vanilla draws on this client tick. */
    public int frameAt(long tick) {
        long t = Math.floorMod(tick, this.loopTicks);
        for (int i = 0; i < this.times.length; i++) {
            if (t < this.times[i]) return this.frames[i];
            t -= this.times[i];
        }
        return this.frames[0];
    }

    public Identifier sprite() {
        return this.sprite;
    }

    /** Frame this animation last had baked into the model textures, -1 for none. */
    public int uploadedFrame() {
        return this.uploadedFrame;
    }

    public void setUploadedFrame(int frame) {
        this.uploadedFrame = frame;
    }

    /** Copies one frame of the sheet into a CPU copy of the block atlas, which holds ABGR ints. */
    public void writeFrame(int frame, int[] atlas) {
        if (atlas.length != this.atlasWidth * this.atlasHeight) {
            throw new IllegalArgumentException("Atlas is " + atlas.length + " texels, expected " + this.atlasWidth * this.atlasHeight);
        }
        int fx = (frame % this.columns) * this.frameWidth;
        int fy = (frame / this.columns) * this.frameHeight;
        for (int y = 0; y < this.frameHeight; y++) {
            int dst = (this.atlasY + y) * this.atlasWidth + this.atlasX;
            int src = (fy + y) * this.sheetWidth + fx;
            //The atlas copy is read from RGBA8 bytes as little-endian ints (VkAtlasTextureReader),
            //so each int is ABGR, as the sheet was stored in load().
            System.arraycopy(this.sheetABGR, src, atlas, dst, this.frameWidth);
        }
    }
}
