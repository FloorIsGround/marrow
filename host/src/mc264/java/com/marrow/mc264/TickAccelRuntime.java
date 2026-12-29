package com.marrow.mc264;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;

/** Direct-typed factories and small-queue operations for the 26.4.1 server tick scheduler. */
public final class TickAccelRuntime {
    private TickAccelRuntime() {}

    public static <T> List<SavedTick<T>> tryPackSmall(
        Queue<ScheduledTick<T>> tickQueue, List<SavedTick<T>> pendingTicks, long gameTime
    ) {
        if (!TickAccelState.isPackEnabled() || pendingTicks != null) return null;
        int size = tickQueue.size();
        if (size > 1) return null;
        if (TickAccelState.STATS) TickAccelState.smallPacks.increment();
        var out = new ArrayList<SavedTick<T>>(size);
        if (size == 1) {
            ScheduledTick<T> head = tickQueue.peek();
            if (head != null) out.add(head.toSavedTick(gameTime));
        }
        return out;
    }

    public static Set<ScheduledTick<?>> newTickPositionSet(Hash.Strategy<ScheduledTick<?>> strategy) {
        return TickAccelState.isProbeEnabled() ? new TickPositionSet(strategy) : new ObjectOpenCustomHashSet<>(strategy);
    }

    /** Same table layout, iteration order, and resize thresholds as fastutil 8.5.19. */
    public static final class TickPositionSet extends ObjectOpenCustomHashSet<ScheduledTick<?>> {
        private static final long serialVersionUID = 1L;

        public TickPositionSet(Hash.Strategy<ScheduledTick<?>> strategy) {
            super(strategy);
        }

        private boolean standard(BlockPos pos, Object type) {
            return strategy == ScheduledTick.UNIQUE_TICK_HASH && type != null && pos != null
                && (pos.getClass() == BlockPos.class || pos.getClass() == BlockPos.MutableBlockPos.class);
        }

        public boolean containsPosType(BlockPos pos, Object type) {
            if (!TickAccelState.isProbeEnabled() || !standard(pos, type)) {
                return super.contains(ScheduledTick.probe(type, pos));
            }
            if (TickAccelState.STATS) TickAccelState.probes.increment();
            if (size == 0) {
                // Fastutil hashes even a miss in an empty table.
                type.hashCode();
                return false;
            }
            return find(pos, type, false) >= 0;
        }

        // A miss returns the complement of the insertion slot. Fastutil stores an Object[] even
        // for a typed set. Read through Object[] to avoid a compiler-generated array downcast.
        private int find(BlockPos pos, Object type, boolean inserting) {
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            int hash = 31 * ((y + z * 31) * 31 + x) + type.hashCode();
            Object[] table = key;
            int slot = HashCommon.mix(hash) & mask;
            while (table[slot] != null) {
                ScheduledTick<?> curr = (ScheduledTick<?>) table[slot];
                if (curr.type() == type) {
                    BlockPos cp = curr.pos();
                    // add compares stored.equals(incoming), while contains and remove use the reverse.
                    if (inserting && cp.getClass() != BlockPos.class) {
                        if (cp.equals(pos)) return slot;
                    } else if (cp.getX() == x && cp.getY() == y && cp.getZ() == z) {
                        return slot;
                    }
                }
                slot = (slot + 1) & mask;
            }
            return ~slot;
        }

        @Override
        public boolean add(ScheduledTick<?> tick) {
            if (!TickAccelState.isProbeEnabled() || tick == null || !standard(tick.pos(), tick.type())) {
                return super.add(tick);
            }
            int slot = find(tick.pos(), tick.type(), true);
            if (slot >= 0) return false;
            Object[] table = key;
            table[~slot] = tick;
            if (size++ >= maxFill) rehash(HashCommon.arraySize(size + 1, f));
            return true;
        }

        @Override
        public boolean remove(Object value) {
            if (!TickAccelState.isProbeEnabled() || !(value instanceof ScheduledTick<?> tick)
                || !standard(tick.pos(), tick.type())) {
                return super.remove(value);
            }
            int slot = find(tick.pos(), tick.type(), false);
            if (slot < 0) return false;
            size--;
            shiftKeys(slot);
            if (n > minN && size < maxFill / 4 && n > 16) rehash(n / 2);
            return true;
        }
    }
}
