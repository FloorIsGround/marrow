package com.marrow.mc264;

import com.marrow.mc264.CompactDataLayers.CompressedDataLayer;
import com.marrow.mc264.CompactDataLayers.MmapDataLayer;
import com.marrow.mc264.MmapLightStore.Slice;
import net.minecraft.world.level.chunk.DataLayer;

/**
 * Little-endian column: minimum section Y, 32-bit presence mask, then one int per set bit.
 * Each entry packs length and relative offset as unsigned shorts. A zero length tags a uniform
 * nibble, 2048 bytes tags a raw layer, and shorter payloads are LZ4 blocks.
 */
final class ColdColumnBlob {
    private static final ThreadLocal<byte[]> BUFFER =
        ThreadLocal.withInitial(() -> new byte[MmapLightStore.MAX_BLOB_BYTES]);

    private final Slice payload;
    private final long firstId = CompactDataLayers.reserveIds(32);
    private volatile MmapDataLayer last;

    private ColdColumnBlob(Slice payload) {
        this.payload = payload;
    }

    int readInt(int offset) {
        return payload.readInt(offset);
    }

    static boolean fits(int minY, int count) {
        return minY >= Byte.MIN_VALUE && minY <= Byte.MAX_VALUE && count > 0 && count <= 32;
    }

    static ColdColumnBlob packAndStore(MmapLightStore store, int minY, DataLayer[] sections, int count) {
        if (!fits(minY, count)) return null;
        int mask = 0;
        for (int i = 0; i < count; i++) {
            if (sections[i] != null) mask |= 1 << i;
        }
        if (mask == 0) return null;
        byte[] buffer = BUFFER.get();
        putInt(buffer, 0, minY);
        putInt(buffer, 4, mask);
        int entry = 8;
        int pos = entry + Integer.bitCount(mask) * 4;
        for (int i = 0; i < count; i++) {
            DataLayer layer = sections[i];
            if (layer == null) continue;
            if (layer.isDefinitelyHomogenous()) {
                putInt(buffer, entry, layer.get(0, 0, 0));
            } else {
                int length;
                if (layer instanceof MmapDataLayer mapped && !mapped.isPromoted()) {
                    length = mapped.payload.length();
                    if (length > buffer.length - pos) return null;
                    mapped.payload.copyTo(buffer, pos);
                } else {
                    byte[] bytes = layer instanceof CompressedDataLayer ram && !ram.isPromoted()
                        ? ram.compressed : layer.getData();
                    length = bytes.length;
                    if (length > buffer.length - pos) return null;
                    System.arraycopy(bytes, 0, buffer, pos, length);
                }
                putInt(buffer, entry, (length << 16) | pos);
                pos += length;
            }
            entry += 4;
        }
        Slice payload = store.append(buffer, pos);
        return payload == null ? null : new ColdColumnBlob(payload);
    }

    private static void putInt(byte[] dst, int pos, int value) {
        for (int i = 0; i < 4; i++) dst[pos + i] = (byte) (value >>> (8 * i));
    }

    static boolean containsSection(ColdColumnBlob blob, int y) {
        int i = y - blob.readInt(0);
        return i >= 0 && i < 32 && (blob.readInt(4) & (1 << i)) != 0;
    }

    static DataLayer readSection(ColdColumnBlob blob, int y, CompactDataLayers layers) {
        int i = y - blob.readInt(0);
        if (i < 0 || i >= 32) return null;
        int mask = blob.readInt(4);
        int bit = 1 << i;
        if ((mask & bit) == 0) return null;
        return readEntry(blob, Integer.bitCount(mask & (bit - 1)), layers);
    }

    static DataLayer readEntry(ColdColumnBlob blob, int rank, CompactDataLayers layers) {
        int entry = blob.readInt(8 + rank * 4);
        int length = entry >>> 16;
        if (length == 0) return layers.uniform(entry);
        // Visible maps disable the vanilla two-entry cache. Reuse the last view and give
        // each rank a stable ID even if another reader replaces that view.
        long id = blob.firstId + rank;
        MmapDataLayer layer = blob.last;
        if (layer == null || layer.id != id) {
            layer = new MmapDataLayer(blob.payload.subSlice(entry & 65535, length), id);
            layer.publish();
            blob.last = layer;
        }
        return layer;
    }
}
