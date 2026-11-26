package dev.longview.core;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.Arrays;

/**
 * Immutable 64 x H x 64 block of voxels stored as vertical runs per column.
 *
 * <p>Terrain is extremely coherent vertically (stone, then a few surface blocks, then sky), so
 * run-length encoding each column keeps a tile at a few hundred kilobytes in memory instead of
 * the ~6 MB a dense array would need, and it deflates to a few kilobytes on disk.
 */
public final class VoxelTile {
    public static final int SIZE = 64;
    public static final int COLUMNS = SIZE * SIZE;
    private static final int FORMAT = 1;

    private final int height;
    /** Index of the first run of each column; {@code colStart[COLUMNS]} is the run count. */
    private final int[] colStart;
    private final int[] runVoxel;
    /** First voxel y covered by the run. A run extends to the next run's start (or the top). */
    private final short[] runY;
    private final short[] biome;

    private VoxelTile(int height, int[] colStart, int[] runVoxel, short[] runY, short[] biome) {
        this.height = height;
        this.colStart = colStart;
        this.runVoxel = runVoxel;
        this.runY = runY;
        this.biome = biome;
    }

    public static VoxelTile empty(int height) {
        Builder b = new Builder(height);
        for (int i = 0; i < COLUMNS; i++) {
            b.beginColumn(0);
            b.endColumn();
        }
        return b.build();
    }

    public static int column(int x, int z) {
        return z * SIZE + x;
    }

    public int height() {
        return height;
    }

    public int runCount() {
        return colStart[COLUMNS];
    }

    public int biome(int column) {
        return biome[column] & 0xFFFF;
    }

    public int get(int x, int y, int z) {
        if (y < 0 || y >= height) {
            return Voxel.AIR;
        }
        int col = column(x, z);
        int lo = colStart[col];
        int hi = colStart[col + 1] - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (runY[mid] <= y) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return runVoxel[lo];
    }

    /** True when the column holds nothing but unlit air, i.e. it was never captured. */
    public boolean isColumnEmpty(int column) {
        return colStart[column + 1] - colStart[column] == 1 && runVoxel[colStart[column]] == Voxel.AIR;
    }

    public boolean isEmpty() {
        if (runCount() != COLUMNS) {
            return false;
        }
        for (int v : runVoxel) {
            if (v != Voxel.AIR) {
                return false;
            }
        }
        return true;
    }

    /** Expands one column into {@code dst[offset + y * stride]} for {@code y} in {@code [0, height)}. */
    public void expandColumn(int column, int[] dst, int offset, int stride) {
        int end = colStart[column + 1];
        for (int r = colStart[column]; r < end; r++) {
            int y0 = runY[r];
            int y1 = r + 1 < end ? runY[r + 1] : height;
            int v = runVoxel[r];
            for (int y = y0; y < y1; y++) {
                dst[offset + y * stride] = v;
            }
        }
    }

    /** Visits every run of a column, bottom to top. */
    public void forEachRun(int column, RunVisitor visitor) {
        int end = colStart[column + 1];
        for (int r = colStart[column]; r < end; r++) {
            visitor.run(runY[r], r + 1 < end ? runY[r + 1] : height, runVoxel[r]);
        }
    }

    @FunctionalInterface
    public interface RunVisitor {
        void run(int yFrom, int yTo, int voxel);
    }

    public long memoryBytes() {
        return 64L + colStart.length * 4L + runVoxel.length * 6L + biome.length * 2L;
    }

    public void write(DataOutput out) throws IOException {
        out.writeByte(FORMAT);
        out.writeShort(height);
        out.writeInt(runCount());
        for (int c = 0; c < COLUMNS; c++) {
            out.writeShort(colStart[c + 1] - colStart[c]);
        }
        for (int v : runVoxel) {
            out.writeInt(v);
        }
        for (short y : runY) {
            out.writeShort(y);
        }
        for (short b : biome) {
            out.writeShort(b);
        }
    }

