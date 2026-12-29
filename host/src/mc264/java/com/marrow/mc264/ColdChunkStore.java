package com.marrow.mc264;

import com.marrow.hostcore.Mc264WorldgenAccelHooks.ColdChunkBridge;
import com.marrow.hostcore.Mc264WorldgenAccelHooks.ColdContainerBridge;
import com.marrow.hostcore.Mc264WorldgenAccelHooks.ColdLevelBridge;
import com.marrow.hostcore.Mc264WorldgenAccelHooks.SectionBridge;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/** Spills section arrays on the owning thread. Readers share a single fault per handle. */
public final class ColdChunkStore {
    private static final Object UNLOADED = new Object();
    private static final Map<Level, ColdSectionCodec.DimStrategies> LEVEL_STRATEGIES =
        new WeakHashMap<>();

    private record ColdSpillHandle(
        ColdSectionCodec.DimStrategies dim, MmapColdArena.SlabSlice slice,
        long digest, int rawLen, byte compressedFlag, byte sectionCount, long nonAirMask, long nonFluidMask
    ) {}

    private ColdChunkStore() {}

    /** Returns {@code true} when {@code chunk} currently has its sections spilled to mmap. */
    static boolean isSpilled(ChunkAccess chunk) {
        return chunk instanceof ColdChunkBridge cb && cb.marrow$getColdSpill() instanceof ColdSpillHandle;
    }

    /**
     * Spills all {@link LevelChunkSection}s of {@code chunk} into {@link MmapColdArena} and sets
     * {@code chunk.sections = null}.
     *
     * <p>Owning-thread-only precondition: must only be called on the server thread (for
     * {@code ServerLevel}) or render thread (for {@code ClientLevel}).
     */
    static boolean spillChunk(LevelChunk chunk, boolean isServer) {
        if (!WorldgenAccelState.isColdSpillEnabled() || chunk == null || chunk.getClass() != LevelChunk.class
                || !(chunk instanceof ColdLevelBridge)
                || !(chunk instanceof ColdChunkBridge cb) || chunk.isEmpty()) {
            return false;
        }
        if (cb.marrow$getColdSpill() != null) {
            return false;
        }
        LevelChunkSection[] sections = (LevelChunkSection[]) cb.marrow$getSectionsRaw();
        if (sections == null || sections.length == 0 || sections.length > 64) {
            return false;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return false;
        }
        ColdSectionCodec.DimStrategies dim = resolveDimStrategies(level, sections[0]);
        if (dim == null) {
            return false;
        }
        ColdSectionCodec.EncodedChunk encoded = ColdSectionCodec.encode(sections, dim);
        if (encoded == null) {
            return false;
        }
        MmapColdArena.SlabSlice slice = MmapColdArena.INSTANCE.write(encoded.payload(), encoded.storedLen(), isServer);
        if (slice == null) {
            return false;
        }
        ColdSpillHandle handle = new ColdSpillHandle(
            dim,
            slice,
            encoded.digest(),
            encoded.rawLen(),
            encoded.compressedFlag(),
            encoded.sectionCount(),
            encoded.nonAirMask(),
            encoded.nonFluidMask()
        );
        // Publish the handle before clearing sections. Fault-in uses the reverse order.
        cb.marrow$setColdSpill(handle);
        cb.marrow$setSectionsRaw(null);

        if (WorldgenAccelState.STATS) {
            WorldgenAccelState.coldChunksSpilled.increment();
            if (isServer) {
                WorldgenAccelState.coldSrvSpilled.increment();
            } else {
                WorldgenAccelState.coldCliSpilled.increment();
            }
            WorldgenAccelState.coldSpillRawBytes.add(encoded.rawLen());
            WorldgenAccelState.coldSpillStoredBytes.add(encoded.storedLen());
        }
        return true;
    }

