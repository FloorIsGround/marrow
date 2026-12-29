package com.marrow.mc264;

import com.marrow.hostcore.PerfAccelConfig;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** Default-off physics accelerators shared by client and server. */
public final class EntityPhysicsAccelState {
    public static final boolean EXPLICIT_OFF =
        PerfAccelConfig.isExplicitlyFalse(System.getProperty("marrow.accel.physics"));
    public static final boolean FORCE = !EXPLICIT_OFF
        && (Boolean.getBoolean("marrow.accel.physics") || Boolean.getBoolean("marrow.accel.force"));
    public static final boolean STATS = Boolean.getBoolean("marrow.accel.stats");
    public static final boolean DISABLE_ENTITY_SECTIONS;
    public static final boolean DISABLE_BLOCK_COLLISIONS;
    public static final boolean DISABLE_VOXEL_SHAPES;
    public static volatile boolean physicsAccel = FORCE;

    public static final LongAdder directQueries = new LongAdder();
    public static final LongAdder boundedQueries = new LongAdder();
    public static final LongAdder fastCursors = new LongAdder();
    public static final LongAdder skippedAirRuns = new LongAdder();
    public static final LongAdder supportCubeShortcuts = new LongAdder();
    public static final LongAdder lazyShapes = new LongAdder();
    public static final LongAdder cachedRanges = new LongAdder();
    public static final LongAdder indexSearches = new LongAdder();
    public static final LongAdder boxCollisions = new LongAdder();
    public static final LongAdder listCollisions = new LongAdder();
    private static final AtomicBoolean STATS_PRINTED = new AtomicBoolean();

    static {
        Set<String> disabled = parseDisableSet(System.getProperty("marrow.accel.disable", ""));
        boolean all = disabled.contains("all") || disabled.contains("physics");
        DISABLE_ENTITY_SECTIONS = all || disabled.contains("entity_sections");
        DISABLE_BLOCK_COLLISIONS = all || disabled.contains("block_collisions");
        DISABLE_VOXEL_SHAPES = all || disabled.contains("voxel_shapes");
        if (STATS) {
            Thread hook = new Thread(EntityPhysicsAccelState::printStatsOnce, "marrow-physics-accel-stats");
            hook.setDaemon(true);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down.
            }
        }
    }

    private EntityPhysicsAccelState() {}

    static Set<String> parseDisableSet(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> disabled = new HashSet<>();
        for (String part : raw.split(",")) {
            String token = part.trim().toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) disabled.add(token);
        }
        return disabled;
    }

    public static boolean isActive() {
        return physicsAccel && !EXPLICIT_OFF && !PerfAccelConfig.isVesselMasterOrParityDisabled();
    }

    public static boolean isEntitySectionsEnabled() {
        return !DISABLE_ENTITY_SECTIONS && isActive();
    }

    public static boolean isBlockCollisionsEnabled() {
        return !DISABLE_BLOCK_COLLISIONS && isActive();
    }

    public static boolean isVoxelShapesEnabled() {
        return !DISABLE_VOXEL_SHAPES && isActive();
    }

    public static String statsSummary() {
        return "physicsAccel=" + physicsAccel
            + " directQueries=" + directQueries.sum() + " boundedQueries=" + boundedQueries.sum()
            + " fastCursors=" + fastCursors.sum() + " skippedAirRuns=" + skippedAirRuns.sum()
            + " supportCubeShortcuts=" + supportCubeShortcuts.sum()
            + " lazyShapes=" + lazyShapes.sum() + " cachedRanges=" + cachedRanges.sum()
            + " indexSearches=" + indexSearches.sum() + " boxCollisions=" + boxCollisions.sum()
            + " listCollisions=" + listCollisions.sum();
    }

    public static void printStatsOnce() {
        if (STATS && STATS_PRINTED.compareAndSet(false, true)) {
            System.err.println("[Marrow] EntityPhysicsAccel stats: " + statsSummary());
        }
    }

    public static void resetStats() {
        directQueries.reset();
        boundedQueries.reset();
        fastCursors.reset();
        skippedAirRuns.reset();
        supportCubeShortcuts.reset();
        lazyShapes.reset();
        cachedRanges.reset();
        indexSearches.reset();
        boxCollisions.reset();
        listCollisions.reset();
        STATS_PRINTED.set(false);
    }
}
