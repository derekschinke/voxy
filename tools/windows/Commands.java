package parity;

import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class Commands {
    private int stage = -1;
    private long nextStep;

    private static void dispatch(Minecraft game, String command, int expected) throws Exception {
        var source = (FabricClientCommandSource)game.getConnection().getSuggestionsProvider();
        var dispatcher = ClientCommands.getActiveDispatcher();
        int result = dispatcher.execute("voxy " + command, source);
        System.out.println("DISPATCH " + command + " status=" + result);
        if (result != expected) throw new AssertionError(command + " returned " + result);
    }

    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void checkCommands(boolean tick, CallbackInfo ci) throws Exception {
        Minecraft game = (Minecraft)(Object)this;
        if (stage == -1 && game.gui.screen() instanceof TitleScreen && game.gui.overlay() == null) {
            stage = 0;
            game.options.pauseOnLostFocus = false;
            game.createWorldOpenFlows().openWorld("Parity", game::stop);
            return;
        }
        if (stage < 0 || game.player == null || game.level == null || game.gui.screen() != null
                || System.nanoTime() < nextStep) return;
        nextStep = System.nanoTime() + 500_000_000L;
        if (Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.isAlive()
                && (t.getName().equals("World importer") || t.getName().equals("DH Importer")
                || t.getName().equals("Verification thread")))) return;
        switch (stage++) {
            case 0 -> {
                if (VoxyCommon.getInstance() == null) throw new AssertionError("No live instance");
                dispatch(game, "import cancel", 1);
                dispatch(game, "import distant_horizons missing.sqlite", 1);
                dispatch(game, "import world \"Test World\"", 0);
                dispatch(game, "import current", 1);
                dispatch(game, "import cancel", 0);
                dispatch(game, "import cancel", 1);
            }
            case 1 -> dispatch(game, "import world \"Test World\"", 0);
            case 2 -> {
                var instance = VoxyCommon.getInstance();
                dispatch(game, "reload", 0);
                if (instance.isRunning() || VoxyCommon.getInstance() == instance) throw new AssertionError("Stale instance");
            }
            case 3 -> {
                var world = WorldIdentifier.ofEngine(game.level);
                int[] count = {0};
                world.storage.iteratePositions(0, key -> {
                    var section = world.acquireIfExists(key);
                    if (section == null) throw new AssertionError("Lost section");
                    try {
                        if (section.getNonEmptyBlockCount() > 0) count[0]++;
                    } finally {
                        section.release();
                    }
                });
                if (count[0] == 0) throw new AssertionError("No imported terrain after reopening");
                System.out.println("PERSISTED occupied level zero sections=" + count[0]);
                dispatch(game, "debug verifyTLNChildMask false", 0);
            }
            case 4 -> dispatch(game, "import raw \"saves/Test World/region\"", 0);
            case 5 -> dispatch(game, "import bobby fixture", 0);
            case 6 -> dispatch(game, "import zip fixture.zip", 0);
            case 7 -> dispatch(game, "import zip fixture.zip \"sample/region\"", 0);
            case 8 -> dispatch(game, "import current", 0);
            case 9 -> dispatch(game, "import distant_horizons fixture.sqlite", 0);
            case 10 -> {
                dispatch(game, "import current", 0);
                dispatch(game, "reload", 0);
            }
            case 11 -> {
                dispatch(game, "import cancel", 1);
                if (!VoxyCommon.getInstance().isRunning()) throw new AssertionError("Reload did not recover");
                System.out.println("PASS live command sequence");
                game.stop();
            }
        }
    }
}
