package com.marrow.mc264;

import com.marrow.hostcore.Mc264WorldgenAccelHooks.PackBridge;
import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Budgeted dormant-chunk {@link SimpleBitStorage} compressor for server and client worlds.
 *
 * <p>Opt-in via {@code -Dmarrow.accel.worldgen.compress_dormant=true} (with worldgen acceleration
 * active). Compresses non-uniform block-state {@code PalettedContainer} arrays in chunks that have
 * settled outside active simulation / camera range:
 * <ul>
 *   <li>Server: chunks outside {@code simulationDistance} ({@code !level.shouldTickBlocksAt(key)},
 *       i.e. neither block-ticking nor entity-ticking) after a {@value #SERVER_GRACE_TICKS}-tick
 *       grace period so initial lighting, network send, and chunk-mirror ingest run uncompressed.</li>
 *   <li>Client: chunks beyond {@value #CLIENT_ACTIVE_RADIUS} chunks (Chebyshev) from the camera
 *       after a {@value #CLIENT_GRACE_TICKS}-tick grace period so initial arrival visibility and
 *       section meshing complete uncompressed.</li>
 * </ul>
 * Stores only primitive chunk coordinates and target ticks (no strong {@code LevelChunk}
 * references) and caps work per tick to keep MSPT and frame pacing flat.
 */
final class DormantChunkCompression {

    static final long SERVER_GRACE_TICKS = 80L;
    static final long CLIENT_GRACE_TICKS = 60L;
    static final long CLIENT_RECHECK_TICKS = CLIENT_GRACE_TICKS;
    static final int CLIENT_ACTIVE_RADIUS = 12;
    static final int MAX_CHUNKS_PER_TICK = 128;
    static final long SERVER_BUDGET_NS = 1_500_000L;
    static final long CLIENT_BUDGET_NS = 750_000L;
    private static final int INITIAL_RING_CAP = 256;
    private static final int MAX_RING_CAP = 65_536;

    private static final ThreadLocal<Object[]> TL_SNAP =
        ThreadLocal.withInitial(() -> new Object[2]);

    // Server-thread-only state.
    private static final WeakHashMap<ServerLevel, PendingRing> SERVER_RINGS = new WeakHashMap<>();
    private static long serverTick;

    // Client-render-thread-only state (typed as Level so this class has zero client-only references).
    private static WeakReference<Level> activeClientLevel = new WeakReference<>(null);
    private static final PendingRing CLIENT_RING = new PendingRing();
    private static long clientTick;

    private DormantChunkCompression() {}

    /** Primitive circular FIFO of (chunkPosLong, eligibleTick) pairs with bounded capacity. */
    static final class PendingRing {
        private long[] keys = new long[INITIAL_RING_CAP];
        private long[] ticks = new long[INITIAL_RING_CAP];
        private int head;
        private int tail;
        private int size;

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        void clear() {
            head = 0;
            tail = 0;
            size = 0;
            if (keys.length > INITIAL_RING_CAP * 4) {
                keys = new long[INITIAL_RING_CAP];
                ticks = new long[INITIAL_RING_CAP];
            }
        }

        void enqueue(long chunkKey, long eligibleTick) {
            if (size == keys.length) {
                if (keys.length < MAX_RING_CAP) {
                    grow();
                } else {
                    // Drop oldest entry when saturated to bound memory strictly.
                    head = (head + 1) & (keys.length - 1);
                    size--;
                }
            }
            keys[tail] = chunkKey;
            ticks[tail] = eligibleTick;
            tail = (tail + 1) & (keys.length - 1);
            size++;
        }

        long peekTick() {
            return ticks[head];
        }

        long pollKey() {
            long k = keys[head];
            head = (head + 1) & (keys.length - 1);
            size--;
            return k;
        }

        private void grow() {
            int oldCap = keys.length;
            int newCap = Math.min(oldCap << 1, MAX_RING_CAP);
            long[] nk = new long[newCap];
            long[] nt = new long[newCap];
            int first = oldCap - head;
            System.arraycopy(keys, head, nk, 0, first);
            System.arraycopy(keys, 0, nk, first, head);
            System.arraycopy(ticks, head, nt, 0, first);
            System.arraycopy(ticks, 0, nt, first, head);
            keys = nk;
            ticks = nt;
            head = 0;
            tail = size;
        }
    }

    static synchronized void onServerChunkLoaded(ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null || !WorldgenAccelState.isCompressDormantEnabled()) {
            return;
        }
        PendingRing ring = SERVER_RINGS.computeIfAbsent(level, ignored -> new PendingRing());
        ring.enqueue(pos.pack(), serverTick + SERVER_GRACE_TICKS);
    }

    static synchronized void onServerTick(MinecraftServer srv) {
        if (srv == null || !WorldgenAccelState.isCompressDormantEnabled()) {
            if (!SERVER_RINGS.isEmpty()) {
                SERVER_RINGS.clear();
            }
            return;
        }
        serverTick++;
        if (SERVER_RINGS.isEmpty()) {
            return;
        }
        long deadline = System.nanoTime() + SERVER_BUDGET_NS;
        int processed = 0;
        Iterator<Map.Entry<ServerLevel, PendingRing>> it = SERVER_RINGS.entrySet().iterator();
        while (it.hasNext() && processed < MAX_CHUNKS_PER_TICK) {
            Map.Entry<ServerLevel, PendingRing> entry = it.next();
            ServerLevel level = entry.getKey();
            PendingRing ring = entry.getValue();
            if (level == null || level.getServer() != srv) {
                it.remove();
                continue;
            }
            ServerChunkCache src = level.getChunkSource();
            if (src == null) {
                continue;
            }
            int inspected = 0;
            int maxInspect = Math.min(ring.size(), MAX_CHUNKS_PER_TICK * 8);
            while (!ring.isEmpty() && ring.peekTick() <= serverTick
                    && processed < MAX_CHUNKS_PER_TICK && inspected < maxInspect) {
                long key = ring.pollKey();
                inspected++;
                int cx = ChunkPos.getX(key);
                int cz = ChunkPos.getZ(key);
                LevelChunk chunk = src.getChunkNow(cx, cz);
                if (chunk == null || chunk.isEmpty()) {
                    continue;
                }
                if (level.shouldTickBlocksAt(key)) {
                    // Inside simulationDistance: keep uncompressed and recheck once player moves away.
                    ring.enqueue(key, serverTick + SERVER_GRACE_TICKS);
                    continue;
                }
                int n = compressChunkSections(chunk);
                if (n > 0) {
                    if (WorldgenAccelState.STATS) {
                        WorldgenAccelState.dormantSrvComp.add(n);
                    }
                    processed++;
                    if (System.nanoTime() >= deadline) {
                        return;
                    }
                }
            }
        }
    }

    static void onClientChunkLoaded(Level level, ChunkPos pos) {
        if (level == null || pos == null || !WorldgenAccelState.isCompressDormantEnabled()) {
            return;
        }
        if (activeClientLevel.get() != level) {
            activeClientLevel = new WeakReference<>(level);
            CLIENT_RING.clear();
        }
        CLIENT_RING.enqueue(pos.pack(), clientTick + CLIENT_GRACE_TICKS);
    }

    static void onClientTick(Level level, int camCx, int camCz, boolean hasCam) {
        if (level == null || !WorldgenAccelState.isCompressDormantEnabled()) {
            if (!CLIENT_RING.isEmpty()) {
                CLIENT_RING.clear();
                activeClientLevel = new WeakReference<>(null);
            }
            return;
        }
        clientTick++;
        if (activeClientLevel.get() != level) {
            activeClientLevel = new WeakReference<>(level);
            CLIENT_RING.clear();
            return;
        }
        if (CLIENT_RING.isEmpty()) {
            return;
        }
        ChunkSource src = level.getChunkSource();
        if (src == null) {
            return;
        }

        long deadline = System.nanoTime() + CLIENT_BUDGET_NS;
        int processed = 0;
        int inspected = 0;
        int maxInspect = Math.min(CLIENT_RING.size(), MAX_CHUNKS_PER_TICK * 8);
        while (!CLIENT_RING.isEmpty() && CLIENT_RING.peekTick() <= clientTick
                && processed < MAX_CHUNKS_PER_TICK && inspected < maxInspect) {
            long key = CLIENT_RING.pollKey();
            inspected++;
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            LevelChunk chunk = src.getChunkNow(cx, cz);
            if (chunk == null || chunk.isEmpty()) {
                continue;
            }
            if (hasCam) {
                int dx = Math.abs(cx - camCx);
                int dz = Math.abs(cz - camCz);
                if (Math.max(dx, dz) <= CLIENT_ACTIVE_RADIUS) {
                    CLIENT_RING.enqueue(key, clientTick + CLIENT_RECHECK_TICKS);
                    continue;
                }
            }
            int n = compressChunkSections(chunk);
            if (n > 0) {
                if (WorldgenAccelState.STATS) {
                    WorldgenAccelState.dormantCliComp.add(n);
                }
                processed++;
                if (System.nanoTime() >= deadline) {
                    break;
                }
            }
        }
    }

    /** Compresses all eligible non-uniform block-state sections in {@code chunk}. */
    static int compressChunkSections(LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return 0;
        }
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null) {
            return 0;
        }
        int compressedCount = 0;
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            if (compressContainer(sec.getStates())) {
                compressedCount++;
            }
        }
        return compressedCount;
    }

    /**
     * Compresses {@code container}'s backing {@link SimpleBitStorage} in place via
     * {@link PackBridge#marrow$replaceStorage(Object, Object)}.
     *
     * @return {@code true} if the container's storage was replaced with a {@link CompressedBitStorage}.
     */
    static boolean compressContainer(PalettedContainer<?> container) {
        if (!(container instanceof PackBridge pb)) {
            return false;
        }
        Object[] snap = TL_SNAP.get();
        pb.marrow$readPackData(snap);
        Object stoObj = snap[1];
        snap[0] = null;
        snap[1] = null;

        SimpleBitStorage src = null;
        if (stoObj instanceof SimpleBitStorage sbs) {
            src = sbs;
        } else if (stoObj instanceof CompressedBitStorage existing) {
            // Re-compress only if a previously compressed storage was promoted and is dormant again.
            src = existing.inflatedOrNull();
            if (src == null) {
                return false;
            }
        } else {
            return false;
        }

        CompressedBitStorage compressed = CompressedBitStorage.tryCompress(src);
        if (compressed == null) {
            if (WorldgenAccelState.STATS) {
                WorldgenAccelState.dormantSectionsSkipped.increment();
            }
            return false;
        }
        if (pb.marrow$replaceStorage(stoObj, compressed)) {
            if (WorldgenAccelState.STATS) {
                WorldgenAccelState.dormantSectionsCompressed.increment();
                WorldgenAccelState.dormantBytesRaw.add((long) compressed.rawLength() << 3);
                WorldgenAccelState.dormantBytesCompressed.add(compressed.compressedBytes());
            }
            return true;
        }
        return false;
    }
}
