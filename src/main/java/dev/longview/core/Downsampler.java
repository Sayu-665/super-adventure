package dev.longview.core;

/**
 * Builds one quadrant of a parent tile from a child tile by merging 2x2x2 voxels into one.
 *
 * <p>The merge is surface preserving: for each of the four child columns the topmost meaningful
 * voxel of the pair is taken, and the most common of those becomes the parent voxel. Solid voxels
 * win over translucent ones, so terrain never develops holes when it gets coarser, and water
 * stays water as long as it covers the whole footprint.
 */
public final class Downsampler {
    private final VoxelKinds kinds;
    private final int[][] cols = new int[4][];

    public Downsampler(VoxelKinds kinds) {
        this.kinds = kinds;
    }

    /**
     * Returns {@code parent} with the 32x32 columns of {@code quadrant} rebuilt from {@code child}.
     * The child must be exactly twice as tall as the parent.
     */
    public VoxelTile apply(VoxelTile parent, VoxelTile child, int quadrant) {
        return apply(parent, child, quadrant, 0, 0, VoxelTile.SIZE, VoxelTile.SIZE);
    }

    /**
     * Same, but only for the parent columns {@code [px0, px1) x [pz0, pz1)} (clipped to the
     * quadrant). Lets a single changed chunk update just its own footprint at every level.
     */
    public VoxelTile apply(VoxelTile parent, VoxelTile child, int quadrant, int px0, int pz0, int px1, int pz1) {
        int childHeight = child.height();
        if (childHeight != parent.height() * 2) {
            throw new IllegalArgumentException("Child height " + childHeight + " does not match parent " + parent.height());
        }
        for (int i = 0; i < 4; i++) {
            if (cols[i] == null || cols[i].length < childHeight) {
                cols[i] = new int[childHeight];
            }
        }
        int half = VoxelTile.SIZE / 2;
        int x0 = (quadrant & 1) * half;
        int z0 = (quadrant >> 1) * half;
        int rx0 = Math.max(px0, x0);
        int rz0 = Math.max(pz0, z0);
        int rx1 = Math.min(px1, x0 + half);
        int rz1 = Math.min(pz1, z0 + half);
        if (rx0 >= rx1 || rz0 >= rz1) {
            return parent;
        }
        return parent.withRegion(rx0, rz0, rx1, rz1, (out, x, z) -> {
            int cx = (x - x0) * 2;
            int cz = (z - z0) * 2;
            boolean any = false;
            for (int i = 0; i < 4; i++) {
                int column = VoxelTile.column(cx + (i & 1), cz + (i >> 1));
                any |= !child.isColumnEmpty(column);
                child.expandColumn(column, cols[i], 0, 1);
            }
            out.beginColumn(child.biome(VoxelTile.column(cx, cz)));
            if (any) {
                for (int y = 0; y < childHeight; y += 2) {
                    out.add(merge(y), 1);
                }
            }
            out.endColumn();
        });
    }

    private int merge(int y) {
        // Fast path: all eight children identical (deep stone, open sky).
        int first = cols[0][y];
        boolean same = true;
        for (int i = 0; i < 4 && same; i++) {
            same = cols[i][y] == first && cols[i][y + 1] == first;
        }
        if (same && kinds.coarseId(Voxel.id(first)) == Voxel.id(first)) {
            return first;
        }

        int best = 0;
        int bestKind = VoxelKinds.EMPTY;
        int bestCount = 0;
        int openSky = 0;
        int openBlock = 0;
        int[] tops = new int[4];
        for (int i = 0; i < 4; i++) {
            int upper = cols[i][y + 1];
            int lower = cols[i][y];
            int ku = kinds.kind(Voxel.id(upper));
            int kl = kinds.kind(Voxel.id(lower));
            tops[i] = ku != VoxelKinds.EMPTY ? upper : kl != VoxelKinds.EMPTY ? lower : 0;
            // Light of the parent comes from whatever is not solid: that is where faces look.
            if (ku != VoxelKinds.SOLID) {
                openSky = Math.max(openSky, Voxel.sky(upper));
                openBlock = Math.max(openBlock, Voxel.block(upper));
            }
            if (kl != VoxelKinds.SOLID) {
                openSky = Math.max(openSky, Voxel.sky(lower));
                openBlock = Math.max(openBlock, Voxel.block(lower));
            }
        }
        for (int i = 0; i < 4; i++) {
            int id = Voxel.id(tops[i]);
            if (id == 0) {
                continue;
            }
            int kind = kinds.kind(id);
            int count = 0;
            for (int j = 0; j < 4; j++) {
                if (Voxel.id(tops[j]) == id) {
                    count++;
                }
            }
            boolean better = kind == VoxelKinds.SOLID && bestKind != VoxelKinds.SOLID
                    || kind == bestKind && count > bestCount
                    || bestKind == VoxelKinds.EMPTY;
            if (better) {
                best = tops[i];
                bestKind = kind;
                bestCount = count;
            }
        }
        if (bestKind == VoxelKinds.EMPTY) {
            return Voxel.of(0, openSky, openBlock);
        }
        int id = kinds.coarseId(Voxel.id(best));
        if (bestKind == VoxelKinds.TRANSLUCENT && kinds.fluidNinths(id) >= 0) {
            id = kinds.withFluidNinths(id, surfaceNinths(y));
        }
        if (bestKind == VoxelKinds.SOLID) {
            // Opaque blocks hold no light of their own (apart from emission); leaves and the like
            // keep theirs, which is what faces between two such voxels are lit by.
            return Voxel.of(id, Voxel.sky(best), Voxel.block(best));
        }
        return Voxel.of(id, openSky, Math.max(openBlock, Voxel.block(best)));
    }

    /**
     * How full the merged voxel is with fluid, so that a coarse water surface sits where the real
     * one does instead of at the top of an ever taller voxel. Rounded down on purpose: finer
     * tiles are always nearer the camera, and a far surface that is lower than the near one can
     * never be looked under, whereas a higher one shows the sea bed through the step.
     */
    private int surfaceNinths(int y) {
        int total = 0;
        int columns = 0;
        for (int i = 0; i < 4; i++) {
            int upper = kinds.coarseId(Voxel.id(cols[i][y + 1]));
            int lower = kinds.coarseId(Voxel.id(cols[i][y]));
            int fu = kinds.fluidNinths(upper);
            int fl = kinds.fluidNinths(lower);
            if (fu >= 0) {
                boolean submerged = y + 2 < cols[i].length && kinds.fluidNinths(kinds.coarseId(Voxel.id(cols[i][y + 2]))) >= 0;
                total += 9 + (submerged ? 9 : fu);
                columns++;
            } else if (fl >= 0) {
                total += kinds.kind(upper) == VoxelKinds.EMPTY ? fl : 18;
                columns++;
            }
        }
        if (columns == 0) {
            return 8;
        }
        // total is in ninths of a child voxel over two child voxels per column.
        return Math.clamp(total / (2 * columns), 1, 8);
    }
}
