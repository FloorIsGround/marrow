package com.marrow.mc264;

import java.util.function.IntConsumer;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;

/**
 * Transparent LZ4-compressed {@link BitStorage} replacement for dormant {@code SimpleBitStorage}
 * chunk sections outside active simulation / camera range.
 *
 * <p>Read-only bulk operations ({@link #copy()}, {@link #unpack(int[])},
 * {@link #getAll(IntConsumer)}, and {@link #readRawReadOnly(long[])}) operate without permanently
 * inflating the resident storage:
 * <ul>
 *   <li>{@link #copy()} shares the immutable compressed {@code byte[]} in O(1), so short-lived
 *       client meshing snapshots ({@code SectionCopy}) inflate only their own copy while the
 *       resident {@code ClientChunkCache} section stays compressed.</li>
 *   <li>{@link #unpack(int[])}, {@link #getAll(IntConsumer)}, and {@link #readRawReadOnly(long[])}
 *       decompress into a reusable thread-local {@code long[]} scratch buffer.</li>
 * </ul>
 * Point accesses and mutators ({@link #get(int)}, {@link #set(int, int)},
 * {@link #getAndSet(int, int)}, {@link #fill(int)}, and {@link #getRaw()} which
 * {@code PalettedContainer.read} mutates in place) transparently promote in place to a vanilla
 * {@link SimpleBitStorage} and drop the compressed buffer for GC.
 */
public final class CompressedBitStorage implements BitStorage {

    private final int bits;
    private final int size;
    private final int rawLength;
    private final boolean snapshot;
    private byte[] compressed;
    private volatile SimpleBitStorage inflated;

    private CompressedBitStorage(int bits, int size, int rawLength, byte[] compressed, boolean snapshot) {
        this.bits = bits;
        this.size = size;
        this.rawLength = rawLength;
        this.compressed = compressed;
        this.snapshot = snapshot;
    }

    /**
     * Attempts to compress {@code src} into a {@link CompressedBitStorage}.
     *
     * @return a new {@link CompressedBitStorage} when compression saves at least
     *     {@link Lz4BlockCodec#MIN_SAVINGS_BYTES} bytes, or {@code null} otherwise.
     */
    public static CompressedBitStorage tryCompress(SimpleBitStorage src) {
        if (src == null) {
            return null;
        }
        int bits = src.getBits();
        int size = src.getSize();
        if (bits < 1 || bits > 32 || size <= 0) {
            return null;
        }
        long[] raw = src.getRaw();
        if (raw == null || raw.length < Lz4BlockCodec.MIN_COMPRESS_LONGS
                || raw.length > Lz4BlockCodec.MAX_COMPRESS_LONGS) {
            return null;
        }
        int valuesPerLong = 64 / bits;
        int expectedWords = (size + valuesPerLong - 1) / valuesPerLong;
        if (raw.length != expectedWords) {
            return null;
        }
        byte[] comp = Lz4BlockCodec.compressLongs(raw);
        if (comp == null) {
            return null;
        }
        return new CompressedBitStorage(bits, size, raw.length, comp, false);
    }

    /** Returns {@code true} while this storage is still holding a compressed buffer. */
    public boolean isCompressed() {
        return inflated == null;
    }

    /** Returns the uncompressed {@code long[]} word length. */
    public int rawLength() {
        return rawLength;
    }

    /** Returns the compressed payload size in bytes, or {@code 0} once inflated. */
    public int compressedBytes() {
        byte[] c = snapshotCompressed();
        return c != null ? c.length : 0;
    }

    /** Returns the promoted {@link SimpleBitStorage} if already inflated, or {@code null}. */
    SimpleBitStorage inflatedOrNull() {
        return inflated;
    }

    /**
     * Copies the uncompressed packed words into {@code dst[0..rawLength-1]} without promoting a
     * compressed instance to permanent heap storage.
     */
    public long[] readRawReadOnly(long[] dst) {
        SimpleBitStorage inf = this.inflated;
        if (inf != null) {
            System.arraycopy(inf.getRaw(), 0, dst, 0, rawLength);
            return dst;
        }
        byte[] c = snapshotCompressed();
        if (c == null) {
            System.arraycopy(this.inflated.getRaw(), 0, dst, 0, rawLength);
            return dst;
        }
        Lz4BlockCodec.decompressInto(c, rawLength, dst);
        if (WorldgenAccelState.STATS) {
            WorldgenAccelState.dormantReadOnlyDecodes.increment();
        }
        return dst;
    }

