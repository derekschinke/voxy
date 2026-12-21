package vktest;

import com.google.gson.JsonParser;
import com.google.gson.internal.UnsafeAllocator;
import com.mojang.realmsclient.dto.RealmsServer;
import com.mojang.serialization.Lifecycle;
import io.netty.buffer.Unpooled;
import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Fabric CLIENT fixture. This JVM never starts Minecraft.main or a dedicated server. */
public final class MultiplayerCompatibility {
    private static int logins, respawns, ingested, checked;
    private static final int SOCKET_TIMEOUT_MS = 30_000;
    private static Minecraft minecraft;
    private static RegistryAccess registries;
    private static PalettedContainerFactory palette;
    private static final Path GAME = Path.of("").toAbsolutePath();
    private static final Path SAVES = GAME.resolve(".voxy/saves");

    public static void run() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        check(VoxyCommon.IS_IN_MINECRAFT && !VoxyCommon.IS_DEDICATED_SERVER, "Wrong Fabric environment");
        System.out.println("Fabric client " + VoxyCommon.MOD_VERSION);
        var vanilla = VanillaRegistries.createWorldLookup();
        var types = new MappedRegistry<>(Registries.DIMENSION_TYPE, Lifecycle.stable());
        for (var key : List.of(BuiltinDimensionTypes.OVERWORLD, BuiltinDimensionTypes.NETHER, BuiltinDimensionTypes.END))
            types.register(key, vanilla.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(key).value(), RegistrationInfo.BUILT_IN);
        types.freeze();
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, vanilla.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
        registries = new RegistryAccess.ImmutableRegistryAccess(List.of(types, biomes));
        palette = PalettedContainerFactory.create(biomes);

        // Supply the minimal session state without initializing authentication, a window, sound or rendering.
        minecraft = UnsafeAllocator.INSTANCE.newInstance(Minecraft.class);
        set(Minecraft.class, null, "instance", minecraft);
        set(Minecraft.class, minecraft, "gameDirectory", GAME.toFile());
        set(Minecraft.class, minecraft, "gameThread", Thread.currentThread());
        set(Minecraft.class, minecraft, "user", new User("Test", new UUID(0, 1), "", Optional.empty(), Optional.empty()));
        VoxyCommon.setInstanceFactory(VoxyClientInstance::new);
        VoxyConfig.CONFIG.enabled = true;
        VoxyConfig.CONFIG.dontUseSodiumBuilderThreads = true;
        VoxyConfig.CONFIG.serviceThreads = 2;

