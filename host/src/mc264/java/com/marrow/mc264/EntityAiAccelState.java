package com.marrow.mc264;

import com.marrow.hostcore.PerfAccelConfig;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** Opt-in server simulation acceleration, per-feature ablations and shutdown statistics. */
public final class EntityAiAccelState {
    public static final boolean EXPLICIT_OFF =
        PerfAccelConfig.isExplicitlyFalse(System.getProperty("marrow.accel.ai"));
    public static final boolean FORCE = !EXPLICIT_OFF
        && (Boolean.getBoolean("marrow.accel.ai") || Boolean.getBoolean("marrow.accel.force"));
    public static final boolean STATS = Boolean.getBoolean("marrow.accel.stats");
    public static volatile boolean aiAccel = FORCE;

    public static final boolean DISABLE_PATH_EVAL;
    public static final boolean DISABLE_PATH_FINDER;
    public static final boolean DISABLE_AI_GOALS_BRAIN;
    public static final boolean DISABLE_POI_LOOKUP;
    public static final boolean DISABLE_ENTITY_TRACKING;

    public static final LongAdder pathTypeValuesCalls = new LongAdder();
    public static final LongAdder pathCachedHits = new LongAdder();
    public static final LongAdder pathCachedMisses = new LongAdder();
    public static final LongAdder pathEvalMobCalls = new LongAdder();
    public static final LongAdder pathCollisionsCalls = new LongAdder();
    public static final LongAdder amphibiousWaterCalls = new LongAdder();
    public static final LongAdder pathFinderSingleTargetCalls = new LongAdder();
    public static final LongAdder pathFinderMultiTargetCalls = new LongAdder();
    public static final LongAdder brainTickCalls = new LongAdder();
    public static final LongAdder brainStopAllCalls = new LongAdder();
    public static final LongAdder poiExistsCalls = new LongAdder();
    public static final LongAdder poiDirectTerminalCalls = new LongAdder();
    public static final LongAdder poiStreamCalls = new LongAdder();
    public static final LongAdder trackedRangeEmptyFastCalls = new LongAdder();
    public static final LongAdder trackedRangePassengerCalls = new LongAdder();

    private static final AtomicBoolean STATS_PRINTED = new AtomicBoolean();

    static {
        Set<String> disabled = parseDisableSet(System.getProperty("marrow.accel.disable", ""));
        boolean all = disabled.contains("all") || disabled.contains("ai");
        DISABLE_PATH_EVAL = all || disabled.contains("path_eval");
        DISABLE_PATH_FINDER = all || disabled.contains("path_finder");
        DISABLE_AI_GOALS_BRAIN = all || disabled.contains("ai_goals_brain");
        DISABLE_POI_LOOKUP = all || disabled.contains("poi_lookup");
        DISABLE_ENTITY_TRACKING = all || disabled.contains("entity_tracking");
        if (STATS) {
            Thread hook = new Thread(EntityAiAccelState::printStatsOnce, "marrow-entity-ai-accel-stats");
            hook.setDaemon(true);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown is already in progress.
            }
        }
    }

    private EntityAiAccelState() {}

    static Set<String> parseDisableSet(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        for (String part : raw.split(",")) {
            String token = part.trim().toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) {
                out.add(token);
            }
        }
        return Set.copyOf(out);
    }

    public static boolean isActive() {
        return aiAccel && !EXPLICIT_OFF && !PerfAccelConfig.isVesselMasterOrParityDisabled();
    }

    public static boolean isPathEvalEnabled() {
        return !DISABLE_PATH_EVAL && isActive();
    }

    public static boolean isPathFinderEnabled() {
        return !DISABLE_PATH_FINDER && isActive();
    }

    public static boolean isAiGoalsBrainEnabled() {
        return !DISABLE_AI_GOALS_BRAIN && isActive();
    }

    public static boolean isPoiLookupEnabled() {
        return !DISABLE_POI_LOOKUP && isActive();
    }

    public static boolean isEntityTrackingEnabled() {
        return !DISABLE_ENTITY_TRACKING && isActive();
    }

    public static String statsSummary() {
        return "aiAccel=" + aiAccel
            + " pathTypeValuesCalls=" + pathTypeValuesCalls.sum()
            + " pathCachedHits=" + pathCachedHits.sum()
            + " pathCachedMisses=" + pathCachedMisses.sum()
            + " pathEvalMobCalls=" + pathEvalMobCalls.sum()
            + " pathCollisionsCalls=" + pathCollisionsCalls.sum()
            + " amphibiousWaterCalls=" + amphibiousWaterCalls.sum()
            + " pathFinderSingleTargetCalls=" + pathFinderSingleTargetCalls.sum()
            + " pathFinderMultiTargetCalls=" + pathFinderMultiTargetCalls.sum()
            + " brainTickCalls=" + brainTickCalls.sum()
            + " brainStopAllCalls=" + brainStopAllCalls.sum()
            + " poiExistsCalls=" + poiExistsCalls.sum()
            + " poiDirectTerminalCalls=" + poiDirectTerminalCalls.sum()
            + " poiStreamCalls=" + poiStreamCalls.sum()
            + " trackedRangeEmptyFastCalls=" + trackedRangeEmptyFastCalls.sum()
            + " trackedRangePassengerCalls=" + trackedRangePassengerCalls.sum();
    }

    public static void printStatsOnce() {
        if (STATS && STATS_PRINTED.compareAndSet(false, true)) {
            System.err.println("[Marrow] EntityAiAccel stats: " + statsSummary());
        }
    }

    public static void resetStats() {
        pathTypeValuesCalls.reset();
        pathCachedHits.reset();
        pathCachedMisses.reset();
        pathEvalMobCalls.reset();
        pathCollisionsCalls.reset();
        amphibiousWaterCalls.reset();
        pathFinderSingleTargetCalls.reset();
        pathFinderMultiTargetCalls.reset();
        brainTickCalls.reset();
        brainStopAllCalls.reset();
        poiExistsCalls.reset();
        poiDirectTerminalCalls.reset();
        poiStreamCalls.reset();
        trackedRangeEmptyFastCalls.reset();
        trackedRangePassengerCalls.reset();
    }
}
