package voxybench;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import voxybenchdata.Counters;

@Mixin(targets = "me.cortex.voxy.client.ClientSessionEvents", remap = false)
abstract class Session {
    @Inject(method = "sessionStart", at = @At("HEAD"))
    private static void begin(CallbackInfo ci) { Counters.start(); }

    @Inject(method = "sessionEnd", at = @At("HEAD"))
    private static void end(CallbackInfo ci) { Counters.report(); }
}

@Mixin(targets = "me.cortex.voxy.common.world.WorldUpdater", remap = false)
abstract class Ingest {
    @Inject(method = "insertUpdate(Lme/cortex/voxy/common/world/WorldEngine;Lme/cortex/voxy/common/voxelization/VoxelizedSection;)V",
            at = @At("RETURN"))
    private static void complete(CallbackInfo ci) { Counters.record(0, 1); }
}

@Mixin(targets = "me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper", remap = false)
abstract class Mip {
    @Inject(method = "mipSection", at = @At("RETURN"))
    private static void complete(CallbackInfo ci) { Counters.record(1, 1); }
}

@Mixin(targets = "me.cortex.voxy.client.core.rendering.building.RenderDataFactory", remap = false)
abstract class Mesh {
    @Inject(method = "generateMesh(Lme/cortex/voxy/common/world/WorldSection;)Lme/cortex/voxy/client/core/rendering/building/BuiltSection;",
            at = @At("RETURN"))
    private void complete(CallbackInfoReturnable<Object> result) { Counters.record(2, 1); }
}

@Mixin(targets = "me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager", remap = false)
abstract class Upload {
    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/common/util/AllocationArena;getSize()J"))
    private long scratch(long elements) {
        Counters.record(3, 1);
        Counters.record(4, elements * 8);
        return elements;
    }

    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lit/unimi/dsi/fastutil/ints/Int2IntOpenHashMap;size()I"))
    private int copies(int count) {
        Counters.record(5, count);
        return count;
    }
}
