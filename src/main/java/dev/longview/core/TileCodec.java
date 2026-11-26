package dev.longview.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Tile (de)serialisation. Deflate at its fastest setting: tiles are already run-length encoded. */
public final class TileCodec {
    private TileCodec() {
    }

    public static byte[] encode(VoxelTile tile) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(16 * 1024);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes, deflater, 8192))) {
            tile.write(out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            deflater.end();
        }
        return bytes.toByteArray();
    }

    public static VoxelTile decode(byte[] data) throws IOException {
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data), new java.util.zip.Inflater(), 8192))) {
            return VoxelTile.read(in);
        }
    }
}
