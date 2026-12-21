package me.cortex.voxy.commonImpl.mixin.minecraft;

import me.cortex.voxy.commonImpl.IWorldGetIdentifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.BiomeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel {
    @Shadow public abstract long getSeed();

    // Match both the integrated client and the biome seed used by older versions of Level.
    @Inject(method = "<init>", at = @At("TAIL"))
    private void voxy$setBiomeSeed(CallbackInfo ci) {
        ((IWorldGetIdentifier)this).voxy$setBiomeSeed(BiomeManager.obfuscateSeed(this.getSeed()));
    }
}
