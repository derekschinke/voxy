package me.cortex.voxy.client.mixin.minecraft.session;

import com.mojang.realmsclient.dto.RealmsServer;
import me.cortex.voxy.client.ClientSessionEvents;
import net.minecraft.client.multiplayer.ServerData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RealmsServer.class)
public class MixinRealmsServer {
    // ServerData only carries the temporary endpoint. Keep the slot on this login's object.
    @Inject(method = "toServerData", at = @At("RETURN"))
    private void voxy$rememberRealm(String hostname, CallbackInfoReturnable<ServerData> callback) {
        ClientSessionEvents.rememberRealm(callback.getReturnValue(), (RealmsServer)(Object)this);
    }
}
