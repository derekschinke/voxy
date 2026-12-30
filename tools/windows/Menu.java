package parity;

import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.client.config.structure.StatefulOption;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Read the live Sodium bindings and exercise reset without loading any save. */
@Mixin(Minecraft.class)
public abstract class Menu {
    private boolean checked;

    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void inspectMenu(boolean tick, CallbackInfo ci) {
        Minecraft game = (Minecraft) (Object) this;
        if (checked || !(game.gui.screen() instanceof TitleScreen) || game.gui.overlay() != null) return;
        checked = true;
        boolean upstream = Boolean.parseBoolean(System.getProperty("voxy.upstreamConfig", "true"));
        String[] keys = {"enabled", "thread_count", "use_sodium_threads", "ingest_enabled", "rendering",
                "subdivsize", "render_distance", "nether_fog_distance", "end_fog_distance", "eviromental_fog", "ssao_mode"};
        var factory = new me.cortex.voxy.client.config.VoxyConfig();
        Object[] defaults = {true, factory.serviceThreads, true, true, true, 37, 256, 0, 0,
                factory.getFogMode(), factory.getSSAOMode()};
        int distinct = 0;
        for (int i = 0; i < keys.length; i++) {
            var option = (StatefulOption<?>)ConfigManager.CONFIG.getOption(Identifier.parse("voxy:" + keys[i]));
            Object opening = option.getBinding().load();
            if (!opening.equals(defaults[i])) distinct++;
            option.resetToDefault();
            Object actual = option.getValidatedValue();
            System.out.println("MENU " + keys[i] + " opening=" + opening + " reset=" + actual);
            if (!actual.equals(upstream ? opening : defaults[i])) throw new AssertionError(keys[i]);
        }
        if (distinct < 8) throw new AssertionError("Insufficient non-default bindings");
        System.out.println("PASS 11 Sodium reset bindings upstream=" + upstream + " distinct=" + distinct);
        game.stop();
    }
}
