package com.marrow.mc264;

import com.marrow.hostcore.PerfAccelConfig;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

/** Opt-in feature placement and independent startup ablations. */
public final class FeatureAccelState {
    public static final boolean FORCE = Boolean.getBoolean("marrow.accel.features")
        || Boolean.getBoolean("marrow.accel.force");
    public static volatile boolean featureAccel = FORCE;
    public static final boolean STATS = Boolean.getBoolean("marrow.accel.stats");
    static final LongAdder regionLookups = new LongAdder();
    static final LongAdder veins = new LongAdder();
    static final LongAdder merges = new LongAdder();
    private static final Set<String> disabled = Set.copyOf(java.util.Arrays.asList(
        System.getProperty("marrow.accel.disable", "").trim().toLowerCase(Locale.ROOT).split("\\s*,\\s*")));
    private static final boolean ALL = disabled.contains("all") || disabled.contains("features");
    private static final boolean REGION = !ALL && !disabled.contains("feature_region_cache");
    private static final boolean ORE = !ALL && !disabled.contains("feature_ore_fast");
    private static final boolean DECO = !ALL && !disabled.contains("feature_deco_cache");

    static {
        if (STATS) {
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> System.err.println(
                    "[marrow] features regionLookups=" + regionLookups.sum() + " veins=" + veins.sum()
                    + " merges=" + merges.sum()), "marrow-feature-accel-stats"));
            } catch (IllegalStateException ignored) {
                // Shutdown already started.
            }
        }
    }

    private FeatureAccelState() {}

    public static boolean isActive() {
        return featureAccel && !PerfAccelConfig.isVesselMasterOrParityDisabled();
    }

    public static boolean isRegionCacheEnabled() { return REGION && isActive(); }
    public static boolean isOreFastEnabled() { return ORE && isActive(); }
    public static boolean isDecoCacheEnabled() { return DECO && isActive(); }
}