    private byte[] snapshotCompressed() {
        if (this.inflated != null) {
            return null;
        }
        synchronized (this) {
            return this.inflated == null ? this.compressed : null;
        }
    }

    private SimpleBitStorage inflate() {
        SimpleBitStorage inf = this.inflated;
        if (inf != null) {
            return inf;
        }
        synchronized (this) {
            inf = this.inflated;
            if (inf != null) {
                return inf;
            }
            long[] longs = Lz4BlockCodec.decompressToLongs(this.compressed, this.rawLength);
            inf = new SimpleBitStorage(this.bits, this.size, longs);
            this.inflated = inf;
            this.compressed = null;
            if (WorldgenAccelState.STATS) {
                if (this.snapshot) {
                    WorldgenAccelState.dormantSnapDecompressions.increment();
                } else {
                    WorldgenAccelState.dormantDecompressions.increment();
                }
            }
            return inf;
        }
    }

    @Override
    public int getAndSet(int index, int value) {
        SimpleBitStorage inf = this.inflated;
        return (inf != null ? inf : inflate()).getAndSet(index, value);
    }

    @Override
    public void set(int index, int value) {
        SimpleBitStorage inf = this.inflated;
        (inf != null ? inf : inflate()).set(index, value);
    }

    @Override
    public void fill(int value) {
        SimpleBitStorage inf = this.inflated;
        (inf != null ? inf : inflate()).fill(value);
    }

    @Override
    public int get(int index) {
        SimpleBitStorage inf = this.inflated;
        return (inf != null ? inf : inflate()).get(index);
    }

    @Override
    public long[] getRaw() {
        SimpleBitStorage inf = this.inflated;
        return (inf != null ? inf : inflate()).getRaw();
    }

    @Override
    public int getSize() {
        return size;
    }

    @Override
    public int getBits() {
        return bits;
    }

    @Override
    public void getAll(IntConsumer consumer) {
        SimpleBitStorage inf = this.inflated;
        if (inf != null) {
            inf.getAll(consumer);
            return;
        }
        long[] scratch = Lz4BlockCodec.acquireLongScratch(rawLength);
        try {
            readRawReadOnly(scratch);
            int valuesPerLong = 64 / bits;
            long mask = (1L << bits) - 1L;
            int idx = 0;
            for (int w = 0; w < rawLength; w++) {
                long word = scratch[w];
                for (int lane = 0; lane < valuesPerLong; lane++) {
                    consumer.accept((int) (word & mask));
                    word >>>= bits;
                    if (++idx >= size) {
                        return;
                    }
                }
            }
        } finally {
            Lz4BlockCodec.releaseLongScratch(scratch);
        }
    }

    @Override
    public void unpack(int[] out) {
        SimpleBitStorage inf = this.inflated;
        if (inf != null) {
            inf.unpack(out);
            return;
        }
        long[] scratch = Lz4BlockCodec.borrowLongScratch(rawLength);
        readRawReadOnly(scratch);
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        int outIdx = 0;
        int fullWords = rawLength - 1;
        for (int w = 0; w < fullWords; w++) {
            long word = scratch[w];
            for (int lane = 0; lane < valuesPerLong; lane++) {
                out[outIdx + lane] = (int) (word & mask);
                word >>>= bits;
            }
            outIdx += valuesPerLong;
        }
        int rem = size - outIdx;
        if (rem > 0 && rawLength > 0) {
            long word = scratch[fullWords];
            for (int lane = 0; lane < rem; lane++) {
                out[outIdx + lane] = (int) (word & mask);
                word >>>= bits;
            }
        }
    }

    @Override
    public BitStorage copy() {
        SimpleBitStorage inf = this.inflated;
        if (inf != null) {
            return inf.copy();
        }
        byte[] c = snapshotCompressed();
        if (c == null) {
            return this.inflated.copy();
        }
        // Immutable compressed byte[] is safe to share across snapshots with zero decompression.
        return new CompressedBitStorage(bits, size, rawLength, c, true);
    }
}