    public static VoxelTile read(DataInput in) throws IOException {
        int format = in.readUnsignedByte();
        if (format != FORMAT) {
            throw new IOException("Unsupported tile format " + format);
        }
        int height = in.readUnsignedShort();
        int runs = in.readInt();
        if (runs < COLUMNS || runs > COLUMNS * Math.max(1, height)) {
            throw new IOException("Corrupt tile: " + runs + " runs");
        }
        int[] colStart = new int[COLUMNS + 1];
        for (int c = 0; c < COLUMNS; c++) {
            colStart[c + 1] = colStart[c] + in.readUnsignedShort();
        }
        if (colStart[COLUMNS] != runs) {
            throw new IOException("Corrupt tile: run table mismatch");
        }
        int[] runVoxel = new int[runs];
        for (int i = 0; i < runs; i++) {
            runVoxel[i] = in.readInt();
        }
        short[] runY = new short[runs];
        for (int i = 0; i < runs; i++) {
            runY[i] = in.readShort();
        }
        short[] biome = new short[COLUMNS];
        for (int i = 0; i < COLUMNS; i++) {
            biome[i] = in.readShort();
        }
        return new VoxelTile(height, colStart, runVoxel, runY, biome);
    }

    /** Builds a tile column by column, in column-index order. Adjacent equal voxels merge into runs. */
    public static final class Builder {
        private final int height;
        private final int[] colStart = new int[COLUMNS + 1];
        private final short[] biome = new short[COLUMNS];
        private int[] runVoxel = new int[COLUMNS * 6];
        private short[] runY = new short[COLUMNS * 6];
        private int runs;
        private int column;
        private int nextY;

        public Builder(int height) {
            this.height = height;
        }

        public int height() {
            return height;
        }

        public void beginColumn(int biomeId) {
            colStart[column] = runs;
            biome[column] = (short) biomeId;
            nextY = 0;
        }

        /** Appends {@code count} voxels on top of what the column holds so far. */
        public void add(int voxel, int count) {
            if (count <= 0) {
                return;
            }
            if (nextY + count > height) {
                throw new IllegalStateException("Column overflows tile height " + height);
            }
            if (runs > colStart[column] && runVoxel[runs - 1] == voxel) {
                nextY += count;
                return;
            }
            if (runs == runVoxel.length) {
                runVoxel = Arrays.copyOf(runVoxel, runs * 2);
                runY = Arrays.copyOf(runY, runs * 2);
            }
            runVoxel[runs] = voxel;
            runY[runs] = (short) nextY;
            runs++;
            nextY += count;
        }

        /** Appends a dense column {@code src[offset + y * stride]}. */
        public void addDense(int[] src, int offset, int stride, int count) {
            for (int y = 0; y < count; y++) {
                add(src[offset + y * stride], 1);
            }
        }

        public void endColumn() {
            if (nextY < height) {
                add(Voxel.AIR, height - nextY);
            }
            column++;
        }

        /** Copies the next column verbatim from another tile of the same height. */
        public void copyColumn(VoxelTile src, int srcColumn) {
            beginColumn(src.biome(srcColumn));
            int end = src.colStart[srcColumn + 1];
            for (int r = src.colStart[srcColumn]; r < end; r++) {
                int y1 = r + 1 < end ? src.runY[r + 1] : src.height;
                add(src.runVoxel[r], y1 - src.runY[r]);
            }
            endColumn();
        }

        public VoxelTile build() {
            if (column != COLUMNS) {
                throw new IllegalStateException("Expected " + COLUMNS + " columns, got " + column);
            }
            colStart[COLUMNS] = runs;
            return new VoxelTile(height, colStart.clone(), Arrays.copyOf(runVoxel, runs), Arrays.copyOf(runY, runs), biome.clone());
        }
    }

    /** Supplies replacement columns for {@link #withRegion}. */
    @FunctionalInterface
    public interface ColumnWriter {
        /** Must call {@code beginColumn}, any number of {@code add}, then {@code endColumn}. */
        void write(Builder out, int x, int z);
    }

    /** Returns a copy of this tile with the columns in {@code [x0, x0+w) x [z0, z0+w)} replaced. */
    public VoxelTile withRegion(int x0, int z0, int w, ColumnWriter writer) {
        return withRegion(x0, z0, x0 + w, z0 + w, writer);
    }

    /** Returns a copy of this tile with the columns in {@code [x0, x1) x [z0, z1)} replaced. */
    public VoxelTile withRegion(int x0, int z0, int x1, int z1, ColumnWriter writer) {
        Builder b = new Builder(height);
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                if (x >= x0 && x < x1 && z >= z0 && z < z1) {
                    writer.write(b, x, z);
                } else {
                    b.copyColumn(this, column(x, z));
                }
            }
        }
        return b.build();
    }
}
