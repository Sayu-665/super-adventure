package dev.longview.client;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Entry point and glue: follows the client's world, captures chunks, hosts the commands. */
public final class LongviewClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final byte PENDING = 0;
    private static final byte CLEAN = 1;
    private static final byte DIRTY = 2;
    private static final int CAPTURES_PER_TICK = 8;
    private static final int RECAPTURE_DELAY_TICKS = 40;

    private static LongviewClient instance;

    private LongviewConfig config;
    private final ChunkTracker chunks = new ChunkTracker();
    private LodRenderer renderer;
    private LodWorld world;
    private ClientLevel level;
    /** Capture state per loaded chunk. */
    private final Long2ByteOpenHashMap captureState = new Long2ByteOpenHashMap();
    private final Long2IntOpenHashMap dueAt = new Long2IntOpenHashMap();
    private final LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
    private final ConcurrentHashMap<Integer, Optional<Biome>> biomeCache = new ConcurrentHashMap<>();
    private volatile Registry<Biome> biomeRegistry;
    private volatile dev.longview.core.Palette biomePalette;

    public static LongviewClient get() {
        return instance;
    }

    public LongviewConfig config() {
        return config;
    }

    /** Capture statistics for the current world, or null when none is open. */
    public String captureStatus() {
        LodWorld w = world;
        return w == null ? null : String.format("%d chunks captured, %.1f ms each, %d tiles stored", w.chunksIngested(), w.averageIngestMillis(), w.storedTiles());
    }

    public ChunkTracker chunks() {
        return chunks;
    }

    public LodRenderer renderer() {
        return renderer;
    }

    /** Whether LOD terrain is being drawn, i.e. whether fog and far plane should make room. */
    public boolean active() {
        return config.enabled && world != null;
    }

    @Override
    public void onInitializeClient() {
        instance = this;
        config = LongviewConfig.load();
        renderer = new LodRenderer(this);
        captureState.defaultReturnValue((byte) -1);

        ClientChunkEvents.CHUNK_LOAD.register(this::onChunkLoad);
        ClientChunkEvents.CHUNK_UNLOAD.register(this::onChunkUnload);
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> closeWorld());
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registries) -> dispatcher.register(
                ClientCommands.literal("longview")
                        .executes(ctx -> status(ctx.getSource()))
                        .then(ClientCommands.literal("on").executes(ctx -> setEnabled(ctx.getSource(), true)))
                        .then(ClientCommands.literal("off").executes(ctx -> setEnabled(ctx.getSource(), false)))
                        .then(ClientCommands.literal("distance").then(ClientCommands.argument("chunks", IntegerArgumentType.integer(16, 1024)).executes(ctx -> {
                            config.lodDistanceChunks = IntegerArgumentType.getInteger(ctx, "chunks");
                            config.save();
                            ctx.getSource().sendFeedback(Component.literal("Longview distance: " + config.lodDistanceChunks + " chunks"));
                            return 1;
                        })))
                        .then(ClientCommands.literal("quality").then(ClientCommands.argument("pixels", DoubleArgumentType.doubleArg(1, 16)).executes(ctx -> {
                            config.pixelsPerVoxel = DoubleArgumentType.getDouble(ctx, "pixels");
                            config.save();
                            ctx.getSource().sendFeedback(Component.literal("Longview detail: " + config.pixelsPerVoxel + " px per voxel"));
                            return 1;
                        })))
                        .then(ClientCommands.literal("reload").executes(ctx -> {
                            config = LongviewConfig.load();
                            renderer.invalidateAll();
                            ctx.getSource().sendFeedback(Component.literal("Longview config reloaded"));
                            return 1;
                        }))));
        LOGGER.info("Longview ready: {} mesh threads, {} MiB mesh budget", config.effectiveMeshThreads(), config.effectiveMeshMemoryBytes() >> 20);
    }

    private int status(FabricClientCommandSource source) {
        if (world == null) {
            source.sendFeedback(Component.literal("Longview: no world"));
            return 1;
        }
        source.sendFeedback(Component.literal("Longview " + (config.enabled ? "on" : "off") + ": " + renderer.status()));
        source.sendFeedback(Component.literal("Stored tiles " + world.storedTiles() + ", chunks captured this session " + world.chunksIngested()
                + String.format(" (%.1f ms each)", world.averageIngestMillis())
                + ", waiting " + (queue.size() + world.pendingChunks()) + ", distance " + config.lodDistanceChunks + " chunks, "
                + config.pixelsPerVoxel + " px/voxel"));
        return 1;
    }

    private int setEnabled(FabricClientCommandSource source, boolean enabled) {
        config.enabled = enabled;
        config.save();
        source.sendFeedback(Component.literal("Longview " + (enabled ? "enabled" : "disabled")));
        return 1;
    }

    // ---- world tracking --------------------------------------------------------------------

    private void ensureWorld(ClientLevel current) {
        if (current == level) {
            return;
        }
        closeWorld();
        level = current;
        if (current == null) {
            return;
        }
        try {
            Path dir = worldDirectory(current);
            world = new LodWorld(dir, current.getMinY(), current.getHeight(), current.dimensionType().hasSkyLight(), current.getSeaLevel());
            biomeRegistry = current.registryAccess().lookupOrThrow(Registries.BIOME);
            biomePalette = world.biomes;
            renderer.setWorld(world);
            LOGGER.info("Longview opened {} ({} tiles stored)", dir, world.storedTiles());
        } catch (Exception e) {
            LOGGER.error("Longview could not open its store for this world; LOD is off here", e);
            world = null;
        }
    }

    private void closeWorld() {
        LodWorld old = world;
        world = null;
        level = null;
        renderer.setWorld(null);
        chunks.clear();
        captureState.clear();
        dueAt.clear();
        queue.clear();
        biomeCache.clear();
        if (old != null) {
            old.close();
        }
    }

    private static String sanitize(String name) {
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isEmpty() ? "_" : cleaned;
    }

    private static Path worldDirectory(ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        Path base = mc.gameDirectory.toPath().resolve("longview");
        String id;
        if (mc.getSingleplayerServer() != null) {
            Path root = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            id = "local/" + sanitize(root.getFileName().toString());
        } else {
            ServerData server = mc.getCurrentServer();
            id = "servers/" + sanitize(server != null ? server.ip : "unknown");
        }
        Identifier dimension = level.dimension().identifier();
        return base.resolve(id).resolve(sanitize(dimension.getNamespace())).resolve(sanitize(dimension.getPath()));
    }

    /** Resolves biome palette ids for the mesh builders. Safe from any thread. */
    public IntFunction<Biome> biomeLookup() {
        Registry<Biome> registry = biomeRegistry;
        dev.longview.core.Palette palette = biomePalette;
        return id -> biomeCache.computeIfAbsent(id, key -> {
            String name = palette.name(key);
            Biome biome = name == null ? null : registry.getValue(Identifier.tryParse(name));
            if (biome == null) {
                biome = registry.getValue(Identifier.withDefaultNamespace("plains"));
            }
            return Optional.ofNullable(biome);
        }).orElse(null);
    }

    // ---- capture ---------------------------------------------------------------------------

    private void onChunkLoad(ClientLevel level, LevelChunk chunk) {
        ensureWorld(level);
        ChunkPos pos = chunk.getPos();
        chunks.onLoad(pos.x(), pos.z(), chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 8, 8));
        schedule(pos.pack(), PENDING, config.captureDelayTicks);
    }

    private void onChunkUnload(ClientLevel level, LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        long key = pos.pack();
        // Last chance to record what this chunk looked like, including edits made since.
        if (world != null && level == this.level && captureState.get(key) != CLEAN) {
            capture(chunk);
        }
        captureState.remove(key);
        dueAt.remove(key);
        chunks.onUnload(pos.x(), pos.z());
    }

    /** A block changed on the client: the chunk's LOD needs refreshing once things settle. */
    public void onBlockChanged(BlockPos pos) {
        long key = ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4);
        if (captureState.get(key) == CLEAN) {
            schedule(key, DIRTY, RECAPTURE_DELAY_TICKS);
        }
    }

    private void schedule(long key, byte state, int delay) {
        captureState.put(key, state);
        dueAt.put(key, chunks.now() + delay);
        queue.enqueue(key);
    }

    private void capture(LevelChunk chunk) {
        try {
            world.ingest(ChunkSnapshot.take(chunk, level));
        } catch (Throwable t) {
            LOGGER.error("Could not snapshot chunk {}", chunk.getPos(), t);
        }
    }

    private void onTick(Minecraft mc) {
        ensureWorld(mc.level);
        chunks.tick(config.handoffDelayTicks);
        if (world == null || level == null) {
            return;
        }
        int budget = CAPTURES_PER_TICK;
        int inspected = queue.size();
        while (budget > 0 && inspected-- > 0 && world.pendingChunks() < 256) {
            long key = queue.dequeueLong();
            byte state = captureState.get(key);
            if (state != PENDING && state != DIRTY) {
                continue; // Unloaded or already handled.
            }
            if (dueAt.get(key) > chunks.now()) {
                queue.enqueue(key);
                continue;
            }
            LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), false);
            if (chunk == null) {
                captureState.remove(key);
                continue;
            }
            capture(chunk);
            captureState.put(key, CLEAN);
            dueAt.remove(key);
            budget--;
        }
    }
}
