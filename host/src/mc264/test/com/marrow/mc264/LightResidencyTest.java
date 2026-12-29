package com.marrow.mc264;

import com.marrow.hostcore.Mc264LightAccelHooks.LightStorageBridge;
import com.marrow.hostcore.PerfAccelConfig;
import com.marrow.mc264.CompactDataLayers.CompressedDataLayer;
import com.marrow.mc264.CompactDataLayers.MmapDataLayer;
import com.marrow.mc264.CompactDataLayers.PackedDataLayer;
import com.marrow.mc264.CompactDataLayers.UniformDataLayer;
import com.marrow.mc264.LightAccelRuntime.CowBuckets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.BlockLightSectionStorage;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;

/** Core checks also run on the CI compile classpath. Run with the agent for live storage hooks. */
public final class LightResidencyTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }

    private static void rejects(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            if (!expected.isInstance(ex)) throw ex;
            checks++;
            return;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    public static void main(String[] args) throws Exception {
        testUniform();
        testCodec();
        testPackedLayers();
        testColumns();
        testCloseRace();
        testSealedSlab();
        boolean transformed = LightStorageBridge.class.isAssignableFrom(LayerLightSectionStorage.class);
        if (transformed) Live.run();
        System.out.println("[LightResidencyTest] PASS (" + checks + " checks, transformed=" + transformed + ")");
    }

    private static void testUniform() {
        CompactDataLayers pool = new CompactDataLayers();
        for (int value = 0; value < 16; value++) {
            UniformDataLayer layer = pool.uniform(value);
            byte[] raw = layer.getData();
            check(layer.isDefinitelyFilledWith(value) && layer.isEmpty() == (value == 0), "uniform flags");
            check(LightByteCodec.detectUniform(raw) == value, "nibble value");
            check(pool.compact(new DataLayer(raw), false) == layer, "canonical collapse");
            for (int index : new int[] {0, 1024, 2047}) {
                raw[index] ^= 1;
                check(LightByteCodec.detectUniform(raw) == -1, "partial uniform");
                raw[index] ^= 1;
            }
            rejects(UnsupportedOperationException.class, () -> layer.fill(3));
            rejects(UnsupportedOperationException.class, () -> layer.set(1, 2, 3, 4));
            raw[0] ^= 15;
            DataLayer copy = layer.copy();
            copy.set(0, 0, 0, value ^ 15);
            check(copy.get(0, 0, 0) != value && layer.get(0, 0, 0) == value, "immutable uniform");
        }
    }

    private static void testCodec() {
        Random random = new Random(42);
        byte[] dst = new byte[2048];
        int kept = 0;
        for (int i = 0; i < 4000; i++) {
            byte[] raw = new byte[2048];
            random.nextBytes(raw);
            int period = 1 + random.nextInt(2048);
            for (int j = period; j < raw.length; j++) {
                if (random.nextInt(32) != 0) raw[j] = raw[j - period];
            }
            byte[] compressed = LightByteCodec.compress(raw);
            if (compressed == null) continue;
            kept++;
            LightByteCodec.decompress(compressed, compressed.length, dst);
            check(Arrays.equals(raw, dst), "round trip " + i);
            int cut = random.nextInt(compressed.length);
            rejects(IllegalStateException.class, () -> LightByteCodec.decompress(compressed, cut, dst));
        }
        check(kept > 1000 && kept < 4000, "compressed and raw paths");
        byte[] extra = new byte[200];
        Arrays.fill(extra, (byte) 255);
        byte[] match = extra.clone();
        match[0] = 31;
        match[2] = 1;
        match[3] = 0;
        for (byte[] bad : new byte[][] {
            {}, {16}, {(byte) 240}, {16, 1, 0}, {16, 1, 0, 0}, {16, 1, 2, 0},
            {31, 1, 1, 0}, {31, 1, 1, 0, -1}, extra, match, new byte[2049]
        }) {
            rejects(IllegalStateException.class, () -> LightByteCodec.decompress(bad, bad.length, dst));
        }
        for (int bad : new int[] {-1, Integer.MIN_VALUE, Integer.MAX_VALUE, 201}) {
            rejects(IllegalStateException.class, () -> LightByteCodec.decompress(extra, bad, dst));
        }
        // A four-byte match with nine output bytes left, followed by five literals.
        byte[] lateMatch = {31, 97, 1, 0, -1, -1, -1, -1, -1, -1, -1, (byte) 234, 0, 1, 0, 80, 1, 2, 3, 4, 5};
        LightByteCodec.decompress(lateMatch, lateMatch.length, dst);
        check(dst[2042] == 97 && dst[2043] == 1 && dst[2047] == 5, "short final match");
        byte[] valid = LightByteCodec.compress(new byte[2048]);
        rejects(IllegalStateException.class, () -> LightByteCodec.decompress(valid, valid.length, new byte[2047]));
        CompressedDataLayer corrupt = new CompressedDataLayer(match);
        for (int i = 0; i < 2; i++) rejects(IllegalStateException.class, () -> corrupt.get(0, 0, 0));
    }

    private static DataLayer gradient(int seed) {
        DataLayer layer = new DataLayer();
        for (int i = 0; i < 4096; i++) layer.set(i & 15, i >> 8, (i >> 4) & 15, (i + seed) & 15);
        return layer;
    }

    private static void testPackedLayers() throws Exception {
        CompactDataLayers pool = new CompactDataLayers();
        try (MmapLightStore store = new MmapLightStore(MmapColdArena.INSTANCE, false)) {
            DataLayer raw = gradient(3);
            var ram = (CompressedDataLayer) pool.compact(raw, true);
            var mapped = (MmapDataLayer) CompactDataLayers.spill(ram, store);
            byte[] noise = new byte[2048];
            new Random(234).nextBytes(noise);
            DataLayer noisy = new DataLayer(noise);
            check(pool.compact(noisy, true) == noisy, "incompressible");
            var uncompressed = (MmapDataLayer) CompactDataLayers.spill(noisy, store);
            for (PackedDataLayer layer : new PackedDataLayer[] {ram, mapped, uncompressed}) {
                DataLayer expected = layer == uncompressed ? noisy : raw;
                for (int i = 0; i < 4096; i++) {
                    int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
                    check(layer.get(x, y, z) == expected.get(x, y, z), "nibble parity");
                }
                byte[] packet = layer.copy().getData();
                check(Arrays.equals(packet, expected.getData()), "packet/save bytes");
                packet[0] ^= 1;
                check(!layer.isPromoted() && layer.get(0, 0, 0) == expected.get(0, 0, 0), "copy isolation");
                try (var executor = Executors.newFixedThreadPool(8)) {
                    CountDownLatch start = new CountDownLatch(1);
                    var futures = new java.util.ArrayList<Future<byte[]>>();
                    for (int i = 0; i < 8; i++) futures.add(executor.submit(() -> {
                        start.await();
                        return layer.getData();
                    }));
                    start.countDown();
                    for (var f : futures) check(f.get() == layer.getData(), "one published promotion");
                }
                layer.set(3, 4, 5, 12);
                check(layer.isPromoted() && layer.get(3, 4, 5) == 12, "promoted write");
                DataLayer compacted = pool.compact(layer, true);
                check(compacted != layer && Arrays.equals(compacted.copy().getData(), layer.getData()),
                    "promoted writes replace stale packed backing");
                byte[] previous = layer.getData();
                layer.fill(0);
                previous[0] = 22;
                check(layer.isEmpty() && layer.isDefinitelyHomogenous() && layer.isDefinitelyFilledWith(0)
                    && layer.copy().isEmpty() && layer.get(0, 0, 0) == 0, "fill zero resets backing");
                layer.fill(7);
                check(!layer.isEmpty() && layer.isDefinitelyHomogenous() && layer.isDefinitelyFilledWith(7),
                    "nonzero fill parity");
                check(layer.get(9, 9, 9) == 7, "promoted fill");
                check(pool.compact(layer, true) == pool.uniform(7), "promoted uniform collapse");
            }
        }
    }

    private static void testColumns() {
        CowBuckets cow = new CowBuckets();
        long col = 42L << 42 | (0x3fffffL & -17) << 20;
        long key = CowBuckets.section(col, -5);
        long high = CowBuckets.section(col, 26);
        try (MmapLightStore store = new MmapLightStore(MmapColdArena.INSTANCE, false)) {
            DataLayer[] buffer = new DataLayer[32];
            check(cow.copyDataLayer(key) == null, "missing bucket");
            DataLayer original = gradient(6);
            var ram = (CompressedDataLayer) cow.layers().compact(original, true);
            var mapped = (MmapDataLayer) CompactDataLayers.spill(ram, store);
            cow.put(key, mapped);
            cow.put(high, new DataLayer(15));
            CowBuckets warm = cow.snapshot();
            int bucket = CowBuckets.bucketOf(key);
            check(!cow.trimBucket(bucket, false) && cow.dirtyMask == 0, "untouched bucket reused");
            check(cow.trimBucket(bucket, true) && cow.dirtyMask == (1L << bucket), "trim dirties bucket");
            check(cow.snapshot().buckets[bucket] != warm.buckets[bucket], "trim republishes bucket");
            for (int min : new int[] {-129, 128}) {
                check(!cow.evictColumn(col, min, 32, store, buffer), "height fallback");
            }
            check(!cow.evictColumn(col, -5, 33, store, buffer), "tall fallback");
            check(cow.evictColumn(col, -5, 32, store, buffer), "evict column");
            check(cow.trimBucket(bucket, true) && cow.buckets[bucket] == null, "empty bucket dropped");
            CowBuckets cold = cow.snapshot();
            check(cold.contains(high) && cold.get(high).get(0, 0, 0) == 15, "sign bit");
            check(!cold.contains(col) && cold.get(col) == null, "gap");
            MmapDataLayer read = (MmapDataLayer) cold.get(key);
            check(read == cold.get(key), "repeated lookup reuses view");
            read.getData()[0] = 11;
            check(read.get(0, 0, 0) == 6 && !read.isPromoted(), "shared cold bytes isolated");
            rejects(UnsupportedOperationException.class, () -> read.fill(0));
            rejects(UnsupportedOperationException.class, () -> read.set(0, 0, 0, 0));
            byte[] payload = new byte[read.payload.length()];
            read.payload.copyTo(payload, 0);
            check(!mapped.isPromoted() && Arrays.equals(payload, ram.compressed), "direct payload repack");
            check(cow.copyDataLayer(col) == null, "unfurl missing section");
            check(cow.evictColumn(col, -5, 32, store, buffer), "repack");
            DataLayer writable = cow.copyDataLayer(key);
            writable.set(0, 0, 0, 9);
            CowBuckets edited = cow.snapshot();
            check(cow.evictColumn(col, -5, 32, store, buffer), "repack edited");
            cow.put(high, new DataLayer(2));
            check(cow.get(key).get(0, 0, 0) == 9, "put preserves neighbors");
            check(cow.evictColumn(col, -5, 32, store, buffer), "repack put");
            check(cow.remove(key).get(0, 0, 0) == 9, "remove unfurls");
            check(!cow.snapshot().contains(key) && cow.get(high).get(0, 0, 0) == 2, "removed from latest");
            check(edited.get(key).get(0, 0, 0) == 9 && edited.get(high).get(0, 0, 0) == 15, "edited snapshot");
            check(warm.get(key) == mapped && cold.get(key).get(0, 0, 0) == 6, "older snapshots");
        }
    }

    private static void testCloseRace() throws Exception {
        MmapLightStore store = new MmapLightStore(MmapColdArena.INSTANCE, false);
        CowBuckets cow = new CowBuckets();
        PackedDataLayer[] layers = new PackedDataLayer[16];
        for (int i = 0; i < layers.length; i++) {
            DataLayer ram = cow.layers().compact(gradient(i), true);
            layers[i] = (PackedDataLayer) ((i & 1) == 0 ? ram : CompactDataLayers.spill(ram, store));
            cow.put(i, layers[i]);
        }
        check(cow.evictColumn(0, 0, 16, store, new DataLayer[16]), "race setup");
        CowBuckets snapshot = cow.snapshot();
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var reads = new java.util.ArrayList<Future<Boolean>>();
            for (int i = 0; i < 8; i++) reads.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                for (int j = 0; j < 2048; j++) {
                    int k = j & 15;
                    if (layers[k].get(0, 0, 0) != k || snapshot.get(k).copy().get(0, 0, 0) != k) return false;
                }
                return true;
            }));
            ready.await();
            start.countDown();
            for (int i = 0; i < 16; i++) {
                cow.remove(i);
                cow.trimBucket(0, true);
                cow.snapshot();
                store.close();
            }
            for (var read : reads) check(read.get(), "concurrent snapshot and close");
        }
        check(store.append(new byte[1], 1) == null, "writer closed");
        for (PackedDataLayer layer : layers) check(!layer.isPromoted(), "zero read promotion");
        check(snapshot.get(15).get(0, 0, 0) == 15, "snapshot outlives writer");
    }

    private static void testSealedSlab() throws Exception {
        byte[] block = new byte[MmapLightStore.MAX_BLOB_BYTES];
        block[0] = 43;
        long digest = com.marrow.hostcore.Xxh64.hash(block, 0);
        MmapLightStore.verify(block, block.length, digest);
        block[4]++;
        rejects(IllegalStateException.class, () -> MmapLightStore.verify(block, block.length, digest));
        for (int limit : new int[] {0, 2}) {
            var arena = new MmapColdArena(limit);
            long previous = arena.generation();
            arena.configure(java.nio.file.Path.of("host", "build"), null);
            check(arena.writeLight(block, block.length, false, previous) == null, "old writer rejected");
            var store = new MmapLightStore(arena, false);
            block[0] = 43;
            var first = store.append(block, block.length);
            block[0] = 16;
            var second = store.append(block, block.length);
            store.close();
            check(store.awaitClosed(10, java.util.concurrent.TimeUnit.SECONDS), "background close");
            check(first.readInt(0) == 43 && second.readInt(0) == 16, "page and tail survive close");
            if (limit == 0) check(arena.liveBytes.sum() == 0, "slab cap retains RAM copy");
            else if (arena.liveBytes.sum() > 0) check(arena.liveBytes.sum() == block.length, "one sealed page");
        }
    }

    private static final class Live extends BlockLightSectionStorage {
        private Live() {
            super(null);
        }

        static void run() {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            boolean previous = LightAccelState.lightAccel;
            try {
                LightAccelState.lightAccel = true;
                boolean enabled = LightAccelState.isResidencyEnabled();
                Live storage = new Live();
                DataLayerStorageMap<?> map = storage.updatingSectionData;
                long key = SectionPos.asLong(1, 2, 3);
                map.setLayer(key, new DataLayer());
                DataLayer uniform = new DataLayer(7);
                uniform.getData();
                storage.queueSectionData(key, uniform);
                check((storage.getDataLayerData(key) instanceof UniformDataLayer) == enabled, "queue gate");
                storage.markNewInconsistencies(null);
                check(storage.changedSections.contains(key), "queued change applied");
                DataLayer shared = map.getLayer(key);
                LightAccelState.lightAccel = false;
                DataLayer write = storage.getDataLayerToWrite(key);
                check(write.getClass() == DataLayer.class && write == map.getLayer(key), "installed mutable layer");
                write.fill(11);
                check(map.getLayer(key).get(0, 0, 0) == 11, "same tick fill");
                if (!enabled) return;
                check(shared.get(0, 0, 0) == 7, "unchanged canonical layer");
                storage.queueSectionData(key, uniform);
                check(storage.getDataLayerData(key) == uniform, "disabled queue bypass");
                storage.queueSectionData(key, null);
                map.setLayer(key, shared);
                map.clearCache();
                storage.setStoredLevel(BlockPos.asLong(16, 32, 48), 5);
                check(map.getLayer(key).get(0, 0, 0) == 5 && shared.get(0, 0, 0) == 7, "vanilla stored write");
                map.setLayer(key, shared);
                map.clearCache();
                var scratch = new LightAccelRuntime.EngineScratch();
                int slot = LightAccelRuntime.EngineScratch.secSlot(1, 2, 3);
                scratch.secDl[slot] = shared;
                scratch.secKey[slot] = key;
                byte[] bytes = scratch.ensureWritable(map, LightAccelRuntime.cowOf(map), storage.changedSections, slot, key);
                bytes[0] = 9;
                check(map.getLayer(key).get(0, 0, 0) == 9 && shared.get(0, 0, 0) == 7, "BFS after disable");
                LightAccelState.lightAccel = true;
                for (String profile : new String[] {"off", "vanilla_parity"}) {
                    PerfAccelConfig.applyConfig("vessel.profile", profile);
                    check(!LightAccelState.isResidencyEnabled(), "Vessel bypass " + profile);
                }
                PerfAccelConfig.resetFromSystemProperties();
                testSweep(-5, 26);
                testSweep(-5, 33);
                testSweep(-129, 26);
                testSweep(128, 26);
            } finally {
                LightAccelState.lightAccel = previous;
                PerfAccelConfig.resetFromSystemProperties();
            }
        }

        private static void testSweep(int minY, int count) {
            var cow = new CowBuckets();
            var sweep = cow.residency();
            long key = SectionPos.asLong(60, minY, 3);
            long near = SectionPos.asLong(12, minY, 0);
            long warm = SectionPos.asLong(15, minY, 0);
            if (LightAccelState.RESIDENCY != LightAccelState.Residency.UNIFORM) {
                try (MmapLightStore store = new MmapLightStore(MmapColdArena.INSTANCE, false)) {
                    DataLayer ram = cow.layers().compact(gradient(1), true);
                    DataLayer mapped = CompactDataLayers.spill(ram, store);
                    ram.getData()[0] = 5;
                    mapped.getData()[0] = 6;
                    cow.put(key, ram);
                    cow.put(key + 1, mapped);
                }
                for (int i = 0; i < CowBuckets.BUCKETS / 2; i++) {
                    sweep.advance(cow, new long[] {0}, minY, count, System.nanoTime() + 1_000_000_000L);
                }
                for (int i = 0; i < 2; i++) {
                    check(cow.get(key + i) instanceof CompressedDataLayer layer && !layer.isPromoted()
                        && layer.get(0, 0, 0) == 5 + i, "recompact direct promotion on next sweep");
                }
            }
            cow.put(key, gradient(2));
            cow.put(near, gradient(3));
            cow.put(warm, gradient(4));
            cow.put(key + 1, new DataLayer(15));
            for (int i = 0; i < 110; i++) {
                sweep.advance(cow, new long[] {0}, minY, count, System.nanoTime() + 1_000_000_000L);
            }
            check(cow.get(near).getClass() == DataLayer.class, "hot layer");
            check(cow.get(key).get(0, 0, 0) == 2 && cow.get(warm).get(0, 0, 0) == 4, "sweep parity");
            check(cow.settled(new long[] {0}) && !cow.settled(new long[] {1}), "idle until player moves");
            CowBuckets published = cow.snapshot();
            if (published.get(key) instanceof PackedDataLayer packed) {
                packed.getData()[0] = 0;
                check(!packed.isPromoted() && packed.get(0, 0, 0) == 2, "published bytes isolated");
                rejects(UnsupportedOperationException.class, () -> packed.fill(1));
            }
            cow.put(near, gradient(3));
            check(!cow.settled(new long[] {0}), "new light wakes idle sweep");
            cow.closeResidency();
            cow.closeResidency();
            check(cow.residency() == null, "closed map cannot create another writer");
            check(!sweep.advance(cow, new long[] {0}, minY, count, Long.MAX_VALUE), "closed sweep cannot resume");
            check(published.get(key).copy().get(0, 0, 0) == 2, "published snapshot survives close");
            boolean far = LightAccelState.RING2_RADIUS < 60;
            switch (LightAccelState.RESIDENCY) {
                case UNIFORM -> check(cow.get(key + 1) instanceof UniformDataLayer, "uniform sweep");
                case RAM -> check(cow.get(key) instanceof CompressedDataLayer, "RAM sweep");
                case MMAP, MMAP_COL -> {
                    check((cow.get(key) instanceof MmapDataLayer) == far, "section spill");
                    boolean column = LightAccelState.RESIDENCY == LightAccelState.Residency.MMAP_COL
                        && ColdColumnBlob.fits(minY, count) && far;
                    check((cow.coldBlob(key) != null) == column, "column fallback");
                    LightAccelState.lightAccel = false;
                    CowBuckets frozen = cow.snapshot();
                    cow.copyDataLayer(key).fill(6);
                    check(frozen.get(key).get(0, 0, 0) == 2 && cow.get(key).get(0, 0, 0) == 6, "disabled unfurl");
                    LightAccelState.lightAccel = true;
                }
                default -> throw new AssertionError();
            }
        }
    }
}
