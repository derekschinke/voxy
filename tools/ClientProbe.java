package vktest;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import me.cortex.voxy.commonImpl.ImportManager;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;

/** Runs only in the disposable Fabric test driver. Each step executes on the render thread. */
final class ClientProbe {
    private static long waitStart;
    private static boolean leaving;

    static boolean run(Minecraft game, String arg) {
        try {
            if (arg.equals("await")) {
                var manager = VoxyCommon.getInstance().getImportManager();
                var field = ImportManager.class.getDeclaredField("activeImporters");
                field.setAccessible(true);
                synchronized (manager) {
                    if (((Map<?, ?>) field.get(manager)).isEmpty()) {
                        waitStart = 0;
                        System.out.println("[Live] queue empty");
                        return true;
                    }
                }
                if (waitStart == 0) waitStart = System.nanoTime();
                if (System.nanoTime() - waitStart > TimeUnit.SECONDS.toNanos(90)) {
                    throw new AssertionError("Import timeout");
                }
                return false;
            }
            if (arg.equals("overlap")) {
                // Do not yield a game tick between the request, duplicate and cancellation.
                run(game, "0 voxy import current");
                run(game, "1 voxy import raw region");
                run(game, "0 voxy import cancel");
                return true;
            }
            var source = (FabricClientCommandSource) (Object) game.player.connection.getSuggestionsProvider();
            var dispatcher = ClientCommands.getActiveDispatcher();
            if (arg.startsWith("suggest ")) {
                var expected = arg.substring(8).split(":", 2);
                var suggestions = dispatcher.getCompletionSuggestions(dispatcher.parse(expected[0], source))
                        .get(5, TimeUnit.SECONDS);
                System.out.println("[Live] suggestions " + suggestions);
                if (suggestions.getList().stream().noneMatch(i -> i.getText().equals(expected[1]))) {
                    throw new AssertionError(arg);
                }
                return true;
            }
            String command = arg.substring(2);
            int result = dispatcher.execute(command, source);
            System.out.println("[Live] result=" + result + " " + command);
            if (result != Integer.parseInt(arg.substring(0, 1))) throw new AssertionError(arg);
            leaving = command.equals("voxyleave");
            return true;
        } catch (Exception e) {
            throw new AssertionError(arg, e);
        }
    }

    static void verifyDisconnect(Minecraft game) {
        if (!leaving || game.level != null || game.player != null || VoxyCommon.getInstance() != null) {
            throw new AssertionError("Expected a full disconnect after voxyleave");
        }
        System.out.println("[Live] disconnected and instance released");
    }
}