    /** Both level unload tails run after the server has taken any required save snapshot. */
    public static void onUnload(LevelChunk chunk) {
        if (chunk instanceof ColdChunkBridge cb && cb.marrow$getColdSpill() instanceof ColdSpillHandle handle) {
            synchronized (handle) {
                if (cb.marrow$getColdSpill() != handle) return;
                cb.marrow$setColdSpill(UNLOADED);
                handle.slice.release();
            }
        }
    }

    /**
     * Linearizable transparent fault-in invoked whenever code accesses {@code ChunkAccess.sections}
     * on a spilled chunk. Safe to call concurrently from any thread.
     */
    public static LevelChunkSection[] faultIn(ChunkAccess chunk) {
        return sections(chunk, false);
    }

    private static LevelChunkSection[] sections(ChunkAccess chunk, boolean snapshot) {
        ColdChunkBridge cb = (ColdChunkBridge) chunk;
        int missing = 0;
        while (true) {
            LevelChunkSection[] sections = (LevelChunkSection[]) cb.marrow$getSectionsRaw();
            if (sections != null) return sections;
            Object current = cb.marrow$getColdSpill();
            if (current == UNLOADED) throw new IllegalStateException("Read after cold chunk unload");
            if (!(current instanceof ColdSpillHandle handle)) {
                // A fault can publish sections and clear the handle between our two reads.
                if (++missing > 16) throw new IllegalStateException("Missing chunk sections and spill handle");
                Thread.onSpinWait();
                continue;
            }
            missing = 0;
            synchronized (handle) {
                sections = (LevelChunkSection[]) cb.marrow$getSectionsRaw();
                if (sections != null) return sections;
                // A completed fault and a new spill may have replaced this handle.
                if (cb.marrow$getColdSpill() != handle) continue;
                long start = WorldgenAccelState.STATS ? System.nanoTime() : 0L;
                sections = ColdSectionCodec.decode(handle.slice, handle.digest, handle.rawLen,
                    handle.compressedFlag, handle.dim);
                if (snapshot) {
                    if (WorldgenAccelState.STATS) WorldgenAccelState.coldSaveSnapshots.increment();
                    return sections;
                }
                cb.marrow$setSectionsRaw(sections);
                cb.marrow$setColdSpill(null);
                handle.slice.release();
                if (WorldgenAccelState.STATS) {
                    WorldgenAccelState.coldFaultIns.increment();
                    WorldgenAccelState.coldFaultInTotalNs.add(System.nanoTime() - start);
                }
            }
            // The scheduler may itself be prefetching. Never enter it under a handle lock.
            if (chunk instanceof LevelChunk lc && WorldgenAccelState.isColdSpillEnabled()) {
                Level level = lc.getLevel();
                if (level instanceof ServerLevel server) {
                    DormantChunkCompression.onServerChunkReenqueue(server, lc.getPos());
                } else if (level != null) {
                    DormantChunkCompression.onClientChunkReenqueue(level, lc.getPos());
                }
            }
            return sections;
        }
    }

    /** Prefetches a spilled chunk back into RAM before the player reaches active range. */
    static boolean prefetch(LevelChunk chunk) {
        if (chunk == null || !(chunk instanceof ColdChunkBridge cb)) {
            return false;
        }
        if (!(cb.marrow$getColdSpill() instanceof ColdSpillHandle)) {
            return false;
        }
        faultIn(chunk);
        if (WorldgenAccelState.STATS) {
            WorldgenAccelState.coldPrefetches.increment();
        }
        return true;
    }

    /**
     * Zero-retention snapshot hook for {@code SerializableChunkData.copyOf(ServerLevel, ChunkAccess)}.
     *
     * <p>When {@code chunk} is currently spilled in {@link MmapColdArena}, decodes an ephemeral
     * {@code LevelChunkSection[]} for serialization without mutating {@code chunk.sections} or
     * releasing its {@link ColdSpillHandle}. Keeps auto-save and shutdown saves from permanently
     * faulting thousands of cold Ring 2 chunks back into Old Gen heap.
     */
    public static LevelChunkSection[] sectionsSnapshotForSave(ChunkAccess chunk) {
        // Keep virtual dispatch for proto chunks and wrappers that delegate getSections().
        return chunk instanceof LevelChunk && chunk instanceof ColdChunkBridge
            ? sections(chunk, true) : chunk.getSections();
    }

