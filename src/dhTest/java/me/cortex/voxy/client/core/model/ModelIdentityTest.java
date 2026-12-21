package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

import static org.lwjgl.opengl.GL33C.*;

/** Feed identical face images to the real bakery's deduplication key. */
public final class ModelIdentityTest {
    private static ModelFactory.ModelEntry key(int material, int emission, int flags, int sides, int colour) {
        var faces = new ColourDepthTextureData[6];
        for (int i = 0; i < 6; i++) {
            faces[i] = new ColourDepthTextureData(new int[]{0xff000000 | i}, new int[]{1}, 1, 1);
        }
        var traits = new ModelFactory.Material(material, emission,
                (flags & 1) == 0 ? ChunkSectionLayer.SOLID : ChunkSectionLayer.TRANSLUCENT,
                (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0, (flags & 16) != 0,
                (flags & 32) != 0, (flags & 64) != 0, (flags & 128) != 0, (flags & 256) != 0,
                (flags & 512) != 0, sides, (flags & 1024) != 0, null, null,
                (flags & 2048) != 0 ? 0.1f : 0.5f, (flags & 4096) != 0 ? 0.25f : 0f);
        return new ModelFactory.ModelEntry(faces, -1, colour, traits);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    /** Run from Gl41OffscreenTest while a real Mesa context is current. */
    public static void checkTextureUnpack() {
        int buffer = glGenBuffers();
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 512);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 7);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 13);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 8);
            var state = ModelStore.UnpackState.begin();
            try {
                check(glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING) == 0);
                check(glGetInteger(GL_UNPACK_ROW_LENGTH) == 0);
                check(glGetInteger(GL_UNPACK_SKIP_PIXELS) == 0);
                check(glGetInteger(GL_UNPACK_SKIP_ROWS) == 0);
                check(glGetInteger(GL_UNPACK_ALIGNMENT) == 4);
            } finally {
                state.restore();
            }
            check(glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING) == buffer);
            check(glGetInteger(GL_UNPACK_ROW_LENGTH) == 512);
            check(glGetInteger(GL_UNPACK_SKIP_PIXELS) == 7);
            check(glGetInteger(GL_UNPACK_SKIP_ROWS) == 13);
            check(glGetInteger(GL_UNPACK_ALIGNMENT) == 8);
            check(glGetError() == GL_NO_ERROR);
            System.out.println("PASS model texture unpack buffer, row, pixel skip and alignment isolation");
        } finally {
            glDeleteBuffers(buffer);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        }
    }

    public static void main(String[] args) {
        ModelSamplingTest.main(args);
        var activity = new ModelBakerySubsystem.BakeActivity();
        check(!activity.pending(() -> false));
        activity.requestAnimation();
        check(activity.pending(() -> false));
        activity.begin();
        check(activity.pending(() -> false)); // dequeued but not yet published
        activity.end();
        check(activity.pending(() -> true)); // upload waiting on render thread
        check(activity.pending(() -> {
            activity.begin();
            activity.end();
            return false;
        }));
        check(!activity.pending(() -> false));
        int[] mappings = {-1};
        var inFlight = new IntOpenHashSet();
        check(ModelFactory.BlockBake.reserve(0, mappings, inFlight));
        check(!ModelFactory.BlockBake.reserve(0, mappings, inFlight));
        // Simulate a duplicate request reaching the lock just after completion.
        mappings[0] = 42;
        check(inFlight.remove(0));
        check(!ModelFactory.BlockBake.reserve(0, mappings, inFlight));
        check(inFlight.isEmpty());
        var map = new Object2IntOpenHashMap<ModelFactory.ModelEntry>();
        for (int flags = 0; flags < 8192; flags++) {
            map.put(key(0, 0, flags, 0, -1), flags);
        }
        check(map.size() == 8192);
        for (int flags = 0; flags < 8192; flags++) {
            check(map.containsKey(key(0, 0, flags, 0, -1)));
            check(map.getInt(key(0, 0, flags, 0, -1)) == flags);
        }
        check(!map.containsKey(key(42, 0, 0, 0, -1)));
        check(!map.containsKey(key(0, 15, 0, 0, -1)));
        check(!map.containsKey(key(0, 0, 0, 1, -1)));
        check(!map.containsKey(key(0, 0, 0, 0, 42)));
        IModelStore.checkColourCapacity(2048, 512);
        for (int n : new int[]{2049, Integer.MAX_VALUE}) {
            try {
                IModelStore.checkColourCapacity(n, 512);
                throw new AssertionError("Accepted oversized biome table");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("Model colour table"));
            }
        }
        System.out.println("PASS pending and completed bake deduplication, 8192 material variants, equal projections, distinct pack IDs, light, tint and culling, biome table bounds");
    }
}
