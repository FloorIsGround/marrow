package com.marrow.mc264;

import com.marrow.hostcore.PerfAccelConfig;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** Opt-in server simulation paths and per-subsystem ablations for Minecraft 26.4.1. */
public final class SimBlockAccelState {
    public static final boolean EXPLICIT_OFF =
        PerfAccelConfig.isExplicitlyFalse(System.getProperty("marrow.accel.sim_blocks"));
    public static final boolean FORCE = !EXPLICIT_OFF
        && (Boolean.getBoolean("marrow.accel.sim_blocks") || Boolean.getBoolean("marrow.accel.force"));
    public static final boolean STATS = Boolean.getBoolean("marrow.accel.stats");
    public static volatile boolean simBlockAccel = FORCE;

    private static final Set<String> DISABLED = parseDisableSet(System.getProperty("marrow.accel.disable"));
    private static final boolean DISABLE_ALL = DISABLED.contains("all") || DISABLED.contains("sim_blocks");
    public static final boolean DISABLE_FLUID_SPREAD = DISABLE_ALL || DISABLED.contains("fluid_spread");
    public static final boolean DISABLE_HOPPER_FAST = DISABLE_ALL || DISABLED.contains("hopper_fast");
    public static final boolean DISABLE_NEIGHBOR_UPDATER = DISABLE_ALL || DISABLED.contains("neighbor_updater");
    public static final boolean DISABLE_BE_TICK = DISABLE_ALL || DISABLED.contains("be_tick");

    public static final LongAdder fluidSpreadFast = new LongAdder();
    public static final LongAdder fluidGetSpreadFast = new LongAdder();
    public static final LongAdder fluidNewLiquidFast = new LongAdder();
    public static final LongAdder fluidPrunedBranches = new LongAdder();
    public static final LongAdder hopperSlots54Hits = new LongAdder();
    public static final LongAdder hopperPushFast = new LongAdder();
    public static final LongAdder hopperFullFast = new LongAdder();
    public static final LongAdder hopperSuckFast = new LongAdder();
    public static final LongAdder hopperAddFast = new LongAdder();
    public static final LongAdder hopperIsEmptySkipped = new LongAdder();
    public static final LongAdder hopperChestFast = new LongAdder();
    public static final LongAdder neighborShapeFast = new LongAdder();
    public static final LongAdder neighborSimpleFast = new LongAdder();
    public static final LongAdder neighborFullFast = new LongAdder();
    public static final LongAdder neighborMultiFast = new LongAdder();
    public static final LongAdder beTickLoops = new LongAdder();
    public static final LongAdder beTickCompacted = new LongAdder();

    private static final AtomicBoolean STATS_PRINTED = new AtomicBoolean();

    static {
        if (STATS) {
            Thread hook = new Thread(SimBlockAccelState::printStatsOnce, "marrow-sim-block-accel-stats");
            hook.setDaemon(true);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown is already in progress.
            }
        }
    }

    private SimBlockAccelState() {}

    static Set<String> parseDisableSet(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> result = new HashSet<>();
        for (String part : raw.split(",")) {
            String token = part.trim().toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) result.add(token);
        }
        return Set.copyOf(result);
    }

    public static void syncFromVessel(boolean requested) {
        simBlockAccel = !EXPLICIT_OFF && (FORCE || requested);
    }

    public static boolean isActive() {
        return simBlockAccel && !EXPLICIT_OFF && !DISABLE_ALL && !PerfAccelConfig.isVesselMasterOrParityDisabled();
    }

    public static boolean isFluidSpreadEnabled() {
        return !DISABLE_FLUID_SPREAD && isActive();
    }

    public static boolean isHopperFastEnabled() {
        return !DISABLE_HOPPER_FAST && isActive();
    }

    public static boolean isNeighborUpdaterEnabled() {
        return !DISABLE_NEIGHBOR_UPDATER && isActive();
    }

    public static boolean isBeTickEnabled() {
        return !DISABLE_BE_TICK && isActive();
    }

    public static String statsSummary() {
        return "simBlockAccel=" + simBlockAccel
            + " fluidSpreadFast=" + fluidSpreadFast.sum()
            + " fluidGetSpreadFast=" + fluidGetSpreadFast.sum()
            + " fluidNewLiquidFast=" + fluidNewLiquidFast.sum()
            + " fluidPrunedBranches=" + fluidPrunedBranches.sum()
            + " hopperSlots54Hits=" + hopperSlots54Hits.sum()
            + " hopperPushFast=" + hopperPushFast.sum()
            + " hopperFullFast=" + hopperFullFast.sum()
            + " hopperSuckFast=" + hopperSuckFast.sum()
            + " hopperAddFast=" + hopperAddFast.sum()
            + " hopperIsEmptySkipped=" + hopperIsEmptySkipped.sum()
            + " hopperChestFast=" + hopperChestFast.sum()
            + " neighborShapeFast=" + neighborShapeFast.sum()
            + " neighborSimpleFast=" + neighborSimpleFast.sum()
            + " neighborFullFast=" + neighborFullFast.sum()
            + " neighborMultiFast=" + neighborMultiFast.sum()
            + " beTickLoops=" + beTickLoops.sum()
            + " beTickCompacted=" + beTickCompacted.sum();
    }

    public static void printStatsOnce() {
        if (STATS && STATS_PRINTED.compareAndSet(false, true)) {
            System.err.println("[Marrow] SimBlockAccel stats: " + statsSummary());
        }
    }

    public static void resetStats() {
        fluidSpreadFast.reset();
        fluidGetSpreadFast.reset();
        fluidNewLiquidFast.reset();
        fluidPrunedBranches.reset();
        hopperSlots54Hits.reset();
        hopperPushFast.reset();
        hopperFullFast.reset();
        hopperSuckFast.reset();
        hopperAddFast.reset();
        hopperIsEmptySkipped.reset();
        hopperChestFast.reset();
        neighborShapeFast.reset();
        neighborSimpleFast.reset();
        neighborFullFast.reset();
        neighborMultiFast.reset();
        beTickLoops.reset();
        beTickCompacted.reset();
    }
}
