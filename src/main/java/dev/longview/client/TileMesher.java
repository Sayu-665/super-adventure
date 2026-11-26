package dev.longview.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.longview.core.TilePos;
import dev.longview.core.Voxel;
import dev.longview.core.VoxelTile;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.lwjgl.system.MemoryUtil;

/**
 * Turns a voxel tile into vertex data by running the game's own block and fluid tessellators over
 * it. Every level is treated as a small world of ordinary blocks, so block models, biome tints,
 * smooth lighting and face culling behave exactly as they do for real chunks; coarser levels are
 * simply scaled up afterwards. One instance per worker thread.
 */
public final class TileMesher {
    private static final int SIZE = VoxelTile.SIZE;
    private static final int BORDER = SIZE + 2;
    /** How many voxels the tile's edge walls reach down, to hide seams between LOD levels. */
    private static final int SKIRT = 2;
    /** Scratch marker for "solid, never drawn": below the grid and under never-seen terrain. */
    private static final int SOLID_MARK = -1;
    /**
     * Scratch marker for sealed-off cave interior. It behaves as rock, and is drawn as rock where
     * it borders open space, so a cave mouth looks plugged rather than like a hole in the world.
     */
    private static final int CAVE_MARK = -2;
    private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState ROCK = Blocks.STONE.defaultBlockState();

    /** Everything a build needs from the game, gathered on the client thread. */
    public record Context(
            BlockStateModelSet blockModels,
            FluidStateModelSet fluidModels,
            BlockColors blockColors,
            boolean ambientOcclusion,
            boolean cutoutLeaves,
            CardinalLighting cardinalLighting,
            java.util.function.IntFunction<Biome> biomes,
            boolean caveCulling) {
    }

    /** CPU-side result. The vertex buffers are native memory owned by whoever receives this. */
    public static final class Mesh {
        public final ByteBuffer[] vertices = new ByteBuffer[LAYERS.length];
        public final int[] vertexCount = new int[LAYERS.length];
        public final VertexFormat[] format = new VertexFormat[LAYERS.length];
        /** Per layer, first vertex of each of the 4x4 sixteen-column blocks, plus the total. */
        public final int[][] blockStart = new int[LAYERS.length][17];

        public long bytes() {
            long n = 0;
            for (ByteBuffer b : vertices) {
                if (b != null) {
                    n += b.capacity();
                }
            }
            return n;
        }

        public void free() {
            for (int i = 0; i < vertices.length; i++) {
                if (vertices[i] != null) {
                    MemoryUtil.memFree(vertices[i]);
                    vertices[i] = null;
                }
            }
        }
    }

    private final ByteBufferBuilder[] buffers = new ByteBufferBuilder[LAYERS.length];
    private final BufferBuilder[] builders = new BufferBuilder[LAYERS.length];
    private final int[] counts = new int[LAYERS.length];
    private final View view = new View();
    private final FluidSink[] fluidSinks = new FluidSink[LAYERS.length];
    private int[] vox = new int[0];
    private boolean leafCull;
    private int leafIndex;
    private int stride;
    private int height;

    public TileMesher() {
        for (int i = 0; i < LAYERS.length; i++) {
            buffers[i] = new ByteBufferBuilder(LAYERS[i].translucent() ? 1 << 16 : 1 << 20);
            fluidSinks[i] = new FluidSink(i);
        }
    }

    private int index(int lx, int ly, int lz) {
        return ((lx + 1) * BORDER + (lz + 1)) * stride + ly + 1;
    }

