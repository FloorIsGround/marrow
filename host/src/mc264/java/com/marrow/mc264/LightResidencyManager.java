package com.marrow.mc264;

import com.marrow.hostcore.Mc264LightAccelHooks.LightEngineBridge;
import com.marrow.hostcore.Mc264LightAccelHooks.LightStateHolder;
import com.marrow.hostcore.Mc264LightAccelHooks.LightStorageBridge;
import com.marrow.mc264.LightAccelRuntime.CowBuckets;
import com.marrow.mc264.LightAccelState.Residency;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Arrays;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Incremental work on the updating map's owner thread. Keep the nearest 12 chunks hot,
 * compress beyond that, and spill settled layers beyond the configured outer radius.
 * A partial sweep retains keys only and looks up current values when it resumes.
 */
final class LightResidencyManager {
    private final LongArrayList pending = new LongArrayList();
    private final LongOpenHashSet columns = new LongOpenHashSet();
    private final DataLayer[] sections = new DataLayer[32];
    private MmapLightStore store;
    private int bucket;
    private int cursor;
    // A bucket can span several ticks, including a publication before its final trim.
    private boolean bucketEvicted;
    private volatile boolean closed;
    private long[] lastCenters;
    private boolean serverSide;

    static void onClientTick(LevelLightEngine engine, ChunkPos camera) {
        sweep(engine, new long[] {camera.pack()}, 750_000L, null);
    }

