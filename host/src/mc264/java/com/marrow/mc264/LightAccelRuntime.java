package com.marrow.mc264;

import com.marrow.hostcore.Mc264LightAccelHooks.LightStateHolder;
import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Runtime callbacks for {@link com.marrow.hostcore.Mc264LightAccelHooks} on Minecraft {@code 26.4.1}.
 *
 * <p>Implements two behavior-exact tick-time optimizations:
 * <ol>
 *   <li>Air-section skipping in {@code ChunkSkyLightSources.findLowestSourceBelow}, avoiding
 *       per-block loops through empty 16-block vertical sections on the server tick thread.</li>
 *   <li>Packed {@code long} {@code checkBlock} coalescing, strict lifecycle barrier flushing,
 *       bounded batch draining, and {@code O(1)} {@code ObjectArrayList.removeElements} draining
 *       in {@code ThreadedLevelLightEngine}.</li>
 * </ol>
 *
 * <p>All Minecraft {@code Blocks} and private handle lookups are isolated in lazy holders so
 * loading this class on a compile-only classpath or dedicated server never triggers
 * {@code Bootstrap} or client-only class initialization.
 */
public final class LightAccelRuntime {

    /**
     * Maximum coalesced {@code checkBlock} positions drained in a single {@code runUpdate()}
     * batch before yielding the lighting executor so queued chunk/player work cannot starve.
     */
    static final int MAX_COALESCED_PER_BATCH = 2048;

    private static final IntSupplier ZERO_PRIORITY = () -> 0;

    private LightAccelRuntime() {}

    /** Lazy holder for {@code Blocks.AIR} so class loading never triggers {@code Bootstrap}. */
    private static final class BlockHolder {
        static final BlockState AIR = Blocks.AIR.defaultBlockState();
    }

    /** Lazy holder for private {@code ChunkSkyLightSources} field access. */
    private static final class SkySourcesHandles {
        static final VarHandle VH_MIN_Y;

