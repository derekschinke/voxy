package me.cortex.voxy.client.mixin.iris;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.uniforms.custom.cached.CachedUniform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.IdentityHashMap;
import java.util.Map;

/** Iris 1.12 uses buffer bindings. Store the Voxy patch indices on the owning Iris pipeline. */
@Mixin(value = CustomUniforms.class, remap = false, priority = 1100)
public abstract class MixinCustomUniforms {
    @Unique private final Map<Object, Object2IntMap<CachedUniform>> voxy$locationMap = new IdentityHashMap<>();
}