    /**
     * @param detail at level 0 only: mesh every block exactly as the game would (plants, fancy
     *               leaves). Without it, the tile is still one voxel per block but leaves out
     *               what cannot be made out at a distance, at a fraction of the vertex count.
     */
    public Mesh build(LodWorld world, TilePos pos, VoxelTile tile, Context ctx, boolean detail) {
        StateTable.Snapshot table = world.states.snapshot();
        int level = pos.level();
        height = tile.height();
        stride = height + 2;
        int needed = BORDER * BORDER * stride;
        if (vox.length < needed) {
            vox = new int[needed];
        }
        int originY = world.grid.baseY() >> level;
        boolean full = level == 0 && detail;
        fill(tile, world, table, ctx, originY, level, level == 0 && !detail);
        view.begin(world, pos, tile, table, ctx, originY);

        Arrays.fill(counts, 0);
        Arrays.fill(builders, null);
        Mesh mesh = new Mesh();
        ModelBlockRenderer blockRenderer = new ModelBlockRenderer(ctx.ambientOcclusion(), true, ctx.blockColors());
        FluidRenderer fluidRenderer = new FluidRenderer(ctx.fluidModels());
        BlockQuadOutput quadOutput = (x, y, z, quad, instance) -> {
            int layer = quad.materialInfo().layer().ordinal();
            builder(layer).putBlockBakedQuad(x, y, z, quad, instance);
            counts[layer] += 4;
        };
        BlockQuadOutput opaqueOutput = (x, y, z, quad, instance) -> {
            if (leafCull && isLeaves(table, vox[leafIndex + neighbourOffset(quad.direction())])) {
                return; // Faces between two leaf voxels are never seen from a distance.
            }
            int layer = ChunkSectionLayer.SOLID.ordinal();
            builder(layer).putBlockBakedQuad(x, y, z, quad, instance);
            counts[layer] += 4;
        };
        FluidRenderer.Output fluidOutput = layer -> fluidSinks[layer.ordinal()];
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int originX = pos.x() * SIZE;
        int originZ = pos.z() * SIZE;
        int up = 1;
        int east = BORDER * stride;
        int south = stride;

        BlockModelLighter.enableCaching();
        try {
            for (int block = 0; block < 16; block++) {
                for (int l = 0; l < LAYERS.length; l++) {
                    mesh.blockStart[l][block] = counts[l];
                }
                int bx = (block & 3) * 16;
                int bz = (block >> 2) * 16;
                for (int lx = bx; lx < bx + 16; lx++) {
                    for (int lz = bz; lz < bz + 16; lz++) {
                        int base = index(lx, 0, lz);
                        for (int ly = 0; ly < height; ly++) {
                            int i = base + ly;
                            int v = vox[i];
                            int id = v & Voxel.ID_MASK;
                            if (v == SOLID_MARK) {
                                continue;
                            }
                            boolean plug = v == CAVE_MARK;
                            if (!plug && id == 0) {
                                continue;
                            }
                            if ((plug || table.opaque(id))
                                    && occludes(table, vox[i + up]) && occludes(table, vox[i - up])
                                    && occludes(table, vox[i + east]) && occludes(table, vox[i - east])
                                    && occludes(table, vox[i + south]) && occludes(table, vox[i - south])) {
                                continue; // Buried: the common case, skipped without touching the tessellator.
                            }
                            BlockState state = plug ? ROCK : table.state(id);
                            // Beyond full resolution, canopies are drawn the way "fast" leaves are:
                            // opaque and without the faces buried inside them. This is by far the
                            // largest saving in forests and makes no visible difference out there.
                            leafCull = !full && state.getBlock() instanceof LeavesBlock;
                            if (leafCull) {
                                leafIndex = i;
                                if (hidesLeaf(table, vox[i + up]) && hidesLeaf(table, vox[i - up])
                                        && hidesLeaf(table, vox[i + east]) && hidesLeaf(table, vox[i - east])
                                        && hidesLeaf(table, vox[i + south]) && hidesLeaf(table, vox[i - south])) {
                                    continue;
                                }
                            }
                            cursor.set(originX + lx, originY + ly, originZ + lz);
                            FluidState fluid = state.getFluidState();
                            if (!fluid.isEmpty()) {
                                // The fluid renderer emits section-relative positions; shift them into the tile.
                                float ox = lx - (cursor.getX() & 15);
                                float oy = ly - (cursor.getY() & 15);
                                float oz = lz - (cursor.getZ() & 15);
                                for (FluidSink sink : fluidSinks) {
                                    sink.offset(ox, oy, oz);
                                }
                                fluidRenderer.tesselate(view, cursor, fluidOutput, state, fluid);
                            }
                            if (state.getRenderShape() == RenderShape.MODEL) {
                                blockRenderer.tesselateBlock(
                                        leafCull || ModelBlockRenderer.forceOpaque(ctx.cutoutLeaves(), state) ? opaqueOutput : quadOutput,
                                        lx, ly, lz, view, cursor, state, ctx.blockModels().get(state), state.getSeed(cursor));
                            }
                        }
                    }
                }
            }
            float scale = 1 << level;
            for (int l = 0; l < LAYERS.length; l++) {
                mesh.blockStart[l][16] = counts[l];
                if (builders[l] == null) {
                    continue;
                }
                try (MeshData data = builders[l].build()) {
                    if (data == null) {
                        continue;
                    }
                    ByteBuffer src = data.vertexBuffer();
                    VertexFormat format = data.drawState().format();
                    ByteBuffer copy = MemoryUtil.memAlloc(src.remaining());
                    copy.order(src.order());
                    MemoryUtil.memCopy(src, copy);
                    if (level > 0) {
                        int vertexSize = format.getVertexSize();
                        for (int o = 0; o + 12 <= copy.capacity(); o += vertexSize) {
                            copy.putFloat(o, copy.getFloat(o) * scale);
                            copy.putFloat(o + 4, copy.getFloat(o + 4) * scale);
                            copy.putFloat(o + 8, copy.getFloat(o + 8) * scale);
                        }
                    }
                    mesh.vertices[l] = copy;
                    mesh.vertexCount[l] = data.drawState().vertexCount();
                    mesh.format[l] = format;
                }
            }
            return mesh;
        } catch (Throwable t) {
            mesh.free();
            for (ByteBufferBuilder buffer : buffers) {
                buffer.discard();
            }
            throw t;
        } finally {
            BlockModelLighter.clearCache();
            Arrays.fill(builders, null);
            view.end();
        }
    }