        try (var first = endpoint(); var second = endpoint()) {
            runSessions(first, second);
        }
        check(logins == 23 && respawns == 5 && ingested == 11 && checked == 15, "Incomplete session coverage");
        System.out.printf("PASS multiplayer fixture with %d logins, %d respawns, %d writes and %d reopened voxels%n",
                logins, respawns, ingested, checked * 4096);
    }

    private static void runSessions(ServerSocket first, ServerSocket second) throws Exception {
        Path base = SAVES.resolve(host(first).replace(':', '_'));
        try (var session = new Session(first, entry(first, "Main"))) {
            check(session.instance().getStorageBasePath().equals(base), "Wrong server path");
            session.visit(Level.OVERWORLD, Blocks.STONE, true);
            session.visit(Level.NETHER, Blocks.NETHERRACK, true);
            session.visit(Level.END, Blocks.END_STONE, true);
        }
        try (var session = new Session(second, entry(second, "Main"))) {
            session.visit(Level.OVERWORLD, Blocks.GOLD_BLOCK, true);
        }
        try (var session = new Session(first, entry(first, "Renamed"))) {
            session.visit(Level.OVERWORLD, Blocks.STONE, false);
            session.visit(Level.END, Blocks.END_STONE, false);
            session.visit(Level.NETHER, Blocks.NETHERRACK, false);
            session.visit(Level.OVERWORLD, Blocks.STONE, false);
        }
        try (var session = new Session(second, null)) {
            session.visit(Level.OVERWORLD, Blocks.GOLD_BLOCK, false);
        }
        System.out.println("PASS reconnect, renamed entry, socket fallback, two ports, three dimensions and repeated respawn");

        // A closed cache in the legacy 26.3 location for biomeSeed 123456789.
        // These known paths are independent of the candidate's ID implementation.
        Path other = SAVES.resolve(host(second).replace(':', '_'));
        Files.move(other.resolve("1649b5d2ccbe735ca969eedc7f3ef39e"), other.resolve("726dfed4c98d73d9d706d74da3636835"));
        visit(second, entry(second, "Main"), null, Blocks.DIRT, true);
        var legacyPath = other.resolve("config.json");
        String defaults = Files.readString(legacyPath);
        var legacy = JsonParser.parseString(defaults).getAsJsonObject();
        legacy.addProperty("biomeSeed", 123456789L);
        Files.writeString(legacyPath, legacy.toString());
        visit(second, entry(second, "Main"), null, Blocks.GOLD_BLOCK, false);
        Files.writeString(legacyPath, defaults);
        visit(second, entry(second, "Main"), null, Blocks.DIRT, false);
        System.out.println("PASS legacy biomeSeed override reopens only the old seed folder");

        var configPath = base.resolve("config.json");
        String original = Files.readString(configPath);
        var config = JsonParser.parseString(original).getAsJsonObject();
        var aliases = new com.google.gson.JsonObject();
        aliases.addProperty("Survival", "s1");
        aliases.addProperty("Creative", "creative");
        config.add("worldIdsByServerName", aliases);
        config.addProperty("worldId", "fallback");
        Files.writeString(configPath, config.toString());
        visit(first, entry(first, "Survival"), "s1", Blocks.COBBLESTONE, true);
        visit(first, entry(first, "Creative"), "creative", Blocks.DIAMOND_BLOCK, true);
        for (var data : new ServerData[]{entry(first, "Unknown"), null}) {
            try (var session = new Session(first, data)) {
                check(session.instance() == null, "Unknown proxy name opened a shared database");
            }
        }
        visit(first, entry(first, "Creative"), "creative", Blocks.DIAMOND_BLOCK, false);
        visit(first, entry(first, "Survival"), "s1", Blocks.COBBLESTONE, false);
        aliases.addProperty("Survival", "s2");
        Files.writeString(configPath, config.toString());
        visit(first, entry(first, "Survival"), "s2", Blocks.IRON_BLOCK, true);
        visit(first, entry(first, "Survival"), "s2", Blocks.IRON_BLOCK, false);
        aliases.addProperty("Survival", "s1");
        Files.writeString(configPath, config.toString());
        visit(first, entry(first, "Survival"), "s1", Blocks.COBBLESTONE, false);
        Files.writeString(configPath, original);
        visit(first, entry(first, "Main"), null, Blocks.STONE, false);
        System.out.println("PASS same-address proxy aliases, explicit world rotation, stale and missing entry rejection and recovery");

        // Let the actual RealmsServer mixin attach metadata. Both records exist before either login.
        var slot1 = realm(first, 1, false);
        var slot2 = realm(first, 2, false);
        visit(first, slot1, null, Blocks.OAK_PLANKS, true);
        visit(first, slot2, null, Blocks.ICE, true);
        visit(first, realm(first, 1, true), null, Blocks.BRICKS, true);
        visit(second, realm(second, 2, false), null, Blocks.ICE, false);
        visit(second, realm(second, 1, false), null, Blocks.OAK_PLANKS, false);
        visit(second, realm(second, 1, true), null, Blocks.BRICKS, false);
        System.out.println("PASS local Realm metadata, two slots and one minigame across endpoint changes");
    }

    private static ServerData realm(ServerSocket endpoint, int slot, boolean minigame) {
        var dto = new RealmsServer();
        dto.id = 41;
        dto.activeSlot = slot;
        dto.worldType = minigame ? RealmsServer.WorldType.MINIGAME : RealmsServer.WorldType.NORMAL;
        dto.minigameId = 10;
        return dto.toServerData(host(endpoint));
    }

    private static void visit(ServerSocket socket, ServerData entry, String alias, Block expected, boolean write) throws Exception {
        try (var session = new Session(socket, entry)) {
            check(java.util.Objects.equals(session.instance().getSelectedWorldId(), alias), "Wrong alias");
            session.visit(Level.OVERWORLD, expected, write);
        }
    }

    private static ServerSocket endpoint() throws Exception {
        var socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        socket.setSoTimeout(SOCKET_TIMEOUT_MS);
        return socket;
    }

    private static String host(ServerSocket server) {
        return "127.0.0.1:" + server.getLocalPort();
    }

    private static ServerData entry(ServerSocket server, String name) {
        var entry = ServerData.read(new ServerData(name, host(server), ServerData.Type.OTHER).write());
        check(name.equals(entry.name) && host(server).equals(entry.ip), "Saved entry lost name or address");
        return entry;
    }

    private static final class Session implements AutoCloseable {
        final Socket client;
        final Socket peer;
        final ClientPacketListener listener;
        final ClientboundLoginPacket login;

        Session(ServerSocket endpoint, ServerData entry) throws Exception {
            client = new Socket(java.net.Proxy.NO_PROXY);
            client.connect(endpoint.getLocalSocketAddress(), SOCKET_TIMEOUT_MS);
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            peer = endpoint.accept();
            check(peer.getRemoteSocketAddress().equals(client.getLocalSocketAddress()), "Unexpected client");
            var connection = new Connection(PacketFlow.CLIENTBOUND);
            set(Connection.class, connection, "address", client.getRemoteSocketAddress());
            listener = UnsafeAllocator.INSTANCE.newInstance(ClientPacketListener.class);
            set(ClientCommonPacketListenerImpl.class, listener, "connection", connection);
            set(ClientCommonPacketListenerImpl.class, listener, "serverData", entry);
            minecraft.gameMode = new MultiPlayerGameMode(minecraft, listener);
            var packet = new ClientboundLoginPacket(42, false, Set.of(Level.OVERWORLD, Level.NETHER, Level.END),
                    20, 8, 8, false, true, false, spawn(Level.OVERWORLD), false, false);
            login = transmit(buf -> ClientboundLoginPacket.STREAM_CODEC.encode(buf, packet), ClientboundLoginPacket.STREAM_CODEC::decode);
            check(login.equals(packet), "Login round trip");
            hook(listener, "voxy$init", login, null);
            check(ClientSessionEvents.inSession, "Missing session start");
            logins++;
            if (logins == 1) {
                var existing = instance();
                hook(listener, "voxy$init", login, null);
                check(existing != null && existing == instance(), "Duplicate login changed the active cache");
            }
        }

        VoxyClientInstance instance() {
            return (VoxyClientInstance) VoxyCommon.getInstance();
        }

        boolean firstVisit = true;
        void visit(ResourceKey<Level> dimension, Block marker, boolean write) throws Exception {
            CommonPlayerSpawnInfo info;
            if (firstVisit) {
                firstVisit = false;
                info = login.commonPlayerSpawnInfo();
            } else {
                var packet = new ClientboundRespawnPacket(spawn(dimension), ClientboundRespawnPacket.KEEP_ALL_DATA);
                var respawn = transmit(buf -> ClientboundRespawnPacket.STREAM_CODEC.encode(buf, packet),
                        ClientboundRespawnPacket.STREAM_CODEC::decode);
                check(respawn.equals(packet), "Respawn round trip");
                info = respawn.commonPlayerSpawnInfo();
                respawns++;
            }
            var level = UnsafeAllocator.INSTANCE.newInstance(ClientLevel.class);
            hook(level, "voxy$injectIdentifier", null, info.dimension(), registries, info.dimensionType(), true, 0, null);
            hook(level, "voxy$setBiomeSeedFromLocalServer", (Object)null);
            var id = WorldIdentifier.of(level);
            check(id.key.equals(dimension) && id.biomeSeed == 0L && id.dimension.equals(info.dimensionType().unwrapKey().orElseThrow()),
                    "Wrong remote dimension or seed");
            var world = instance().getOrCreate(id, true);
            try {
                var stored = world.acquireIfExists(0, 0, 0, 0);
                if (write) {
                    if (stored != null) {
                        stored.release();
                        throw new AssertionError("New identity reused existing terrain");
                    }
                    var source = new LevelChunkSection(palette);
                    for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
                        source.setBlockState(x, y, z, marker.defaultBlockState());
                    var received = transmit(source::write, buf -> {
                        var target = new LevelChunkSection(palette);
                        target.read(buf);
                        return target;
                    });
                    check(VoxelIngestService.rawIngest(id, received, 0, 0, 0, new DataLayer(6), new DataLayer(8)), "Ingest rejected");
                    ingested++;
                    return;
                }
                check(stored != null, "Missing terrain after reconnect");
                try {
                    for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                        long data = stored._unsafeGetRawDataArray()[x | z << 5 | y << 10];
                        check(world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(data)).is(marker), "Terrain leak");
                        check(Mapper.getLightId(data) == 0x68, "Lost light");
                    }
                } finally {
                    stored.release();
                }
                for (int lod = 1; lod <= WorldEngine.MAX_LOD_LAYER; lod++) {
                    var parent = world.acquireIfExists(lod, 0, 0, 0);
                    check(parent != null, "Missing LOD " + lod);
                    try {
                        check(parent.getNonEmptyChildren() == 1, "Unexpected LOD coverage");
                    } finally {
                        parent.release();
                    }
                }
                checked++;
            } finally {
                world.releaseRef();
            }
        }

        <T> T transmit(java.util.function.Consumer<RegistryFriendlyByteBuf> encode,
                       java.util.function.Function<RegistryFriendlyByteBuf, T> decode) throws Exception {
            var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
            try {
                encode.accept(buffer);
                int length = buffer.readableBytes();
                check(length > 0 && length < 8192, "Unexpected frame size");
                buffer.readBytes(peer.getOutputStream(), length);
                byte[] input = new byte[length];
                new DataInputStream(client.getInputStream()).readFully(input);
                buffer.clear().writeBytes(input);
                var value = decode.apply(buffer);
                check(!buffer.isReadable(), "Trailing packet bytes");
                return value;
            } finally {
                buffer.release();
            }
        }

        @Override public void close() throws Exception {
            try (client; peer) {
                var before = instance();
                hook(minecraft, "voxy$injectWorldClose", (Object)null);
                check(!ClientSessionEvents.inSession && instance() == null && (before == null || !before.isRunning()), "Leaked session");
                minecraft.gameMode = null;
            }
        }
    }

    private static CommonPlayerSpawnInfo spawn(ResourceKey<Level> dimension) {
        var key = ResourceKey.create(Registries.DIMENSION_TYPE, dimension.identifier());
        return new CommonPlayerSpawnInfo(registries.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(key),
                dimension, GameType.SURVIVAL, Optional.empty(), false, Optional.empty(), 0, 63);
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // Call the candidate's actual transformed login and disconnect callbacks directly on the fixture objects.
    private static void hook(Object target, String suffix, Object... arguments) throws Exception {
        Class<?> owner = suffix.equals("voxy$injectIdentifier") ? Level.class : target.getClass();
        for (var method : owner.getDeclaredMethods()) {
            if (method.getName().endsWith(suffix)) {
                method.setAccessible(true);
                method.invoke(target, arguments);
                return;
            }
        }
        throw new AssertionError("Missing mixin " + suffix);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
