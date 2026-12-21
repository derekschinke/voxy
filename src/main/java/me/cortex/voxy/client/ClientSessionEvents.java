package me.cortex.voxy.client;

import com.mojang.realmsclient.dto.RealmsServer;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.multiplayer.ServerData;

import java.nio.file.Path;
import java.util.WeakHashMap;

public class ClientSessionEvents {
    public interface ReportDetails {
        void voxy$snapshotReport();
        String voxy$reportDetail(String key);
    }

    public static boolean inSession = false;
    private static final WeakHashMap<ServerData, Path> realms = new WeakHashMap<>();

    // Realms creates ServerData on the connection thread. Keep failed and parallel logins separate.
    public static synchronized void rememberRealm(ServerData data, RealmsServer realm) {
        realms.put(data, ServerCachePath.realm(realm.id, realm.activeSlot, realm.isMinigameActive(), realm.minigameId));
    }

    static synchronized Path realmPath(ServerData data) {
        return realms.get(data);
    }

    public static void sessionStart() {
        if (inSession) throw new IllegalStateException("Cannot start new session while in a session");
        inSession = true;

        //Should never try creating multiple instances via session start
        if (VoxyCommon.getInstance() != null) throw new IllegalStateException();

        if (VoxyCommon.isAvailable()) {
            if (VoxyConfig.CONFIG.enabled) {
                VoxyCommon.createInstance();
            }
        }
    }

    public static void sessionEnd() {
        if (!inSession) throw new IllegalStateException("Cannot end a session while not in a session");
        inSession = false;

        VoxyCommon.shutdownInstance();
    }
}
