package dev.longview.client;

import dev.longview.core.DimensionGrid;
import dev.longview.core.Downsampler;
import dev.longview.core.Palette;
import dev.longview.core.TileCodec;
import dev.longview.core.TilePos;
import dev.longview.core.TileStore;
import dev.longview.core.VoxelTile;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * All LOD data of one dimension of one world or server: the on-disk store, the palettes, and the
 * single writer thread that folds captured chunks into the tile pyramid.
 *
 * <p>Tiles are immutable, so readers (mesh builders, the renderer) never block the writer and
 * never see a half-updated tile.
 */
public final class LodWorld {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final int CACHE_TILES = 96;
    private static final long FLUSH_INTERVAL_MS = 4000;
    private static final long PROPAGATE_DELAY_MS = 250;

    public final Path dir;
    public final DimensionGrid grid;
    public final StateTable states;
    public final Palette biomes;
    public final boolean hasSkyLight;
    public final int seaLevel;

    private final TileStore store;
    private final Palette blockPalette;
    private final ScheduledExecutorService data;
    private final Downsampler downsampler;
    /** Tiles changed since the last flush. Readers consult this before the disk. */
    private final ConcurrentHashMap<Long, VoxelTile> dirty = new ConcurrentHashMap<>();
    private final LinkedHashMap<Long, VoxelTile> cache = new LinkedHashMap<>(CACHE_TILES * 2, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, VoxelTile> eldest) {
            return size() > CACHE_TILES;
        }
    };
    /** Parent tile key -> rectangle of its columns {x0, z0, x1, z1} to rebuild. Data thread only. */
    private final HashMap<Long, int[]> pendingParents = new HashMap<>();
    private final AtomicBoolean propagateScheduled = new AtomicBoolean();
    private final AtomicInteger queuedChunks = new AtomicInteger();
    private volatile Consumer<TilePos> changeListener = pos -> { };
    private volatile boolean closed;
    private volatile long chunksIngested;
    private volatile long ingestNanos;

    public LodWorld(Path dir, int minY, int height, boolean hasSkyLight, int seaLevel) throws IOException {
        this.dir = dir;
        this.grid = DimensionGrid.of(minY, height);
        this.hasSkyLight = hasSkyLight;
        this.seaLevel = seaLevel;
        this.store = new TileStore(dir.resolve("tiles"));
        this.blockPalette = new Palette(dir.resolve("blocks.txt"), "minecraft:air", dev.longview.core.Voxel.MAX_ID - 1);
        this.biomes = new Palette(dir.resolve("biomes.txt"), "minecraft:plains", 0xFFFF);
        this.states = new StateTable(blockPalette);
        this.downsampler = new Downsampler(states);
        this.data = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Longview data");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        data.scheduleWithFixedDelay(this::flushQuietly, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public void setChangeListener(Consumer<TilePos> listener) {
        this.changeListener = listener;
    }

    public boolean exists(int level, int x, int z) {
        return dirty.containsKey(TilePos.key(level, x, z)) || store.exists(new TilePos(level, x, z));
    }

    public int storedTiles() {
        return store.tileCount();
    }

    public int pendingChunks() {
        return queuedChunks.get();
    }

    public long chunksIngested() {
        return chunksIngested;
    }

    /** Average time to fold one captured chunk into its tile, in milliseconds. */
    public double averageIngestMillis() {
        long n = chunksIngested;
        return n == 0 ? 0 : ingestNanos / 1e6 / n;
    }

    /** Current contents of a tile, or null if nothing is known about it. Safe from any thread. */
    public VoxelTile load(TilePos pos) {
        long key = pos.key();
        VoxelTile tile = dirty.get(key);
        if (tile != null) {
            return tile;
        }
        synchronized (cache) {
            tile = cache.get(key);
        }
        if (tile != null) {
            return tile;
        }
        try {
            byte[] bytes = store.read(pos);
            if (bytes == null) {
                return null;
            }
            tile = TileCodec.decode(bytes);
        } catch (IOException e) {
            LOGGER.warn("Could not read LOD tile {}", pos, e);
            return null;
        }
        if (tile.height() != grid.voxelHeight(pos.level())) {
            return null; // Written for a different world height (datapack change); recapture.
        }
        synchronized (cache) {
            cache.put(key, tile);
        }
        return tile;
    }

    /** Queues a captured chunk for inclusion. Returns immediately. */
    public void ingest(ChunkSnapshot snapshot) {
        if (closed) {
            return;
        }
        queuedChunks.incrementAndGet();
        data.execute(() -> {
            long start = System.nanoTime();
            try {
                TilePos pos = new TilePos(0, snapshot.chunkX >> 2, snapshot.chunkZ >> 2);
                VoxelTile tile = load(pos);
                if (tile == null) {
                    tile = VoxelTile.empty(grid.voxelHeight(0));
                }
                int x0 = (snapshot.chunkX & 3) * 16;
                int z0 = (snapshot.chunkZ & 3) * 16;
                put(pos, snapshot.applyTo(tile, grid, states, biomes), x0, z0, x0 + 16, z0 + 16);
                chunksIngested++;
            } catch (Throwable t) {
                LOGGER.error("Failed to capture chunk {}, {}", snapshot.chunkX, snapshot.chunkZ, t);
            } finally {
                ingestNanos += System.nanoTime() - start;
                queuedChunks.decrementAndGet();
            }
        });
    }

    /** Publishes a new version of a tile in which the columns {@code [x0, x1) x [z0, z1)} changed. */
    private void put(TilePos pos, VoxelTile tile, int x0, int z0, int x1, int z1) {
        dirty.put(pos.key(), tile);
        changeListener.accept(pos);
        if (pos.level() < TilePos.MAX_LEVEL) {
            // The same area in the parent: half the size, offset into this tile's quadrant.
            int half = VoxelTile.SIZE / 2;
            int ox = (pos.quadrant() & 1) * half;
            int oz = (pos.quadrant() >> 1) * half;
            int[] rect = {ox + (x0 >> 1), oz + (z0 >> 1), ox + ((x1 + 1) >> 1), oz + ((z1 + 1) >> 1)};
            pendingParents.merge(pos.parent().key(), rect, (a, b) -> new int[] {
                    Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3])});
            if (!closed && propagateScheduled.compareAndSet(false, true)) {
                // A short delay batches the many chunks that arrive together into one pass per parent.
                data.schedule(this::propagate, PROPAGATE_DELAY_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    /** Rebuilds every coarser tile affected by recent changes, finest level first. */
    private void propagate() {
        propagateScheduled.set(false);
        try {
            for (int level = 1; level <= TilePos.MAX_LEVEL; level++) {
                List<Map.Entry<Long, int[]>> batch = new ArrayList<>();
                for (Map.Entry<Long, int[]> e : pendingParents.entrySet()) {
                    if (TilePos.ofKey(e.getKey()).level() == level) {
                        batch.add(Map.entry(e.getKey(), e.getValue()));
                    }
                }
                for (Map.Entry<Long, int[]> e : batch) {
                    pendingParents.remove(e.getKey());
                    TilePos pos = TilePos.ofKey(e.getKey());
                    int[] r = e.getValue();
                    VoxelTile parent = load(pos);
                    if (parent == null) {
                        parent = VoxelTile.empty(grid.voxelHeight(level));
                    }
                    int half = VoxelTile.SIZE / 2;
                    for (int q = 0; q < 4; q++) {
                        int qx = (q & 1) * half;
                        int qz = (q >> 1) * half;
                        if (r[0] >= qx + half || r[2] <= qx || r[1] >= qz + half || r[3] <= qz) {
                            continue; // Nothing changed in this quadrant.
                        }
                        VoxelTile child = load(pos.child(q));
                        if (child != null) {
                            parent = downsampler.apply(parent, child, q, r[0], r[1], r[2], r[3]);
                        }
                    }
                    put(pos, parent, r[0], r[1], r[2], r[3]);
                }
            }
        } catch (Throwable t) {
            LOGGER.error("LOD propagation failed", t);
        }
    }

    private void flushQuietly() {
        try {
            flush();
        } catch (Throwable t) {
            LOGGER.error("Could not save LOD data", t);
        }
    }

    private void flush() throws IOException {
        if (dirty.isEmpty()) {
            return;
        }
        // Names first: a tile must never reach the disk before the ids it uses.
        blockPalette.save();
        biomes.save();
        for (Map.Entry<Long, VoxelTile> e : new ArrayList<>(dirty.entrySet())) {
            TilePos pos = TilePos.ofKey(e.getKey());
            VoxelTile tile = e.getValue();
            store.write(pos, TileCodec.encode(tile));
            synchronized (cache) {
                cache.put(e.getKey(), tile);
            }
            // Only drop it if it was not replaced by a newer version meanwhile.
            dirty.remove(e.getKey(), tile);
        }
    }

    /** Finishes outstanding work, saves and releases the files. Blocks briefly. */
    public void close() {
        closed = true;
        data.execute(() -> {
            propagate();
            flushQuietly();
        });
        data.shutdown();
        try {
            if (!data.awaitTermination(20, TimeUnit.SECONDS)) {
                LOGGER.warn("Timed out saving LOD data for {}", dir);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            store.close();
        } catch (IOException e) {
            LOGGER.warn("Could not close LOD store", e);
        }
    }
}
