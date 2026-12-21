package me.cortex.voxy.client.mixin.minecraft.util;

import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.LoadException;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientCommonPacketListenerImpl.class)
public class MixinClientCommonPacketListenerImpl implements ClientSessionEvents.ReportDetails {
    @Shadow protected java.util.Map<String, String> customReportDetails;
    @Unique private java.util.Map<String, String> voxy$loginReport;

    @Override
    public void voxy$snapshotReport() {
        // Keep reports delivered later in play from changing cache selection on a Voxy reload.
        voxy$loginReport = customReportDetails == null ? null : java.util.Map.copyOf(customReportDetails);
    }

    @Override
    public String voxy$reportDetail(String key) {
        return voxy$loginReport == null ? null : voxy$loginReport.get(key);
    }

    @Inject(method = "onPacketError", at = @At("HEAD"), cancellable = true)
    private void handleDisconnectAsCrash(Packet<?> packet, Exception exception, CallbackInfo ci) {
        if (packet instanceof ClientboundLoginPacket) {
            ci.cancel();
            throw new LoadException("Force crashing due to exception during on game join", exception);
        }
    }
}