    private BufferBuilder builder(int layer) {
        BufferBuilder b = builders[layer];
        if (b == null) {
            b = new BufferBuilder(buffers[layer], PrimitiveTopology.QUADS, LAYERS[layer].vertexFormat());
            builders[layer] = b;
        }
        return b;
    }

    private static boolean isLeaves(StateTable.Snapshot table, int voxel) {
        return voxel != SOLID_MARK && voxel != CAVE_MARK && table.state(voxel & Voxel.ID_MASK).getBlock() instanceof LeavesBlock;
    }

    private static boolean hidesLeaf(StateTable.Snapshot table, int voxel) {
        return occludes(table, voxel) || isLeaves(table, voxel);
    }

    private int neighbourOffset(Direction direction) {
        return switch (direction) {
            case UP -> 1;
            case DOWN -> -1;
            case EAST -> BORDER * stride;
            case WEST -> -BORDER * stride;
            case SOUTH -> stride;
            case NORTH -> -stride;
        };
    }

    private static boolean occludes(StateTable.Snapshot table, int voxel) {
        return voxel == SOLID_MARK || voxel == CAVE_MARK || table.opaque(voxel & Voxel.ID_MASK);
    }

    /** Expands the tile into the dense scratch grid, including its one-voxel border. */
    private void fill(VoxelTile tile, LodWorld world, StateTable.Snapshot table, Context ctx, int originY, int level, boolean lite) {
        int topAir = world.hasSkyLight ? Voxel.of(0, 15, 0) : Voxel.AIR;
        // Unlit space below sea level is cave interior nobody can see from afar: treating it as rock
        // removes every cave surface from the mesh. Dimensions without sky light are all "cave".
        int cullBelow = ctx.caveCulling() && world.hasSkyLight
                ? Math.clamp(((world.seaLevel - 8) >> level) - originY, 0, height)
                : 0;
        for (int lx = 0; lx < SIZE; lx++) {
            for (int lz = 0; lz < SIZE; lz++) {
                int base = index(lx, 0, lz);
                vox[base - 1] = SOLID_MARK;
                vox[base + height] = topAir;
                int column = VoxelTile.column(lx, lz);
                tile.expandColumn(column, vox, base, 1);
                boolean captured = !tile.isColumnEmpty(column);
                if (lite) {
                    for (int ly = 0; ly < height; ly++) {
                        int v = vox[base + ly];
                        int id = v & Voxel.ID_MASK;
                        if (id != 0) {
                            int to = table.lite(id);
                            if (to != id) {
                                vox[base + ly] = (v & ~Voxel.ID_MASK) | to;
                            }
                        }
                    }
                }
                // Top-down: once the column has gone through something solid, whatever unlit
                // space follows below sea level is cave interior, flooded or not. The open sea
                // above the sea bed is never touched, however deep and dark it is.
                boolean covered = false;
                for (int ly = height - 1; ly >= 0; ly--) {
                    int v = vox[base + ly];
                    int id = v & Voxel.ID_MASK;
                    if (id != 0 && table.opaque(id)) {
                        covered = true;
                    } else if (covered && ly < cullBelow && Voxel.sky(v) == 0) {
                        vox[base + ly] = CAVE_MARK;
                    }
                }
                if (!captured) {
                    // Never-seen terrain: open, lit air above ground (so the edge of the explored
                    // world looks like the edge of loaded chunks) and rock below.
                    Arrays.fill(vox, base, base + height, topAir);
                    for (int ly = 0; ly < cullBelow; ly++) {
                        vox[base + ly] = SOLID_MARK;
                    }
                }
            }
        }
        // Border columns repeat the edge column shifted down, which yields a short wall (a skirt)
        // around the tile. Neighbouring tiles of another level then never show a gap.
        for (int lx = -1; lx <= SIZE; lx++) {
            for (int lz = -1; lz <= SIZE; lz++) {
                if (lx >= 0 && lx < SIZE && lz >= 0 && lz < SIZE) {
                    continue;
                }
                int src = index(Math.clamp(lx, 0, SIZE - 1), 0, Math.clamp(lz, 0, SIZE - 1));
                int dst = index(lx, 0, lz);
                vox[dst - 1] = SOLID_MARK;
                vox[dst + height] = topAir;
                for (int ly = 0; ly < height; ly++) {
                    int own = vox[src + ly];
                    int ownId = own & Voxel.ID_MASK;
                    if (own != SOLID_MARK && own != CAVE_MARK && ownId != 0 && !table.opaque(ownId)) {
                        // No skirts on water, glass or leaves: they would show through as a grid.
                        vox[dst + ly] = own;
                    } else {
                        vox[dst + ly] = ly + SKIRT < height ? vox[src + ly + SKIRT] : topAir;
                    }
                }
            }
        }
    }

