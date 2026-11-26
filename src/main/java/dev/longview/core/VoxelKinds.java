package dev.longview.core;

/** Classifies palette ids for the downsampler. Implementations must be thread safe. */
public interface VoxelKinds {
    /** Nothing worth keeping at coarser levels (air, plants, torches, fences...). */
    int EMPTY = 0;
    /** Opaque-ish full volume: wins over everything else when levels are merged. */
    int SOLID = 1;
    /** Fluids and see-through cubes (water, glass, ice). */
    int TRANSLUCENT = 2;

    int kind(int id);

    /**
     * Id to use when this voxel becomes the representative of a coarser voxel. Lets thin covers
     * (snow layers, carpets) turn into their full-block equivalent instead of vanishing.
     */
    default int coarseId(int id) {
        return id;
    }

    /**
     * How full a fluid voxel is, in ninths of its height: 8 for a source (fluids never quite
     * reach the top of their block), 1..7 for shallower states, or -1 if the id is not a plain
     * fluid.
     */
    default int fluidNinths(int id) {
        return -1;
    }

    /** The same fluid as {@code id} filled to {@code ninths} (1..8) of its voxel. */
    default int withFluidNinths(int id, int ninths) {
        return id;
    }
}
