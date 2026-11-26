package dev.longview.core;

/**
 * Address of one LOD tile. A tile is {@link VoxelTile#SIZE}² voxel columns; at level {@code L}
 * every voxel is {@code 2^L} blocks wide, so the tile spans {@code 64 << L} blocks.
 */
public record TilePos(int level, int x, int z) {
    public static final int MAX_LEVEL = 6;

    public static long key(int level, int x, int z) {
        return ((long) level << 58) | ((x & 0x1FFFFFFFL) << 29) | (z & 0x1FFFFFFFL);
    }

    public static TilePos ofKey(long key) {
        int level = (int) (key >>> 58);
        int x = (int) (key << 6 >> 35);
        int z = (int) (key << 35 >> 35);
        return new TilePos(level, x, z);
    }

    public long key() {
        return key(level, x, z);
    }

    /** Edge length of the tile in blocks. */
    public int blockSize() {
        return VoxelTile.SIZE << level;
    }

    public int voxelSize() {
        return 1 << level;
    }

    public int minBlockX() {
        return x * blockSize();
    }

    public int minBlockZ() {
        return z * blockSize();
    }

    public TilePos parent() {
        return new TilePos(level + 1, x >> 1, z >> 1);
    }

    public TilePos child(int quadrant) {
        return new TilePos(level - 1, (x << 1) + (quadrant & 1), (z << 1) + (quadrant >> 1));
    }

    /** Which quadrant (0..3, bit0 = x, bit1 = z) of its parent this tile occupies. */
    public int quadrant() {
        return (x & 1) | ((z & 1) << 1);
    }
}
