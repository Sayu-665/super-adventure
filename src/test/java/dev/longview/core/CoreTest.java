package dev.longview.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoreTest {
    private static final int STONE = 1;
    private static final int WATER = 2;
    private static final int GRASS = 3;
    private static final int SNOW_LAYER = 4;
    private static final int SNOW_BLOCK = 5;
    private static final int FLOWER = 6;
    /** Ids 10..17: water filled to (id - 9) ninths; 17 is a source. */
    private static final int WATER_NINTHS_BASE = 9;

    private static final VoxelKinds KINDS = new VoxelKinds() {
        @Override
        public int kind(int id) {
            return switch (id) {
                case STONE, GRASS, SNOW_LAYER, SNOW_BLOCK -> SOLID;
                case WATER -> TRANSLUCENT;
                default -> id > WATER_NINTHS_BASE && id <= WATER_NINTHS_BASE + 8 ? TRANSLUCENT : EMPTY;
            };
        }

        @Override
        public int fluidNinths(int id) {
            return id == WATER ? 8 : id > WATER_NINTHS_BASE && id <= WATER_NINTHS_BASE + 8 ? id - WATER_NINTHS_BASE : -1;
        }

        @Override
        public int withFluidNinths(int id, int ninths) {
            return ninths == 8 ? WATER : WATER_NINTHS_BASE + ninths;
        }

        @Override
        public int coarseId(int id) {
            return id == SNOW_LAYER ? SNOW_BLOCK : id;
        }
    };

    /** Terrain with a per-column height function; stone below, grass on top, lit air above. */
    private static VoxelTile terrain(int height, java.util.function.IntBinaryOperator surface) {
        VoxelTile.Builder b = new VoxelTile.Builder(height);
        for (int z = 0; z < VoxelTile.SIZE; z++) {
            for (int x = 0; x < VoxelTile.SIZE; x++) {
                int h = surface.applyAsInt(x, z);
                b.beginColumn(7);
                b.add(Voxel.of(STONE, 0, 0), h - 1);
                b.add(Voxel.of(GRASS, 0, 0), 1);
                b.add(Voxel.of(0, 15, 0), height - h);
                b.endColumn();
            }
        }
        return b.build();
    }

    @Test
    void tilePosKeyRoundTripsIncludingNegatives() {
        for (TilePos pos : List.of(new TilePos(0, 0, 0), new TilePos(6, -1, -1), new TilePos(3, -123456, 98765), new TilePos(0, 400000, -400000))) {
            assertEquals(pos, TilePos.ofKey(pos.key()));
        }
        assertEquals(new TilePos(1, -1, 0), new TilePos(0, -1, 1).parent());
        assertEquals(3, new TilePos(0, -1, 1).quadrant());
        assertEquals(new TilePos(0, -1, 1), new TilePos(1, -1, 0).child(3));
    }

    @Test
    void dimensionGridAlignsToCoarsestVoxel() {
        DimensionGrid overworld = DimensionGrid.of(-64, 384);
        assertEquals(-64, overworld.baseY());
        assertEquals(384, overworld.voxelHeight(0));
        assertEquals(6, overworld.voxelHeight(6));
        DimensionGrid odd = DimensionGrid.of(-48, 304);
        assertEquals(-64, odd.baseY());
        assertEquals(320, odd.blockHeight());
    }

    @Test
    void tileStoresAndReturnsEveryVoxel() {
        Random rnd = new Random(42);
        int height = 96;
        int[][] dense = new int[VoxelTile.COLUMNS][height];
        VoxelTile.Builder b = new VoxelTile.Builder(height);
        for (int c = 0; c < VoxelTile.COLUMNS; c++) {
            b.beginColumn(c % 50);
            int y = 0;
            while (y < height) {
                int len = Math.min(height - y, 1 + rnd.nextInt(20));
                int v = Voxel.of(rnd.nextInt(5), rnd.nextInt(16), rnd.nextInt(16));
                for (int i = 0; i < len; i++) {
                    dense[c][y + i] = v;
                }
                b.add(v, len);
                y += len;
            }
            b.endColumn();
        }
        VoxelTile tile = b.build();
        int[] column = new int[height];
        for (int c = 0; c < VoxelTile.COLUMNS; c++) {
            tile.expandColumn(c, column, 0, 1);
            assertArrayEquals(dense[c], column);
            assertEquals(c % 50, tile.biome(c));
        }
        assertEquals(dense[VoxelTile.column(5, 9)][37], tile.get(5, 37, 9));
        assertEquals(Voxel.AIR, tile.get(5, -1, 9));
        assertEquals(Voxel.AIR, tile.get(5, height, 9));
    }

    @Test
    void codecRoundTripIsLosslessAndCompact() throws Exception {
        VoxelTile tile = terrain(384, (x, z) -> 120 + (int) (10 * Math.sin(x * 0.2) * Math.cos(z * 0.15)));
        byte[] bytes = TileCodec.encode(tile);
        assertTrue(bytes.length < 40_000, "encoded size " + bytes.length);
        VoxelTile back = TileCodec.decode(bytes);
        int[] a = new int[384];
        int[] c = new int[384];
        for (int col = 0; col < VoxelTile.COLUMNS; col++) {
            tile.expandColumn(col, a, 0, 1);
            back.expandColumn(col, c, 0, 1);
            assertArrayEquals(a, c);
        }
    }

    @Test
    void withRegionReplacesOnlyTheRequestedColumns() {
        VoxelTile base = terrain(64, (x, z) -> 10);
        VoxelTile changed = base.withRegion(16, 32, 16, (out, x, z) -> {
            out.beginColumn(9);
            out.add(Voxel.of(STONE, 0, 0), 40);
            out.endColumn();
        });
        assertEquals(STONE, Voxel.id(changed.get(16, 39, 32)));
        assertEquals(STONE, Voxel.id(changed.get(31, 39, 47)));
        assertEquals(0, Voxel.id(changed.get(15, 39, 32)));
        assertEquals(0, Voxel.id(changed.get(32, 39, 47)));
        assertEquals(GRASS, Voxel.id(changed.get(0, 9, 0)));
        assertEquals(9, changed.biome(VoxelTile.column(20, 40)));
        assertEquals(7, changed.biome(VoxelTile.column(0, 0)));
    }

    @Test
    void downsamplingKeepsSurfacesClosedAndHalvesResolution() {
        VoxelTile child = terrain(128, (x, z) -> 40 + ((x / 2 + z / 2) % 7));
        VoxelTile parent = new Downsampler(KINDS).apply(VoxelTile.empty(64), child, 3);
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                int h = 40 + ((x + z) % 7);
                int px = 32 + x;
                int pz = 32 + z;
                int top = (h - 1) / 2; // parent voxel holding the child's top block
                assertEquals(GRASS, Voxel.id(parent.get(px, top, pz)), "surface at " + x + "," + z);
                assertEquals(STONE, Voxel.id(parent.get(px, top - 1, pz)));
                assertEquals(0, Voxel.id(parent.get(px, top + 1, pz)));
                assertEquals(15, Voxel.sky(parent.get(px, top + 1, pz)), "air above the surface stays lit");
            }
        }
        // Other quadrants untouched.
        assertTrue(parent.isColumnEmpty(VoxelTile.column(0, 0)));
        assertTrue(parent.isColumnEmpty(VoxelTile.column(40, 10)));
    }

    @Test
    void downsamplingPrefersSolidOverWaterAndPromotesCovers() {
        VoxelTile.Builder b = new VoxelTile.Builder(8);
        for (int z = 0; z < VoxelTile.SIZE; z++) {
            for (int x = 0; x < VoxelTile.SIZE; x++) {
                b.beginColumn(0);
                if (x < 2 && z < 2) {
                    // One stone pillar poking out of a lake.
                    boolean pillar = x == 0 && z == 0;
                    b.add(Voxel.of(pillar ? STONE : WATER, 0, 0), 4);
                    b.add(Voxel.of(0, 15, 0), 4);
                } else if (x < 4 && z < 2) {
                    b.add(Voxel.of(WATER, 12, 0), 4);
                    b.add(Voxel.of(FLOWER, 15, 0), 1);
                    b.add(Voxel.of(0, 15, 0), 3);
                } else if (x < 6 && z < 2) {
                    b.add(Voxel.of(GRASS, 0, 0), 4);
                    b.add(Voxel.of(SNOW_LAYER, 15, 0), 1);
                    b.add(Voxel.of(0, 15, 0), 3);
                }
                b.endColumn();
            }
        }
        VoxelTile parent = new Downsampler(KINDS).apply(VoxelTile.empty(4), b.build(), 0);
        assertEquals(STONE, Voxel.id(parent.get(0, 1, 0)), "a solid block in the footprint wins over water");
        assertEquals(WATER, Voxel.id(parent.get(1, 1, 0)), "pure water stays water");
        assertEquals(0, Voxel.id(parent.get(1, 2, 0)), "plants are dropped at coarser levels");
        assertEquals(15, Voxel.sky(parent.get(1, 2, 0)));
        assertEquals(GRASS, Voxel.id(parent.get(2, 1, 0)));
        assertEquals(SNOW_BLOCK, Voxel.id(parent.get(2, 2, 0)), "a snow layer becomes a snow block");
    }

    /** Height of the fluid surface in blocks, as the renderer would draw it at the given level. */
    private static double surfaceHeight(VoxelTile tile, int level) {
        for (int y = tile.height() - 1; y >= 0; y--) {
            int ninths = KINDS.fluidNinths(Voxel.id(tile.get(3, y, 3)));
            if (ninths >= 0) {
                return (y + ninths / 9.0) * (1 << level);
            }
        }
        throw new AssertionError("no fluid");
    }

    @Test
    void coarseWaterSurfacesStayAtTheRealWaterLevelAndNeverAboveIt() {
        // Sea level as in the overworld: the top water block is the lower half of its level 1 voxel.
        for (int top : new int[] {126, 127, 125, 100}) {
            VoxelTile.Builder b = new VoxelTile.Builder(256);
            for (int i = 0; i < VoxelTile.COLUMNS; i++) {
                b.beginColumn(0);
                b.add(Voxel.of(STONE, 0, 0), 40);
                b.add(Voxel.of(WATER, 10, 0), top + 1 - 40);
                b.add(Voxel.of(0, 15, 0), 256 - top - 1);
                b.endColumn();
            }
            VoxelTile tile = b.build();
            double real = surfaceHeight(tile, 0);
            assertEquals(top + 8 / 9.0, real, 1e-9);
            double previous = real;
            Downsampler downsampler = new Downsampler(KINDS);
            for (int level = 1; level <= 4; level++) {
                tile = downsampler.apply(VoxelTile.empty(tile.height() / 2), tile, 0);
                double surface = surfaceHeight(tile, level);
                assertTrue(surface <= previous + 1e-9, "level " + level + " water (" + surface + ") must not rise above level " + (level - 1) + " (" + previous + ")");
                assertTrue(real - surface < (1 << level) / 9.0 + 0.2, "level " + level + " water " + surface + " strays too far below " + real);
                previous = surface;
            }
        }
    }

    @Test
    void storePersistsOverwritesAndReopens(@TempDir Path dir) throws Exception {
        TilePos a = new TilePos(0, -3, 70);
        TilePos b = new TilePos(4, 1, -1);
        try (TileStore store = new TileStore(dir)) {
            assertFalse(store.exists(a));
            assertNull(store.read(a));
            store.write(a, new byte[] {1, 2, 3});
            store.write(b, new byte[] {9});
            store.write(a, new byte[] {4, 5, 6, 7});
            assertTrue(store.exists(a));
            assertArrayEquals(new byte[] {4, 5, 6, 7}, store.read(a));
        }
        try (TileStore store = new TileStore(dir)) {
            assertTrue(store.exists(a));
            assertTrue(store.exists(b));
            assertFalse(store.exists(new TilePos(0, -3, 71)));
            assertArrayEquals(new byte[] {4, 5, 6, 7}, store.read(a));
            assertArrayEquals(new byte[] {9}, store.read(b));
            assertEquals(2, store.tileCount());
        }
    }

    @Test
    void storeReusesFreedSpaceAndSurvivesTornWrites(@TempDir Path dir) throws Exception {
        TilePos pos = new TilePos(1, 5, 5);
        TilePos other = new TilePos(1, 6, 5);
        byte[] big = new byte[300_000];
        Random rnd = new Random(7);
        try (TileStore store = new TileStore(dir)) {
            // The same tiles rewritten over and over, as happens while chunks stream in.
            for (int i = 0; i < 200; i++) {
                big[0] = (byte) i;
                store.write(pos, java.util.Arrays.copyOf(big, 250_000 + rnd.nextInt(50_000)));
                store.write(other, new byte[] {(byte) i, 1, 2});
            }
            assertEquals((byte) 199, store.read(pos)[0]);
            assertEquals((byte) 199, store.read(other)[0]);
        }
        Path file = dir.resolve("L1").resolve("r.0.0.lvr");
        assertTrue(Files.size(file) < 1_000_000, "rewrites must not grow the file without bound: " + Files.size(file));
        try (TileStore store = new TileStore(dir)) {
            assertEquals((byte) 199, store.read(pos)[0]);
            assertEquals((byte) 199, store.read(other)[0]);
            // Growing a tile moves it; the neighbour must stay intact.
            store.write(other, new byte[400_000]);
            assertEquals((byte) 199, store.read(pos)[0]);
            assertEquals(400_000, store.read(other).length);
            store.write(other, new byte[] {42});
        }
        // Chop the file inside the big blob: that tile must read as absent, not as garbage.
        try (var ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            ch.truncate(12292 + 256 + 100_000);
        }
        try (TileStore store = new TileStore(dir)) {
            assertFalse(store.exists(pos) && store.exists(other), "a truncated blob is dropped");
        }
    }

    @Test
    void paletteIsStableAcrossSessions(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("blocks.txt");
        Palette p = new Palette(file, "air", 100);
        assertEquals(0, p.idOf("air"));
        assertEquals(1, p.idOf("stone"));
        assertEquals(2, p.idOf("grass[snowy=false]"));
        assertEquals(1, p.idOf("stone"));
        p.save();
        p.idOf("dirt");
        p.save();
        Palette q = new Palette(file, "air", 100);
        assertEquals(4, q.size());
        assertEquals(2, q.idOf("grass[snowy=false]"));
        assertEquals("dirt", q.name(3));
        assertEquals(4, q.idOf("sand"));
    }

    /** Everything exists; readiness is whatever the test put in the set. */
    private static final class FakeTiles implements LodSelector.Tiles {
        final Set<Long> ready = new HashSet<>();
        boolean allReady;
        double viewMinX = Double.NaN;
        double viewMaxX;
        LodSelector.Params real;

        @Override
        public boolean hidden(int x, int z) {
            return real != null && x * 64 >= real.realMinX && x * 64 + 64 <= real.realMaxX && z * 64 >= real.realMinZ && z * 64 + 64 <= real.realMaxZ;
        }

        @Override
        public boolean exists(int level, int x, int z) {
            return true;
        }

        @Override
        public boolean ready(int level, int x, int z) {
            return allReady || ready.contains(TilePos.key(level, x, z));
        }

        @Override
        public boolean inView(double minX, double minZ, double maxX, double maxZ) {
            return !Double.isNaN(viewMinX) && maxX > viewMinX && minX < viewMaxX;
        }
    }

    private static final class Collect implements LodSelector.Output {
        final List<TilePos> draws = new ArrayList<>();
        final List<TilePos> requests = new ArrayList<>();

        @Override
        public void draw(int level, int x, int z) {
            draws.add(new TilePos(level, x, z));
        }

        @Override
        public void request(int level, int x, int z, double distance) {
            requests.add(new TilePos(level, x, z));
        }
    }

    private static LodSelector.Params params() {
        LodSelector.Params p = new LodSelector.Params();
        p.camX = 100.5;
        p.camZ = -40.5;
        p.baseScale = 771; // 1080p at 70 degrees
        p.viewScale = 771;
        p.maxPixelsPerVoxel = 2;
        p.maxDistance = 4096;
        return p;
    }

    /** Asserts the drawn tiles tile the plane without overlap inside the given block square. */
    private static void assertPartition(List<TilePos> draws, LodSelector.Params p, int radius) {
        int step = 16;
        for (int bz = (int) p.camZ - radius; bz < p.camZ + radius; bz += step) {
            for (int bx = (int) p.camX - radius; bx < p.camX + radius; bx += step) {
                boolean real = p.realMaxX > p.realMinX && bx >= p.realMinX && bx < p.realMaxX && bz >= p.realMinZ && bz < p.realMaxZ;
                int hits = 0;
                for (TilePos t : draws) {
                    if (bx >= t.minBlockX() && bx < t.minBlockX() + t.blockSize() && bz >= t.minBlockZ() && bz < t.minBlockZ() + t.blockSize()) {
                        hits++;
                    }
                }
                if (!real) {
                    assertEquals(1, hits, "coverage at " + bx + "," + bz);
                } else {
                    assertTrue(hits <= 1);
                }
            }
        }
    }

    @Test
    void selectorCoversThePlaneExactlyOnceWithDetailFallingOffByDistance() {
        LodSelector.Params p = params();
        FakeTiles tiles = new FakeTiles();
        tiles.allReady = true;
        Collect out = new Collect();
        new LodSelector().select(p, tiles, out);
        assertTrue(out.requests.isEmpty());
        assertPartition(out.draws, p, 3000);
        for (TilePos t : out.draws) {
            double cx = t.minBlockX() + t.blockSize() / 2.0 - p.camX;
            double cz = t.minBlockZ() + t.blockSize() / 2.0 - p.camZ;
            double far = Math.hypot(cx, cz) + t.blockSize();
            // A tile is split while its own voxels exceed 2 px, so level L-1 tiles only appear
            // where level L voxels would be too big: L0 never beyond ~771 blocks (plus tile slack).
            if (t.level() == 0) {
                assertTrue(far < 771 + 4 * 64 * 1.5, "L0 tile too far: " + t);
            }
            double near = Math.max(0, Math.hypot(cx, cz) - t.blockSize());
            assertTrue((1 << t.level()) * 771 / Math.max(near, 1) <= 2.0 * 2.5 || t.level() == 0, "voxels too large on screen: " + t);
        }
        assertTrue(out.draws.stream().anyMatch(t -> t.level() == 0));
        assertTrue(out.draws.stream().anyMatch(t -> t.level() >= 3));
        assertTrue(out.draws.size() < 1500, "tile count stays bounded: " + out.draws.size());
    }

    @Test
    void selectorRefinesProgressivelyAndNeverLeavesGaps() {
        LodSelector.Params p = params();
        p.maxDistance = 1500;
        FakeTiles tiles = new FakeTiles();
        LodSelector selector = new LodSelector();
        int previous = -1;
        for (int round = 0; round < 12; round++) {
            Collect out = new Collect();
            selector.select(p, tiles, out);
            if (round == 0) {
                assertTrue(out.draws.isEmpty());
                assertTrue(out.requests.stream().allMatch(t -> t.level() == TilePos.MAX_LEVEL), "only roots are requested first");
            } else {
                assertPartition(out.draws, p, 1000);
            }
            if (out.requests.isEmpty()) {
                assertTrue(round >= TilePos.MAX_LEVEL, "needs one round per level");
                assertTrue(out.draws.stream().anyMatch(t -> t.level() == 0));
                return;
            }
            assertTrue(out.draws.size() >= previous || previous < 0);
            previous = out.draws.size();
            out.requests.forEach(t -> tiles.ready.add(t.key()));
        }
        throw new AssertionError("selection never converged");
    }

    @Test
    void zoomingPullsFullDetailIntoTheViewConeOnly() {
        LodSelector.Params p = params();
        FakeTiles tiles = new FakeTiles();
        tiles.allReady = true;
        Collect normal = new Collect();
        new LodSelector().select(p, tiles, normal);

        p.viewScale = p.baseScale * 10; // roughly a spyglass
        tiles.viewMinX = 1500;
        tiles.viewMaxX = 1700;
        Collect zoomed = new Collect();
        new LodSelector().select(p, tiles, zoomed);
        assertPartition(zoomed.draws, p, 3000);

        java.util.function.BiFunction<Collect, Integer, Integer> levelAt = (c, bx) -> c.draws.stream()
                .filter(t -> bx >= t.minBlockX() && bx < t.minBlockX() + t.blockSize() && -40 >= t.minBlockZ() && -40 < t.minBlockZ() + t.blockSize())
                .findFirst().orElseThrow().level();
        assertTrue(levelAt.apply(normal, 1600) >= 1, "1500 blocks away is coarse without zoom");
        assertEquals(0, levelAt.apply(zoomed, 1600), "the same spot is full resolution through the zoom");
        assertEquals(levelAt.apply(normal, -1500), levelAt.apply(zoomed, -1500), "behind the camera nothing changes");
    }

    @Test
    void selectorLeavesTheRegularRenderAreaAloneAndMeetsItAtFullDetail() {
        LodSelector.Params p = params();
        p.realMinX = -92; // 12 chunk radius around chunk (6, -3), deliberately not tile aligned
        p.realMaxX = 308;
        p.realMinZ = -240;
        p.realMaxZ = 160;
        p.realMinX = Math.floorDiv(p.realMinX, 16) * 16;
        p.realMaxX = Math.floorDiv(p.realMaxX, 16) * 16;
        FakeTiles tiles = new FakeTiles();
        tiles.allReady = true;
        tiles.real = p;
        Collect out = new Collect();
        new LodSelector().select(p, tiles, out);
        assertPartition(out.draws, p, 3000);
        assertTrue(out.draws.stream().noneMatch(t -> t.level() == 0 && tiles.hidden(t.x(), t.z())), "fully real tiles need no mesh");
        for (TilePos t : out.draws) {
            boolean touches = t.minBlockX() < p.realMaxX && t.minBlockX() + t.blockSize() > p.realMinX
                    && t.minBlockZ() < p.realMaxZ && t.minBlockZ() + t.blockSize() > p.realMinZ;
            if (touches) {
                assertEquals(0, t.level(), "tiles overlapping the real area must be per-chunk maskable: " + t);
            }
        }
    }
}
