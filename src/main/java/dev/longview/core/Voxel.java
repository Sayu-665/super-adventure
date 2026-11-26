package dev.longview.core;

/**
 * Bit layout of a single voxel, shared by every LOD level.
 *
 * <pre>
 * bits  0..19  palette id of the block state (0 is always air)
 * bits 20..23  sky light  (only meaningful for non-opaque voxels)
 * bits 24..27  block light
 * </pre>
 */
public final class Voxel {
    public static final int ID_BITS = 20;
    public static final int ID_MASK = (1 << ID_BITS) - 1;
    public static final int MAX_ID = ID_MASK;
    public static final int AIR = 0;

    private Voxel() {
    }

    public static int of(int id, int sky, int block) {
        return (id & ID_MASK) | ((sky & 15) << 20) | ((block & 15) << 24);
    }

    public static int id(int voxel) {
        return voxel & ID_MASK;
    }

    public static int sky(int voxel) {
        return (voxel >>> 20) & 15;
    }

    public static int block(int voxel) {
        return (voxel >>> 24) & 15;
    }
}
