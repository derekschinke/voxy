package vktest;

import com.google.gson.JsonParser;
import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.record.ReplayExporter;
import com.moulberry.flashback.exporting.PerfectFrames;
import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.compat.FlashbackCompat;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.zip.ZipFile;

/** Test only. Requires the disposable route's dedicated game and cache directories. */
final class CheckReplayInGame {
    private static final String WORLD = "settings-test-recording";
    private static Path source;
    private static Path replay;
    private static boolean opening;
    private static Path missingReplay;

    static void changeIdentity(String id) throws IOException {
        var config = source.resolve("config.json");
        var data = JsonParser.parseString(Files.readString(config)).getAsJsonObject();
        data.addProperty("worldId", id);
        Files.writeString(config, data.toString());
    }

    static boolean check(Minecraft mc, String command, int tick) {
        try {
            return run(mc, command, tick);
        } catch (IOException ioe) {
            throw new UncheckedIOException(ioe);
        }
    }

    private static boolean run(Minecraft mc, String command, int tick) throws IOException {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        switch (command) {
            case "replay-frex-on" -> {
                if (VoxyClient.isFrexActive()) throw new AssertionError("Capture active before request");
                PerfectFrames.enable();
                if (!VoxyClient.isFrexActive()) throw new AssertionError("No Flawless Frames registration");
            }
            case "replay-frex-off" -> {
                if (!VoxyClient.isFrexActive()) throw new AssertionError("Lost capture signal");
                PerfectFrames.disable();
                if (VoxyClient.isFrexActive()) throw new AssertionError("Capture stuck active");
            }
            case "replay-prime" -> {
                var game = mc.gameDirectory.toPath().toRealPath();
                source = instance.getStorageBasePath().toRealPath();
                if (!source.equals(game.resolve("saves/check/voxy")) || !Files.isRegularFile(game.resolve(".voxy-test-profile")))
                    throw new AssertionError("Unexpected cache " + source);
                replay = game.resolve("voxy-recording.zip");
                changeIdentity(WORLD);
            }
            case "replay-start" -> {
                if (!WORLD.equals(instance.getSelectedWorldId()) || !instance.isIngestEnabled(null))
                    throw new AssertionError("Wrong source world");
                Flashback.startRecordingReplay();
                if (Flashback.RECORDER == null) throw new AssertionError("Recorder did not start");
            }
            case "replay-export" -> {
                var recorder = Flashback.RECORDER;
                Flashback.RECORDER = null;
                recorder.endTickWithContext(true);
                ReplayExporter.export(recorder.finish(), replay, "Voxy test");
                try (var zip = new ZipFile(replay.toFile());
                     var input = new InputStreamReader(zip.getInputStream(zip.getEntry("metadata.json")))) {
                    var metadata = JsonParser.parseReader(input).getAsJsonObject();
                    if (!WORLD.equals(metadata.get("voxy_world_id").getAsString())
                            || !source.equals(Path.of(metadata.get("voxy_storage_path").getAsString()).toRealPath()))
                        throw new AssertionError("Wrong recorded cache");
                }
                changeIdentity("changed-after-recording");
                missingReplay = replay.resolveSibling("unavailable-cache.zip");
                Files.copy(replay, missingReplay);
                try (var zip = FileSystems.newFileSystem(missingReplay)) {
                    var file = zip.getPath("/metadata.json");
                    var metadata = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                    metadata.addProperty("voxy_storage_path", source.resolveSibling("missing-cache").toString());
                    Files.writeString(file, metadata.toString());
                }
            }
            case "replay-open", "replay-missing" -> {
                boolean missing = command.equals("replay-missing");
                if (tick == 1) {
                    opening = false;
                    mc.disconnect(new TitleScreen(), false, false);
                    return false;
                }
                if (tick > 2400) throw new AssertionError("Replay failed to open");
                if (!opening && mc.level == null && mc.getSingleplayerServer() == null) {
                    opening = true;
                    Flashback.openReplayWorld(missing ? missingReplay : replay);
                    return false;
                }
                if (mc.level == null || mc.player == null || Flashback.getReplayServer() == null || !ClientSessionEvents.inSession)
                    return false;
                if (missing) {
                    if (instance != null || FlashbackCompat.getReplayStoragePath() != null
                            || Files.exists(source.resolveSibling("missing-cache")))
                        throw new AssertionError("Opened cache for a replay with missing storage");
                } else if (instance == null || !source.equals(instance.getStorageBasePath().toRealPath())
                        || !WORLD.equals(FlashbackCompat.getReplayWorldId())
                        || !WORLD.equals(instance.getSelectedWorldId()) || instance.isIngestEnabled(null))
                    throw new AssertionError("Replay lost cache, changed identity, or enabled ingestion");
            }
            default -> throw new IllegalArgumentException(command);
        }
        System.out.println("[VoxyReplayCheck] PASS " + command);
        return true;
    }
}
