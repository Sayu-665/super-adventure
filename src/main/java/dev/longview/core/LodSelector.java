package dev.longview.core;

/**
 * Picks which tiles to draw for one frame by walking the quadtree top-down.
 *
 * <p>A tile is refined while one of its voxels would cover more than {@code maxPixelsPerVoxel}
 * pixels on screen. Because the projection scale is part of that test, zooming in (a smaller
 * field of view) automatically pulls finer levels into the visible cone, all the way down to
 * full block resolution, while everything outside the cone keeps the un-zoomed level.
 *
 * <p>Refinement is progressive: a tile's children are only considered once the tile itself has a
 * mesh, and a tile keeps being drawn until all of its children can replace it. The result is that
 * the picture is always complete and gap-free, and detail streams in coarse to fine.
 */
public final class LodSelector {
    /** What the selector needs to know about the outside world. */
    public interface Tiles {
        /** Whether any data is stored for this tile. */
        boolean exists(int level, int x, int z);

        /** Whether a mesh for this tile is on the GPU. Also counts as "still in use". */
        boolean ready(int level, int x, int z);

        /**
         * Whether a level 0 tile is drawn entirely by the regular renderer, so it needs no mesh.
         * Only asked for tiles that touch the real-render square.
         */
        boolean hidden(int x, int z);

        /** Whether the block-space rectangle is inside the current view cone. */
        boolean inView(double minX, double minZ, double maxX, double maxZ);
    }

    public interface Output {
        void draw(int level, int x, int z);

        /** A mesh is wanted. Called coarse levels first, so earlier calls are more urgent. */
        void request(int level, int x, int z, double distance);
    }

    public static final class Params {
        public double camX;
        public double camZ;
        /** Pixels covered by one block at one block distance, for the player's normal FOV. */
        public double baseScale;
        /** Same, for the FOV currently in effect (larger while zoomed in). */
        public double viewScale;
        public double maxPixelsPerVoxel = 2.0;
        /** Tiles further than this (in blocks) are ignored. */
        public double maxDistance;
        /**
         * Block-space square in which the regular renderer may be drawing chunks. Tiles touching
         * it are refined to level 0 so they can be masked chunk by chunk; an empty square disables it.
         */
        public int realMinX;
        public int realMinZ;
        public int realMaxX;
        public int realMaxZ;
        public int maxLevel = TilePos.MAX_LEVEL;
    }

    private final int[] stack = new int[4096 * 3];
    private int drawn;
    private Params p;
    private Tiles tiles;

    /** Runs the selection. Draw calls are emitted once the walk is complete. */
    public void select(Params params, Tiles tiles, Output out) {
        this.p = params;
        this.tiles = tiles;
        this.drawn = 0;
        this.out = out;
        int rootSize = VoxelTile.SIZE << params.maxLevel;
        int x0 = Math.floorDiv((int) Math.floor(params.camX - params.maxDistance), rootSize);
        int x1 = Math.floorDiv((int) Math.floor(params.camX + params.maxDistance), rootSize);
        int z0 = Math.floorDiv((int) Math.floor(params.camZ - params.maxDistance), rootSize);
        int z1 = Math.floorDiv((int) Math.floor(params.camZ + params.maxDistance), rootSize);
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                visit(params.maxLevel, x, z);
            }
        }
        for (int i = 0; i < drawn; i++) {
            out.draw(stack[i * 3], stack[i * 3 + 1], stack[i * 3 + 2]);
        }
        this.out = null;
        this.tiles = null;
    }

    private Output out;

    /** Returns true when the tile's area is fully accounted for by what has been emitted. */
    private boolean visit(int level, int x, int z) {
        int size = VoxelTile.SIZE << level;
        double minX = (double) x * size;
        double minZ = (double) z * size;
        double maxX = minX + size;
        double maxZ = minZ + size;
        double dx = Math.max(0, Math.max(minX - p.camX, p.camX - maxX));
        double dz = Math.max(0, Math.max(minZ - p.camZ, p.camZ - maxZ));
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist > p.maxDistance) {
            return true;
        }
        boolean hasReal = p.realMaxX > p.realMinX;
        boolean touchesReal = hasReal && minX < p.realMaxX && maxX > p.realMinX && minZ < p.realMaxZ && maxZ > p.realMinZ;
        if (level == 0 && touchesReal && tiles.hidden(x, z)) {
            return true; // Every chunk of this tile is drawn by the regular renderer.
        }
        if (!tiles.exists(level, x, z)) {
            return true; // Never explored: nothing to show here.
        }
        boolean ready = tiles.ready(level, x, z);
        boolean split = false;
        if (level > 0) {
            if (touchesReal) {
                split = true; // Must reach per-chunk resolution to hand over cleanly.
            } else {
                double scale = p.baseScale;
                if (p.viewScale > p.baseScale * 1.02 && tiles.inView(minX, minZ, maxX, maxZ)) {
                    scale = p.viewScale;
                }
                double pixels = (1 << level) * scale / Math.max(dist, 1.0);
                split = pixels > p.maxPixelsPerVoxel;
            }
        }
        if (!ready) {
            out.request(level, x, z, dist);
            return false;
        }
        if (!split) {
            push(level, x, z);
            return true;
        }
        int mark = drawn;
        boolean covered = true;
        for (int q = 0; q < 4; q++) {
            covered &= visit(level - 1, (x << 1) + (q & 1), (z << 1) + (q >> 1));
        }
        if (!covered) {
            drawn = mark;
            push(level, x, z);
        }
        return true;
    }

    private void push(int level, int x, int z) {
        if (drawn * 3 + 3 > stack.length) {
            return; // Absurdly many tiles; drop the excess rather than grow without bound.
        }
        stack[drawn * 3] = level;
        stack[drawn * 3 + 1] = x;
        stack[drawn * 3 + 2] = z;
        drawn++;
    }
}
