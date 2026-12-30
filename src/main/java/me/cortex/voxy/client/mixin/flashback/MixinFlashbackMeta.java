package me.cortex.voxy.client.mixin.flashback;

import com.google.gson.JsonObject;
import com.moulberry.flashback.record.FlashbackMeta;
import me.cortex.voxy.client.compat.IFlashbackMeta;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;

@Mixin(value = FlashbackMeta.class, remap = false)
public class MixinFlashbackMeta implements IFlashbackMeta {
    @Unique private File voxyPath;
    @Unique private String voxyWorldId;
    @Unique private String voxyReportScope;
    @Unique private Long voxyBiomeSeed;
    @Unique private boolean voxyDimensionPath;

    @Override
    public void setVoxyDimensionPath(boolean enabled) { this.voxyDimensionPath = enabled; }

    @Override
    public boolean getVoxyDimensionPath() { return this.voxyDimensionPath; }

    @Override
    public void setVoxyBiomeSeed(Long seed) { this.voxyBiomeSeed = seed; }

    @Override
    public Long getVoxyBiomeSeed() { return this.voxyBiomeSeed; }

    @Override
    public void setVoxyReportScope(String scope) { this.voxyReportScope = scope; }

    @Override
    public String getVoxyReportScope() { return this.voxyReportScope; }

    @Override
    public void setVoxyWorldId(String id) { this.voxyWorldId = id; }

    @Override
    public String getVoxyWorldId() { return this.voxyWorldId; }

    @Override
    public void setVoxyPath(File path) {
        this.voxyPath = path;
    }

    @Override
    public File getVoxyPath() {
        return this.voxyPath;
    }

    @Inject(method = "toJson", at = @At("RETURN"))
    private void voxy$injectSaveVoxyPath(CallbackInfoReturnable<JsonObject> cir) {
        var val = cir.getReturnValue();
        if (val != null) ((IFlashbackMeta)this).voxy$writeCache(val);
    }

    @Inject(method = "fromJson", at = @At("RETURN"))
    private static void voxy$injectGetVoxyPath(JsonObject meta, CallbackInfoReturnable<FlashbackMeta> cir) {
        var val = cir.getReturnValue();
        if (val != null && meta != null) ((IFlashbackMeta)val).voxy$readCache(meta);
    }
}
