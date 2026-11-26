package dev.longview.client;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;

/**
 * Knows which chunks the regular renderer is showing right now, so LOD terrain can leave exactly
 * those out. When in doubt a chunk counts as not shown: drawing a chunk twice is harmless, a hole
 * in the world is not.
 */
public final class ChunkTracker {
    private static final boolean SODIUM = FabricLoader.getInstance().isModLoaded("sodium");

    /** Chunk -> tick it arrived at, in the upper bits, and its surface height in the lower 12. */
    private final Long2IntOpenHashMap loaded = new Long2IntOpenHashMap();
    private int tick;
    private int handoffDelay = 40;
    private double camX;
    private double camY;
    private double camZ;
    private int centerX;
    private int centerZ;
    private int radius;

    public ChunkTracker() {
        loaded.defaultReturnValue(Integer.MIN_VALUE);
    }

    public void clear() {
        loaded.clear();
    }

    public void tick(int handoffDelay) {
        this.tick++;
        this.handoffDelay = handoffDelay;
    }

    public int now() {
        return tick;
    }

    public void onLoad(int cx, int cz, int surfaceY) {
        loaded.put(ChunkPos.pack(cx, cz), (tick << 12) | (Math.clamp(surfaceY + 2048, 0, 4095)));
    }

    public void onUnload(int cx, int cz) {
        loaded.remove(ChunkPos.pack(cx, cz));
    }

    public boolean isLoaded(int cx, int cz) {
        return loaded.containsKey(ChunkPos.pack(cx, cz));
    }

    public int loadedCount() {
        return loaded.size();
    }

    /** Render distance in chunks, or 0 while no level is being rendered. */
    public int realRadius() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null ? 0 : mc.options.getEffectiveRenderDistance();
    }

    public void setView(double camX, double camY, double camZ, int radius) {
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.centerX = (int) Math.floor(camX) >> 4;
        this.centerZ = (int) Math.floor(camZ) >> 4;
        this.radius = radius;
    }

    /** Whether the regular renderer can be relied on to draw this chunk in the current frame. */
    public boolean isReal(int cx, int cz) {
        if (radius <= 0) {
            return false;
        }
        int packed = loaded.get(ChunkPos.pack(cx, cz));
        if (packed == Integer.MIN_VALUE) {
            return false;
        }
        // The game needs a moment to mesh a new chunk; LOD keeps covering it meanwhile.
        if (tick - (packed >> 12) < handoffDelay) {
            return false;
        }
        // Chunks are only meshed once all four neighbours are present.
        if (!isLoaded(cx - 1, cz) || !isLoaded(cx + 1, cz) || !isLoaded(cx, cz - 1) || !isLoaded(cx, cz + 1)) {
            return false;
        }
        // The vanilla visibility rule: a circle in chunk units with one chunk of slack.
        long dx = Math.max(0, Math.abs(cx - centerX) - 1);
        long dz = Math.max(0, Math.abs(cz - centerZ) - 1);
        if (dx * dx + dz * dz >= (long) radius * radius) {
            return false;
        }
        int surfaceY = (packed & 4095) - 2048;
        double limit = radius * 16.0;
        if (SODIUM) {
            // Sodium draws a section when the nearest point of its box, grown by one block, is
            // inside a cylinder of the render distance around the camera. Mirror that, erring by
            // half a block towards "not shown" so a chunk on the rim is drawn twice for a moment
            // rather than not at all.
            double nx = Math.max(0, Math.max(cx * 16 - 1 - camX, camX - (cx * 16 + 17)));
            double nz = Math.max(0, Math.max(cz * 16 - 1 - camZ, camZ - (cz * 16 + 17)));
            int sectionY = Math.floorDiv(surfaceY, 16) * 16;
            double ny = Math.max(0, Math.max(sectionY - 1 - camY, camY - (sectionY + 17)));
            double edge = limit - 0.5;
            return nx * nx + nz * nz < edge * edge && ny < limit - 16;
        }
        // Vanilla drops sections further than the render distance above or below the camera.
        return Math.abs(camY - surfaceY) < limit - 16;
    }
}
