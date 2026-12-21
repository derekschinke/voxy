package me.cortex.voxy.common;

import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import java.util.function.Predicate;

public class MixinConfig implements IMixinConfigPlugin {
    private String mixinPackage;
    private final Predicate<String> isModLoaded;

    public MixinConfig() {
        this(id -> FabricLoader.getInstance().isModLoaded(id));
    }

    MixinConfig(Predicate<String> isModLoaded) {
        this.isModLoaded = isModLoaded;
    }

    @Override
    public void onLoad(String mixinPackage) {
        this.mixinPackage = mixinPackage + ".";
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixin) {
        if (mixin.startsWith(this.mixinPackage)) {
            var pth = mixin.substring(this.mixinPackage.length());
            if (!pth.contains(".")) return true;
            var targetMod = pth.substring(0, pth.indexOf('.'));
            return this.isModLoaded.test(targetMod);
        }
        return true;
    }
}
