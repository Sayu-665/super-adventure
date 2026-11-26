package dev.longview.client;

import dev.longview.core.DimensionGrid;
import dev.longview.core.Palette;
import dev.longview.core.Voxel;
import dev.longview.core.VoxelTile;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LayerLightEventListener;

/**
 * A private copy of everything needed from one chunk, taken on the client thread in a fraction of
 * a millisecond. Turning it into voxels happens later on a worker.
 */
public final class ChunkSnapshot {
    public final int chunkX;
    public final int chunkZ;
    private final int minY;
    private final PalettedContainer<BlockState>[] states;
    private final DataLayer[] sky;
    private final DataLayer[] block;
    private final String[] biomes = new String[16];
    private final boolean hasSkyLight;

    @SuppressWarnings("unchecked")
    private ChunkSnapshot(LevelChunk chunk, ClientLevel level) {
        this.chunkX = chunk.getPos().x();
        this.chunkZ = chunk.getPos().z();
        this.minY = chunk.getMinY();
        this.hasSkyLight = level.dimensionType().hasSkyLight();
        LevelChunkSection[] sections = chunk.getSections();
        this.states = new PalettedContainer[sections.length];
        this.sky = new DataLayer[sections.length];
        this.block = new DataLayer[sections.length];
        LayerLightEventListener skyLight = level.getLightEngine().getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockLight = level.getLightEngine().getLayerListener(LightLayer.BLOCK);
        int minSection = chunk.getMinSectionY();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section != null && !section.hasOnlyAir()) {
                states[i] = section.getStates().copy();
            }
            SectionPos pos = SectionPos.of(chunkX, minSection + i, chunkZ);
            DataLayer s = hasSkyLight ? skyLight.getDataLayerData(pos) : null;
            DataLayer b = blockLight.getDataLayerData(pos);
            sky[i] = s == null ? null : s.copy();
            block[i] = b == null || b.isEmpty() ? null : b.copy();
        }
        for (int qz = 0; qz < 4; qz++) {
            for (int qx = 0; qx < 4; qx++) {
                int surface = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, qx * 4 + 2, qz * 4 + 2);
                Holder<Biome> biome = chunk.getNoiseBiome(QuartPos.fromSection(chunkX) + qx, QuartPos.fromBlock(surface), QuartPos.fromSection(chunkZ) + qz);
                biomes[qz * 4 + qx] = biome.unwrapKey().map(key -> key.identifier().toString()).orElse("minecraft:plains");
            }
        }
    }

    public static ChunkSnapshot take(LevelChunk chunk, ClientLevel level) {
        return new ChunkSnapshot(chunk, level);
    }

    /** Rewrites this chunk's 16x16 columns inside its level 0 tile. Runs on the data thread. */
    public VoxelTile applyTo(VoxelTile tile, DimensionGrid grid, StateTable table, Palette biomePalette) {
        int x0 = (chunkX & 3) * 16;
        int z0 = (chunkZ & 3) * 16;
        int[] biomeIds = new int[16];
        for (int i = 0; i < 16; i++) {
            biomeIds[i] = Math.max(0, biomePalette.idOf(biomes[i]));
        }
        int sections = states.length;
        // For sections without stored sky light the engine reports the light of the nearest
        // stored section above, or full daylight when there is none.
        int[] skySource = new int[sections];
        int above = -1;
        for (int i = sections - 1; i >= 0; i--) {
            skySource[i] = above;
            if (sky[i] != null) {
                above = i;
            }
        }
        int padding = minY - grid.baseY();
        BlockState[] lastState = new BlockState[1];
        int[] lastId = new int[1];
        return tile.withRegion(x0, z0, 16, (out, x, z) -> {
            int lx = x - x0;
            int lz = z - z0;
            out.beginColumn(biomeIds[(lz >> 2) * 4 + (lx >> 2)]);
            out.add(Voxel.AIR, padding);
            for (int i = 0; i < sections; i++) {
                PalettedContainer<BlockState> container = states[i];
                DataLayer s = sky[i];
                DataLayer b = block[i];
                int inherited = 0;
                if (s == null && hasSkyLight) {
                    inherited = skySource[i] < 0 ? 15 : sky[skySource[i]].get(lx, 0, lz);
                }
                if (container == null && s == null && b == null) {
                    out.add(Voxel.of(0, inherited, 0), 16);
                    continue;
                }
                for (int y = 0; y < 16; y++) {
                    int id = 0;
                    if (container != null) {
                        BlockState state = container.get(lx, y, lz);
                        if (state != lastState[0]) {
                            lastState[0] = state;
                            lastId[0] = table.idOf(state);
                        }
                        id = lastId[0];
                    }
                    int skyValue = s != null ? s.get(lx, y, lz) : inherited;
                    int blockValue = b != null ? b.get(lx, y, lz) : 0;
                    out.add(Voxel.of(id, skyValue, blockValue), 1);
                }
            }
            out.endColumn();
        });
    }
}
