package me.cortex.voxy.client;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.BiomeManager;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.HashSet;

public final class WorldIdentityTest {
    public static void main(String[] args) {
        Path old = server("play.example:25565");
        check(old.equals(Path.of("play.example_25565")), "Existing server cache changed");
        check(server("my_server.example").equals(Path.of("my_server.example")), "Safe hostname changed");
        check(!old.equals(server("play.example_25565")), "A literal underscore collided with a port");
        check(!old.equals(server("play.example:25566")), "Ports shared a cache");
        check(!server("../outside").normalize().startsWith(".."), "Server escaped the cache directory");
        check(!server("/outside").isAbsolute(), "Absolute server name passed through");
        check(!server("realms").equals(Path.of("realms")), "A server reused the shared Realms folder");

        var report = ServerCachePath.reportScope(old, "local", null, "server:world", "season1");
        check(report.equals(ServerCachePath.reportScope(old, "local", 99L, "server:world", "season1")), "Seed overrode alias");
        check(!report.equals(ServerCachePath.reportScope(old, "other", null, "server:world", "season1")), "Proxy aliases collided");
        check(!report.equals(ServerCachePath.reportScope(old, "local", null, "server:world", "season2")), "Reset reused old cache");
        check(!report.equals(ServerCachePath.reportScope(server("other"), "local", null, "server:world", "season1")), "Servers collided");
        check(!report.equals(ServerCachePath.reportScope(old, "local", null, "other", "season1")), "Report keys collided");
        check(!ServerCachePath.reportScope(old, null, 1L, "key", "id").equals(
                ServerCachePath.reportScope(old, null, 2L, "key", "id")), "Legacy seeds collided");
        check(ServerCachePath.reportScope(old, null, null, "key", "a".repeat(64)).matches("[0-9a-f]{64}"), "Boundary report");
        for (String value : new String[]{null, "", "  ", "line\nbreak", "a".repeat(65), "../other", "a\\b", "bad\0value", "☃"}) {
            try {
                ServerCachePath.reportScope(old, null, null, "key", value);
                throw new AssertionError("Invalid report accepted");
            } catch (IllegalArgumentException expected) {
                // A configured report must fail closed.
            }
        }

        var socket = InetSocketAddress.createUnresolved("play.example", 25565);
        check(ServerCachePath.resolve(null, false, null, socket).equals(old), "Missing server data ignored the socket");
        var slot = ServerCachePath.realm(77, 1, false, -1);
        check(slot.equals(ServerCachePath.resolve(slot, true, "transient.host", socket)), "Endpoint overrode Realm ID");
        check(!slot.equals(ServerCachePath.realm(78, 1, false, -1)), "Realms shared a cache");
        check(!slot.equals(ServerCachePath.realm(77, 2, false, -1)), "Realm slots shared a cache");
        check(!slot.equals(ServerCachePath.realm(77, 1, true, 1)), "Minigame reused the active slot");

        class Recording implements me.cortex.voxy.client.compat.IFlashbackMeta {
            java.io.File path;
            String id;
            public java.io.File getVoxyPath() { return path; }
            public void setVoxyPath(java.io.File path) { this.path = path; }
            public String getVoxyWorldId() { return id; }
            public void setVoxyWorldId(String id) { this.id = id; }
        }
        var saved = new Recording();
        saved.setVoxyPath(old.toFile());
        saved.setVoxyWorldId("survival");
        var json = new com.google.gson.JsonObject();
        saved.voxy$writeCache(json);
        var replay = new Recording();
        replay.voxy$readCache(json);
        check(replay.path.equals(old.toFile().getAbsoluteFile()) && "survival".equals(replay.id), "Replay changed proxy world");
        json.remove("voxy_world_id");
        replay.voxy$readCache(json);
        check(replay.id == null && replay.path != null, "Legacy replay changed");
        json.addProperty("voxy_storage_path", 5);
        var broken = new Recording();
        broken.voxy$readCache(json);
        check(broken.path == null, "Malformed replay selected a storage path");

        var aliases = java.util.Map.of("Server A", "survival", "Server B", "creative");
        check("survival".equals(ServerCachePath.worldId("fallback", aliases, "Server A")), "Wrong proxy world");
        check("creative".equals(ServerCachePath.worldId(null, aliases, "Server B")), "Proxy worlds collided");
        check(ServerCachePath.worldId(null, null, null) == null, "Legacy seed path changed");
        check("default".equals(ServerCachePath.worldId("default", java.util.Map.of(), "server")), "Existing ID changed");
        for (String unknown : new String[]{"unknown", null}) {
            try {
                ServerCachePath.worldId("fallback", aliases, unknown);
                throw new AssertionError("Unmapped proxy entry selected a shared cache");
            } catch (IllegalArgumentException expected) {
                // The instance must remain closed.
            }
        }

        long seed = BiomeManager.obfuscateSeed(12345L);
        var folders = new HashSet<String>();
        for (String name : new String[]{"overworld", "the_nether", "the_end"}) {
            var key = ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace(name));
            var type = ResourceKey.create(Registries.DIMENSION_TYPE, Identifier.withDefaultNamespace(name));
            var remote = new WorldIdentifier(key, 0, type);
            var seedless = new WorldIdentifier(key, type);
            check(!seedless.equals(remote) && !remote.equals(seedless), "Seedless and seeded-zero identities collided");
            check(seedless.getLongHash() == (remote.getLongHash() ^ WorldIdentifier.mixStafford13(0L)), "Seedless hash");
            String path = Path.of(name, name).toString();
            check(seedless.getWorldId().equals(path), "Seedless path");
            var adapter = WorldIdentifier.GsonAdapter.INSTANCE;
            try {
                for (var id : new WorldIdentifier[]{remote, seedless}) {
                    String jsonId = adapter.toJson(id);
                    check(jsonId.contains("biomeSeed") == (id == remote), "Seed field");
                    check(adapter.fromJson(jsonId).getWorldId().equals(id.getWorldId()), "Identifier round trip");
                }
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            var ctx = new ConfigBuildCtx();
            ServerCachePath.configureWorld(ctx, remote, true, null, null, null);
            check(ctx.upstreamSectionKeys && ctx.substituteString("{world_identifier}").equals(path)
                    && ctx.substituteString("{world_dimension}/{world_key}").equals(name + "/" + name), "Template mismatch");
            try {
                ctx.pushPath("/custom").resolvePath();
                throw new AssertionError("Fixed path accepted for mixed key layouts");
            } catch (IllegalArgumentException expected) {
                ctx.popPath();
            }
            ServerCachePath.configureWorld(ctx, remote, true, null, 0L, null);
            check(!ctx.upstreamSectionKeys && ctx.substituteString("{world_identifier}").equals(remote.getWorldId()), "Explicit seed lost");
            ServerCachePath.configureWorld(ctx, remote, true, "name", null, null);
            check(!ctx.upstreamSectionKeys, "Manual cache changed");
            ServerCachePath.configureWorld(ctx, remote, true, null, null, report);
            check(!ctx.upstreamSectionKeys, "Report cache changed");
            ServerCachePath.configureWorld(ctx, remote, false, null, null, null);
            check(!ctx.upstreamSectionKeys, "Legacy layout changed");
            var modded = ResourceKey.create(Registries.DIMENSION, Identifier.parse("test:deep/caves"));
            check(new WorldIdentifier(modded, type).getKey().equals("test_deep.caves"), "Modded key");
            for (String unsafe : new String[]{"..", ".", "nul", "lpt1.txt", "foo.", "a".repeat(256)}) {
                var odd = ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace(unsafe));
                check(new WorldIdentifier(odd, type).getKey().startsWith("~"), "Unsafe component " + unsafe);
            }
            String reportId = ServerCachePath.storageId(remote, "local", null, report);
            check(reportId.matches("r-[0-9a-f]{32}") && folders.add(reportId), "Reported dimension collision");
            check(!reportId.equals(remote.getWorldId(report, null)), "Reported world selected a local alias");
            check(!reportId.equals(remote.getWorldId(reportId, null)), "Reported world selected a local folder");
            check(reportId.equals(ServerCachePath.storageId(remote, "changed", 888L, report)), "Replay changed report scope");
            var local = new WorldIdentifier(key, seed, type);
            if (name.equals("overworld")) {
                check(remote.getWorldId().equals("1649b5d2ccbe735ca969eedc7f3ef39e"), "Old Overworld cache changed");
            }
            check(folders.add(remote.getWorldId()), "Remote dimensions shared a cache");
            check(folders.add(local.getWorldId()), "Local dimensions shared a cache");
            check(folders.add(remote.getWorldId("survival", seed)), "Named worlds shared a cache");
            check(remote.getWorldId(null, seed).equals(local.getWorldId()), "Legacy biome seed did not restore cache");
            check(remote.getWorldId("survival", seed).equals(remote.getWorldId("survival", null)), "Seed overrode world ID");
            check(!remote.getWorldId("creative", null).equals(remote.getWorldId("survival", null)), "Proxy worlds collided");
            check(remote.getWorldId(null, null).equals(remote.getWorldId(" ", null)), "Blank override changed cache");
        }
        System.out.println("PASS seeded and seedless world paths, templates, aliases, reports and reserved names");
    }

    private static Path server(String address) {
        return ServerCachePath.resolve(null, false, address, null);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
