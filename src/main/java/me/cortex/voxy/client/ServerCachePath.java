package me.cortex.voxy.client;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.commonImpl.WorldIdentifier;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Selects a directory under .voxy/saves without treating remote input as a path. */
final class ServerCachePath {
    private ServerCachePath() {}

    static Path realm(long id, int slot, boolean minigame, int minigameId) {
        if (id <= 0 || (minigame ? minigameId < 0 : slot <= 0)) return null;
        return Path.of("realms", Long.toString(id), minigame ? "minigame-" + minigameId : "slot-" + slot);
    }

    static Path resolve(Path realm, boolean isRealm, String address, SocketAddress endpoint) {
        if (realm != null) return realm;
        if (address == null || address.isBlank()) {
            if (!(endpoint instanceof InetSocketAddress remote)) {
                // A shared UNKNOWN database can leak terrain between unrelated connections.
                return Path.of(".unknown", UUID.randomUUID().toString());
            }
            address = remote.getHostString() + ":" + remote.getPort();
        }
        if (isRealm) return Path.of("realms", "endpoint-" + digest(address));

        // Keep ordinary host, host:port and IPv6 folders. A name ending in _digits
        // can also be the legacy directory for a host with an explicit port.
        if (address.length() <= 255 && address.matches("[a-zA-Z0-9.\\[\\]:_-]+")
                && !address.matches(".*_[0-9]+$") && !address.contains("__")
                && !address.startsWith(".") && !address.endsWith(".") && !address.contains("..")
                && !address.equalsIgnoreCase("realms") && !address.equalsIgnoreCase("UNKNOWN")
                && !address.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
            return Path.of(address.replace(':', '_'));
        }
        return Path.of(".servers", digest(address));
    }

    /** Saved server entries can identify different proxy destinations at the same address. */
    static String worldId(String fallback, java.util.Map<String, String> byName, String name) {
        if (byName == null || byName.isEmpty()) return fallback;
        String selected = name == null ? null : byName.get(name);
        if (selected == null || selected.isBlank()) {
            throw new IllegalArgumentException("Missing worldIdsByServerName mapping for this server entry");
        }
        return selected;
    }

    // The opt-in report is an opaque reset identifier. Never use the remote value as a path,
    // expose it in errors, or let it choose a local override, another server or a legacy cache.
    static String reportScope(Path server, String alias, Long biomeSeed, String reportKey, String value) {
        if (!reportKey.matches("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,63}") || value == null
                || !value.matches("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,63}")) {
            throw new IllegalArgumentException("Missing or invalid worldIdReportKey or server world identifier");
        }
        String local = alias != null && !alias.isBlank() ? "world:" + alias : "seed:" + (biomeSeed == null ? 0L : biomeSeed);
        // NUL is excluded from the first three fields. The local alias is last and may be arbitrary.
        String input = server.toString().replace(java.io.File.separatorChar, '/') + '\0'
                + reportKey + '\0' + value + '\0' + local;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void configureWorld(ConfigBuildCtx ctx, WorldIdentifier identifier, boolean upstreamPaths,
                               String alias, Long legacySeed, String reportScope) {
        // The path also selects the on-disk section key encoding. Never reinterpret
        // a 26.3 cache, manual override, or per-server reset scope as a 26.4 database.
        ctx.upstreamSectionKeys = upstreamPaths && (alias == null || alias.isBlank())
                && legacySeed == null && reportScope == null;
        ctx.setProperty(ConfigBuildCtx.WORLD_DIMENSION, identifier.getDim())
                .setProperty(ConfigBuildCtx.WORLD_KEY, identifier.getKey())
                .setProperty(ConfigBuildCtx.WORLD_IDENTIFIER, ctx.upstreamSectionKeys
                        ? identifier.dimensionPath() : storageId(identifier, alias, legacySeed, reportScope));
    }

    static String storageId(WorldIdentifier identifier, String alias, Long legacySeed, String reportScope) {
        // All existing local IDs are exactly 32 hexadecimal digits, including those for arbitrary aliases.
        return reportScope == null ? identifier.getWorldId(alias, legacySeed) : "r-" + identifier.getWorldId(reportScope, null);
    }

    private static String digest(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
}
