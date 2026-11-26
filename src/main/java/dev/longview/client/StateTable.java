package dev.longview.client;

import dev.longview.core.Palette;
import dev.longview.core.Voxel;
import dev.longview.core.VoxelKinds;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.Arrays;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maps block states to the palette ids stored in tiles and back, and classifies them for the
 * downsampler. Lookups by id read immutable snapshot arrays and are safe from any thread.
 */
public final class StateTable implements VoxelKinds {
    private static final Logger LOGGER = LoggerFactory.getLogger("Longview");
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final Palette palette;
    private final Reference2IntOpenHashMap<BlockState> ids = new Reference2IntOpenHashMap<>();
    private volatile Snapshot snapshot = new Snapshot(new BlockState[0], new byte[0], new int[0], new boolean[0], new int[0], new byte[0]);

    /** Immutable view of the table; arrays are replaced, never mutated, once published. */
    public record Snapshot(BlockState[] states, byte[] kinds, int[] coarse, boolean[] opaque, int[] lite, byte[] fluid) {
        /**
         * Id to mesh at block resolution when fine detail is not wanted: 0 for things too small
         * to matter from afar (plants, torches, fences), plain water for waterlogged plants.
         */
        public int lite(int id) {
            return id < lite.length ? lite[id] : id;
        }

        public BlockState state(int id) {
            return id < states.length ? states[id] : AIR;
        }

        public boolean opaque(int id) {
            return id < opaque.length && opaque[id];
        }
    }

    public StateTable(Palette palette) {
        this.palette = palette;
        ids.defaultReturnValue(-1);
        int n = palette.size();
        for (int id = 0; id < n; id++) {
            BlockState state = id == 0 ? AIR : parse(palette.name(id));
            append(id, state);
            if (state != AIR || id == 0) {
                ids.putIfAbsent(state, id);
            }
        }
        // Substitutes may register new ids, so resolve them after the initial load.
        for (int id = 1; id < n; id++) {
            resolveCoarse(id);
        }
    }

