package io.github.minelzu.wgpu_mcsave_viewer.mixin;

import io.github.minelzu.wgpu_mcsave_viewer.ArgosCapture;
import net.minecraft.world.chunk.light.LightStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Notes which Sections receive a light nibble, independently of block changes.
 *
 * <p>The hook sits on the storage write rather than on the update queue so a Section is marked even
 * when the engine postpones the visible light update to a later tick; the read still happens at the
 * end of the tick that marked it.
 */
@Mixin(LightStorage.class)
public abstract class LightStorageSetMixin {
    @Inject(method = "set(JI)V", at = @At("HEAD"))
    private void argos$recordLightChange(long blockPos, int value, CallbackInfo ci) {
        ArgosCapture.get().onLightChanged(blockPos);
    }
}
