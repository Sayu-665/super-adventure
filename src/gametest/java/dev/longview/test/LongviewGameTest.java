package dev.longview.test;

import dev.longview.client.LongviewClient;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * End-to-end check in a real client: explore an area with a normal render distance, then shrink
 * the render distance and confirm the remembered terrain is still drawn, sharpens under zoom, and
 * is back immediately after leaving and re-entering the world. Screenshots land in the run
 * directory's {@code screenshots} folder for comparison by eye.
 *
 * <p>{@code -Dlongview.test.radius=N} sets how many 192-block steps are explored in each
 * direction (default 1); {@code -Dlongview.test.oit=true} uses improved transparency;
 * {@code -Dlongview.test.shaderpack=true} (with Iris installed) additionally switches on a tiny
 * built-in shader pack that paints all terrain red, to show that LOD terrain goes through the
 * pack's terrain program like real chunks do.
 */
public class LongviewGameTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("LongviewTest");
    private static final int STEP = 192;

    @Override
    public void runTest(ClientGameTestContext context) {
        int radius = Integer.getInteger("longview.test.radius", 1);
        boolean oit = Boolean.getBoolean("longview.test.oit");
        context.runOnClient(mc -> {
            mc.options.renderDistance().set(8);
            mc.options.fov().set(70);
            mc.options.improvedTransparency().set(oit);
            // Capturing runs regardless; drawing is switched on once the area has been explored.
            LongviewClient.get().config().enabled = false;
            LongviewClient.get().config().lodDistanceChunks = 128;
        });
        TestWorldSave save;
        try (TestSingleplayerContext world = context.worldBuilder()
                .setUseConsistentSettings(false)
                .adjustSettings(settings -> {
                    settings.setSeed("longview");
                    settings.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
                    settings.setAllowCommands(true);
                })
                .create()) {
            save = world.getWorldSave();
            context.runOnClient(mc -> {
                if (!mc.gui.hud.isHidden()) {
                    mc.gui.hud.toggle();
                }
            });
            world.getServer().runCommand("gamemode spectator @a");
            world.getServer().runCommand("time set noon");
            world.getServer().runCommand("gamerule advance_time false");
            world.getServer().runCommand("gamerule advance_weather false");

            // Explore: visit a grid of spots so the client is sent a wide area once.
            for (int gz = -radius; gz <= radius; gz++) {
                for (int gx = -radius; gx <= radius; gx++) {
                    world.getServer().runCommand("tp @a " + gx * STEP + " 200 " + gz * STEP + " -45 30");
                    context.waitTicks(5);
                    waitForChunks(context, false);
                    context.waitTicks(70);
                }
            }
            log(context, "explored");
            context.runOnClient(mc -> LongviewClient.get().config().enabled = true);

            world.getServer().runCommand("tp @a 0 200 0 -45 22");
            context.waitTicks(5);
            waitForChunks(context, true);
            context.waitTicks(120);
            log(context, "back at centre, rd 8");
            context.takeScreenshot("1-rd8-with-lod");

            context.runOnClient(mc -> LongviewClient.get().config().enabled = false);
            context.waitTicks(10);
            context.takeScreenshot("2-rd8-vanilla-only");

            context.runOnClient(mc -> {
                LongviewClient.get().config().enabled = true;
                mc.options.renderDistance().set(2);
            });
            context.waitTicks(100);
            waitForChunks(context, true);
            context.waitTicks(60);
            log(context, "rd 2");
            context.takeScreenshot("3-rd2-with-lod");

            context.runOnClient(mc -> mc.options.fov().set(30));
            context.waitTicks(100);
            log(context, "rd 2, zoomed");
            context.takeScreenshot("4-rd2-with-lod-zoom");
            context.runOnClient(mc -> mc.options.fov().set(70));

            // Standing on the ground with a short render distance: real chunks up close, LOD
            // taking over where they end. The two must meet without gaps or doubled terrain.
            context.runOnClient(mc -> mc.options.renderDistance().set(4));
            world.getServer().runCommand("tp @a 96 200 40");
            context.waitTicks(60);
            world.getServer().runCommand("execute as @a at @s positioned over world_surface run tp @s ~ ~14 ~ -60 12");
            context.waitTicks(100);
            waitForChunks(context, true);
            context.waitTicks(100);
            log(context, "handoff, rd 4");
            context.takeScreenshot("5a-rd4-handoff-with-lod");
            context.runOnClient(mc -> LongviewClient.get().config().enabled = false);
            context.waitTicks(10);
            context.takeScreenshot("5b-rd4-handoff-vanilla-only");
            context.runOnClient(mc -> {
                LongviewClient.get().config().enabled = true;
                mc.options.renderDistance().set(2);
            });

            if (Boolean.getBoolean("longview.test.shaderpack")) {
                context.runOnClient(mc -> {
                    LongviewClient.get().config().enabled = true;
                    mc.options.renderDistance().set(4);
                });
                context.waitTicks(100);
                waitForChunks(context, true);
                context.waitTicks(60);
                context.runOnClient(LongviewGameTest::enableTestShaderPack);
                context.waitTicks(120);
                log(context, "shader pack on");
                context.takeScreenshot("5c-shaderpack-with-lod");
                context.runOnClient(mc -> LongviewClient.get().config().enabled = false);
                context.waitTicks(10);
                context.takeScreenshot("5d-shaderpack-vanilla-only");
                context.runOnClient(mc -> {
                    LongviewClient.get().config().enabled = true;
                    setShaders(false);
                    mc.options.renderDistance().set(2);
                });
                context.waitTicks(60);
            }

            // Low and level: the horizon view where seams and water artefacts would show.
            world.getServer().runCommand("tp @a 0 110 0 -45 5");
            context.waitTicks(100);
            waitForChunks(context, true);
            context.waitTicks(60);
            log(context, "low view");
            context.takeScreenshot("5-rd2-low-view");
        }

        // Rejoin: everything must come back from disk without visiting anything again.
        try (TestSingleplayerContext world = save.open()) {
            context.waitTicks(40);
            log(context, "2 s after rejoin");
            context.takeScreenshot("6-rejoin-after-2s");
            waitForChunks(context, true);
            context.waitTicks(100);
            log(context, "rejoin settled");
            context.takeScreenshot("7-rejoin-settled");
        }
    }

    /**
     * Waits until the server has sent every chunk it is going to send around the player, and
     * optionally until the game has meshed them. (The framework's own helper expects a full
     * square of chunks, which a server never sends after a long teleport.)
     */
    private static void waitForChunks(ClientGameTestContext context, boolean rendered) {
        context.waitFor(mc -> {
            if (mc.level == null || mc.player == null) {
                return false;
            }
            int radius = mc.options.getEffectiveRenderDistance();
            ChunkPos centre = mc.player.chunkPosition();
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    long ex = Math.max(0, Math.abs(dx) - 1);
                    long ez = Math.max(0, Math.abs(dz) - 1);
                    if (ex * ex + ez * ez < (long) radius * radius && !mc.level.getChunkSource().hasChunk(centre.x() + dx, centre.z() + dz)) {
                        return false;
                    }
                }
            }
            return !rendered || mc.levelRenderer.hasRenderedAllSections();
        }, 20000);
    }

    /** Writes a minimal OptiFine-format pack that tints terrain red and tells Iris to use it. */
    private static void enableTestShaderPack(Minecraft mc) {
        try {
            Path shaders = mc.gameDirectory.toPath().resolve("shaderpacks").resolve("LongviewTestPack").resolve("shaders");
            Files.createDirectories(shaders);
            String vertex = """
                    #version 330 compatibility
                    out vec2 texcoord;
                    out vec2 lmcoord;
                    out vec4 glcolor;
                    void main() {
                        gl_Position = ftransform();
                        texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
                        lmcoord = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;
                        glcolor = gl_Color;
                    }
                    """;
            String fragment = """
                    #version 330 compatibility
                    uniform sampler2D gtexture;
                    uniform sampler2D lightmap;
                    in vec2 texcoord;
                    in vec2 lmcoord;
                    in vec4 glcolor;
                    /* RENDERTARGETS: 0 */
                    layout(location = 0) out vec4 color;
                    void main() {
                        color = texture(gtexture, texcoord) * glcolor * texture(lightmap, lmcoord);
                        if (color.a < 0.1) discard;
                        color.rgb = mix(color.rgb, vec3(TINT), 0.6);
                    }
                    """;
            Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), vertex);
            Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), fragment.replace("TINT", "1.0, 0.0, 0.0"));
            Files.writeString(shaders.resolve("gbuffers_water.vsh"), vertex);
            Files.writeString(shaders.resolve("gbuffers_water.fsh"), fragment.replace("TINT", "0.0, 1.0, 0.0"));
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object config = iris.getMethod("getIrisConfig").invoke(null);
            config.getClass().getMethod("setShaderPackName", String.class).invoke(config, "LongviewTestPack");
            setShaders(true);
        } catch (Exception e) {
            throw new IllegalStateException("Could not enable the test shader pack (is Iris installed?)", e);
        }
    }

    private static void setShaders(boolean enabled) {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object config = iris.getMethod("getIrisConfig").invoke(null);
            config.getClass().getMethod("setShadersEnabled", boolean.class).invoke(config, enabled);
            config.getClass().getMethod("save").invoke(config); // reload() re-reads the file
            iris.getMethod("reload").invoke(null);
            LOGGER.info("Shaders {}: pack in use = {}", enabled ? "on" : "off", iris.getMethod("getCurrentPackName").invoke(null));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void log(ClientGameTestContext context, String when) {
        context.runOnClient(mc -> LOGGER.info("[{}] {} | {}", when, LongviewClient.get().renderer().status(), LongviewClient.get().captureStatus()));
    }
}
