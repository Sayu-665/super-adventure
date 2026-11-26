package dev.longview.client;

import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decides which of the game's pipelines LOD terrain is drawn with.
 *
 * <p>Normally that is the chunk terrain pipelines. Iris, however, only re-shades the chunk
 * terrain that the chunk renderer itself draws; what it does support for everything else is the
 * game's "block" pipelines (the ones pistons and falling blocks use), which carry a plain model
 * offset. So while an Iris shader pack is active, LOD terrain goes through those instead and is
 * shaded by the pack's terrain program like any other block geometry.
 *
 * <p>Vitrail is deliberately not treated this way: with a pack loaded it expects its own vertex
 * layout on the block pipelines, so LOD terrain stays on the terrain pipelines there and is
 * drawn with the game's own shading.
 */
public final class ShaderCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final Object IRIS_API;
    private static final MethodHandle IRIS_PACK_IN_USE;
    /**
     * Translucent LOD terrain (in practice: water) while a shader pack is active. A pipeline of
     * our own, identical to the game's translucent block pipeline, so that it can be registered
     * with Iris as "translucent terrain" and be shaded by the pack's water program instead of
     * its generic block program.
     */
    private static RenderPipeline translucent;

    static {
        Object api = null;
        MethodHandle inUse = null;
        if (FabricLoader.getInstance().isModLoaded("iris")) {
            try {
                Class<?> type = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                api = lookup.findStatic(type, "getInstance", MethodType.methodType(type)).invoke();
                inUse = lookup.findVirtual(type, "isShaderPackInUse", MethodType.methodType(boolean.class));
            } catch (Throwable t) {
                LOGGER.warn("Iris is installed but its API could not be reached; assuming no shader pack", t);
                api = null;
                inUse = null;
            }
        }
        IRIS_API = api;
        IRIS_PACK_IN_USE = inUse;
    }

    /** Pipeline for translucent LOD terrain in block mode. Render thread only. */
    public static RenderPipeline translucentPipeline() {
        if (translucent == null) {
            translucent = RenderPipelines.TRANSLUCENT_BLOCK;
            if (IRIS_API != null) {
                try {
                    RenderPipeline own = RenderPipeline.builder(RenderPipelines.BLOCK_SNIPPET)
                            .withLocation(Identifier.fromNamespaceAndPath("longview", "pipeline/lod_translucent"))
                            .withShaderDefine("ALPHA_CUTOUT", 0.1F)
                            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                            .withDepthStencilState(DepthStencilState.DEFAULT)
                            .build();
                    Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                    Class<?> program = Class.forName("net.irisshaders.iris.api.v0.IrisProgram");
                    Object water = program.getField("TRANSLUCENT").get(null);
                    api.getMethod("assignPipeline", RenderPipeline.class, program).invoke(IRIS_API, own, water);
                    translucent = own;
                } catch (Throwable t) {
                    LOGGER.warn("Could not register a translucent pipeline with Iris; distant water will use the block program", t);
                }
            }
        }
        return translucent;
    }

    private ShaderCompat() {
    }

    public static boolean shaderPackActive() {
        if (IRIS_PACK_IN_USE == null) {
            return false;
        }
        try {
            return (boolean) IRIS_PACK_IN_USE.invoke(IRIS_API);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Whether to draw through the block pipelines this frame. */
    public static boolean useBlockPipelines(LongviewConfig config) {
        return switch (config.pipelines) {
            case "block" -> true;
            case "terrain" -> false;
            default -> shaderPackActive();
        };
    }
}
