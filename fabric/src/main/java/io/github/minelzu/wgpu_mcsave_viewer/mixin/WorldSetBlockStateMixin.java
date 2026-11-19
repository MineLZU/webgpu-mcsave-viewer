package io.github.minelzu.wgpu_mcsave_viewer.mixin;

import io.github.minelzu.wgpu_mcsave_viewer.ArgosCapture;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Reports blocks that actually changed, at the single place every mutation funnels through. */
@Mixin(World.class)
public abstract class WorldSetBlockStateMixin {
    @Inject(method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
            at = @At("RETURN"))
    private void argos$recordBlockChange(BlockPos pos, BlockState state, int flags, int maxUpdateDepth,
                                         CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            ArgosCapture.get().onBlockChanged((World) (Object) this, pos);
        }
    }
}
