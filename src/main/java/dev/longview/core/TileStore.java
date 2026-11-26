package dev.longview.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tile persistence. Tiles are grouped 32x32 into region files per level:
 * {@code <dir>/L<level>/r.<x>.<z>.lvr}. A region is a fixed header of (offset, length) entries
 * followed by blobs. A rewritten tile goes into free space that does not overlap its previous
 * copy and only then is the header entry repointed, so a crash can never corrupt an existing
 * tile. Space freed this way is reused by later writes, and a region that still ends up mostly
 * slack is rewritten compactly the next time it is opened.
 */
public final class TileStore implements Closeable {
    private static final int MAGIC = 0x4C565231; // "LVR1"
    private static final int REGION_BITS = 5;
    private static final int REGION_SIZE = 1 << REGION_BITS;
    private static final int ENTRIES = REGION_SIZE * REGION_SIZE;
    private static final int ENTRY_BYTES = 12;
    private static final int HEADER_BYTES = 4 + ENTRIES * ENTRY_BYTES;
    /** Blobs start on, and are padded to, multiples of this so freed space is easy to reuse. */
    private static final long SLOT_ALIGN = 256;
    private static final long DATA_START = (HEADER_BYTES + SLOT_ALIGN - 1) & -SLOT_ALIGN;

    private final Path dir;
    private final ConcurrentHashMap<Long, Region> regions = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public TileStore(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
        // Open every existing region up front so exists() never touches the disk afterwards.
        for (int level = 0; level <= TilePos.MAX_LEVEL; level++) {
            Path levelDir = dir.resolve("L" + level);
            if (!Files.isDirectory(levelDir)) {
                continue;
            }
            try (DirectoryStream<Path> files = Files.newDirectoryStream(levelDir, "r.*.lvr")) {
                for (Path file : files) {
                    String[] parts = file.getFileName().toString().split("\\.");
                    if (parts.length != 4) {
                        continue;
                    }
                    try {
                        int rx = Integer.parseInt(parts[1]);
                        int rz = Integer.parseInt(parts[2]);
                        regions.put(TilePos.key(level, rx, rz), new Region(file));
                    } catch (NumberFormatException | IOException ignored) {
                        // Not one of ours, or unreadable: leave it alone.
                    }
                }
            }
        }
    }

    private static int entryIndex(TilePos pos) {
        return (pos.z() & (REGION_SIZE - 1)) * REGION_SIZE + (pos.x() & (REGION_SIZE - 1));
    }

    private static long regionKey(TilePos pos) {
        return TilePos.key(pos.level(), pos.x() >> REGION_BITS, pos.z() >> REGION_BITS);
    }

    /** Cheap, lock-free and never blocks on IO. */
    public boolean exists(TilePos pos) {
        Region region = regions.get(regionKey(pos));
        return region != null && region.lengths[entryIndex(pos)] > 0;
    }

    public byte[] read(TilePos pos) throws IOException {
        Region region = regions.get(regionKey(pos));
        return region == null ? null : region.read(entryIndex(pos));
    }

    public void write(TilePos pos, byte[] data) throws IOException {
        if (closed) {
            throw new IOException("Store is closed");
        }
        long key = regionKey(pos);
        Region region = regions.get(key);
        if (region == null) {
            Path levelDir = dir.resolve("L" + pos.level());
            Files.createDirectories(levelDir);
            Path file = levelDir.resolve("r." + (pos.x() >> REGION_BITS) + "." + (pos.z() >> REGION_BITS) + ".lvr");
            region = new Region(file);
            regions.put(key, region);
        }
        region.write(entryIndex(pos), data);
    }

    /** Number of tiles stored across all levels. */
    public int tileCount() {
        int n = 0;
        for (Region region : regions.values()) {
            for (int length : region.lengths) {
                if (length > 0) {
                    n++;
                }
            }
        }
        return n;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        IOException failure = null;
        for (Region region : regions.values()) {
            try {
                region.close();
            } catch (IOException e) {
                failure = e;
            }
        }
        regions.clear();
        if (failure != null) {
            throw failure;
        }
    }

    private static final class Region {
        private final Path file;
        private FileChannel channel;
        private final long[] offsets = new long[ENTRIES];
        /** Read without the lock by {@link TileStore#exists}; a stale zero only delays a tile. */
        private final int[] lengths = new int[ENTRIES];

