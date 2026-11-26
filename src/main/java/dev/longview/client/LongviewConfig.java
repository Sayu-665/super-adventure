package dev.longview.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** User settings, stored as {@code config/longview.json}. */
public final class LongviewConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Master switch. Capturing terrain keeps running while this is off. */
    public boolean enabled = true;
    /** How far LOD terrain is drawn, in chunks. */
    public int lodDistanceChunks = 256;
    /**
     * Largest size, in screen pixels, a LOD voxel may have before the next finer level is used.
     * Lower is sharper and costs more memory; 2 is indistinguishable from real chunks, 4 is cheap.
     */
    public double pixelsPerVoxel = 3.0;
    /**
     * On-screen size of one block, in pixels, from which block-resolution terrain is drawn with
     * every plant and with see-through leaves exactly as real chunks are. Below it the same
     * resolution is kept but such small detail is left out.
     */
    public double detailPixels = 4.0;
    /** Mesh builder threads. 0 picks a value from the CPU core count. */
    public int meshThreads = 0;
    /**
     * Budget for LOD meshes in MiB. Detail is eased off automatically when what is on screen would
     * not fit. 0 picks a value from the memory given to the game.
     */
    public int meshMemoryMb = 0;
    /** Push render-distance fog out to the LOD distance so far terrain is not fogged away. */
    public boolean extendFog = true;
    /**
     * Which of the game's pipelines LOD terrain is drawn with: "terrain" (chunk terrain), "block"
     * (the pipelines moving blocks use, which shader mods re-shade), or "auto" to use "block"
     * whenever a shader pack is active.
     */
    public String pipelines = "auto";
    /** Skip unlit cave surfaces below sea level; they are never visible from afar. */
    public boolean caveCulling = true;
    /** Ticks a freshly loaded chunk stays LOD-drawn while the game builds its real mesh. */
    public int handoffDelayTicks = 40;
    /** Ticks to wait after a chunk arrives before capturing it, so its lighting has settled. */
    public int captureDelayTicks = 20;

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("longview.json");
    }

    public static LongviewConfig load() {
        Path path = path();
        LongviewConfig config = null;
        if (Files.exists(path)) {
            try {
                config = GSON.fromJson(Files.readString(path), LongviewConfig.class);
            } catch (Exception e) {
                LOGGER.warn("Could not read {}, using defaults", path, e);
            }
        }
        if (config == null) {
            config = new LongviewConfig();
        }
        config.sanitize();
        config.save();
        return config;
    }

    public void sanitize() {
        lodDistanceChunks = Math.clamp(lodDistanceChunks, 16, 1024);
        pixelsPerVoxel = Math.clamp(pixelsPerVoxel, 1.0, 16.0);
        detailPixels = Math.clamp(detailPixels, 1.0, 64.0);
        meshThreads = Math.clamp(meshThreads, 0, 32);
        meshMemoryMb = Math.clamp(meshMemoryMb, 0, 16384);
        if (!"terrain".equals(pipelines) && !"block".equals(pipelines)) {
            pipelines = "auto";
        }
        handoffDelayTicks = Math.clamp(handoffDelayTicks, 0, 400);
        captureDelayTicks = Math.clamp(captureDelayTicks, 1, 400);
    }

    public void save() {
        try {
            Files.createDirectories(path().getParent());
            Files.writeString(path(), GSON.toJson(this));
        } catch (IOException e) {
            LOGGER.warn("Could not save config", e);
        }
    }

    /** Scales with the machine: leave two cores for the game itself. */
    public int effectiveMeshThreads() {
        if (meshThreads > 0) {
            return meshThreads;
        }
        return Math.clamp(Runtime.getRuntime().availableProcessors() - 2, 1, 12);
    }

    public long effectiveMeshMemoryBytes() {
        if (meshMemoryMb > 0) {
            return (long) meshMemoryMb << 20;
        }
        long heap = Runtime.getRuntime().maxMemory();
        return Math.clamp(heap / 4, 384L << 20, 1536L << 20);
    }

    public int lodDistanceBlocks() {
        return lodDistanceChunks * 16;
    }
}
