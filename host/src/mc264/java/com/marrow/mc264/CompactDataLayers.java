package com.marrow.mc264;

import com.marrow.mc264.MmapLightStore.Slice;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.chunk.DataLayer;

/** Canonical uniform values belong to a storage map and its snapshots, never a global cache. */
final class CompactDataLayers {
    private static final AtomicLong NEXT_ID = new AtomicLong(1);
    private final UniformDataLayer[] values = new UniformDataLayer[16];

    CompactDataLayers() {
        for (int i = 0; i < values.length; i++) values[i] = new UniformDataLayer(i);
    }

    UniformDataLayer uniform(int value) {
        return values[value & 15];
    }

    abstract static class CompactDataLayer extends DataLayer {
        CompactDataLayer(int value) {
            super(value);
        }
    }

    static final class UniformDataLayer extends CompactDataLayer {
        UniformDataLayer(int value) {
            super(value);
        }

        @Override public byte[] getData() {
            byte[] raw = new byte[SIZE];
            Arrays.fill(raw, LightByteCodec.packFilled(get(0, 0, 0)));
            return raw;
        }

        @Override public void set(int x, int y, int z, int value) {
            throw new UnsupportedOperationException("Copy shared light before writing");
        }

        @Override public void fill(int value) {
            throw new UnsupportedOperationException("Copy shared light before filling");
        }
    }

    /** Reads and vanilla packet/save copies never install a resident byte array. */
    abstract static class PackedDataLayer extends CompactDataLayer {
        final long id;
        private volatile DataLayer promoted;
        private volatile boolean shared;

        PackedDataLayer(long id) {
            super(0);
            this.id = id;
        }

        abstract void decode(byte[] dst, byte[] scratch);

        final boolean isPromoted() {
            return promoted != null;
        }

        // Once published, only copy-before-write may mutate this section. If a caller
        // already holds its live byte array, detach the snapshot from that caller.
        final synchronized DataLayer publish() {
            if (promoted != null) return promoted.copy();
            shared = true;
            return this;
        }

        final byte[] readBytes() {
            DataLayer current = promoted;
            return current != null ? current.getData() : LightByteCodec.cached(this);
        }

        @Override public final int get(int x, int y, int z) {
            DataLayer current = promoted;
            if (current != null) return current.get(x, y, z);
            int index = (y << 8) | (z << 4) | x;
            return (LightByteCodec.cached(this)[index >>> 1] >>> ((index & 1) << 2)) & 15;
        }

        @Override public final boolean isDefinitelyHomogenous() {
            return promoted != null && promoted.isDefinitelyHomogenous();
        }

        @Override public final boolean isDefinitelyFilledWith(int value) {
            return promoted != null && promoted.isDefinitelyFilledWith(value);
        }

        @Override public final boolean isEmpty() {
            return promoted != null && promoted.isEmpty();
        }

        @Override public final DataLayer copy() {
            DataLayer current = promoted;
            return current != null ? current.copy() : new DataLayer(LightByteCodec.cached(this).clone());
        }

        // Vanilla's debug methods use its private get(index), bypassing get(x,y,z).
        @Override public final String toString() { return copy().toString(); }
        @Override public final String layerToString(int y) { return copy().layerToString(y); }

        @Override public final byte[] getData() {
            DataLayer current = promoted;
            if (current != null && !current.isDefinitelyHomogenous()) return current.getData();
            synchronized (this) {
                if (shared) return LightByteCodec.cached(this).clone();
                if (promoted == null) {
                    promoted = new DataLayer(LightByteCodec.cached(this).clone());
                    if (LightAccelState.STATS) LightAccelState.directPromotions.increment();
                }
                return promoted.getData();
            }
        }

        @Override public final synchronized void set(int x, int y, int z, int value) {
            if (shared) throw new UnsupportedOperationException("Copy shared light before writing");
            super.set(x, y, z, value);
        }

        @Override public final synchronized void fill(int value) {
            if (shared) throw new UnsupportedOperationException("Copy shared light before filling");
            promoted = new DataLayer(value);
        }
    }

    static long reserveIds(int count) {
        return NEXT_ID.getAndAdd(count);
    }

    static final class CompressedDataLayer extends PackedDataLayer {
        final byte[] compressed;

        CompressedDataLayer(byte[] compressed) {
            super(reserveIds(1));
            this.compressed = compressed;
        }

        @Override void decode(byte[] dst, byte[] scratch) {
            LightByteCodec.decompress(compressed, compressed.length, dst);
        }
    }

    static final class MmapDataLayer extends PackedDataLayer {
        final Slice payload;

        MmapDataLayer(Slice payload) {
            this(payload, reserveIds(1));
        }

        MmapDataLayer(Slice payload, long id) {
            super(id);
            this.payload = payload;
        }

        @Override void decode(byte[] dst, byte[] scratch) {
            if (payload.length() == SIZE) {
                payload.copyTo(dst, 0);
            } else {
                payload.copyTo(scratch, 0);
                LightByteCodec.decompress(scratch, payload.length(), dst);
            }
        }
    }

    /** Borrow for immediate reads only. A later decode on this thread can recycle the buffer. */
    static byte[] readOnlyBytes(DataLayer layer) {
        return layer instanceof PackedDataLayer packed ? packed.readBytes() : layer.getData();
    }

    DataLayer compact(DataLayer layer, boolean compress) {
        if (layer == null || layer instanceof UniformDataLayer
                || (layer instanceof PackedDataLayer packed && !packed.isPromoted())) return layer;
        int value = layer.isDefinitelyHomogenous() ? layer.get(0, 0, 0) : LightByteCodec.detectUniform(layer.getData());
        if (value >= 0) {
            if (LightAccelState.STATS) LightAccelState.uniformLayers.increment();
            return uniform(value);
        }
        if (compress) {
            byte[] bytes = LightByteCodec.compress(layer.getData());
            if (bytes != null) {
                if (LightAccelState.STATS) LightAccelState.compressedLayers.increment();
                return new CompressedDataLayer(bytes);
            }
        }
        // Direct mutable access can leave a packed layer holding both representations.
        return layer instanceof PackedDataLayer ? layer.copy() : layer;
    }

    /** Input has already passed the uniform and compression checks. Raw blocks use exactly SIZE bytes. */
    static DataLayer spill(DataLayer layer, MmapLightStore store) {
        if (layer instanceof UniformDataLayer || (layer instanceof MmapDataLayer mapped && !mapped.isPromoted())) return layer;
        byte[] bytes = layer instanceof CompressedDataLayer ram && !ram.isPromoted()
            ? ram.compressed : layer.getData();
        Slice slice = store.append(bytes, bytes.length);
        return slice == null ? layer : new MmapDataLayer(slice);
    }
}
