package dev.longview.mixin;

import dev.longview.client.LongviewClient;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Moves the far clipping plane out so LOD terrain is not clipped away. */
@Mixin(Camera.class)
public abstract class CameraMixin {
    @Shadow
    private float depthFar;

    @Inject(method = "update", at = @At(value = "FIELD", target = "Lnet/minecraft/client/Camera;depthFar:F", opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void longview$extendFarPlane(DeltaTracker deltaTracker, CallbackInfo ci) {
        LongviewClient client = LongviewClient.get();
        if (client != null && client.active()) {
            // Tiles are selected by horizontal distance; leave headroom for height and tile size.
            this.depthFar = Math.max(this.depthFar, client.config().lodDistanceBlocks() * 1.25F + 512.0F);
        }
    }
}
