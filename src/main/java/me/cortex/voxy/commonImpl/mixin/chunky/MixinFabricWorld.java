package me.cortex.voxy.commonImpl.mixin.chunky;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

@Pseudo
@Mixin(targets = "org.popcraft.chunky.platform.FabricWorld", remap = false)
public abstract class MixinFabricWorld {
    @Shadow @Final private ServerLevel world;
    @Unique private boolean voxy$reportedIngest;
    @Unique private boolean voxy$reportedFailure;

    // Chunky holds a ticket until its continuation runs. Read the finished chunk on
    // the server thread before returning the result to that continuation.
    @ModifyExpressionValue(method = "getChunkAtAsync(II)Ljava/util/concurrent/CompletableFuture;",
            at = @At(value = "INVOKE", target = "Lorg/popcraft/chunky/mixin/ServerChunkCacheMixin;invokeGetChunkFutureMainThread(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Ljava/util/concurrent/CompletableFuture;"),
            require = 0)
    private CompletableFuture<ChunkResult<ChunkAccess>> voxy$captureGeneratedChunk(
            CompletableFuture<ChunkResult<ChunkAccess>> future) {
        var session = VoxyCommon.getInstance();
        if (session == null || !session.isRunning()) return future;
        var id = WorldIdentifier.of(world);
        if (id == null || !session.isIngestEnabled(id)) return future;
        return future.thenApplyAsync(result -> {
            if (VoxyCommon.getInstance() != session || !session.isRunning()) return result;
            if (!(result.orElse(null) instanceof LevelChunk chunk) || chunk.getLevel() != world) return result;
            try {
                if (VoxelIngestService.tryIngestChunk(session, id, chunk) && !voxy$reportedIngest) {
                    voxy$reportedIngest = true;
                    String message = "Queued first Chunky chunk " + chunk.getPos() + " in " + id.key.identifier()
                            + " for cache " + id.getWorldId();
                    if (VoxyCommon.isVerificationFlagOn("debugChunky")) Logger.info(message);
                    else Logger.debug(() -> message);
                }
            } catch (RuntimeException ex) {
                // A cache failure must not stop pregeneration or prevent ticket removal.
                if (!voxy$reportedFailure) {
                    voxy$reportedFailure = true;
                    Logger.warn("Voxy could not ingest a Chunky chunk in", id.key.identifier(), ex);
                }
            }
            return result;
        }, world.getServer());
    }
}
