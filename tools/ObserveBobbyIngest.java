package vktest.mixin;

import me.cortex.voxy.common.world.service.VoxelIngestService;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Test-driver diagnostic that observes the caller and accepted result. */
@Mixin(value = VoxelIngestService.class, remap = false)
public class ObserveBobbyIngest {
    @Inject(method = "tryAutoIngestChunk", at = @At("RETURN"))
    private static void configCheck$observe(LevelChunk chunk, CallbackInfoReturnable<Boolean> result) {
        for (var element : Thread.currentThread().getStackTrace()) {
            String name = element.getMethodName();
            if (name.contains("voxy$captureChunkBeforeUnload") || name.contains("voxy$injectIngest")
                    || name.contains("voxy$ingestOnAdd")) {
                System.out.println("[BobbyIngest] " + name + " " + result.getReturnValue() + " " + chunk.getPos());
                break;
            }
        }
    }
}
