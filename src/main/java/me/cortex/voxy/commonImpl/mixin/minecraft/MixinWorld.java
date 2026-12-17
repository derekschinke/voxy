package me.cortex.voxy.commonImpl.mixin.minecraft;

import me.cortex.voxy.commonImpl.IWorldGetIdentifier;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Level.class)
public class MixinWorld implements IWorldGetIdentifier {
    //Volatile because MixinClientLevel replaces it after Level's constructor, and other threads read it later
    @Unique
    private volatile WorldIdentifier identifier;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void voxy$injectIdentifier(WritableLevelData properties,
                                       ResourceKey<Level> key,
                                       RegistryAccess registryManager,
                                       Holder<DimensionType> dimensionEntry,
                                       boolean isClient,
                                       int maxChainedNeighborUpdates,
                                       CallbackInfo ci) {
        if (key != null) {
            //26.4 dropped the seed from the Level constructor and LevelData, so the identifier starts
            //with seed 0. In singleplayer, MixinClientLevel sets the real seed at the end of its constructor.
            this.identifier = new WorldIdentifier(key, 0L, dimensionEntry == null?null:dimensionEntry.unwrapKey().orElse(null));
        } else {
            this.identifier = null;
        }
    }

    @Override
    public WorldIdentifier voxy$getIdentifier() {
        return this.identifier;
    }

    @Override
    public void voxy$setBiomeSeed(long biomeSeed) {
        var current = this.identifier;
        if (current != null) {
            this.identifier = new WorldIdentifier(current.key, biomeSeed, current.dimension);
        }
    }
}
