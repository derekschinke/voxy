package me.cortex.voxy.commonImpl;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public class WorldIdentifier {
    private static final ResourceKey<DimensionType> NULL_DIM_KEY = ResourceKey.create(Registries.DIMENSION_TYPE, Identifier.parse("voxy:null_dimension_id"));

    public final ResourceKey<Level> key;
    public final long biomeSeed;
    private final boolean seedless;
    public final ResourceKey<DimensionType> dimension;//Maybe?
    private final transient long hashCode;
    @Nullable transient WeakReference<WorldEngine> cachedEngineObject;

    /** Upstream 26.4 API. Existing three-argument callers retain their seeded cache identity. */
    public WorldIdentifier(@NotNull ResourceKey<Level> key, @Nullable ResourceKey<DimensionType> dimension) {
        this(key, 0L, dimension, true);
    }

    public WorldIdentifier(@NotNull ResourceKey<Level> key, long biomeSeed, @Nullable ResourceKey<DimensionType> dimension) {
        this(key, biomeSeed, dimension, false);
    }

    private WorldIdentifier(ResourceKey<Level> key, long biomeSeed, ResourceKey<DimensionType> dimension, boolean seedless) {
        if (key == null) {
            throw new IllegalStateException("Key cannot be null");
        }
        dimension = dimension==null?NULL_DIM_KEY:dimension;
        this.key = key;
        this.biomeSeed = biomeSeed;
        this.seedless = seedless;
        this.dimension = dimension;
        this.hashCode = mixStafford13(registryKeyHashCode(key)) ^ mixStafford13(registryKeyHashCode(dimension))
                ^ (seedless ? 0L : mixStafford13(biomeSeed));
    }

    @Override
    public int hashCode() {
        return (int) this.hashCode;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof WorldIdentifier other) {
            return other.hashCode == this.hashCode &&
                    other.seedless == this.seedless &&
                    other.biomeSeed == this.biomeSeed &&
                    equal(other.key, this.key) &&//other.key.equals(this.key) &&
                    equal(other.dimension, this.dimension)//other.dimension.equals(this.dimension)
                    ;
        }
        return false;
    }

    private static <T> boolean equal(ResourceKey<T> a, ResourceKey<T> b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.registry().equals(b.registry()) && a.identifier().equals(b.identifier());
    }

    //Quick access utility method to get or create a world object in the current instance
    public WorldEngine getOrCreateEngine() {
        return getOrCreateEngine(false);
    }

    public WorldEngine getOrCreateEngine(boolean allowNull) {
        var instance = VoxyCommon.getInstance();
        if (instance == null) {
            this.cachedEngineObject = null;
            return null;
        }
        var engine = instance.getOrCreate(this);
        // An in-flight callback may observe the instance just before shutdown detaches it.
        if (!allowNull && engine == null && instance.isRunning()) {
            throw new IllegalStateException("Engine null on creation");
        }
        return engine;
    }

    public WorldEngine getNullable() {
        var instance = VoxyCommon.getInstance();
        if (instance == null) {
            this.cachedEngineObject = null;
            return null;
        }
        return instance.getNullable(this);
    }

    public static WorldIdentifier of(Level level) {
        //Gets or makes an identifier for world
        if (level == null) {
            return null;
        }
        return ((IWorldGetIdentifier)level).voxy$getIdentifier();
    }

    //Common utility function to get or create a world engine
    public static WorldEngine ofEngine(Level level) {
        var id = of(level);
        if (id == null) {
            return null;
        }
        return id.getOrCreateEngine();
    }

    public static WorldEngine ofEngineNullable(Level level) {
        var id = of(level);
        if (id == null) {
            return null;
        }
        return id.getNullable();
    }

    public static long mixStafford13(long seed) {
        seed += 918759875987111L;
        seed = (seed ^ seed >>> 30) * -4658895280553007687L;
        seed = (seed ^ seed >>> 27) * -7723592293110705685L;
        return seed ^ seed >>> 31;
    }

    public long getLongHash() {
        return this.hashCode;
    }

    private static long registryKeyHashCode(ResourceKey<?> key) {
        var A = key.registry();
        var B = key.identifier();
        int a = A==null?0:A.hashCode();
        int b = B==null?0:B.hashCode();
        return (Integer.toUnsignedLong(a)<<32)|Integer.toUnsignedLong(b);
    }


    private static String bytesToHex(byte[] hash) {
        StringBuilder hexString = new StringBuilder(2 * hash.length);
        for (byte b : hash) {
            String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) {
                hexString.append('0');
            }
            hexString.append(hex);
        }
        return hexString.toString();
    }

    public String getWorldId() {
        return getWorldId(this);
    }

    public static String getWorldId(WorldIdentifier identifier) {
        return identifier.seedless ? identifier.dimensionPath() : identifier.getWorldId(null, null);
    }

    public String getDim() {
        return fileComponent(dimension.identifier());
    }

    public String getKey() {
        return fileComponent(key.identifier());
    }

    public String dimensionPath() {
        return getDim() + java.io.File.separator + getKey();
    }

    private static String fileComponent(Identifier id) {
        String name = id.toShortString().replace(':', '_').replace('/', '.').replace('\\', '.');
        // Dimension identifiers may originate from a remote server. Keep the component
        // local even when it contains a dot segment, a DOS device name or an empty path.
        if (name.isEmpty() || name.length() > 255 || name.endsWith(".")
                || name.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
            return "~" + java.util.UUID.nameUUIDFromBytes(id.toString().getBytes(StandardCharsets.UTF_8));
        }
        return name;
    }

    public String getWorldId(@Nullable String worldId, @Nullable Long legacyBiomeSeed) {
        // Preserve the existing seed + ResourceKey format when no world name was configured.
        String prefix = worldId != null && !worldId.isBlank()
                ? "world:" + worldId + ":"
                : Long.toString(legacyBiomeSeed == null ? biomeSeed : legacyBiomeSeed);
        String data = prefix + key;
        try {
            return bytesToHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (
                NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String toString() {
        return "WorldIdentifier[" + this.key.identifier() + ", " + (this.seedless ? "" : this.biomeSeed + ", ")
                + this.dimension.identifier() + ']';
    }

    public static class GsonAdapter extends TypeAdapter<WorldIdentifier> {
        public static final GsonAdapter INSTANCE = new GsonAdapter();

        private GsonAdapter(){}

        @Override
        public void write(JsonWriter writer, WorldIdentifier identifier) throws IOException {
            writer.beginObject();

            writer.name("key");
            writer.value(identifier.key.identifier().toString());

            if (!identifier.seedless) {
                writer.name("biomeSeed");
                writer.value(identifier.biomeSeed);
            }

            writer.name("dimension");
            writer.value(identifier.dimension.identifier().toString());

            writer.endObject();
        }


        private static final Gson GSON = new Gson();
        @Override
        public WorldIdentifier read(JsonReader reader) throws IOException {
            var obj = GSON.getAdapter(JsonElement.class).read(reader).getAsJsonObject();

            var sKey = obj.getAsJsonPrimitive("key").getAsString();
            var sDim = obj.getAsJsonPrimitive("dimension").getAsString();

            var key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(sKey));
            var dim = ResourceKey.create(Registries.DIMENSION_TYPE, Identifier.parse(sDim));
            return obj.has("biomeSeed") ? new WorldIdentifier(key, obj.getAsJsonPrimitive("biomeSeed").getAsLong(), dim)
                    : new WorldIdentifier(key, dim);
        }
    }
}