        static {
            try {
                MethodHandles.Lookup l =
                    MethodHandles.privateLookupIn(ChunkSkyLightSources.class, MethodHandles.lookup());
                VH_MIN_Y = l.findVarHandle(ChunkSkyLightSources.class, "minY", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** Lazy holder for private {@code ThreadedLevelLightEngine} field and method handles. */
    private static final class ThreadedHandles {
        static final VarHandle VH_TASKS;
        static final VarHandle VH_SCHEDULED;
        static final VarHandle VH_EXECUTOR;
        static final MethodHandle MH_CONSEC_SCHEDULE;
        static final MethodHandle MH_TLLE_RUN_UPDATE;
        static final MethodHandle MH_TLLE_ADD_TASK;
        static final MethodHandle MH_LLE_SUPER_RUN;
        static final MethodHandle MH_LLE_SUPER_CHECK;
        static final MethodHandle MH_LLE_SUPER_HAS_WORK;
        static final Object TASK_PRE_UPDATE;

        static {
            try {
                MethodHandles.Lookup base = MethodHandles.lookup();
                MethodHandles.Lookup lTlle =
                    MethodHandles.privateLookupIn(ThreadedLevelLightEngine.class, base);
                VH_TASKS = lTlle.findVarHandle(ThreadedLevelLightEngine.class, "lightTasks", ObjectList.class);
                VH_SCHEDULED = lTlle.findVarHandle(ThreadedLevelLightEngine.class, "scheduled", AtomicBoolean.class);

                Class<?> consecCls = Class.forName("net.minecraft.util.thread.ConsecutiveExecutor");
                VH_EXECUTOR = lTlle.findVarHandle(ThreadedLevelLightEngine.class, "consecutiveExecutor", consecCls);
                MH_CONSEC_SCHEDULE = base.findVirtual(
                    consecCls, "schedule", MethodType.methodType(void.class, Runnable.class)
                );

                Class<?> taskTypeCls = Class.forName("net.minecraft.server.level.ThreadedLevelLightEngine$TaskType");
                Object[] enumConstants = taskTypeCls.getEnumConstants();
                if (enumConstants == null || enumConstants.length < 2) {
                    throw new IllegalStateException("Unexpected ThreadedLevelLightEngine$TaskType enum constants");
                }
                TASK_PRE_UPDATE = enumConstants[0];

                MH_TLLE_RUN_UPDATE = lTlle.findVirtual(
                    ThreadedLevelLightEngine.class, "runUpdate", MethodType.methodType(void.class)
                );
                MH_TLLE_ADD_TASK = lTlle.findVirtual(
                    ThreadedLevelLightEngine.class,
                    "addTask",
                    MethodType.methodType(void.class, int.class, int.class, IntSupplier.class, taskTypeCls, Runnable.class)
                );
                MH_LLE_SUPER_RUN = lTlle.findSpecial(
                    LevelLightEngine.class, "runLightUpdates", MethodType.methodType(int.class),
                    ThreadedLevelLightEngine.class
                );
                MH_LLE_SUPER_CHECK = lTlle.findSpecial(
                    LevelLightEngine.class, "checkBlock", MethodType.methodType(void.class, BlockPos.class),
                    ThreadedLevelLightEngine.class
                );
                MH_LLE_SUPER_HAS_WORK = lTlle.findSpecial(
                    LevelLightEngine.class, "hasLightWork", MethodType.methodType(boolean.class),
                    ThreadedLevelLightEngine.class
                );
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    // =========================================================================
    // 1. ChunkSkyLightSources.findLowestSourceBelow air-section skipping
    // =========================================================================

    private static boolean isEmptyShape(BlockState state) {
        return !state.canOcclude() || !state.useShapeForLightOcclusion();
    }

    private static boolean isSkyEdgeOccluded(BlockState upper, BlockState lower) {
        if (lower.getLightDampening() != 0) {
            return true;
        }
        if (isEmptyShape(upper) && isEmptyShape(lower)) {
            return false;
        }
        VoxelShape upperShape = LightEngine.getOcclusionShape(upper, Direction.DOWN);
        VoxelShape lowerShape = LightEngine.getOcclusionShape(lower, Direction.UP);
        return Shapes.faceShapeOccludes(upperShape, lowerShape);
    }

    /**
     * Head hook for {@code ChunkSkyLightSources.findLowestSourceBelow}.
     *
     * <p>Returns {@link Integer#MIN_VALUE} to fall through to vanilla when disabled or when
     * {@code getter} is not a {@link ChunkAccess}; otherwise computes the exact vanilla result
     * while skipping entire 16-block {@code hasOnlyAir()} sections.
     */
    public static int findLowestSourceBelow(
        ChunkSkyLightSources self,
        BlockGetter getter,
        BlockPos startPos,
        BlockState startState
    ) {
        if (!LightAccelState.isSkyHeightEnabled() || !(getter instanceof ChunkAccess chunk)) {
            return Integer.MIN_VALUE;
        }
        if (LightAccelState.STATS) {
            LightAccelState.skyHeightFastCalls.increment();
        }
        int minYMinus1 = (int) SkySourcesHandles.VH_MIN_Y.get(self);
        LevelChunkSection[] secs = chunk.getSections();
        int minSecY = chunk.getMinSectionY();
        int numSecs = secs.length;
        int lx = startPos.getX() & 15;
        int lz = startPos.getZ() & 15;
        BlockState air = BlockHolder.AIR;
        BlockState prev = startState;
        int y = startPos.getY() - 1;
        while (y >= minYMinus1) {
            int si = (y >> 4) - minSecY;
            if (si >= 0 && si < numSecs) {
                LevelChunkSection sec = secs[si];
                if (sec.hasOnlyAir()) {
                    if (prev != air && isSkyEdgeOccluded(prev, air)) {
                        return y + 1;
                    }
                    prev = air;
                    y = ((si + minSecY) << 4) - 1;
                    if (LightAccelState.STATS) {
                        LightAccelState.skyHeightAirSectionsSkipped.increment();
                    }
                    continue;
                }
                BlockState cur = sec.getBlockState(lx, y & 15, lz);
                if (isSkyEdgeOccluded(prev, cur)) {
                    return y + 1;
                }
                prev = cur;
                y--;
            } else {
                if (prev != air && isSkyEdgeOccluded(prev, air)) {
                    return y + 1;
                }
                prev = air;
                y--;
            }
        }
        return minYMinus1;
    }

    // =========================================================================
    // 2. ThreadedLevelLightEngine checkBlock coalescing, barriers, bounded drain
    // =========================================================================

    static final class ThreadedState {
        LongOpenHashSet pendingBlocks = new LongOpenHashSet(256, 0.5f);
        LongOpenHashSet drainSwap = new LongOpenHashSet(256, 0.5f);
        final long[] cappedDrainBuf = new long[MAX_COALESCED_PER_BATCH];
        final BlockPos.MutableBlockPos drainPos = new BlockPos.MutableBlockPos();
        volatile boolean hasPending;
    }

    private static ThreadedState existingState(ThreadedLevelLightEngine self) {
        if (self instanceof LightStateHolder holder) {
            return (ThreadedState) holder.marrow$getLightState();
        }
        return null;
    }

    private static ThreadedState getOrCreateState(ThreadedLevelLightEngine self) {
        if (!(self instanceof LightStateHolder holder)) {
            return null;
        }
        ThreadedState st = (ThreadedState) holder.marrow$getLightState();
        if (st != null) {
            return st;
        }
        synchronized (self) {
            st = (ThreadedState) holder.marrow$getLightState();
            if (st == null) {
                st = new ThreadedState();
                holder.marrow$setLightState(st);
            }
            return st;
        }
    }

    private static boolean hasCoalescedWork(ThreadedLevelLightEngine self) {
        ThreadedState st = existingState(self);
        return st != null && st.hasPending;
    }

    /** Head-veto hook for {@code ThreadedLevelLightEngine.checkBlock(BlockPos)}. */
    public static boolean onThreadedCheckBlock(ThreadedLevelLightEngine self, BlockPos pos) {
        if (!LightAccelState.isThreadedEnabled()) {
            return false;
        }
        ThreadedState st = getOrCreateState(self);
        if (st == null) {
            return false;
        }
        long packed = pos.asLong();
        boolean added;
        synchronized (st) {
            added = st.pendingBlocks.add(packed);
            st.hasPending = true;
        }
        if (LightAccelState.STATS) {
            LightAccelState.threadedCheckBlockCoalesced.increment();
            if (!added) {
                LightAccelState.threadedCheckBlockDeduped.increment();
            }
        }
        return true;
    }

    /** Lifecycle barrier hook for methods taking a {@link ChunkPos}. */
    public static void onThreadedChunkBarrier(ThreadedLevelLightEngine self, ChunkPos pos) {
        if (pos == null) {
            return;
        }
        flushCoalescedBeforeBarrier(self, pos.x(), pos.z());
    }

    /** Lifecycle barrier hook for methods taking a {@link SectionPos}. */
    public static void onThreadedSectionBarrier(ThreadedLevelLightEngine self, SectionPos pos) {
        if (pos == null) {
            return;
        }
        flushCoalescedBeforeBarrier(self, pos.x(), pos.z());
    }

    /** Lifecycle barrier hook for methods taking a {@link ChunkAccess}. */
    public static void onThreadedChunkAccessBarrier(ThreadedLevelLightEngine self, ChunkAccess chunk) {
        if (chunk == null) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        if (pos != null) {
            flushCoalescedBeforeBarrier(self, pos.x(), pos.z());
        }
    }

    /** Lifecycle barrier hook for {@code waitForPendingTasks(int, int)}. */
    public static void onThreadedCoordsBarrier(ThreadedLevelLightEngine self, int cx, int cz) {
        flushCoalescedBeforeBarrier(self, cx, cz);
    }

    /**
     * Flushes any coalesced {@code checkBlock} positions into {@code ThreadedLevelLightEngine}'s
     * {@code PRE_UPDATE} queue at priority {@code 0} strictly before a lifecycle transition
     * (chunk unload/status, section emptiness change, data retention, or {@code waitForPendingTasks})
     * so vanilla causal ordering is preserved.
     */
    private static void flushCoalescedBeforeBarrier(ThreadedLevelLightEngine self, int cx, int cz) {
        ThreadedState st = existingState(self);
        if (st == null || !st.hasPending) {
            return;
        }
        long[] snapshot;
        synchronized (st) {
            if (st.pendingBlocks.isEmpty()) {
                st.hasPending = false;
                return;
            }
            snapshot = st.pendingBlocks.toLongArray();
            st.pendingBlocks.clear();
            st.pendingBlocks.trim(512);
            st.hasPending = false;
        }
        if (LightAccelState.STATS) {
            LightAccelState.threadedBarrierFlushes.increment();
        }
        int total = snapshot.length;
        for (int off = 0; off < total; off += MAX_COALESCED_PER_BATCH) {
            int end = Math.min(off + MAX_COALESCED_PER_BATCH, total);
            long[] slice = (off == 0 && end == total) ? snapshot : Arrays.copyOfRange(snapshot, off, end);
            Runnable task = () -> applyBlockCheckSlice(self, slice, slice.length);
            try {
                ThreadedHandles.MH_TLLE_ADD_TASK.invoke(
                    self, cx, cz, ZERO_PRIORITY, ThreadedHandles.TASK_PRE_UPDATE, task
                );
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable t) {
                throw new RuntimeException("Failed flushing coalesced light checks before barrier", t);
            }
        }
    }

    private static void applyBlockCheckSlice(ThreadedLevelLightEngine self, long[] packedPositions, int count) {
        ThreadedState st = existingState(self);
        BlockPos.MutableBlockPos mp = st != null ? st.drainPos : new BlockPos.MutableBlockPos();
        try {
            for (int i = 0; i < count; i++) {
                mp.set(packedPositions[i]);
                ThreadedHandles.MH_LLE_SUPER_CHECK.invokeExact(self, (BlockPos) mp);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed applying coalesced light check slice", t);
        }
    }

    private static void drainCoalescedChecksBounded(ThreadedLevelLightEngine self, ThreadedState st) {
        if (!st.hasPending) {
            return;
        }
        LongOpenHashSet fullBatch = null;
        int cappedCount = 0;
        synchronized (st) {
            int sz = st.pendingBlocks.size();
            if (sz == 0) {
                st.hasPending = false;
                return;
            }
            if (sz <= MAX_COALESCED_PER_BATCH) {
                fullBatch = st.pendingBlocks;
                st.pendingBlocks = st.drainSwap;
                st.drainSwap = fullBatch;
                st.hasPending = false;
            } else {
                long[] buf = st.cappedDrainBuf;
                LongIterator it = st.pendingBlocks.iterator();
                while (cappedCount < MAX_COALESCED_PER_BATCH && it.hasNext()) {
                    buf[cappedCount++] = it.nextLong();
                    it.remove();
                }
                st.hasPending = !st.pendingBlocks.isEmpty();
            }
        }
        if (fullBatch != null) {
            BlockPos.MutableBlockPos mp = st.drainPos;
            LongIterator it = fullBatch.iterator();
            try {
                while (it.hasNext()) {
                    mp.set(it.nextLong());
                    ThreadedHandles.MH_LLE_SUPER_CHECK.invokeExact(self, (BlockPos) mp);
                }
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable t) {
                throw new RuntimeException("Failed draining coalesced light checks", t);
            } finally {
                fullBatch.clear();
                fullBatch.trim(512);
            }
        } else if (cappedCount > 0) {
            if (LightAccelState.STATS) {
                LightAccelState.threadedCappedDrains.increment();
            }
            applyBlockCheckSlice(self, st.cappedDrainBuf, cappedCount);
        }
    }

    /** Head-veto hook for {@code ThreadedLevelLightEngine.tryScheduleUpdate()}. */
    @SuppressWarnings("unchecked")
    public static boolean onThreadedTryScheduleUpdate(ThreadedLevelLightEngine self) {
        boolean coalesced = hasCoalescedWork(self);
        if (!LightAccelState.isThreadedEnabled() && !coalesced) {
            return false;
        }
        ObjectList<Pair<?, Runnable>> tasks =
            (ObjectList<Pair<?, Runnable>>) ThreadedHandles.VH_TASKS.get(self);
        boolean hasWork = coalesced || !tasks.isEmpty();
        if (!hasWork) {
            try {
                hasWork = (boolean) ThreadedHandles.MH_LLE_SUPER_HAS_WORK.invokeExact(self);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable t) {
                throw new RuntimeException("Failed checking super.hasLightWork", t);
            }
        }
        if (!hasWork) {
            return true;
        }
        AtomicBoolean sched = (AtomicBoolean) ThreadedHandles.VH_SCHEDULED.get(self);
        if (sched.compareAndSet(false, true)) {
            Object exec = ThreadedHandles.VH_EXECUTOR.get(self);
            Runnable task = () -> {
                try {
                    ThreadedHandles.MH_TLLE_RUN_UPDATE.invokeExact(self);
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable t) {
                    throw new RuntimeException("Failed executing threaded light update", t);
                } finally {
                    sched.set(false);
                }
                if (hasCoalescedWork(self)) {
                    self.tryScheduleUpdate();
                }
            };
            try {
                ThreadedHandles.MH_CONSEC_SCHEDULE.invoke(exec, task);
            } catch (RuntimeException | Error e) {
                sched.set(false);
                throw e;
            } catch (Throwable t) {
                sched.set(false);
                throw new RuntimeException("Failed scheduling threaded light update", t);
            }
        }
        return true;
    }

    /** Head-veto hook for {@code ThreadedLevelLightEngine.runUpdate()}. */
    @SuppressWarnings("unchecked")
    public static boolean onThreadedRunUpdate(ThreadedLevelLightEngine self) {
        ThreadedState st = existingState(self);
        boolean hasPending = st != null && st.hasPending;
        if (!LightAccelState.isThreadedEnabled() && !hasPending) {
            return false;
        }
        if (LightAccelState.STATS) {
            LightAccelState.threadedRunUpdates.increment();
        }
        ObjectList<Pair<?, Runnable>> tasks =
            (ObjectList<Pair<?, Runnable>>) ThreadedHandles.VH_TASKS.get(self);
        int count = Math.min(tasks.size(), 1000);
        for (int i = 0; i < count; i++) {
            Pair<?, Runnable> p = tasks.get(i);
            if (((Enum<?>) p.getFirst()).ordinal() == 0) {
                p.getSecond().run();
            }
        }
        if (st != null && st.hasPending) {
            drainCoalescedChecksBounded(self, st);
        }
        try {
            int ignored = (int) ThreadedHandles.MH_LLE_SUPER_RUN.invokeExact(self);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed running light updates", t);
        }
        for (int i = 0; i < count; i++) {
            Pair<?, Runnable> p = tasks.get(i);
            if (((Enum<?>) p.getFirst()).ordinal() == 1) {
                p.getSecond().run();
            }
        }
        if (count > 0) {
            if (count == tasks.size()) {
                tasks.clear();
            } else if (tasks instanceof ObjectArrayList<?> oal) {
                oal.removeElements(0, count);
            } else {
                tasks.subList(0, count).clear();
            }
        }
        return true;
    }
}
