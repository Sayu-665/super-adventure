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
}
