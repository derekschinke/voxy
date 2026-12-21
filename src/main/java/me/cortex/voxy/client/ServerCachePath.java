package me.cortex.voxy.client;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Path;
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

    private static String digest(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
}