    /** Zero-fault fast path for {@code ChunkAccess.getHighestFilledSectionIndex()}. */
    public static int highestFilledSectionIndex(ChunkAccess chunk) {
        ColdChunkBridge cb = (ColdChunkBridge) chunk;
        Object hObj = cb.marrow$getColdSpill();
        if (hObj instanceof ColdSpillHandle handle) {
            if (WorldgenAccelState.STATS) {
                WorldgenAccelState.coldZeroFaultFastHits.increment();
            }
            long mask = handle.nonAirMask;
            return mask == 0L ? -1 : 63 - Long.numberOfLeadingZeros(mask);
        }
        LevelChunkSection[] secs = faultIn(chunk);
        for (int i = secs.length - 1; i >= 0; i--) {
            if (!secs[i].hasOnlyAir()) {
                return i;
            }
        }
        return -1;
    }

    /** Zero-fault fast path for {@code ChunkAccess.isYSpaceEmpty(int, int)}. */
    public static boolean isYSpaceEmpty(ChunkAccess chunk, int minY, int maxY) {
        ColdChunkBridge cb = (ColdChunkBridge) chunk;
        Object hObj = cb.marrow$getColdSpill();
        if (hObj instanceof ColdSpillHandle handle) {
            if (WorldgenAccelState.STATS) {
                WorldgenAccelState.coldZeroFaultFastHits.increment();
            }
            int clampedMin = Math.max(minY, chunk.getMinY());
            int clampedMax = Math.min(maxY, chunk.getMaxY());
            if (clampedMin > clampedMax) {
                return true;
            }
            int secCount = handle.sectionCount;
            long mask = handle.nonAirMask;
            for (int y = clampedMin; y <= clampedMax; y += 16) {
                int idx = chunk.getSectionIndex(y);
                if (idx >= 0 && idx < secCount && (mask & (1L << idx)) != 0L) {
                    return false;
                }
            }
            return true;
        }
        LevelChunkSection[] secs = faultIn(chunk);
        int clampedMin = Math.max(minY, chunk.getMinY());
        int clampedMax = Math.min(maxY, chunk.getMaxY());
        for (int y = clampedMin; y <= clampedMax; y += 16) {
            if (!secs[chunk.getSectionIndex(y)].hasOnlyAir()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Fast path for {@code LevelChunk.getBlockState(BlockPos)} when {@code sections == null}.
     * Answers all-air sections directly from {@code nonAirMask} with zero fault-in.
     */
    public static BlockState getBlockState(LevelChunk chunk, BlockPos pos) {
        int y = pos.getY();
        int secIdx = chunk.getSectionIndex(y);
        ColdChunkBridge cb = (ColdChunkBridge) chunk;
        Object hObj = cb.marrow$getColdSpill();
        if (hObj instanceof ColdSpillHandle handle) {
            if (secIdx < 0 || secIdx >= handle.sectionCount || (handle.nonAirMask & (1L << secIdx)) == 0L) {
                if (WorldgenAccelState.STATS) {
                    WorldgenAccelState.coldZeroFaultFastHits.increment();
                }
                return Blocks.AIR.defaultBlockState();
            }
        }
        LevelChunkSection[] secs = faultIn(chunk);
        if (secIdx >= 0 && secIdx < secs.length) {
            LevelChunkSection sec = secs[secIdx];
            if (!sec.hasOnlyAir()) {
                return sec.getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
            }
        }
        return Blocks.AIR.defaultBlockState();
    }

    /**
     * Fast path for {@code LevelChunk.getFluidState(int, int, int)} when {@code sections == null}.
     * Answers non-fluid sections directly from {@code nonFluidMask} with zero fault-in.
     */
    public static FluidState getFluidState(LevelChunk chunk, int x, int y, int z) {
        int secIdx = chunk.getSectionIndex(y);
        ColdChunkBridge cb = (ColdChunkBridge) chunk;
        Object hObj = cb.marrow$getColdSpill();
        if (hObj instanceof ColdSpillHandle handle) {
            if (secIdx < 0 || secIdx >= handle.sectionCount || (handle.nonFluidMask & (1L << secIdx)) == 0L) {
                if (WorldgenAccelState.STATS) {
                    WorldgenAccelState.coldZeroFaultFastHits.increment();
                }
                return Fluids.EMPTY.defaultFluidState();
            }
        }
        LevelChunkSection[] secs = faultIn(chunk);
        if (secIdx >= 0 && secIdx < secs.length) {
            LevelChunkSection sec = secs[secIdx];
            if (!sec.hasOnlyAir()) {
                return sec.getFluidState(x & 15, y & 15, z & 15);
            }
        }
        return Fluids.EMPTY.defaultFluidState();
    }

    @SuppressWarnings("unchecked")
    private static ColdSectionCodec.DimStrategies resolveDimStrategies(Level level, LevelChunkSection sample) {
        synchronized (LEVEL_STRATEGIES) {
            ColdSectionCodec.DimStrategies cached = LEVEL_STRATEGIES.get(level);
            if (cached != null) {
                return cached;
            }
        }
        if (!(sample instanceof SectionBridge sb)
                || !(sample.getStates() instanceof ColdContainerBridge spb)
                || !(sample.getBiomes() instanceof ColdContainerBridge bpb)) {
            return null;
        }
        Object[] fd = new Object[4];
        Strategy<BlockState> blockStrategy;
        Strategy<Holder<Biome>> biomeStrategy;
        var states = sample.getStates();
        if (!(sample.getBiomes() instanceof net.minecraft.world.level.chunk.PalettedContainer<?> biomes)) return null;
        states.acquire();
        try {
            spb.marrow$readFullData(fd);
            blockStrategy = (Strategy<BlockState>) fd[0];
        } finally {
            states.release();
        }
        biomes.acquire();
        try {
            bpb.marrow$readFullData(fd);
            biomeStrategy = (Strategy<Holder<Biome>>) fd[0];
        } finally {
            biomes.release();
        }
        if (blockStrategy == null || biomeStrategy == null) {
            return null;
        }
        // Build tiny standalone dummy containers/section so DimStrategies retains zero live chunk objects.
        Configuration bCfg = (Configuration) spb.marrow$configForBits(blockStrategy, 0);
        Configuration bioCfg = (Configuration) bpb.marrow$configForBits(biomeStrategy, 0);
        if (bCfg == null || bioCfg == null) {
            return null;
        }
        Object airState = blockStrategy.globalMap().byIdOrThrow(0);
        Object firstBiome = biomeStrategy.globalMap().byIdOrThrow(0);
        ColdContainerBridge containerFactory = (ColdContainerBridge) spb.marrow$createContainer(
            blockStrategy,
            bCfg,
            WorldgenAccelRuntime.zeroBitStorage(blockStrategy.entryCount()),
            SingleValuePalette.create(0, List.of(airState))
        );
        Object dummyBiomes = bpb.marrow$createContainer(
            biomeStrategy,
            bioCfg,
            WorldgenAccelRuntime.zeroBitStorage(biomeStrategy.entryCount()),
            SingleValuePalette.create(0, List.of(firstBiome))
        );
        SectionBridge sectionFactory = (SectionBridge) sb.marrow$createSection(
            containerFactory, dummyBiomes, (short) 0, (short) 0, (short) 0, (short) 0
        );
        ColdSectionCodec.DimStrategies created = new ColdSectionCodec.DimStrategies(
            blockStrategy, biomeStrategy, containerFactory, sectionFactory
        );
        synchronized (LEVEL_STRATEGIES) {
            ColdSectionCodec.DimStrategies existing = LEVEL_STRATEGIES.putIfAbsent(level, created);
            return existing != null ? existing : created;
        }
    }
}
