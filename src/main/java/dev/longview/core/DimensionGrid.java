package dev.longview.core;

/**
 * Vertical voxel grid of a dimension. The grid is aligned to multiples of the coarsest voxel
 * size so that every level shares the same base and coarser voxels always cover whole finer ones.
 */
public record DimensionGrid(int baseY, int blockHeight) {
    private static final int ALIGN = 1 << TilePos.MAX_LEVEL;

    public static DimensionGrid of(int minY, int height) {
        int base = Math.floorDiv(minY, ALIGN) * ALIGN;
        int top = minY + height;
        int alignedHeight = Math.max(ALIGN, Math.ceilDiv(top - base, ALIGN) * ALIGN);
        return new DimensionGrid(base, alignedHeight);
    }

    /** Number of voxels stacked vertically at the given level. */
    public int voxelHeight(int level) {
        return blockHeight >> level;
    }
}
