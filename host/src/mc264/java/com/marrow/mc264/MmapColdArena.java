package com.marrow.mc264;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Append-only mappings. The active slab and each outstanding record own one reference. */
final class MmapColdArena {
    static final int SLAB_SIZE = 32 * 1024 * 1024;
    static final int MAX_RECORD_BYTES = 4 * 1024 * 1024;
    private static final Cleaner CLEANER = Cleaner.create();
    static final MmapColdArena INSTANCE = new MmapColdArena();

    private static final class MappedSlab {
        final Arena arena;
        final MemorySegment segment;
        final AtomicInteger references = new AtomicInteger(1);
        int writePos;

        MappedSlab(Arena arena, MemorySegment segment) {
            this.arena = arena;
            this.segment = segment;
        }

        void release() {
            if (references.decrementAndGet() == 0) {
                arena.close();
                INSTANCE.liveSlabs.decrement();
            }
        }
    }

    static final class SlabSlice {
        final int length;
        private final int offset;
        private final SlabReleaser release;
        private final Cleaner.Cleanable cleanable;

        SlabSlice(MappedSlab slab, int offset, int length) {
            this.length = length;
            this.offset = offset;
            release = new SlabReleaser(slab, length);
            cleanable = CLEANER.register(this, release);
        }

        void readInto(byte[] dst) {
            try {
                synchronized (release) {
                    if (release.released) throw new IllegalStateException("Released cold record");
                    MemorySegment.copy(release.slab.segment, ValueLayout.JAVA_BYTE, offset, dst, 0, length);
                }
            } finally {
                Reference.reachabilityFence(this);
            }
        }

        void release() {
            cleanable.clean();
        }
    }

    /** The cleaning action must never retain the slice, its handle or its chunk. */
    private static final class SlabReleaser implements Runnable {
        final MappedSlab slab;
        final int length;
        boolean released;

        SlabReleaser(MappedSlab slab, int length) {
            this.slab = slab;
            this.length = length;
        }

        @Override
        public synchronized void run() {
            if (released) return;
            released = true;
            INSTANCE.liveBytes.add(-length);
            slab.release();
        }
    }

    private MappedSlab active;
    private boolean failed;
    final LongAdder liveSlabs = new LongAdder();
    final LongAdder unloadCalls = new LongAdder();
    final LongAdder liveBytes = new LongAdder();

    private MmapColdArena() {}

    synchronized SlabSlice write(byte[] src, int len) {
        if (failed || src == null || len <= 0 || len > src.length || len > MAX_RECORD_BYTES) return null;
        if (active == null || len > SLAB_SIZE - active.writePos) {
            seal();
            try {
                active = openSlab();
                liveSlabs.increment();
            } catch (IOException | RuntimeException e) {
                failed = true;
                System.err.println("[marrow-cold-spill] Cannot map spill file: " + e);
                return null;
            }
        }
        int offset = active.writePos;
        MemorySegment.copy(src, 0, active.segment, ValueLayout.JAVA_BYTE, offset, len);
        active.writePos += len;
        active.references.incrementAndGet();
        liveBytes.add(len);
        return new SlabSlice(active, offset, len);
    }

    /** Drop the writer reference only after the optional page eviction advice completes. */
    synchronized void seal() {
        MappedSlab slab = active;
        if (slab == null) return;
        active = null;
        try {
            if (WorldgenAccelState.COLD_SPILL_UNLOAD && slab.references.get() > 1) {
                slab.segment.unload();
                unloadCalls.increment();
            }
        } catch (RuntimeException e) {
            System.err.println("[marrow-cold-spill] Cannot unload sealed slab: " + e);
        } finally {
            slab.release();
        }
    }

    private static MappedSlab openSlab() throws IOException {
        String dir = System.getProperty("marrow.accel.worldgen.cold_spill.dir", "").trim();
        Path base = dir.isEmpty() ? Path.of(System.getProperty("java.io.tmpdir")) : Path.of(dir);
        Files.createDirectories(base);
        boolean posix = Files.getFileAttributeView(base, PosixFileAttributeView.class) != null;
        Path path = Files.createTempFile(base, "marrow-cold-", ".mmap");
        Arena arena = Arena.ofShared();
        // The mapping outlives the channel. Close it immediately to bound descriptor use.
        try (FileChannel channel = posix
                ? FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE,
                    StandardOpenOption.DELETE_ON_CLOSE)) {
            if (posix) Files.delete(path);
            return new MappedSlab(arena, channel.map(FileChannel.MapMode.READ_WRITE, 0, SLAB_SIZE, arena));
        } catch (IOException | RuntimeException | Error failure) {
            arena.close();
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
}
