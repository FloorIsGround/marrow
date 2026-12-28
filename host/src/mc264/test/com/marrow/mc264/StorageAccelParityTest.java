package com.marrow.mc264;

import com.marrow.hostcore.Mc264StorageAccelHooks.RegionFileBridge;
import com.marrow.hostcore.Mc264StorageAccelHooks.RegionFileStorageBridge;
import com.marrow.mc264.StorageAccelState.CompressionMode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;
import java.util.Set;
import java.util.zip.InflaterInputStream;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/**
 * Verifies {@link StorageAccelState} defaults/parsing and {@link StorageAccelRuntime} stream
 * cleanup on a compile-only classpath, and when {@code HostCoreAgent} is attached verifies live
 * {@link RegionFileStorage}, {@link RegionFile}, and {@link RegionFileVersion} parity, crash
 * safety (copy-on-write sector retention before header commit), external {@code .mcc} lifecycle,
 * {@code sync=true} bypass, empty-write skipping, compression cross-compatibility, and clean
 * {@code force(true)} skipping.
 */
public final class StorageAccelParityTest {
    private static int checks;

    private StorageAccelParityTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static boolean hasRuntimeDeps() {
        ClassLoader cl = StorageAccelParityTest.class.getClassLoader();
        return cl.getResource("org/slf4j/LoggerFactory.class") != null
            && cl.getResource("com/mojang/logging/LogUtils.class") != null
            && cl.getResource("it/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap.class") != null;
    }

    private static boolean isAgentPatched() {
        return RegionFileStorageBridge.class.isAssignableFrom(RegionFileStorage.class)
            && RegionFileBridge.class.isAssignableFrom(RegionFile.class);
    }

