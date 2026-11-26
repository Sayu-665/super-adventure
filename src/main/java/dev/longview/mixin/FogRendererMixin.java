package dev.longview.mixin;

import dev.longview.client.LongviewClient;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The game hides the edge of the loaded world behind "render distance fog". With LOD terrain
 * beyond that edge the fog has to start where the LOD ends instead. Only that one fog band is
 * touched: weather, water, lava, blindness and biome fog are left exactly as computed, and a
 * value that something else already pushed further out is kept.
 */
@Mixin(value = FogRenderer.class, priority = 900)
public abstract class FogRendererMixin {
    @Inject(method = "setupFog", at = @At("RETURN"))
    private void longview$extendRenderDistanceFog(Camera camera, int renderDistanceInChunks, DeltaTracker deltaTracker, float darkenWorldAmount, ClientLevel level,
            CallbackInfoReturnable<FogData> cir) {
        LongviewClient client = LongviewClient.get();
        if (client == null || !client.active() || !client.config().extendFog) {
            return;
        }
        FogData fog = cir.getReturnValue();
        float end = client.config().lodDistanceBlocks();
        if (fog != null && fog.renderDistanceEnd < end) {
            fog.renderDistanceEnd = end;
            fog.renderDistanceStart = end - Math.clamp(end / 10.0F, 64.0F, 512.0F);
        }
    }
}
