package dev.longview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.longview.client.LongviewClient;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws LOD terrain as part of the game's own terrain draws.
 *
 * <p>The three hooks wrap the calls that draw chunk layers, and the low priority makes these the
 * innermost wrappers. Whatever another mod sets up around "draw the terrain" (a shader mod
 * switching to its terrain programs and targets, for instance) is therefore still in effect while
 * the LOD tiles are drawn, and they come out shaded like any other chunk.
 */
@Mixin(value = LevelRenderer.class, priority = 500)
public abstract class LevelRendererMixin {
    private static final String RENDER_GROUP = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup("
            + "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;"
            + "Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Z)V";

    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;addMainPass("
            + "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Z)V"))
    private void longview$prepare(CallbackInfo ci) {
        LongviewClient client = LongviewClient.get();
        if (client != null) {
            client.renderer().prepare(this.levelRenderState.cameraRenderState, new Matrix4f(this.levelRenderState.cameraRenderState.viewRotationMatrix));
        }
    }

    @WrapOperation(method = "executeSolid", at = @At(value = "INVOKE", target = RENDER_GROUP))
    private void longview$opaque(ChunkSectionsToRender sections, ChunkSectionLayerGroup group, RenderPass pass, GpuSampler sampler, GpuTextureView atlas,
            boolean wireframe, Operation<Void> original) {
        original.call(sections, group, pass, sampler, atlas, wireframe);
        LongviewClient client = LongviewClient.get();
        if (client != null && !wireframe) {
            client.renderer().drawOpaque(pass, sampler, atlas);
        }
    }

    @WrapOperation(method = "executeClassicTransparency", at = @At(value = "INVOKE", target = RENDER_GROUP))
    private void longview$translucent(ChunkSectionsToRender sections, ChunkSectionLayerGroup group, RenderPass pass, GpuSampler sampler, GpuTextureView atlas,
            boolean wireframe, Operation<Void> original) {
        original.call(sections, group, pass, sampler, atlas, wireframe);
        LongviewClient client = LongviewClient.get();
        if (client != null && !wireframe) {
            client.renderer().drawTranslucent(pass, sampler, atlas);
        }
    }

    @WrapOperation(method = "executeOit", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderOit("
            + "Lcom/mojang/renderpearl/api/textures/GpuSampler;Lnet/minecraft/client/renderer/oit/OitStage;"
            + "Lnet/minecraft/client/renderer/oit/OitRenderPassProvider$Parameters;Lcom/mojang/renderpearl/api/textures/GpuTextureView;"
            + "Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"))
    private void longview$oit(ChunkSectionsToRender sections, GpuSampler sampler, OitStage stage, OitRenderPassProvider.Parameters oit, GpuTextureView atlas,
            GpuTextureView lightmap, Operation<Void> original) {
        original.call(sections, sampler, stage, oit, atlas, lightmap);
        LongviewClient client = LongviewClient.get();
        if (client != null) {
            client.renderer().drawOit(sampler, stage, oit, atlas);
        }
    }
}