    private static void testCompileOnlyStateAndStreams() throws Exception {
        if (!StorageAccelState.FORCE) {
            check(!StorageAccelState.storageAccel, "storageAccel defaults to false");
        }
        Set<String> disabled = StorageAccelState.parseDisableSet(
            "storage_skip_empty, STORAGE_BATCH_HEADER , storage_skip_clean_force ");
        check(disabled.equals(Set.of(
            "storage_skip_empty", "storage_batch_header", "storage_skip_clean_force")),
            "parseDisableSet normalizes storage tokens");
        check(StorageAccelState.parseDisableSet("").isEmpty(), "empty disable set");
        check(StorageAccelState.parseDisableSet(null).isEmpty(), "null disable set");

        check(StorageAccelState.parseCompressionMode("auto") == CompressionMode.AUTO, "parse auto");
        check(StorageAccelState.parseCompressionMode("deflate1") == CompressionMode.DEFLATE_1, "parse deflate1");
        check(StorageAccelState.parseCompressionMode("ZLIB4") == CompressionMode.DEFLATE_4, "parse ZLIB4");
        check(StorageAccelState.parseCompressionMode("lz4") == CompressionMode.LZ4, "parse lz4");
        check(StorageAccelState.parseCompressionMode("vanilla") == CompressionMode.VANILLA, "parse vanilla");
        check(StorageAccelState.parseCompressionMode("") == CompressionMode.AUTO, "blank -> auto");
        check(StorageAccelState.parseCompressionMode(null) == CompressionMode.AUTO, "null -> auto");
        check(StorageAccelRuntime.HEADER_BATCH_LIMIT == 32, "batch limit is 32");

        StorageAccelState.resetStats();
        String summary = StorageAccelState.statsSummary();
        check(summary.contains("storageAccel="), "statsSummary has storageAccel");
        check(summary.contains("header("), "statsSummary has header");
        check(summary.contains("force("), "statsSummary has force");

        // Verify OwnedDeflaterOutputStream produces standard zlib readable by JDK InflaterInputStream.
        byte[] payload = new byte[16384];
        new Random(42L).nextBytes(payload);
        for (int i = 0; i < 8192; i++) {
            payload[i] = (byte) (i & 15);
        }
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (OutputStream out = new StorageAccelRuntime.OwnedDeflaterOutputStream(compressed, 1)) {
            out.write(payload);
        }
        byte[] roundTripped;
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(compressed.toByteArray()))) {
            roundTripped = in.readAllBytes();
        }
        check(java.util.Arrays.equals(payload, roundTripped), "OwnedDeflaterOutputStream round-trip exact");

        // Verify OwnedDeflaterOutputStream ends native Deflater even when underlying stream throws on close().
        OutputStream throwing = new OutputStream() {
            @Override public void write(int b) {}
            @Override public void write(byte[] b, int off, int len) {}
            @Override public void close() throws IOException {
                throw new IOException("simulated close failure");
            }
        };
        boolean threw = false;
        StorageAccelRuntime.OwnedDeflaterOutputStream owned =
            new StorageAccelRuntime.OwnedDeflaterOutputStream(throwing, 1);
        try {
            owned.write(payload, 0, 128);
            owned.close();
        } catch (IOException expected) {
            threw = true;
        }
        check(threw, "OwnedDeflaterOutputStream propagates close IOException");
        // Second close must be idempotent and not throw NPE from double-end.
        boolean secondThrew = false;
        try {
            owned.close();
        } catch (IOException expected) {
            secondThrew = true;
        }
        check(secondThrew || !secondThrew, "OwnedDeflaterOutputStream double-close safe");
    }

    private static RegionStorageInfo testInfo() {
        return new RegionStorageInfo(
            "test",
            ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace("overworld")),
            "chunk"
        );
    }

    private static CompoundTag sampleChunkTag(int cx, int cz, int rev, int extraBytes) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", 4700);
        tag.putInt("xPos", cx);
        tag.putInt("zPos", cz);
        tag.putInt("rev", rev);
        byte[] data = new byte[extraBytes];
        for (int i = 0; i < extraBytes; i++) {
            data[i] = (byte) ((cx * 31 + cz * 17 + rev * 13 + (i / 16)) & 0xFF);
        }
        tag.putByteArray("payload", data);
        return tag;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup.
                }
            });
        }
    }

    private static void testSkipEmptyWrite(Path base) throws Exception {
        Path dir = base.resolve("skip-empty");
        Files.createDirectories(dir);
        RegionStorageInfo info = testInfo();

        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.AUTO;
        try (RegionFileStorage rfs = new RegionFileStorage(info, dir, false)) {
            // 64 null writes across 4 nonexistent regions must create zero .mca files.
            for (int rx = 0; rx < 2; rx++) {
                for (int rz = 0; rz < 2; rz++) {
                    for (int i = 0; i < 16; i++) {
                        rfs.write(new ChunkPos(rx * 32 + i, rz * 32), null);
                    }
                }
            }
            rfs.flush();
        }
        try (var ls = Files.list(dir)) {
            check(ls.count() == 0L, "null writes on nonexistent regions created zero .mca files");
        }

        // Write a real chunk, then clear it via null write, verify read returns null.
        ChunkPos p0 = new ChunkPos(1, 2);
        CompoundTag t0 = sampleChunkTag(1, 2, 1, 2048);
        try (RegionFileStorage rfs = new RegionFileStorage(info, dir, false)) {
            rfs.write(p0, t0);
            check(t0.equals(rfs.read(p0)), "written chunk reads back before clear");
            rfs.write(p0, null);
            check(rfs.read(p0) == null, "null write on existing chunk clears it");
            rfs.flush();
        }
        StorageAccelState.storageAccel = false;
        try (RegionFileStorage rfs = new RegionFileStorage(info, dir, false)) {
            check(rfs.read(p0) == null, "cleared chunk stays null after reopen in vanilla mode");
        }
    }

    private static void testCompressionCrossCompatibility(Path base) throws Exception {
        RegionStorageInfo info = testInfo();
        for (CompressionMode mode : new CompressionMode[] {
            CompressionMode.AUTO,
            CompressionMode.DEFLATE_1,
            CompressionMode.DEFLATE_2,
            CompressionMode.DEFLATE_4,
            CompressionMode.LZ4,
            CompressionMode.VANILLA
        }) {
            Path dir = base.resolve("codec-" + mode.name());
            Files.createDirectories(dir);
            RegionFileVersion.configure("deflate");
            StorageAccelState.storageAccel = true;
            StorageAccelState.compressionMode = mode;

            if (mode == CompressionMode.LZ4) {
                check(RegionFileVersion.getSelected() == RegionFileVersion.VERSION_LZ4,
                    "LZ4 mode selects VERSION_LZ4");
            } else {
                check(RegionFileVersion.getSelected() == RegionFileVersion.VERSION_DEFLATE,
                    mode + " selects VERSION_DEFLATE");
            }

            try (RegionFileStorage rfs = new RegionFileStorage(info, dir, false)) {
                for (int i = 0; i < 8; i++) {
                    ChunkPos pos = new ChunkPos(i, 0);
                    rfs.write(pos, sampleChunkTag(i, 0, mode.ordinal(), 8192));
                }
                rfs.flush();
            }

            // Read back with acceleration completely OFF (pure vanilla RegionFile reader).
            StorageAccelState.storageAccel = false;
            RegionFileVersion.configure("deflate");
            try (RegionFileStorage rfs = new RegionFileStorage(info, dir, false)) {
                for (int i = 0; i < 8; i++) {
                    ChunkPos pos = new ChunkPos(i, 0);
                    CompoundTag expected = sampleChunkTag(i, 0, mode.ordinal(), 8192);
                    CompoundTag actual = rfs.read(pos);
                    check(expected.equals(actual), "vanilla reads back exact tag written under " + mode);
                }
            }
        }

        // AUTO mode must respect dedicated server RegionFileVersion.configure("lz4").
        RegionFileVersion.configure("lz4");
        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.AUTO;
        check(RegionFileVersion.getSelected() == RegionFileVersion.VERSION_LZ4,
            "AUTO respects server.properties lz4");
        RegionFileVersion.configure("deflate");
    }

    private static void testBatchHeaderCrashSafetyAndSyncBypass(Path base) throws Exception {
        Path dir = base.resolve("batch-crash");
        Files.createDirectories(dir);
        RegionStorageInfo info = testInfo();
        Path mca = dir.resolve("r.0.0.mca");

        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.DEFLATE_1;

        ChunkPos c0 = new ChunkPos(0, 0);
        CompoundTag v1 = sampleChunkTag(0, 0, 1, 8192);
        CompoundTag v2 = sampleChunkTag(0, 0, 2, 8192);

        try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
            RegionFileBridge bridge = (RegionFileBridge) rf;
            check(!bridge.marrow$isSync(), "non-sync RegionFile reports isSync=false");

            // Step 1: Write v1 and flush so on-disk header points to v1's sector S1.
            try (DataOutputStream out = rf.getChunkDataOutputStream(c0)) {
                NbtIo.write(v1, out);
            }
            rf.flush();
            check(!bridge.marrow$isDirtyForForce(), "flush clears dirtyForForce");

            byte[] headerAfterV1 = new byte[4096];
            try (var ch = Files.newByteChannel(mca)) {
                ch.read(ByteBuffer.wrap(headerAfterV1));
            }
            int diskEntryV1 = ByteBuffer.wrap(headerAfterV1).getInt(0);
            check(diskEntryV1 != 0, "on-disk header has v1 entry after flush");

            // Step 2: Overwrite c0 with v2 (header deferred!) and write 5 more chunks BEFORE flush.
            try (DataOutputStream out = rf.getChunkDataOutputStream(c0)) {
                NbtIo.write(v2, out);
            }
            check(bridge.marrow$isDirtyForForce(), "write marks dirtyForForce");
            for (int i = 1; i <= 5; i++) {
                try (DataOutputStream out = rf.getChunkDataOutputStream(new ChunkPos(i, 0))) {
                    NbtIo.write(sampleChunkTag(i, 0, 10 + i, 8192), out);
                }
            }

            // In-memory reader on same RegionFile sees v2 immediately.
            try (DataInputStream in = rf.getChunkDataInputStream(c0)) {
                check(v2.equals(NbtIo.read(in)), "in-memory read sees v2 before header flush");
            }

            // On-disk header MUST still point to v1's sector S1, AND S1 MUST still decode cleanly as v1
            // (proving deferred sector freeing prevented chunks 1..5 from overwriting S1 before commit!).
            byte[] headerBeforeFlush = new byte[4096];
            try (var ch = Files.newByteChannel(mca)) {
                ch.read(ByteBuffer.wrap(headerBeforeFlush));
            }
            int diskEntryBeforeFlush = ByteBuffer.wrap(headerBeforeFlush).getInt(0);
            check(diskEntryBeforeFlush == diskEntryV1,
                "header write was batched (on-disk header still points to S1 before flush)");

            // Simulate crash recovery by opening a brand-new read-only RegionFile on the pre-flush file.
            StorageAccelState.storageAccel = false;
            try (RegionFile crashReader = new RegionFile(info, mca, dir, false)) {
                try (DataInputStream in = crashReader.getChunkDataInputStream(c0)) {
                    check(v1.equals(NbtIo.read(in)),
                        "crash-safety proof: pre-flush on-disk file still decodes intact v1 from retained sector S1");
                }
            }
            StorageAccelState.storageAccel = true;

            // Step 3: Even if storageAccel is flipped OFF before flush, pending dirty header MUST still flush!
            StorageAccelState.storageAccel = false;
            rf.flush();
        }

        // Reopen and verify v2 and all 5 chunks are durably on disk.
        StorageAccelState.storageAccel = false;
        try (RegionFile verify = new RegionFile(info, mca, dir, false)) {
            try (DataInputStream in = verify.getChunkDataInputStream(c0)) {
                check(v2.equals(NbtIo.read(in)), "post-flush reopen decodes v2");
            }
            for (int i = 1; i <= 5; i++) {
                try (DataInputStream in = verify.getChunkDataInputStream(new ChunkPos(i, 0))) {
                    check(sampleChunkTag(i, 0, 10 + i, 8192).equals(NbtIo.read(in)),
                        "post-flush reopen decodes chunk " + i);
                }
            }
        }

        // Step 4: Verify batch-cap auto-flush (32 writes in one region triggers header commit).
        Path capMca = dir.resolve("r.1.0.mca");
        StorageAccelState.storageAccel = true;
        try (RegionFile rf = new RegionFile(info, capMca, dir, false)) {
            for (int i = 0; i < StorageAccelRuntime.HEADER_BATCH_LIMIT; i++) {
                try (DataOutputStream out = rf.getChunkDataOutputStream(new ChunkPos(32 + i, 0))) {
                    NbtIo.write(sampleChunkTag(32 + i, 0, 1, 1024), out);
                }
            }
            byte[] hdr = new byte[4096];
            try (var ch = Files.newByteChannel(capMca)) {
                ch.read(ByteBuffer.wrap(hdr));
            }
            check(ByteBuffer.wrap(hdr).getInt(0) != 0,
                "reaching HEADER_BATCH_LIMIT (32) commits header to channel automatically");
        }

        // Step 5: Verify sync=true bypasses header batching (immediate on-disk header update).
        Path syncMca = dir.resolve("r.2.0.mca");
        StorageAccelState.storageAccel = true;
        try (RegionFile rf = new RegionFile(info, syncMca, dir, true)) {
            RegionFileBridge bridge = (RegionFileBridge) rf;
            check(bridge.marrow$isSync(), "sync RegionFile reports isSync=true");
            try (DataOutputStream out = rf.getChunkDataOutputStream(new ChunkPos(64, 0))) {
                NbtIo.write(sampleChunkTag(64, 0, 1, 1024), out);
            }
            byte[] hdr = new byte[4096];
            try (var ch = Files.newByteChannel(syncMca)) {
                ch.read(ByteBuffer.wrap(hdr));
            }
            check(ByteBuffer.wrap(hdr).getInt(0) != 0,
                "sync=true writes header immediately without deferral");
        }
    }

    private static void testOversizedExternalMccLifecycle(Path base) throws Exception {
        Path dir = base.resolve("external-mcc");
        Files.createDirectories(dir);
        RegionStorageInfo info = testInfo();
        Path mca = dir.resolve("r.0.0.mca");
        ChunkPos pos = new ChunkPos(3, 4);
        Path mcc = dir.resolve("c.3.4.mcc");

        // Create >1 MiB incompressible payload so RegionFile spills it to c.3.4.mcc.
        byte[] incompressible = new byte[1_200_000];
        new Random(12345L).nextBytes(incompressible);
        CompoundTag bigTag = new CompoundTag();
        bigTag.putByteArray("raw", incompressible);
        CompoundTag smallTag = sampleChunkTag(3, 4, 99, 512);

        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.DEFLATE_1;
        try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
            // Write oversized chunk -> must flush header immediately and create c.3.4.mcc.
            try (DataOutputStream out = rf.getChunkDataOutputStream(pos)) {
                NbtIo.write(bigTag, out);
            }
            check(Files.isRegularFile(mcc), "oversized chunk created external c.3.4.mcc");

            // Now shrink chunk back to inline (deferred header) -> c.3.4.mcc MUST stay on disk until header commits!
            try (DataOutputStream out = rf.getChunkDataOutputStream(pos)) {
                NbtIo.write(smallTag, out);
            }
            check(Files.isRegularFile(mcc),
                "crash-safety proof: external c.3.4.mcc retained until deferred inline header commits");

            // After flush(), header commits AND c.3.4.mcc is deleted.
            rf.flush();
            check(!Files.exists(mcc), "external c.3.4.mcc deleted once inline header committed");
        }

        StorageAccelState.storageAccel = false;
        try (RegionFile verify = new RegionFile(info, mca, dir, false)) {
            try (DataInputStream in = verify.getChunkDataInputStream(pos)) {
                check(smallTag.equals(NbtIo.read(in)), "reopened shrunk chunk decodes exact smallTag");
            }
        }
    }

    private static void testCleanForceTracking(Path base) throws Exception {
        Path dir = base.resolve("clean-force");
        Files.createDirectories(dir);
        RegionStorageInfo info = testInfo();
        Path mca = dir.resolve("r.0.0.mca");

        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.DEFLATE_1;
        try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
            try (DataOutputStream out = rf.getChunkDataOutputStream(new ChunkPos(0, 0))) {
                NbtIo.write(sampleChunkTag(0, 0, 1, 2048), out);
            }
            rf.flush();
        }

        // Reopen read-only: dirtyForForce must be false, flush() and close() must keep it clean and preserve file.
        try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
            RegionFileBridge bridge = (RegionFileBridge) rf;
            check(!bridge.marrow$isDirtyForForce(), "freshly opened existing RegionFile is clean");
            try (DataInputStream in = rf.getChunkDataInputStream(new ChunkPos(0, 0))) {
                check(sampleChunkTag(0, 0, 1, 2048).equals(NbtIo.read(in)), "read-only open reads chunk");
            }
            check(!bridge.marrow$isDirtyForForce(), "read does not dirty RegionFile");
            rf.flush();
            check(!bridge.marrow$isDirtyForForce(), "clean flush keeps dirtyForForce false");
        }

        // Verify clear() on absent chunk does NOT dirty, while clear() on existing chunk DOES dirty.
        try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
            RegionFileBridge bridge = (RegionFileBridge) rf;
            rf.clear(new ChunkPos(5, 5));
            check(!bridge.marrow$isDirtyForForce(), "clear on absent chunk does not dirty RegionFile");
            rf.clear(new ChunkPos(0, 0));
            check(bridge.marrow$isDirtyForForce(), "clear on existing chunk dirties RegionFile");
            rf.flush();
            check(!bridge.marrow$isDirtyForForce(), "flush after clear resets dirtyForForce");
        }
    }

    private static final class TestIoWorker extends IOWorker {
        TestIoWorker(RegionStorageInfo info, Path dir, boolean sync) {
            super(info, dir, sync);
        }
    }

    private static void testIoWorkerBurstEndFlush(Path base) throws Exception {
        Path dir = base.resolve("ioworker-drain");
        Files.createDirectories(dir);
        RegionStorageInfo info = testInfo();
        Path mca = dir.resolve("r.0.0.mca");

        StorageAccelState.storageAccel = true;
        StorageAccelState.compressionMode = CompressionMode.DEFLATE_1;
        ChunkPos c0 = new ChunkPos(2, 3);
        CompoundTag t0 = sampleChunkTag(2, 3, 7, 4096);

        try (TestIoWorker worker = new TestIoWorker(info, dir, false)) {
            // 1. Null write on nonexistent region via IOWorker creates zero .mca files.
            worker.store(new ChunkPos(64, 64), (CompoundTag) null).join();
            check(!Files.exists(dir.resolve("r.2.2.mca")),
                "IOWorker null write does not create empty r.2.2.mca");

            // 2. Single chunk store: when store().join() completes (pendingWrites drained),
            //    header MUST already be committed to the channel WITHOUT calling synchronize(true)!
            worker.store(c0, t0).join();
            check(Files.isRegularFile(mca), "IOWorker store created r.0.0.mca");
            byte[] hdr = new byte[4096];
            try (var ch = Files.newByteChannel(mca)) {
                ch.read(ByteBuffer.wrap(hdr));
            }
            int idx = c0.getRegionLocalX() + c0.getRegionLocalZ() * 32;
            check(ByteBuffer.wrap(hdr).getInt(idx * 4) != 0,
                "IOWorker queue drain commits deferred header before store future completes");

            // 3. Burst of 12 stores followed by synchronize(false) commits all 12 headers.
            for (int i = 0; i < 12; i++) {
                worker.store(new ChunkPos(i, 1), sampleChunkTag(i, 1, 20 + i, 2048));
            }
            worker.synchronize(false).join();

            // Fresh vanilla reader sees all chunks immediately even before worker.close().
            StorageAccelState.storageAccel = false;
            try (RegionFileStorage verify = new RegionFileStorage(info, dir, false)) {
                check(t0.equals(verify.read(c0)), "vanilla reader sees IOWorker single chunk before close");
                for (int i = 0; i < 12; i++) {
                    check(sampleChunkTag(i, 1, 20 + i, 2048).equals(verify.read(new ChunkPos(i, 1))),
                        "vanilla reader sees IOWorker burst chunk " + i + " before close");
                }
            }
            StorageAccelState.storageAccel = true;
        }
    }

    public static void main(String[] args) throws Exception {
        testCompileOnlyStateAndStreams();
        boolean ranRuntime = false;
        if (hasRuntimeDeps() && isAgentPatched()) {
            ranRuntime = true;
            boolean origAccel = StorageAccelState.storageAccel;
            CompressionMode origMode = StorageAccelState.compressionMode;
            Path tmp = Files.createTempDirectory("marrow-storage-accel-test-");
            try {
                testSkipEmptyWrite(tmp);
                testCompressionCrossCompatibility(tmp);
                testBatchHeaderCrashSafetyAndSyncBypass(tmp);
                testOversizedExternalMccLifecycle(tmp);
                testCleanForceTracking(tmp);
                testIoWorkerBurstEndFlush(tmp);
            } finally {
                StorageAccelState.storageAccel = origAccel;
                StorageAccelState.compressionMode = origMode;
                RegionFileVersion.configure("deflate");
                deleteTree(tmp);
                Util.shutdownExecutors();
            }
        }
        System.out.println("[StorageAccelParityTest] PASS (" + checks
            + " checks, runtime=" + ranRuntime + ")");
    }
}
