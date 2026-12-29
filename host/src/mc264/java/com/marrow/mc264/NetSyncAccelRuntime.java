package com.marrow.mc264;

import com.marrow.hostcore.Mc264NetSyncAccelHooks.PlayerChunkSenderBridge;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

/** Server-side callbacks for the optional 26.4.1 network synchronization hooks. */
public final class NetSyncAccelRuntime {
    private NetSyncAccelRuntime() {}

    private static final List<LevelChunk> EMPTY_CHUNK_LIST = Stream.<LevelChunk>empty().toList();
    private static final ThreadLocal<Min1Selector> MIN = ThreadLocal.withInitial(Min1Selector::new);
    private static final ThreadLocal<TopKScratch> TOP = ThreadLocal.withInitial(TopKScratch::new);

    /** A null result keeps the original stream path, including its argument validation order. */
    public static List<LevelChunk> onCollectChunksToSend(PlayerChunkSender sender, ChunkMap map, ChunkPos center) {
        if (!NetSyncAccelState.isChunkSenderEnabled()) return null;
        if (!(sender instanceof PlayerChunkSenderBridge bridge) || bridge.marrow$memoryConnection()) {
            return senderFallback();
        }
        int k = Mth.floor(bridge.marrow$batchQuota());
        if (k < 1 || k > 64 || (k > 1 && !NetSyncAccelState.isChunkSenderTopKEnabled())) {
            return senderFallback();
        }
        Object raw = bridge.marrow$pendingChunks();
        if (raw == null || raw.getClass() != LongOpenHashSet.class) return senderFallback();
        LongOpenHashSet pending = (LongOpenHashSet) raw;
        if (pending.size() <= k || center == null || map == null) return senderFallback();

        // The spliterator visits the table in stream order. The iterator scans backwards.
        if (k == 1) {
            Min1Selector selector = MIN.get();
            if (selector.inUse) selector = new Min1Selector();
            if (!selector.select(pending, center)) return EMPTY_CHUNK_LIST;
            if (NetSyncAccelState.STATS) NetSyncAccelState.senderK1Hits.increment();
            LevelChunk chunk = map.getChunkToSend(selector.bestKey);
            if (chunk == null) return EMPTY_CHUNK_LIST;
            pending.remove(chunk.getPos().pack());
            return Stream.of(chunk).toList();
        }

        TopKScratch scratch = TOP.get();
        if (scratch.inUse) scratch = new TopKScratch();
        long[] winners = scratch.select(pending, center, k);
        if (NetSyncAccelState.STATS) NetSyncAccelState.senderTopKHits.increment();
        LevelChunk[] chunks = new LevelChunk[k];
        int count = 0;
        for (long key : winners) {
            LevelChunk chunk = map.getChunkToSend(key);
            if (chunk != null) chunks[count++] = chunk;
        }
        // Vanilla finishes all lookups before the first removal, even when a lookup throws.
        for (int i = 0; i < count; i++) pending.remove(chunks[i].getPos().pack());
        return count == 0 ? EMPTY_CHUNK_LIST : Arrays.stream(chunks, 0, count).toList();
    }

    private static List<LevelChunk> senderFallback() {
        if (NetSyncAccelState.STATS) NetSyncAccelState.senderFallbacks.increment();
        return null;
    }

    static final class Min1Selector implements LongConsumer {
        private boolean inUse;
        private ChunkPos center;
        private boolean found;
        private int bestDist;
        private long bestKey;

        boolean select(LongOpenHashSet pending, ChunkPos pos) {
            inUse = true;
            try {
                center = pos;
                found = false;
                pending.spliterator().forEachRemaining((LongConsumer) this);
                return found;
            } finally {
                center = null;
                inUse = false;
            }
        }

        @Override public void accept(long key) {
            // Signed overflow can beat zero. Keep the first key at equal distance.
            int distance = center.distanceSquared(key);
            if (!found || distance < bestDist) {
                found = true;
                bestDist = distance;
                bestKey = key;
            }
        }
    }

    /**
     * Primitive equivalent of Guava 33.8.0-jre TopKSelector. Its partition swaps affect
     * ties, so a stable sort of the original input would produce different winners.
     */
    static final class TopKScratch implements LongConsumer {
        private final long[] keys = new long[128];
        private final int[] dists = new int[128];
        private boolean inUse;
        private ChunkPos center;
        private int k;
        private int size;
        private int threshold;

        long[] select(LongOpenHashSet pending, ChunkPos pos, int quota) {
            inUse = true;
            try {
                center = pos;
                k = quota;
                size = 0;
                threshold = Integer.MIN_VALUE;
                pending.spliterator().forEachRemaining((LongConsumer) this);
                stableSort(0, size);
                // Map lookups can reenter this sender and reuse both buffers.
                return Arrays.copyOf(keys, Math.min(size, k));
            } finally {
                center = null;
                inUse = false;
            }
        }

        @Override public void accept(long key) {
            int distance = center.distanceSquared(key);
            if (size < k) {
                threshold = Math.max(threshold, distance);
            } else if (distance >= threshold) {
                return;
            }
            keys[size] = key;
            dists[size++] = distance;
            if (size == 2 * k) trim();
        }

