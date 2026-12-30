package parity;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.level.*;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.io.File;

@Mixin(Minecraft.class)
public abstract class Route {
    private int parityStage = -1;
    private long parityStart, parityLast;
    private int parityFrames;
    private final StringBuilder parityTimes = new StringBuilder();

    @Inject(method="renderFrame", at=@At("RETURN"))
    private void parityFrame(boolean tick, CallbackInfo ci) {
        Minecraft game = (Minecraft)(Object)this;
        long now = System.nanoTime();
        if (parityStage == -1 && game.gui.screen() instanceof TitleScreen && game.gui.overlay() == null) {
            parityStage = 0;
            game.options.pauseOnLostFocus = false;
            game.options.renderDistance().set(8);
            game.options.simulationDistance().set(5);
            game.options.cloudStatus().set(CloudStatus.OFF);
            if (new File("saves/Parity/level.dat").exists()) {
                game.createWorldOpenFlows().openWorld("Parity", game::stop);
            } else {
                var settings = new LevelSettings("Parity", GameType.SPECTATOR,
                    LevelSettings.DifficultySettings.DEFAULT, true, WorldDataConfiguration.DEFAULT);
                game.createWorldOpenFlows().createFreshLevel("Parity", settings,
                    new WorldOptions(2604L,true,false), WorldPresets::createNormalWorldDimensions, game.gui.screen());
            }
            return;
        }
        if (parityStage < 0 || game.player == null || game.level == null || game.gui.screen()!=null) return;
        if (parityStage == 0) {
            if (!game.gui.hud.isHidden()) game.gui.hud.toggle();
            for (String cmd : new String[]{"gamemode spectator","tp @s 16.5 170 6.5 0 20",
                    "time set noon","weather clear","gamerule minecraft:advance_time false",
                    "gamerule minecraft:advance_weather false"}) game.player.connection.sendCommand(cmd);
            parityStage++;
            parityLast = parityStart = now;
            return;
        }
        parityFrames++;
        parityTimes.append(now-parityLast).append(',');
        parityLast = now;
        if (now-parityStart < (parityStage==1 ? 15000000000L : parityStage==4 ? 2000000000L : 7000000000L)
                || parityFrames < (parityStage==1 ? 60 : 36)) return;
        if (parityStage == 4) {
            parityStage = -2;
            System.out.println("ROUTE finished");
            game.stop();
            return;
        }
        String label = new String[]{"","ridge","short","restored"}[parityStage];
        System.out.println("ROUTE "+label+" "+game.player.position()+" "+game.player.getYRot()+" "+game.player.getXRot()
            +" distance="+game.options.renderDistance().get()+" chunks="+game.level.getChunkSource().getLoadedChunksCount());
        System.out.println("FRAMES "+label+" "+parityTimes);
        Screenshot.grab(game.gameDirectory,"check-"+label+".png",game.gameRenderer.mainRenderTarget(),1,
                msg -> System.out.println("CAPTURE "+msg.getString()));
        game.options.renderDistance().set(parityStage==1 ? 2 : 8);
        parityFrames = 0;
        parityTimes.setLength(0);
        parityStart = now;
        parityStage++;
    }
}