    static void onServerTick(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) {
            ThreadedLevelLightEngine engine = level.getChunkSource().getLightEngine();
            if (!(engine instanceof LightStateHolder holder) || level.players().isEmpty()) continue;
            var state = LightAccelRuntime.getOrCreateState(engine);
            if (state.closed || state.sweepPending) continue;
            long[] players = new long[level.players().size()];
            for (int i = 0; i < players.length; i++) players[i] = level.players().get(i).chunkPosition().pack();
            if (settled(engine, LightLayer.SKY, players) && settled(engine, LightLayer.BLOCK, players)) continue;
            submit(holder, state, players, () -> sweep(engine, players, 1_500_000L, state));
            engine.tryScheduleUpdate();
        }
    }

    // Read only the volatile completion marker here. Map iteration belongs to the light executor.
    private static boolean settled(LevelLightEngine engine, LightLayer layer, long[] centers) {
        LightStorageBridge storage = storageOf(engine, layer);
        if (storage == null) return true;
        CowBuckets cow = LightAccelRuntime.cowOf((DataLayerStorageMap<?>) storage.marrow$updatingSectionData());
        return cow == null || cow.settled(centers);
    }

    static void submit(LightStateHolder holder, LightAccelRuntime.ThreadedState state, long[] players, Runnable work) {
        state.sweepPending = true;
        try {
            holder.marrow$addPostUpdateTask(ChunkPos.getX(players[0]), ChunkPos.getZ(players[0]), () -> {
                try {
                    if (!state.closed) work.run();
                } finally {
                    state.sweepPending = false;
                }
            });
        } catch (RuntimeException | Error failure) {
            state.sweepPending = false;
            throw failure;
        }
    }

    private static void sweep(LevelLightEngine engine, long[] centers, long budget, LightAccelRuntime.ThreadedState state) {
        if (!LightAccelState.isResidencyEnabled()) return;
        sweepLayer(engine, LightLayer.SKY, centers, budget / 2, state);
        sweepLayer(engine, LightLayer.BLOCK, centers, budget / 2, state);
    }

    private static LightStorageBridge storageOf(LevelLightEngine engine, LightLayer layer) {
        return engine.getLayerListener(layer) instanceof LightEngineBridge bridge
            && bridge.marrow$storage() instanceof LightStorageBridge storage ? storage : null;
    }

    static void closeEngine(LevelLightEngine engine) {
        closeLayer(engine, LightLayer.SKY);
        closeLayer(engine, LightLayer.BLOCK);
    }

    private static void closeLayer(LevelLightEngine engine, LightLayer layer) {
        LightStorageBridge storage = storageOf(engine, layer);
        if (storage == null) return;
        CowBuckets cow = LightAccelRuntime.cowOf((DataLayerStorageMap<?>) storage.marrow$updatingSectionData());
        if (cow != null) cow.closeResidency();
    }

    private static void sweepLayer(LevelLightEngine engine, LightLayer layer, long[] centers, long budget,
            LightAccelRuntime.ThreadedState state) {
        LightStorageBridge storage = storageOf(engine, layer);
        if (storage == null) return;
        DataLayerStorageMap<?> updating = (DataLayerStorageMap<?>) storage.marrow$updatingSectionData();
        CowBuckets cow = LightAccelRuntime.cowOf(updating);
        if (cow == null || cow.settled(centers) || !((LongSet) storage.marrow$changedSections()).isEmpty()) return;
        LightResidencyManager sweep = cow.residency();
        if (sweep == null) return;
        synchronized (sweep) {
            sweep.serverSide = state != null;
            if (!sweep.advance(cow, centers, engine.getMinLightSection(), engine.getLightSectionCount(),
                    System.nanoTime() + budget)) return;
            updating.clearCache();
            // Client close takes the sweep lock. Threaded close marks state first, then
            // releases the state lock before waiting for either layer's sweep.
            if (state == null) {
                storage.marrow$publishVisibleSnapshot();
            } else {
                synchronized (state) {
                    if (!state.closed) storage.marrow$publishVisibleSnapshot();
                }
            }
        }
    }

    synchronized void close() {
        closed = true;
        if (store != null) {
            store.close();
            store = null;
        }
        pending.clear();
        columns.clear();
    }

    synchronized boolean advance(CowBuckets cow, long[] centers, int minY, int count, long deadline) {
        if (closed || !LightAccelState.isResidencyEnabled() || centers.length == 0) return false;
        if (!Arrays.equals(lastCenters, centers)) {
            lastCenters = centers.clone();
            cow.invalidateResidency();
        }
        Residency mode = LightAccelState.RESIDENCY;
        boolean pack = mode == Residency.MMAP_COL && ColdColumnBlob.fits(minY, count);
        boolean spill = mode == Residency.MMAP || mode == Residency.MMAP_COL;
        boolean changed = false;
        for (int pass = 0; pass < 2; pass++) {
            var map = cow.buckets[bucket];
            if (pending.isEmpty() && map != null) {
                var keys = map.keySet().iterator();
                while (keys.hasNext()) {
                    long key = keys.nextLong();
                    if (!pack || columns.add(CowBuckets.column(key))) pending.add(key);
                }
                columns.clear();
            }
            while (cursor < pending.size()) {
                long key = pending.getLong(cursor++);
                int distance = distance(key, centers);
                if (distance > LightAccelState.HOT_RADIUS) {
                    boolean far = spill && distance > LightAccelState.RING2_RADIUS;
                    if (far && store == null) store = new MmapLightStore(MmapColdArena.INSTANCE, serverSide);
                    if (pack) {
                        changed |= processColumn(cow, CowBuckets.column(key), minY, count, far);
                    } else {
                        changed |= processSection(cow, key, mode != Residency.UNIFORM, far);
                    }
                }
                if (System.nanoTime() - deadline >= 0 || !LightAccelState.isResidencyEnabled()) return changed;
            }
            if (pack) changed |= cow.trimBucket(bucket, bucketEvicted);
            cow.finishBucket(lastCenters, changed || bucketEvicted);
            bucketEvicted = false;
            pending.clear();
            cursor = 0;
            bucket = (bucket + 1) & CowBuckets.MASK;
        }
        return changed;
    }

    private boolean processColumn(CowBuckets cow, long column, int minY, int count, boolean far) {
        boolean changed = false;
        for (int i = 0; i < count; i++) {
            changed |= processSection(cow, CowBuckets.section(column, minY + i), true, false);
        }
        if (changed || !far) return changed;
        // Only evict a settled column. Incompressible layers can exceed the directory's 64 KiB.
        try {
            if (cow.evictColumn(column, minY, count, store, sections)) {
                bucketEvicted = true;
                return true;
            }
        } finally {
            Arrays.fill(sections, null);
        }
        for (int i = 0; i < count; i++) {
            changed |= processSection(cow, CowBuckets.section(column, minY + i), false, true);
        }
        return changed;
    }

    private boolean processSection(CowBuckets cow, long key, boolean compress, boolean far) {
        var map = cow.buckets[CowBuckets.bucketOf(key)];
        DataLayer current = map == null ? null : map.get(key);
        if (current == null) return false;
        DataLayer next = cow.layers().compact(current, compress);
        if (far && next == current) next = CompactDataLayers.spill(current, store);
        if (next == current) return false;
        cow.put(key, next);
        return true;
    }

    private static int distance(long key, long[] centers) {
        int x = SectionPos.x(key);
        int z = SectionPos.z(key);
        int nearest = Integer.MAX_VALUE;
        for (long center : centers) {
            nearest = Math.min(nearest, Math.max(Math.abs(x - ChunkPos.getX(center)), Math.abs(z - ChunkPos.getZ(center))));
            if (nearest <= LightAccelState.HOT_RADIUS) break;
        }
        return nearest;
    }
}
