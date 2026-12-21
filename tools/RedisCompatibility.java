import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.redis.RedisStorageBackend;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import redis.clients.jedis.Jedis;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;

/** The companion script starts and stops an isolated Redis instance for each check. */
public final class RedisCompatibility {
    private static final String HOST = "127.0.0.1";

    private static StorageBackend open(int port, String world) {
        String password = System.getenv("TEST_REDIS_PASSWORD");
        if (password != null) return new RedisStorageBackend(HOST, port, world + ":", "default", password);
        var config = new RedisStorageBackend.Config();
        config.host = HOST;
        config.port = port;
        config.prefix = ConfigBuildCtx.WORLD_IDENTIFIER + ":";
        return config.build(new ConfigBuildCtx().setProperty(ConfigBuildCtx.WORLD_IDENTIFIER, world));
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(args[0]);
        String prefix = "voxy-test-" + UUID.randomUUID();
        int count = 768;
        var payload = new MemoryBuffer(128).zero();
        var scratch = new MemoryBuffer(128);
        try {
            var keys = new HashSet<Long>();
            var first = open(port, prefix);
            try {
                for (int i = 0; i < count; i++) {
                    long key = WorldEngine.getWorldSectionId(i % 5, i - 400, (byte)i, 400 - i);
                    keys.add(key);
                    payload.asByteBuffer().putLong(0, key).putLong(120, ~key);
                    first.setSectionData(key, payload);
                }
                var value = ByteBuffer.wrap(new byte[]{1, 0, (byte)255, 0, 7}).position(1);
                first.putIdMapping(0x80000001, value);
                require(value.position() == 1, "Changed mapping position");
                first.flush();
            } finally {
                first.close();
            }

            var reopened = open(port, prefix);
            var other = open(port, prefix + "-other");
            try {
                require(Arrays.equals(reopened.getIdMappingsData().get(0x80000001), new byte[]{0, (byte)255, 0, 7}),
                        "Binary mapping mismatch");
                require(other.getIdMappingsData().isEmpty(), "Cross-world mapping");
                other.iteratePositions(-1, key -> { throw new AssertionError("Cross-world terrain"); });
                for (int level = -1; level < 5; level++) {
                    var expected = new HashSet<>(keys);
                    int filter = level;
                    if (filter != -1) expected.removeIf(key -> WorldEngine.getLevel(key) != filter);
                    reopened.iteratePositions(level, key -> {
                        require(expected.remove(key), "Wrong level or repeated key");
                        var data = reopened.getSectionData(key, scratch.createUntrackedUnfreeableReference()).asByteBuffer();
                        require(data.remaining() == 128 && data.getLong(0) == key && data.getLong(120) == ~key,
                                "Section changed");
                    });
                    require(expected.isEmpty(), "Incomplete scan");
                }
                long key = keys.iterator().next();
                var shortBuffer = scratch.createUntrackedUnfreeableReference().subSize(64);
                try {
                    reopened.getSectionData(key, shortBuffer);
                    throw new AssertionError("Read into undersized buffer");
                } catch (IllegalArgumentException expected) {
                    require(expected.getMessage().contains("buffer"), "Unexpected size error");
                }
                reopened.deleteSectionData(key);
                reopened.deleteSectionData(key);
                require(reopened.getSectionData(key, scratch.createUntrackedUnfreeableReference()) == null, "Delete failed");
                try (var jedis = new Jedis(HOST, port)) {
                    String password = System.getenv("TEST_REDIS_PASSWORD");
                    if (password != null) jedis.auth("default", password);
                    for (String kind : new String[]{"world_sections", "id_mappings"}) {
                        jedis.hset((prefix + ":" + kind).getBytes(StandardCharsets.UTF_8), new byte[1], new byte[2]);
                        try {
                            if (kind.equals("world_sections")) reopened.iteratePositions(-1, id -> {});
                            else reopened.getIdMappingsData();
                            throw new AssertionError("Invalid Redis key accepted");
                        } catch (IllegalStateException expected) {
                            require(expected.getMessage().startsWith("Invalid Redis"), "Unexpected key error");
                        }
                    }
                    System.out.println("PASS Redis auth=" + (password != null) + ", 768 sections, 1536 reads, all levels, " +
                            "prefix isolation, reconnect, delete, invalid keys, size checks");
                }
            } finally {
                other.close();
                reopened.close();
            }
        } finally {
            scratch.free();
            payload.free();
        }
    }

    private static void require(boolean success, String error) {
        if (!success) throw new AssertionError(error);
    }
}
