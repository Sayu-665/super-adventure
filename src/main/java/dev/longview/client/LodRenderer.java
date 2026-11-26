package dev.longview.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.longview.core.LodSelector;
import dev.longview.core.TilePos;
import dev.longview.core.VoxelTile;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.DynamicGpuDataStorageMapped;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the GPU side: which tiles have meshes, which are drawn this frame, and the draw calls.
 *
 * <p>Everything is drawn with the game's own terrain pipelines, inside the game's own terrain
 * render passes, with the game's own uniforms. To the rest of the renderer (and to anything that
 * replaces terrain shaders) LOD tiles are just more chunk sections.
 */
public final class LodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
    private static final int SOLID = ChunkSectionLayer.SOLID.ordinal();
    private static final int CUTOUT = ChunkSectionLayer.CUTOUT.ordinal();
    private static final int TRANSLUCENT = ChunkSectionLayer.TRANSLUCENT.ordinal();
    private static final Vector4f WHITE = new Vector4f(1.0f, 1.0f, 1.0f, 1.0f);
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static final long FADE_MS = 350;
    private static final long REBUILD_INTERVAL_MS = 400;
    private static final int SIDE_PLANES = FrustumIntersection.PLANE_MASK_NX | FrustumIntersection.PLANE_MASK_PX
            | FrustumIntersection.PLANE_MASK_NY | FrustumIntersection.PLANE_MASK_PY;

    private static final class Entry {
        final int level;
        final int x;
        final int z;
        final GpuBuffer[] buffers = new GpuBuffer[LAYERS.length];
        final int[] vertexCount = new int[LAYERS.length];
        final VertexFormat[] format = new VertexFormat[LAYERS.length];
        int[][] blockStart;
        boolean ready;
        boolean queued;
        boolean stale;
        long lastUsed;
        long bytes;
        long readySince;
        long builtAt;
        /** Level 0 only: whether the mesh on the GPU is the full-detail variant. */
        boolean detail;

        Entry(int level, int x, int z) {
            this.level = level;
            this.x = x;
            this.z = z;
        }

        long key() {
            return TilePos.key(level, x, z);
        }
    }

    private record Result(int session, TilePos pos, TileMesher.Mesh mesh, boolean detail) {
    }

    private record Request(Entry entry, double distance, boolean detail) {
    }

    private final LongviewClient client;
    private final Long2ObjectOpenHashMap<Entry> entries = new Long2ObjectOpenHashMap<>();
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<TilePos> changed = new ConcurrentLinkedQueue<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final LodSelector selector = new LodSelector();
    private final LodSelector.Params params = new LodSelector.Params();
    private final FrustumIntersection frustum = new FrustumIntersection();
    private final Matrix4f viewProjection = new Matrix4f();
    private final List<Entry> selected = new ArrayList<>();
    private final List<Request> requests = new ArrayList<>();
    @SuppressWarnings("unchecked")
    private final List<RenderPass.Draw<GpuBufferSlice[]>>[] draws = new List[LAYERS.length];

    private ExecutorService pool;
    private int poolThreads;
    private final ThreadLocal<TileMesher> meshers = ThreadLocal.withInitial(TileMesher::new);
    private LodWorld world;
    private int session;
    private TileMesher.Context context;
    private Object contextModels;
    private VertexFormat[] liveFormats = new VertexFormat[LAYERS.length];
    private long frame;
    private long meshBytes;
    private boolean frameActive;
    private GpuBufferSlice terrainUbo;
    /**
     * Per-tile origin uniforms. Deliberately not the game's shared chunk-section storage: that one
     * is switched between a uniform and a vertex-buffer flavour depending on how the game draws
     * its own chunks, and writing the other flavour into it would pull its buffer out from under
     * the game mid-frame.
     */
    private DynamicGpuDataStorageMapped<DynamicGpuData.ChunkSectionInfo> sectionStorage;
    /** Per-tile transforms for the block pipelines; see {@link ShaderCompat}. */
    private DynamicGpuDataStorageMapped<DynamicGpuData.Transform> transformStorage;
    private GpuBufferSlice[] transformUbos;
    private boolean blockMode;
    private GpuBufferSlice[] sectionUbos;
    private int maxIndices;
    private double camX;
    private double camY;
    private double camZ;
    private boolean zoomed;
    private int drawnTiles;
    private long drawnVertices;
    private final long[] drawnPerLayer = new long[LAYERS.length];
    private final int[] drawnPerLevel = new int[TilePos.MAX_LEVEL + 1];
    private long nowMs;
    /**
     * Multiplier on the configured voxel size, raised automatically while the meshes in use do
     * not fit the memory budget and lowered again when there is room. 1 means "as configured".
     */
    private double quality = 1.0;

    public LodRenderer(LongviewClient client) {
        this.client = client;
        for (int i = 0; i < draws.length; i++) {
            draws[i] = new ArrayList<>();
        }
    }

    // ---- lifecycle -------------------------------------------------------------------------

    /** Switches to another world (or none). Client thread. */
    public void setWorld(LodWorld world) {
        session++;
        releaseAll();
        this.world = world;
        this.context = null;
        this.contextModels = null;
        changed.clear();
        if (world != null) {
            world.setChangeListener(changed::add);
        }
    }

    private void releaseAll() {
        for (Entry e : entries.values()) {
            release(e);
        }
        entries.clear();
        meshBytes = 0;
        frameActive = false;
        for (List<?> list : draws) {
            list.clear();
        }
        Result r;
        while ((r = results.poll()) != null) {
            r.mesh.free();
            inFlight.decrementAndGet();
        }
    }

    private void release(Entry e) {
        for (int l = 0; l < LAYERS.length; l++) {
            if (e.buffers[l] != null) {
                e.buffers[l].close();
                e.buffers[l] = null;
            }
            e.vertexCount[l] = 0;
        }
        meshBytes -= e.bytes;
        e.bytes = 0;
        e.ready = false;
    }

    /** Forces every mesh to be rebuilt (resource reload, settings that change geometry). */
    public void invalidateAll() {
        for (Entry e : entries.values()) {
            e.stale = true;
        }
    }

    public String status() {
        int ready = 0;
        for (Entry e : entries.values()) {
            if (e.ready) {
                ready++;
            }
        }
        StringBuilder levels = new StringBuilder();
        for (int l = 0; l < drawnPerLevel.length; l++) {
            levels.append(l == 0 ? "" : "/").append(drawnPerLevel[l]);
        }
        return "tiles drawn " + drawnTiles + " (L0.." + TilePos.MAX_LEVEL + ": " + levels + "), " + (drawnVertices / 4000) + "k quads (solid " + (drawnPerLayer[SOLID] / 4000)
                + "k, cutout " + (drawnPerLayer[CUTOUT] / 4000) + "k, translucent " + (drawnPerLayer[TRANSLUCENT] / 4000) + "k), meshes " + ready
                + " (" + (meshBytes >> 20) + " MiB), building " + inFlight.get() + (zoomed ? ", zoom detail active" : "")
                + (blockMode ? ", block pipelines (shader pack)" : "") + (quality > 1.01 ? String.format(", detail eased x%.2f to fit the memory budget", quality) : "");
    }

    private void ensurePool() {
        int threads = client.config().effectiveMeshThreads();
        if (pool != null && threads == poolThreads) {
            return;
        }
        if (pool != null) {
            pool.shutdown();
        }
        poolThreads = threads;
        AtomicInteger n = new AtomicInteger();
        pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "Longview mesher " + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    }

    // ---- per-frame preparation -------------------------------------------------------------

    /** Called once per frame before the frame graph runs, outside of any render pass. */
    public void prepare(CameraRenderState camera, Matrix4fc terrainModelView) {
        frame++;
        frameActive = false;
        if (sectionStorage != null) {
            sectionStorage.endFrame();
        }
        if (transformStorage != null) {
            transformStorage.endFrame();
        }
        for (List<?> list : draws) {
            list.clear();
        }
        LongviewConfig config = client.config();
        LodWorld world = this.world;
        Minecraft mc = Minecraft.getInstance();
        if (world == null || !config.enabled || mc.level == null || !camera.initialized) {
            return;
        }
        try {
            ensurePool();
            blockMode = ShaderCompat.useBlockPipelines(config);
            refreshContext(mc, world, config);
            if (frame % 20 == 0) {
                probeFormats();
            }
            applyChanges();
            upload();
            select(mc, camera, config, world);
            buildDraws(mc, camera, world, terrainModelView);
            submitRequests(world);
            if (frame % 40 == 0) {
                evict(config);
            }
        } catch (Throwable t) {
            LOGGER.error("LOD frame preparation failed; skipping this frame", t);
            frameActive = false;
        }
    }

    private void refreshContext(Minecraft mc, LodWorld world, LongviewConfig config) {
        Object models = mc.getModelManager().getBlockStateModelSet();
        boolean ao = mc.options.ambientOcclusion().get();
        boolean cutoutLeaves = mc.options.cutoutLeaves().get();
        if (context != null && models == contextModels && context.ambientOcclusion() == ao
                && context.cutoutLeaves() == cutoutLeaves && context.caveCulling() == config.caveCulling) {
            return;
        }
        if (context != null) {
            invalidateAll();
        }
        contextModels = models;
        context = new TileMesher.Context(
                mc.getModelManager().getBlockStateModelSet(),
                mc.getModelManager().getFluidStateModelSet(),
                mc.getBlockColors(),
                ao,
                cutoutLeaves,
                mc.level.cardinalLighting(),
                client.biomeLookup(),
                config.caveCulling);
    }

    /**
     * Finds out which vertex format the game currently produces for each terrain layer. Shader
     * mods may widen it while a pack is active; meshes built in another format must be rebuilt.
     */
    private void probeFormats() {
        for (int l = 0; l < LAYERS.length; l++) {
            try (ByteBufferBuilder bytes = new ByteBufferBuilder(256)) {
                BufferBuilder builder = new BufferBuilder(bytes, PrimitiveTopology.QUADS, LAYERS[l].vertexFormat());
                for (int i = 0; i < 4; i++) {
                    builder.addVertex(0, 0, 0, -1, 0, 0, 0, 0, 0, 1, 0);
                }
                try (MeshData data = builder.build()) {
                    VertexFormat format = data == null ? LAYERS[l].vertexFormat() : data.drawState().format();
                    if (liveFormats[l] != null && !liveFormats[l].equals(format)) {
                        invalidateAll();
                    }
                    liveFormats[l] = format;
                }
            }
        }
    }

    private void applyChanges() {
        TilePos pos;
        while ((pos = changed.poll()) != null) {
            Entry e = entries.get(pos.key());
            if (e != null) {
                e.stale = true;
            }
        }
    }

    private void upload() {
        long deadline = System.nanoTime() + 3_000_000L;
        long now = System.currentTimeMillis();
        Result r;
        while ((r = results.poll()) != null) {
            inFlight.decrementAndGet();
            Entry e = r.session == session ? entries.get(r.pos.key()) : null;
            if (e == null) {
                r.mesh.free();
                continue;
            }
            boolean wasReady = e.ready;
            release(e);
            e.queued = false;
            for (int l = 0; l < LAYERS.length; l++) {
                if (r.mesh.vertices[l] != null && r.mesh.vertexCount[l] > 0) {
                    int layer = l;
                    e.buffers[l] = RenderSystem.getDevice().createBuffer(() -> "Longview " + LAYERS[layer].label(), GpuBuffer.USAGE_VERTEX, r.mesh.vertices[l]);
                    e.vertexCount[l] = r.mesh.vertexCount[l];
                    e.format[l] = r.mesh.format[l];
                }
            }
            e.blockStart = r.mesh.blockStart;
            e.bytes = r.mesh.bytes();
            meshBytes += e.bytes;
            r.mesh.free();
            e.ready = true;
            e.detail = r.detail;
            e.builtAt = now;
            if (!wasReady) {
                // Only tiles that appear out of nothing fade in from the haze; a tile refining an
                // already visible parent must swap in at once or it would flash.
                Entry parent = e.level < TilePos.MAX_LEVEL ? entries.get(TilePos.key(e.level + 1, e.x >> 1, e.z >> 1)) : null;
                e.readySince = parent != null && parent.ready ? 0 : now;
            }
            if (System.nanoTime() > deadline) {
                break; // Spread big bursts over several frames to keep frame times even.
            }
        }
    }

    private final LodSelector.Tiles tiles = new LodSelector.Tiles() {
        @Override
        public boolean exists(int level, int x, int z) {
            return world.exists(level, x, z);
        }

        @Override
        public boolean ready(int level, int x, int z) {
            Entry e = entries.get(TilePos.key(level, x, z));
            if (e == null || !e.ready) {
                return false;
            }
            e.lastUsed = frame;
            return true;
        }

        @Override
        public boolean hidden(int x, int z) {
            ChunkTracker chunks = client.chunks();
            for (int cz = 0; cz < 4; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    if (!chunks.isReal(x * 4 + cx, z * 4 + cz)) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Override
        public boolean inView(double minX, double minZ, double maxX, double maxZ) {
            return visible(minX, minZ, maxX, maxZ);
        }
    };

    private final LodSelector.Output output = new LodSelector.Output() {
        @Override
        public void draw(int level, int x, int z) {
            Entry e = entries.get(TilePos.key(level, x, z));
            if (e != null && e.ready) {
                selected.add(e);
                if (e.queued) {
                    return;
                }
                boolean detail = level == 0 && wantsDetail(e.x, e.z, e.detail);
                if (detail != e.detail) {
                    requests.add(new Request(e, 0, detail));
                } else if (e.stale && nowMs - e.builtAt >= REBUILD_INTERVAL_MS) {
                    // While chunks stream in, a tile changes many times a second. Rebuilding it at most
                    // a few times per second keeps the builders free for tiles that have no mesh yet.
                    requests.add(new Request(e, 0, detail));
                }
            }
        }

        @Override
        public void request(int level, int x, int z, double distance) {
            long key = TilePos.key(level, x, z);
            Entry e = entries.get(key);
            if (e == null) {
                e = new Entry(level, x, z);
                entries.put(key, e);
            }
            e.lastUsed = frame;
            if (!e.queued) {
                requests.add(new Request(e, distance, level == 0 && wantsDetail(x, z, false)));
            }
        }
    };

    /**
     * Whether a level 0 tile is big enough on screen for plants and leaf transparency to be
     * worth their vertices. A tile that already has them keeps them a little longer, so tiles at
     * the threshold do not flip back and forth.
     */
    private boolean wantsDetail(int x, int z, boolean has) {
        double minX = (double) x * VoxelTile.SIZE;
        double minZ = (double) z * VoxelTile.SIZE;
        double maxX = minX + VoxelTile.SIZE;
        double maxZ = minZ + VoxelTile.SIZE;
        double dx = Math.max(0, Math.max(minX - camX, camX - maxX));
        double dz = Math.max(0, Math.max(minZ - camZ, camZ - maxZ));
        double scale = zoomed && visible(minX, minZ, maxX, maxZ) ? params.viewScale : params.baseScale;
        double pixels = scale / Math.max(Math.sqrt(dx * dx + dz * dz), 1.0);
        double threshold = client.config().detailPixels * quality;
        return pixels >= (has ? threshold * 0.75 : threshold);
    }

    private boolean visible(double minX, double minZ, double maxX, double maxZ) {
        LodWorld w = world;
        float y0 = (float) (w.grid.baseY() - camY);
        float y1 = y0 + w.grid.blockHeight();
        int r = frustum.intersectAab((float) (minX - camX), y0, (float) (minZ - camZ), (float) (maxX - camX), y1, (float) (maxZ - camZ), SIDE_PLANES);
        return r == FrustumIntersection.INSIDE || r == FrustumIntersection.INTERSECT;
    }

    private void select(Minecraft mc, CameraRenderState camera, LongviewConfig config, LodWorld world) {
        camX = camera.pos.x;
        camY = camera.pos.y;
        camZ = camera.pos.z;
        viewProjection.set(camera.projectionMatrix).mul(camera.viewRotationMatrix);
        frustum.set(viewProjection, false);

        double screenHeight = mc.gameRenderer.mainRenderTarget().height;
        double normalFov = Math.toRadians(mc.options.fov().get());
        params.camX = camX;
        params.camZ = camZ;
        params.baseScale = screenHeight / (2.0 * Math.tan(normalFov / 2.0));
        // m11 of a perspective matrix is 1/tan(fov/2), whatever set the field of view (zoom mods,
        // spyglass, sprinting), so this follows the picture actually being rendered.
        params.viewScale = Math.max(params.baseScale, screenHeight * Math.abs(camera.projectionMatrix.m11()) / 2.0);
        params.maxPixelsPerVoxel = config.pixelsPerVoxel * quality;
        params.maxDistance = config.lodDistanceBlocks();
        zoomed = params.viewScale > params.baseScale * 1.02;

        ChunkTracker chunks = client.chunks();
        int radius = chunks.realRadius();
        int ccx = camera.blockPos.getX() >> 4;
        int ccz = camera.blockPos.getZ() >> 4;
        chunks.setView(camX, camY, camZ, radius);
        if (radius > 0) {
            params.realMinX = (ccx - radius) * 16;
            params.realMaxX = (ccx + radius + 1) * 16;
            params.realMinZ = (ccz - radius) * 16;
            params.realMaxZ = (ccz + radius + 1) * 16;
        } else {
            params.realMinX = params.realMaxX = params.realMinZ = params.realMaxZ = 0;
        }
        selected.clear();
        requests.clear();
        nowMs = System.currentTimeMillis();
        selector.select(params, tiles, output);
    }

    private void buildDraws(Minecraft mc, CameraRenderState camera, LodWorld world, Matrix4fc terrainModelView) {
        drawnTiles = 0;
        drawnVertices = 0;
        java.util.Arrays.fill(drawnPerLevel, 0);
        java.util.Arrays.fill(drawnPerLayer, 0);
        if (selected.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        ChunkTracker chunks = client.chunks();
        List<DynamicGpuData.ChunkSectionInfo> infos = new ArrayList<>(selected.size());
        String uniform = blockMode ? "DynamicTransforms" : "ChunkSection";
        maxIndices = 0;
        for (Entry e : selected) {
            int size = VoxelTile.SIZE << e.level;
            double minX = (double) e.x * size;
            double minZ = (double) e.z * size;
            if (!visible(minX, minZ, minX + size, minZ + size)) {
                continue;
            }
            boolean formatsMatch = true;
            for (int l = 0; l < LAYERS.length; l++) {
                if (e.buffers[l] != null && liveFormats[l] != null && !liveFormats[l].equals(e.format[l])) {
                    formatsMatch = false;
                }
            }
            if (!formatsMatch) {
                e.stale = true;
                continue;
            }
            // Level 0 tiles next to the player are drawn chunk by chunk, leaving out every chunk
            // the regular renderer is showing.
            int mask = 0xFFFF;
            if (e.level == 0 && minX < params.realMaxX && minX + size > params.realMinX && minZ < params.realMaxZ && minZ + size > params.realMinZ) {
                for (int block = 0; block < 16; block++) {
                    if (chunks.isReal(e.x * 4 + (block & 3), e.z * 4 + (block >> 2))) {
                        mask &= ~(1 << block);
                    }
                }
                if (mask == 0) {
                    continue;
                }
            }
            float visibility = Math.clamp((now - e.readySince) / (float) FADE_MS, 0.0f, 1.0f);
            int infoIndex = infos.size();
            infos.add(new DynamicGpuData.ChunkSectionInfo((int) minX, world.grid.baseY(), (int) minZ, visibility));
            boolean any = false;
            for (int l = 0; l < LAYERS.length; l++) {
                GpuBuffer buffer = e.buffers[l];
                if (buffer == null) {
                    continue;
                }
                int[] starts = e.blockStart[l];
                int block = 0;
                while (block < 16) {
                    if ((mask & (1 << block)) == 0) {
                        block++;
                        continue;
                    }
                    int end = block;
                    while (end < 16 && (mask & (1 << end)) != 0) {
                        end++;
                    }
                    int first = starts[block];
                    int count = starts[end] - first;
                    block = end;
                    if (count <= 0) {
                        continue;
                    }
                    drawnVertices += count;
                    drawnPerLayer[l] += count;
                    int indices = count / 4 * 6;
                    maxIndices = Math.max(maxIndices, indices);
                    draws[l].add(new RenderPass.Draw<>(0, buffer, null, null, 0, indices, first,
                            (ubos, uploader) -> uploader.setUniform(uniform, ubos[infoIndex])));
                    any = true;
                }
            }
            if (any) {
                drawnTiles++;
                drawnPerLevel[e.level]++;
            }
        }
        if (infos.isEmpty() || maxIndices == 0) {
            return;
        }
        if (blockMode) {
            // The block shader places geometry at Position + ModelOffset, relative to the camera.
            DynamicGpuData.Transform[] transforms = new DynamicGpuData.Transform[infos.size()];
            for (int i = 0; i < transforms.length; i++) {
                DynamicGpuData.ChunkSectionInfo info = infos.get(i);
                transforms[i] = new DynamicGpuData.Transform(terrainModelView, WHITE,
                        new Vector3f((float) (info.x() - camX), (float) (info.y() - camY), (float) (info.z() - camZ)), IDENTITY);
            }
            if (transformStorage == null) {
                transformStorage = new DynamicGpuDataStorageMapped<>("Longview Transforms UBO", DynamicGpuData.TRANSFORM_UBO_SIZE, GpuBuffer.USAGE_UNIFORM, 256);
            }
            transformUbos = transformStorage.writeData(transforms);
        } else {
            GpuTextureView atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
            terrainUbo = RenderSystem.getDynamicUniforms().writeTerrainTransform(terrainModelView, atlas.getWidth(0), atlas.getHeight(0));
            if (sectionStorage == null) {
                sectionStorage = new DynamicGpuDataStorageMapped<>("Longview Sections UBO", DynamicGpuData.CHUNK_SECTION_UBO_SIZE, GpuBuffer.USAGE_UNIFORM, 256);
            }
            sectionUbos = sectionStorage.writeData(infos.toArray(new DynamicGpuData.ChunkSectionInfo[0]));
        }
        RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(maxIndices);
        frameActive = true;
    }

    private void submitRequests(LodWorld world) {
        if (requests.isEmpty() || context == null) {
            return;
        }
        // Coarse first: a handful of big tiles cover the whole view at once, detail follows.
        requests.sort(Comparator.<Request>comparingInt(r -> -r.entry.level).thenComparingDouble(r -> r.distance));
        int limit = poolThreads * 3;
        int session = this.session;
        TileMesher.Context ctx = context;
        for (Request request : requests) {
            if (inFlight.get() >= limit) {
                break;
            }
            Entry e = request.entry;
            boolean detail = request.detail;
            e.queued = true;
            e.stale = false;
            inFlight.incrementAndGet();
            TilePos pos = new TilePos(e.level, e.x, e.z);
            pool.execute(() -> {
                TileMesher.Mesh mesh;
                try {
                    VoxelTile tile = world.load(pos);
                    mesh = tile == null ? new TileMesher.Mesh() : meshers.get().build(world, pos, tile, ctx, detail);
                } catch (Throwable t) {
                    LOGGER.error("Could not build LOD mesh for {}", pos, t);
                    mesh = new TileMesher.Mesh();
                }
                results.add(new Result(session, pos, mesh, detail));
            });
        }
    }

    /**
     * Keeps mesh memory within budget: first by freeing meshes that have not been needed for a
     * while, and if what is on screen alone is too much, by easing off the detail a notch.
     */
    private void evict(LongviewConfig config) {
        long budget = config.effectiveMeshMemoryBytes();
        if (meshBytes > budget || entries.size() > 20000) {
            List<Entry> idle = new ArrayList<>();
            for (Entry e : entries.values()) {
                if (!e.queued && frame - e.lastUsed > 120) {
                    idle.add(e);
                }
            }
            idle.sort(Comparator.comparingLong(e -> e.lastUsed));
            for (Entry e : idle) {
                if (meshBytes <= budget * 3 / 4 && entries.size() < 15000) {
                    break;
                }
                release(e);
                entries.remove(e.key());
            }
        }
        if (meshBytes > budget) {
            quality = Math.min(4.0, quality * 1.12);
        } else if (quality > 1.0 && meshBytes < budget * 0.6) {
            quality = Math.max(1.0, quality / 1.06);
        }
    }

    // ---- drawing ---------------------------------------------------------------------------

    private void bind(RenderPass pass, GpuSampler sampler, GpuTextureView atlas) {
        // Never assume the pass still has the game's standard uniforms: another mod may have
        // swapped in a pass of its own that only carries what its own draws need.
        RenderSystem.bindDefaultUniforms(pass);
        if (!blockMode) {
            pass.setUniform("TerrainUniform", terrainUbo);
        }
        pass.setUniform("Sampler0", atlas, sampler);
        pass.setUniform("Sampler2", Minecraft.getInstance().gameRenderer.lightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
    }

    private void drawLayer(RenderPass pass, int layer, RenderPipeline pipeline) {
        if (draws[layer].isEmpty()) {
            return;
        }
        RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer indexBuffer = indices.getBuffer(maxIndices);
        IndexType indexType = indices.type();
        pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
        if (blockMode) {
            pass.drawMultipleIndexed(draws[layer], indexBuffer, indexType, List.of("DynamicTransforms"), transformUbos);
        } else {
            pass.drawMultipleIndexed(draws[layer], indexBuffer, indexType, List.of("ChunkSection"), sectionUbos);
        }
    }

    /** Solid and cutout LOD terrain, right after the game's own opaque terrain in the same pass. */
    public void drawOpaque(RenderPass pass, GpuSampler sampler, GpuTextureView atlas) {
        if (!frameActive) {
            return;
        }
        pass.pushDebugGroup(() -> "Longview opaque");
        bind(pass, sampler, atlas);
        drawLayer(pass, SOLID, blockMode ? RenderPipelines.SOLID_BLOCK : ChunkSectionLayer.SOLID.pipeline(false));
        drawLayer(pass, CUTOUT, blockMode ? RenderPipelines.CUTOUT_BLOCK : ChunkSectionLayer.CUTOUT.pipeline(false));
        pass.popDebugGroup();
    }

    /** Water and glass when the classic (sorted) transparency path is in use. */
    public void drawTranslucent(RenderPass pass, GpuSampler sampler, GpuTextureView atlas) {
        if (!frameActive || draws[TRANSLUCENT].isEmpty()) {
            return;
        }
        pass.pushDebugGroup(() -> "Longview translucent");
        bind(pass, sampler, atlas);
        drawLayer(pass, TRANSLUCENT, blockMode ? ShaderCompat.translucentPipeline() : ChunkSectionLayer.TRANSLUCENT.pipeline(false));
        pass.popDebugGroup();
    }

    /** Water and glass for one stage of the order-independent transparency path. */
    public void drawOit(GpuSampler sampler, OitStage stage, OitRenderPassProvider.Parameters oit, GpuTextureView atlas) {
        if (!frameActive || draws[TRANSLUCENT].isEmpty()) {
            return;
        }
        try (RenderPass pass = OitRenderPassProvider.createRenderPass(stage, () -> "Longview terrain", oit)) {
            bind(pass, sampler, atlas);
            drawLayer(pass, TRANSLUCENT, (blockMode ? RenderPipelines.OIT_TRANSLUCENT_BLOCK : RenderPipelines.OIT_TERRAIN).getPipeline(stage));
        }
    }
}
