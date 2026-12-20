package me.cortex.voxy.client.mixin.minecraft;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

//Gives the block's own shade brightness. Iris changes the result of BlockState.getShadeBrightness by the shader pack's
// ambient occlusion level, but it does not change this method on the block
@Mixin(BlockBehaviour.class)
public interface AccessorBlockBehaviour {
    @Invoker("getShadeBrightness")
    float voxy$getShadeBrightness(BlockState state, BlockGetter level, BlockPos pos);
}