    /** Receives fluid vertices, moves them into tile space and counts them. */
    private final class FluidSink implements VertexConsumer {
        private final int layer;
        private float ox;
        private float oy;
        private float oz;

        FluidSink(int layer) {
            this.layer = layer;
        }

        void offset(float x, float y, float z) {
            ox = x;
            oy = y;
            oz = z;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            counts[layer]++;
            builder(layer).addVertex(x + ox, y + oy, z + oz);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            builder(layer).setColor(r, g, b, a);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            builder(layer).setColor(color);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            builder(layer).setUv(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            builder(layer).setUv1(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            builder(layer).setUv2(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            builder(layer).setUv3(u, v);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            builder(layer).setNormal(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            builder(layer).setLineWidth(width);
            return this;
        }
    }

    /** The voxel grid presented to the tessellators as a block world, in voxel coordinates. */
    private final class View implements BlockAndTintGetter {
        private StateTable.Snapshot table;
        private Context ctx;
        private VoxelTile tile;
        private int originX;
        private int originY;
        private int originZ;
        private int voxelSize;
        private final IdentityHashMap<ColorResolver, int[]> tints = new IdentityHashMap<>();

        void begin(LodWorld world, TilePos pos, VoxelTile tile, StateTable.Snapshot table, Context ctx, int originY) {
            this.table = table;
            this.ctx = ctx;
            this.tile = tile;
            this.originX = pos.x() * SIZE;
            this.originZ = pos.z() * SIZE;
            this.originY = originY;
            this.voxelSize = pos.voxelSize();
            this.tints.clear();
        }

        void end() {
            this.tile = null;
            this.ctx = null;
            this.table = null;
            this.tints.clear();
        }

        private int voxel(BlockPos pos) {
            int lx = pos.getX() - originX;
            int ly = pos.getY() - originY;
            int lz = pos.getZ() - originZ;
            if (lx < -1 || lx > SIZE || lz < -1 || lz > SIZE || ly > height) {
                return Voxel.AIR;
            }
            if (ly < -1) {
                return SOLID_MARK;
            }
            return vox[index(lx, ly, lz)];
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            int v = voxel(pos);
            if (v == SOLID_MARK || v == CAVE_MARK) {
                return ROCK;
            }
            int id = v & Voxel.ID_MASK;
            return id == 0 ? AIR : table.state(id);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return LevelLightEngine.EMPTY;
        }

        @Override
        public int getBrightness(LightLayer layer, BlockPos pos) {
            int v = voxel(pos);
            if (v == SOLID_MARK || v == CAVE_MARK) {
                return 0;
            }
            return layer == LightLayer.SKY ? Voxel.sky(v) : Voxel.block(v);
        }

        @Override
        public int getRawBrightness(BlockPos pos, int darkening) {
            int v = voxel(pos);
            if (v == SOLID_MARK || v == CAVE_MARK) {
                return 0;
            }
            return Math.max(Voxel.sky(v) - darkening, Voxel.block(v));
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return ctx.cardinalLighting();
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            int lx = Math.clamp(pos.getX() - originX, 0, SIZE - 1);
            int lz = Math.clamp(pos.getZ() - originZ, 0, SIZE - 1);
            int[] cache = tints.computeIfAbsent(resolver, r -> new int[VoxelTile.COLUMNS]);
            int column = VoxelTile.column(lx, lz);
            int color = cache[column];
            if (color == 0) {
                // A small blend so biome borders are not hard edges, as with the game's biome blend.
                int r = 0;
                int g = 0;
                int b = 0;
                int n = 0;
                for (int dz = -2; dz <= 2; dz += 2) {
                    for (int dx = -2; dx <= 2; dx += 2) {
                        int sx = Math.clamp(lx + dx, 0, SIZE - 1);
                        int sz = Math.clamp(lz + dz, 0, SIZE - 1);
                        Biome biome = ctx.biomes().apply(tile.biome(VoxelTile.column(sx, sz)));
                        if (biome == null) {
                            continue;
                        }
                        int c = resolver.getColor(biome, (double) (originX + sx) * voxelSize, (double) (originZ + sz) * voxelSize);
                        r += (c >> 16) & 0xFF;
                        g += (c >> 8) & 0xFF;
                        b += c & 0xFF;
                        n++;
                    }
                }
                color = n == 0 ? 0xFFFFFFFF : 0xFF000000 | (r / n) << 16 | (g / n) << 8 | (b / n);
                cache[column] = color;
            }
            return color;
        }

        @Override
        public int getHeight() {
            return height;
        }

        @Override
        public int getMinY() {
            return originY;
        }
    }
}