    private static BlockState parse(String name) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, name, false).blockState();
        } catch (Exception e) {
            // A block from a mod that is no longer installed: draw nothing for it.
            return AIR;
        }
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    /** Id for a state, registering it on first sight. Returns 0 (air) if the palette is full. */
    public synchronized int idOf(BlockState state) {
        int id = ids.getInt(state);
        if (id >= 0) {
            return id;
        }
        if (state.isAir()) {
            ids.put(state, 0);
            return 0;
        }
        id = palette.idOf(BlockStateParser.serialize(state));
        if (id < 0 || id > Voxel.MAX_ID) {
            LOGGER.warn("Block state palette is full; {} will not be captured", state);
            ids.put(state, 0);
            return 0;
        }
        ids.put(state, id);
        if (id >= snapshot.states.length) {
            append(id, state);
            resolveCoarse(id);
        }
        return id;
    }

    private void append(int id, BlockState state) {
        Snapshot old = snapshot;
        int size = Math.max(old.states.length, id + 1);
        BlockState[] states = Arrays.copyOf(old.states, size);
        byte[] kinds = Arrays.copyOf(old.kinds, size);
        int[] coarse = Arrays.copyOf(old.coarse, size);
        boolean[] opaque = Arrays.copyOf(old.opaque, size);
        int[] lite = Arrays.copyOf(old.lite, size);
        byte[] fluid = Arrays.copyOf(old.fluid, size);
        for (int i = old.states.length; i < size; i++) {
            states[i] = AIR;
            coarse[i] = i;
            lite[i] = i;
            fluid[i] = -1;
        }
        states[id] = state;
        kinds[id] = (byte) classify(state);
        coarse[id] = id;
        opaque[id] = state.isSolidRender();
        lite[id] = kinds[id] == VoxelKinds.EMPTY ? 0 : id;
        fluid[id] = (byte) (state.getBlock() instanceof LiquidBlock ? Math.clamp(state.getFluidState().getAmount(), 1, 8) : -1);
        snapshot = new Snapshot(states, kinds, coarse, opaque, lite, fluid);
    }

    private void resolveCoarse(int id) {
        BlockState state = snapshot.states[id];
        BlockState substitute = coarseSubstitute(state);
        if (substitute != null) {
            int target = idOf(substitute);
            if (target > 0) {
                Snapshot now = snapshot;
                now.coarse[id] = target;
                now.kinds[id] = now.kinds[target];
                if (!state.getFluidState().isEmpty()) {
                    now.lite[id] = target; // A waterlogged plant is just water once detail is dropped.
                }
                // Republish so the writes above are visible to other threads.
                snapshot = new Snapshot(now.states, now.kinds, now.coarse, now.opaque, now.lite, now.fluid);
            }
        }
    }

    /** Thin full-footprint covers stand in as their full block once voxels get bigger than a block. */
    private static BlockState coarseSubstitute(BlockState state) {
        Block block = state.getBlock();
        if (!state.getFluidState().isEmpty() && !(block instanceof LiquidBlock) && !state.isSolidRender()
                && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
            // Kelp, seagrass and other waterlogged decoration: keep the water, drop the plant.
            return state.getFluidState().getType().defaultFluidState().createLegacyBlock();
        }
        if (block instanceof SnowLayerBlock) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        String path = key.getPath();
        if (path.endsWith("_carpet")) {
            String base = path.substring(0, path.length() - "_carpet".length());
            for (String candidate : new String[] {base + "_wool", base + "_block"}) {
                Identifier id = Identifier.fromNamespaceAndPath(key.getNamespace(), candidate);
                if (BuiltInRegistries.BLOCK.containsKey(id)) {
                    return BuiltInRegistries.BLOCK.getValue(id).defaultBlockState();
                }
            }
        }
        return null;
    }

    private static int classify(BlockState state) {
        if (state.isAir()) {
            return VoxelKinds.EMPTY;
        }
        if (!state.getFluidState().isEmpty() && !state.isSolidRender()) {
            return VoxelKinds.TRANSLUCENT;
        }
        if (state.getRenderShape() != RenderShape.MODEL) {
            return VoxelKinds.EMPTY;
        }
        if (state.isSolidRender()) {
            return VoxelKinds.SOLID;
        }
        try {
            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty()) {
                return VoxelKinds.EMPTY;
            }
            if (Block.isShapeFullBlock(shape)) {
                return state.getBlock() instanceof LeavesBlock ? VoxelKinds.SOLID : VoxelKinds.TRANSLUCENT;
            }
            double[] volume = {0};
            shape.forAllBoxes((x0, y0, z0, x1, y1, z1) -> volume[0] += (x1 - x0) * (y1 - y0) * (z1 - z0));
            // Slabs, stairs, paths and farmland still read as terrain; fences and panes do not.
            return volume[0] >= 0.45 ? VoxelKinds.SOLID : VoxelKinds.EMPTY;
        } catch (Exception e) {
            return VoxelKinds.EMPTY;
        }
    }

    @Override
    public int kind(int id) {
        byte[] kinds = snapshot.kinds;
        return id < kinds.length ? kinds[id] : VoxelKinds.EMPTY;
    }

    @Override
    public int fluidNinths(int id) {
        byte[] fluid = snapshot.fluid;
        return id < fluid.length ? fluid[id] : -1;
    }

    @Override
    public int withFluidNinths(int id, int ninths) {
        BlockState state = snapshot.state(id);
        if (!(state.getBlock() instanceof LiquidBlock) || !state.hasProperty(LiquidBlock.LEVEL)) {
            return id;
        }
        // Liquid levels count down from the top: 0 is a source (8/9 full), 7 the thinnest film.
        int target = idOf(state.setValue(LiquidBlock.LEVEL, 8 - Math.clamp(ninths, 1, 8)));
        return target > 0 ? target : id;
    }

    @Override
    public int coarseId(int id) {
        int[] coarse = snapshot.coarse;
        return id < coarse.length ? coarse[id] : id;
    }
}
