package com.marrow.mc264;

import com.marrow.mc264.CompactDataLayers.PackedDataLayer;
import java.util.Arrays;

/** Fixed-size light blocks. Thread-local buffers contain only bytes and primitive payload IDs. */
final class LightByteCodec {
    static final int DATA_LAYER_BYTES = 2048;
    static final int MAX_COMPRESSED_KEEP = DATA_LAYER_BYTES - Lz4BlockCodec.MIN_SAVINGS_BYTES;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final byte[] output = new byte[MAX_COMPRESSED_KEEP];
        final byte[] input = new byte[DATA_LAYER_BYTES];
        final long[] ids = new long[4];
        final byte[][] decoded = new byte[4][DATA_LAYER_BYTES];
        int next;
    }

    private LightByteCodec() {}

    static int detectUniform(byte[] raw) {
        int first = raw[0] & 255;
        if ((first & 15) != (first >>> 4) || raw[1] != raw[0]) return -1;
        return Arrays.equals(raw, 0, raw.length - 1, raw, 1, raw.length) ? first & 15 : -1;
    }

    static byte packFilled(int value) {
        return (byte) ((value & 15) * 17);
    }

    static byte[] compress(byte[] raw) {
        if (raw.length != DATA_LAYER_BYTES) throw new IllegalArgumentException("Invalid light array");
        byte[] out = SCRATCH.get().output;
        int size = Lz4BlockCodec.compressBytes(raw, raw.length, out, out.length);
        return size < 0 ? null : Arrays.copyOf(out, size);
    }

    static void decompress(byte[] src, int srcLen, byte[] dst) {
        if (src == null || srcLen <= 0 || srcLen > src.length || srcLen > MAX_COMPRESSED_KEEP
                || dst == null || dst.length < DATA_LAYER_BYTES || src == dst) {
            throw new IllegalStateException("Invalid compressed light block");
        }
        Lz4BlockCodec.decompressBlock(src, srcLen, dst, DATA_LAYER_BYTES);
    }

    static byte[] cached(PackedDataLayer layer) {
        Scratch sc = SCRATCH.get();
        for (int i = 0; i < sc.ids.length; i++) {
            if (sc.ids[i] == layer.id) return sc.decoded[i];
        }
        int slot = sc.next++ & 3;
        // A failed decode must not publish either the old or new ID.
        sc.ids[slot] = 0;
        layer.decode(sc.decoded[slot], sc.input);
        sc.ids[slot] = layer.id;
        return sc.decoded[slot];
    }
}