        Region(Path file) throws IOException {
            this.file = file;
            open();
            long live = DATA_START;
            for (int length : lengths) {
                live += capacity(length);
            }
            if (channel.size() > live * 2 + (1 << 20)) {
                compact();
            }
        }

        private void open() throws IOException {
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            if (channel.size() < HEADER_BYTES) {
                ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(0, MAGIC);
                channel.truncate(0);
                writeFully(header, 0);
                return;
            }
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            readFully(header, 0);
            header.flip();
            if (header.getInt() != MAGIC) {
                throw new IOException("Not a Longview region: " + file);
            }
            long size = channel.size();
            for (int i = 0; i < ENTRIES; i++) {
                long offset = header.getLong();
                int length = header.getInt();
                // Entries pointing past the end mean a torn write; treat the tile as absent.
                if (length > 0 && offset >= HEADER_BYTES && offset + length <= size) {
                    offsets[i] = offset;
                    lengths[i] = length;
                }
            }
        }

        synchronized byte[] read(int index) throws IOException {
            int length = lengths[index];
            if (length <= 0) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.allocate(length);
            readFully(buf, offsets[index]);
            return buf.array();
        }

        synchronized void write(int index, byte[] data) throws IOException {
            long offset = allocate(data.length);
            writeFully(ByteBuffer.wrap(data), offset);
            ByteBuffer entry = ByteBuffer.allocate(ENTRY_BYTES);
            entry.putLong(offset).putInt(data.length).flip();
            writeFully(entry, 4 + (long) index * ENTRY_BYTES);
            offsets[index] = offset;
            lengths[index] = data.length;
        }

        private static long capacity(int length) {
            return (length + (SLOT_ALIGN - 1L)) & -SLOT_ALIGN;
        }

        /**
         * First gap between live blobs that fits, else the end of the file. Every live blob,
         * including the one about to be replaced, counts as occupied.
         */
        private long allocate(int length) {
            long needed = capacity(length);
            int n = 0;
            long[] extents = new long[ENTRIES];
            for (int i = 0; i < ENTRIES; i++) {
                if (lengths[i] > 0) {
                    // Offsets are slot aligned and capacities are below 2^24 slots, so both pack into a long.
                    extents[n++] = offsets[i] << 24 | capacity(lengths[i]) / SLOT_ALIGN;
                }
            }
            java.util.Arrays.sort(extents, 0, n);
            long cursor = DATA_START;
            for (int i = 0; i < n; i++) {
                long start = extents[i] >>> 24;
                if (start - cursor >= needed) {
                    return cursor;
                }
                cursor = Math.max(cursor, start + (extents[i] & 0xFFFFFF) * SLOT_ALIGN);
            }
            return cursor;
        }

        private synchronized void compact() throws IOException {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(MAGIC);
                long position = DATA_START;
                long[] newOffsets = new long[ENTRIES];
                for (int i = 0; i < ENTRIES; i++) {
                    if (lengths[i] > 0) {
                        ByteBuffer blob = ByteBuffer.allocate(lengths[i]);
                        readFully(blob, offsets[i]);
                        blob.flip();
                        while (blob.hasRemaining()) {
                            out.write(blob, position + blob.position());
                        }
                        newOffsets[i] = position;
                        position += capacity(lengths[i]);
                    }
                    header.putLong(newOffsets[i]).putInt(lengths[i]);
                }
                header.flip();
                while (header.hasRemaining()) {
                    out.write(header, header.position());
                }
                out.force(false);
                System.arraycopy(newOffsets, 0, offsets, 0, ENTRIES);
            }
            channel.close();
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        }

        private void readFully(ByteBuffer buf, long position) throws IOException {
            while (buf.hasRemaining()) {
                int n = channel.read(buf, position + buf.position());
                if (n < 0) {
                    throw new IOException("Unexpected end of " + file);
                }
            }
        }

        private void writeFully(ByteBuffer buf, long position) throws IOException {
            while (buf.hasRemaining()) {
                channel.write(buf, position + buf.position());
            }
        }

        synchronized void close() throws IOException {
            channel.close();
        }
    }
}
