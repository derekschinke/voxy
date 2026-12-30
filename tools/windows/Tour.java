package parity;

import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Executes only inside a dedicated test profile with its own disposable save. */
@Mixin(Minecraft.class)
public abstract class Tour {
    private List<String> parityActions;
    private long parityDeadline;
    private int parityIndex;
    private String parityLabel;
    private boolean parityRestore;

    @Inject(method="renderFrame", at=@At("RETURN"))
    private void parityFrame(boolean tick, CallbackInfo ci) throws Exception {
        Minecraft game = (Minecraft)(Object)this;
        if (parityActions == null && game.gui.screen() instanceof TitleScreen && game.gui.overlay()==null) {
            parityActions = Files.readAllLines(Path.of("tour.steps"));
            game.options.pauseOnLostFocus = false;
            game.options.cloudStatus().set(CloudStatus.OFF);
            game.createWorldOpenFlows().openWorld("Parity", game::stop);
            return;
        }
        if (parityActions == null || game.player==null || game.level==null || game.gui.screen()!=null
                || game.gui.overlay()!=null || System.nanoTime()<parityDeadline) return;
        if (!game.gui.hud.isHidden()) game.gui.hud.toggle();
        if (parityRestore) {
            parityRestore=false;
            game.getWindow().setWindowed(854,480);
            parityDeadline=System.nanoTime()+3_000_000_000L;
            return;
        }
        if (parityLabel!=null) {
            System.out.println("TOUR "+parityLabel+" "+game.level.dimension()+" "+game.player.position()
                +" yaw="+game.player.getYRot()+" pitch="+game.player.getXRot()+" chunks="
                +game.level.getChunkSource().getLoadedChunksCount()+" rain="+game.level.getRainLevel(1));
            Screenshot.grab(game.gameDirectory,"tour-"+parityLabel+".png",game.gameRenderer.mainRenderTarget(),1,
                    msg -> System.out.println("CAPTURE "+msg.getString()));
            parityLabel=null;
            parityDeadline=System.nanoTime()+500_000_000L;
            return;
        }
        if (parityIndex==parityActions.size()) {
            System.out.println("TOUR finished");
            parityDeadline=Long.MAX_VALUE;
            game.stop();
            return;
        }
        String[] action=parityActions.get(parityIndex++).split(" ",3);
        parityLabel=action[0].equals("-") ? null : action[0];
        for (String command:action[2].split(";")) {
            if (command.startsWith("distance ")) {
                game.options.renderDistance().set(Integer.valueOf(command.substring(9)));
                game.options.broadcastOptions();
            }
            else if (command.equals("resize")) game.getWindow().setWindowed(1280,720);
            else if (command.equals("full")) game.getWindow().setFullscreen(true);
            else if (command.equals("window")) {
                game.getWindow().setFullscreen(false);
                game.getWindow().updateFullscreenIfChanged();
                long handle=game.getWindow().handle();
                if ((org.lwjgl.sdl.SDLVideo.SDL_GetWindowFlags(handle)
                        & org.lwjgl.sdl.SDLVideo.SDL_WINDOW_MINIMIZED)!=0) {
                    System.out.println("Restoring minimized test window");
                    org.lwjgl.sdl.SDLVideo.SDL_RestoreWindow(handle);
                }
                parityRestore=true;
            }
            else if (command.equals("reload")) game.reloadResourcePacks();
            else if (command.equals("fly") || command.equals("halt")) {
                game.options.keyUp.setDown(command.equals("fly"));
                game.options.keySprint.setDown(command.equals("fly"));
            }
            else if (command.startsWith("pack ")) {
                String name = command.substring(5);
                var iris = Class.forName("net.irisshaders.iris.Iris");
                var config = iris.getMethod("getIrisConfig").invoke(null);
                var type = config.getClass();
                boolean enabled = !name.equals("off");
                type.getMethod("setShadersEnabled", boolean.class).invoke(config,enabled);
                if (enabled) type.getMethod("setShaderPackName", String.class).invoke(config,name);
                type.getMethod("save").invoke(config);
                iris.getMethod("reload").invoke(null);
                var loaded = (java.util.Optional<?>)iris.getMethod("getCurrentPack").invoke(null);
                System.out.println("PACK "+name+" active="+loaded.isPresent());
                if (enabled!=loaded.isPresent()) throw new AssertionError("Iris state mismatch: "+name);
            }
            else game.player.connection.sendCommand(command);
        }
        parityDeadline=System.nanoTime()+(parityRestore ? 1000L : Long.parseLong(action[1]))*1_000_000L;
    }
}