        private void trim() {
            int left = 0, right = size - 1, lowerBound = 0;
            int remaining = 3 * (32 - Integer.numberOfLeadingZeros(right - 1));
            while (left < right) {
                int pivot = partition(left, right, (left + right + 1) >>> 1);
                if (pivot > k) {
                    right = pivot - 1;
                } else if (pivot < k) {
                    left = Math.max(pivot, left + 1);
                    lowerBound = pivot;
                } else {
                    break;
                }
                if (--remaining == 0) {
                    stableSort(left, right + 1);
                    break;
                }
            }
            size = k;
            threshold = dists[lowerBound];
            for (int i = lowerBound + 1; i < k; i++) threshold = Math.max(threshold, dists[i]);
        }

        private int partition(int left, int right, int pivot) {
            int distance = dists[pivot];
            swap(pivot, right);
            int next = left;
            for (int i = left; i < right; i++) {
                if (dists[i] < distance) swap(next++, i);
            }
            swap(next, right);
            return next;
        }

        private void swap(int a, int b) {
            long key = keys[a];
            keys[a] = keys[b];
            keys[b] = key;
            int distance = dists[a];
            dists[a] = dists[b];
            dists[b] = distance;
        }

        private void stableSort(int start, int end) {
            for (int i = start + 1; i < end; i++) {
                int distance = dists[i];
                long key = keys[i];
                int j = i;
                while (j > start && dists[j - 1] > distance) {
                    dists[j] = dists[j - 1];
                    keys[j] = keys[j - 1];
                    j--;
                }
                dists[j] = distance;
                keys[j] = key;
            }
        }
    }

    private static final int[][] HALF_WIDTH = new int[33][];
    static {
        for (int r = 1; r <= 32; r++) {
            HALF_WIDTH[r] = new int[r + 2];
            for (int ax = 0; ax <= r + 1; ax++) {
                int dx = Math.max(0, ax - 2);
                // Strict squared distance < r*r with the two-chunk padding.
                HALF_WIDTH[r][ax] = 2 + (int) Math.sqrt(r * r - 1 - dx * dx);
            }
        }
    }

    /** Emits the same x-major, then z-major callback sequence as the vanilla square scan. */
    public static boolean onTrackingViewDifference(ChunkTrackingView oldView, ChunkTrackingView newView,
                                                   Consumer<ChunkPos> onAdd, Consumer<ChunkPos> onRemove) {
        if (!NetSyncAccelState.isTrackingViewEnabled()) return false;
        if (!(oldView instanceof ChunkTrackingView.Positioned oldPos)
            || !(newView instanceof ChunkTrackingView.Positioned newPos)) return trackingFallback();
        if (oldPos.equals(newPos)) {
            if (NetSyncAccelState.STATS) NetSyncAccelState.trackingViewEqualsHits.increment();
            return true;
        }
        if (onAdd == null || onRemove == null) return trackingFallback();
        ChunkPos c0 = oldPos.center(), c1 = newPos.center();
        int r0 = oldPos.viewDistance(), r1 = newPos.viewDistance();
        if (!supported(c0, r0) || !supported(c1, r1)) return trackingFallback();
        int minX0 = c0.x() - r0 - 1, maxX0 = c0.x() + r0 + 1;
        int minX1 = c1.x() - r1 - 1, maxX1 = c1.x() + r1 + 1;
        int minZ0 = c0.z() - r0 - 1, maxZ0 = c0.z() + r0 + 1;
        int minZ1 = c1.z() - r1 - 1, maxZ1 = c1.z() + r1 + 1;
        if (minX0 > maxX1 || maxX0 < minX1 || minZ0 > maxZ1 || maxZ0 < minZ1) return trackingFallback();

        for (int x = Math.min(minX0, minX1); x <= Math.max(maxX0, maxX1); x++) {
            int dx0 = Math.abs(x - c0.x()), dx1 = Math.abs(x - c1.x());
            if (dx0 > r0 + 1) {
                if (dx1 <= r1 + 1) {
                    int w = HALF_WIDTH[r1][dx1];
                    emit(onAdd, x, c1.z() - w, c1.z() + w);
                }
                continue;
            }
            int w0 = HALF_WIDTH[r0][dx0];
            int a0 = c0.z() - w0, a1 = c0.z() + w0;
            if (dx1 > r1 + 1) {
                emit(onRemove, x, a0, a1);
                continue;
            }
            int w1 = HALF_WIDTH[r1][dx1];
            int b0 = c1.z() - w1, b1 = c1.z() + w1;
            if (a0 == b0 && a1 == b1) continue;
            // Clip each tail at the other interval. Disjoint intervals emit only their
            // nearer tails, in order, and the empty gap is skipped.
            if (a0 < b0) emit(onRemove, x, a0, Math.min(a1, b0 - 1));
            if (b0 < a0) emit(onAdd, x, b0, Math.min(b1, a0 - 1));
            if (a1 > b1) emit(onRemove, x, Math.max(a0, b1 + 1), a1);
            if (b1 > a1) emit(onAdd, x, Math.max(b0, a1 + 1), b1);
        }
        if (NetSyncAccelState.STATS) NetSyncAccelState.trackingViewFastHits.increment();
        return true;
    }

    private static boolean supported(ChunkPos center, int radius) {
        return center != null && radius >= 1 && radius <= 32
            && Math.abs((long) center.x()) <= 2_000_000L && Math.abs((long) center.z()) <= 2_000_000L;
    }

    private static boolean trackingFallback() {
        if (NetSyncAccelState.STATS) NetSyncAccelState.trackingViewFallbacks.increment();
        return false;
    }

    private static void emit(Consumer<ChunkPos> consumer, int x, int from, int to) {
        for (int z = from; z <= to; z++) consumer.accept(new ChunkPos(x, z));
    }
}
