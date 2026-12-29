package com.marrow.mc264;

import static com.marrow.mc264.EntityAiAccelState.STATS;

import com.marrow.hostcore.Mc264EntityAiAccelHooks.BrainBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.PathFinderBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.PoiManagerBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.PoiSectionBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.TrackedEntityBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.WalkNodeEvaluatorBridge;
import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2BooleanMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;

/** Server-side callbacks for the optional entity and AI hooks. Scratch belongs to its vanilla owner. */
public final class EntityAiAccelRuntime {
    private EntityAiAccelRuntime() {}

    // Avoid initializing pathfinding classes when only behaviors or tracking are used.
    private static final class PathTypes {
        static final PathType[] ALL = PathType.values();
        private static final PathType[] TAGGED_PATH_TYPES = {
            PathType.OPEN, PathType.DROP_DOWN, PathType.POWDER_SNOW, PathType.RAIL,
            PathType.DAMAGING, PathType.LEAVES, PathType.STICKY, PathType.AVOID_IN_AIR,
            PathType.DAMAGE_CAUTIOUS
        };
        static final Direction[] ALL_DIRECTIONS = Direction.values();
        static final int FENCE_BIT = 1 << PathType.FENCE.ordinal();
        static final int UNPASSABLE_RAIL_BIT = 1 << PathType.UNPASSABLE_RAIL.ordinal();
    }

    /** Only the nine tagged constants can match isForState, in declaration order. */
    public static PathType[] pathTypeValuesForState() {
        if (!EntityAiAccelState.isPathEvalEnabled()) {
            return PathType.values();
        }
        if (STATS) EntityAiAccelState.pathTypeValuesCalls.increment();
        return PathTypes.TAGGED_PATH_TYPES;
    }

    @SuppressWarnings("unchecked")
    public static PathType getCachedPathType(Object self, int x, int y, int z) {
        WalkNodeEvaluatorBridge bridge = (WalkNodeEvaluatorBridge) self;
        Long2ObjectMap<PathType> cache = (Long2ObjectMap<PathType>) bridge.marrow$pathTypesCache();
        long key = BlockPos.asLong(x, y, z);
        PathType def = cache.defaultReturnValue();
        PathType type = cache.get(key);
        if (type != def || cache.containsKey(key)) {
            if (STATS) EntityAiAccelState.pathCachedHits.increment();
            return type;
        }
        if (STATS) EntityAiAccelState.pathCachedMisses.increment();
        type = ((WalkNodeEvaluator) self).getPathTypeOfMob(
            (PathfindingContext) bridge.marrow$currentContext(), x, y, z, (Mob) bridge.marrow$mob());
        cache.put(key, type);
        return type;
    }

    @SuppressWarnings("unchecked")
    public static boolean hasCollisions(Object self, AABB box) {
        if (STATS) EntityAiAccelState.pathCollisionsCalls.increment();
        WalkNodeEvaluatorBridge bridge = (WalkNodeEvaluatorBridge) self;
        Object2BooleanMap<AABB> cache = (Object2BooleanMap<AABB>) bridge.marrow$collisionCache();
        boolean def = cache.defaultReturnValue();
        boolean value = cache.getBoolean(box);
        if (value != def || cache.containsKey(box)) return value;
        PathfindingContext context = (PathfindingContext) bridge.marrow$currentContext();
        boolean computed = !context.level().noCollision((Mob) bridge.marrow$mob(), box);
        cache.put(box, computed);
        return computed;
    }

    public static PathType getWalkPathTypeNoAlloc(PathfindingContext ctx, int x, int y, int z) {
        return getWalkPathTypeFromCenter(ctx, x, y, z, ctx.getPathTypeFromState(x, y, z));
    }

    private static PathType getWalkPathTypeFromCenter(PathfindingContext ctx, int x, int y, int z, PathType type) {
        if (type != PathType.OPEN || y < ctx.level().getMinY() + 1) return type;
        return switch (ctx.getPathTypeFromState(x, y - 1, z)) {
            case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
            case FIRE -> PathType.FIRE;
            case DAMAGING -> PathType.DAMAGING;
            case STICKY -> PathType.STICKY;
            case POWDER_SNOW -> PathType.ON_TOP_OF_POWDER_SNOW;
            case DAMAGE_CAUTIOUS -> PathType.DAMAGE_CAUTIOUS;
            case DROP_DOWN -> PathType.ON_TOP_OF_DROP_DOWN;
            default -> WalkNodeEvaluator.checkNeighbourBlocks(ctx, x, y, z, PathType.WALKABLE);
        };
    }

    public static PathType getAmphibiousPathType(Object self, PathfindingContext ctx, int x, int y, int z) {
        PathType center = ctx.getPathTypeFromState(x, y, z);
        if (center != PathType.WATER) {
            return ctx.getClass() == PathfindingContext.class
                ? getWalkPathTypeFromCenter(ctx, x, y, z, center) : getWalkPathTypeNoAlloc(ctx, x, y, z);
        }
        if (STATS) EntityAiAccelState.amphibiousWaterCalls.increment();
        for (Direction d : PathTypes.ALL_DIRECTIONS) {
            if (ctx.getPathTypeFromState(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ()) == PathType.BLOCKED) {
                return PathType.WATER_BORDER;
            }
        }
        return PathType.WATER;
    }

    public static boolean isStandardWalkEvaluator(Object self, PathfindingContext ctx) {
        Class<?> c = self.getClass();
        return ctx != null && ctx.getClass() == PathfindingContext.class
            && (c == WalkNodeEvaluator.class || c == AmphibiousNodeEvaluator.class || c == FlyNodeEvaluator.class);
    }

    public static PathType getPathTypeOfMob(Object self, PathfindingContext ctx, int x, int y, int z, Mob mob) {
        if (STATS) EntityAiAccelState.pathEvalMobCalls.increment();
        WalkNodeEvaluator evaluator = (WalkNodeEvaluator) self;
        WalkNodeEvaluatorBridge bridge = (WalkNodeEvaluatorBridge) self;
        int width = bridge.marrow$entityWidth();
        int height = bridge.marrow$entityHeight();
        int depth = bridge.marrow$entityDepth();
        int mask = 0;
        PathType origin = null;
        if (width > 0 && height > 0 && depth > 0) {
            BlockPos pos = ((Mob) bridge.marrow$mob()).blockPosition();
            boolean pass = bridge.marrow$canPassDoors();
            boolean open = pass && bridge.marrow$canOpenDoors();
            for (int dx = 0; dx < width; dx++) {
                for (int dy = 0; dy < height; dy++) {
                    for (int dz = 0; dz < depth; dz++) {
                        PathType type = evaluator.getPathType(ctx, x + dx, y + dy, z + dz);
                        if ((dx | dy | dz) == 0) origin = type;
                        if (type == PathType.DOOR_WOOD_CLOSED && open) {
                            type = PathType.WALKABLE_DOOR;
                        } else if (type == PathType.DOOR_OPEN && !pass) {
                            type = PathType.BLOCKED;
                        } else if (type == PathType.RAIL
                            && evaluator.getPathType(ctx, pos.getX(), pos.getY(), pos.getZ()) != PathType.RAIL
                            && evaluator.getPathType(ctx, pos.getX(), pos.getY() - 1, pos.getZ()) != PathType.RAIL) {
                            type = PathType.UNPASSABLE_RAIL;
                        }
                        mask |= 1 << type.ordinal();
                    }
                }
            }
        }
        if (mask != 0 && (mask & (mask - 1)) == 0) return PathTypes.ALL[Integer.numberOfTrailingZeros(mask)];
        if ((mask & PathTypes.FENCE_BIT) != 0) return PathType.FENCE;
        if ((mask & PathTypes.UNPASSABLE_RAIL_BIT) != 0) return PathType.UNPASSABLE_RAIL;
        PathType best = PathType.BLOCKED;
        float bestMalus = mob.getPathfindingMalus(best);
        // Ascending ordinals preserve EnumSet order, including ties and the first negative malus.
        for (int rem = mask; rem != 0; rem &= rem - 1) {
            PathType type = PathTypes.ALL[Integer.numberOfTrailingZeros(rem)];
            float malus = mob.getPathfindingMalus(type);
            if (malus < 0.0f) return type;
            if (malus >= bestMalus) {
                best = type;
                bestMalus = malus;
            }
        }
        if (origin == null) origin = evaluator.getPathType(ctx, x, y, z);
        if (width > 1) {
            if (mob.getPathfindingMalus(origin) < bestMalus
                && mob.getPathfindingMalus(PathType.BIG_MOBS_CLOSE_TO_DANGER) < bestMalus) {
                return PathType.BIG_MOBS_CLOSE_TO_DANGER;
            }
        } else if (origin == PathType.OPEN && best != PathType.OPEN && bestMalus == 0.0f) {
            return PathType.OPEN;
        }
        return best;
    }

    private static final class PathScratch {
        final Target[] targets;
        final BlockPos[] positions;
        final boolean[] reached;
        boolean inUse;

        PathScratch(int size) {
            targets = new Target[size];
            positions = new BlockPos[size];
            reached = new boolean[size];
        }

        void clear(int size) {
            Arrays.fill(targets, 0, size, null);
            Arrays.fill(positions, 0, size, null);
            Arrays.fill(reached, 0, size, false);
        }
    }

    public static Path findPath(Object self, PathNavigationRegion region, Mob mob, Set<BlockPos> positions,
                                float maxRange, int accuracy, float multiplier) {
        PathFinderBridge finder = (PathFinderBridge) self;
        BinaryHeap open = (BinaryHeap) finder.marrow$openSet();
        NodeEvaluator evaluator = (NodeEvaluator) finder.marrow$nodeEvaluator();
        open.clear();
        evaluator.prepare(region, mob);
        Node start = evaluator.getStart();
        if (start == null) return null;

        Path path;
        if (positions.size() == 1) {
            if (STATS) EntityAiAccelState.pathFinderSingleTargetCalls.increment();
            BlockPos pos = positions.iterator().next();
            Target target = evaluator.getTarget(pos.getX(), pos.getY(), pos.getZ());
            path = search(finder, evaluator, open, start, maxRange, accuracy, multiplier, target, pos, null, null);
        } else {
            if (STATS) EntityAiAccelState.pathFinderMultiTargetCalls.increment();
            // Collectors.toMap uses a fresh default HashMap. Its encounter order breaks ties
            // and can differ from the input set, even for two targets with distinct hashes.
            Map<Target, BlockPos> byTarget = new HashMap<>();
            for (BlockPos pos : positions) {
                Target target = evaluator.getTarget(pos.getX(), pos.getY(), pos.getZ());
                BlockPos previous = byTarget.putIfAbsent(target, pos);
                if (previous != null) {
                    throw new IllegalStateException("Duplicate key " + target
                        + " (attempted merging values " + previous + " and " + pos + ")");
                }
            }
            int size = byTarget.size();
            PathScratch scratch = (PathScratch) finder.marrow$getPfScratch();
            boolean wasInUse = scratch != null && scratch.inUse;
            if (scratch == null || wasInUse || scratch.targets.length < size) {
                scratch = new PathScratch(size);
                if (!wasInUse && size <= 64) finder.marrow$setPfScratch(scratch);
            }
            scratch.inUse = true;
            try {
                int index = 0;
                for (Map.Entry<Target, BlockPos> entry : byTarget.entrySet()) {
                    scratch.targets[index] = entry.getKey();
                    scratch.positions[index++] = entry.getValue();
                }
                path = search(finder, evaluator, open, start, maxRange, accuracy, multiplier,
                    null, null, scratch, byTarget);
            } finally {
                scratch.clear(size);
                scratch.inUse = false;
            }
        }
        evaluator.done();
        return path;
    }

    private static Path search(PathFinderBridge finder, NodeEvaluator evaluator, BinaryHeap open, Node start,
                               float maxRange, int accuracy, float multiplier, Target single, BlockPos position,
                               PathScratch many, Map<Target, BlockPos> byTarget) {
        ProfilerFiller profiler = Profiler.get();
        profiler.push("find_path");
        profiler.markForCharting(MetricCategory.PATH_FINDING);
        int count = many == null ? 1 : byTarget.size();
        Node[] neighbors = (Node[]) finder.marrow$neighbors();
        start.g = 0.0f;
        start.h = bestH(start, single, many, count);
        start.f = start.h;
        open.clear();
        open.insert(start);
        boolean debug = ((BooleanSupplier) finder.marrow$captureDebug()).getAsBoolean();
        Set<Node> closed = debug ? new HashSet<>() : Set.of();
        int visited = 0;
        int reached = 0;
        int maxVisited = (int) (finder.marrow$maxVisitedNodes() * multiplier);
        while (!open.isEmpty() && ++visited < maxVisited) {
            Node cur = open.pop();
            cur.closed = true;
            if (many == null) {
                if (cur.distanceManhattan(single) <= accuracy) {
                    single.setReached();
                    reached = 1;
                }
            } else {
                for (int i = 0; i < count; i++) {
                    Target target = many.targets[i];
                    if (cur.distanceManhattan(target) <= accuracy) {
                        target.setReached();
                        many.reached[i] = true;
                        reached++;
                    }
                }
            }
            if (reached != 0) break;
            if (debug) closed.add(cur);
            if (cur.distanceTo(start) >= maxRange) continue;
            int n = evaluator.getNeighbors(neighbors, cur);
            for (int i = 0; i < n; i++) {
                Node next = neighbors[i];
                float distance = finder.marrow$distance(cur, next);
                next.walkedDistance = cur.walkedDistance + distance;
                float cost = cur.g + distance + next.costMalus;
                if (next.walkedDistance < maxRange && (!next.inOpenSet() || cost < next.g)) {
                    next.cameFrom = cur;
                    next.g = cost;
                    next.h = bestH(next, single, many, count) * 1.5f;
                    if (next.inOpenSet()) {
                        open.changeCost(next, next.g + next.h);
                    } else {
                        next.f = next.g + next.h;
                        open.insert(next);
                    }
                }
            }
        }
        Path path = many == null
            ? reconstructPathFast(single.getBestNode(), position, reached != 0)
            : selectPath(many, byTarget, reached);
        profiler.pop();
        if (debug && path != null) {
            Map<Target, BlockPos> debugMap = byTarget;
            if (many == null) {
                debugMap = new HashMap<>(2);
                debugMap.put(single, position);
            }
            finder.marrow$setDebug(path, List.of(open.getHeap()), List.copyOf(closed), debugMap.keySet());
        }
        return path;
    }

    private static float bestH(Node node, Target single, PathScratch many, int count) {
        if (many == null) {
            float distance = node.distanceTo(single);
            single.updateBest(distance, node);
            return Math.min(distance, Float.MAX_VALUE);
        }
        float best = Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            Target target = many.targets[i];
            float distance = node.distanceTo(target);
            target.updateBest(distance, node);
            best = Math.min(distance, best);
        }
        return best;
    }

    private static Path selectPath(PathScratch many, Map<Target, BlockPos> byTarget, int reached) {
        Path best = null;
        int count = byTarget.size();
        if (reached > 1) {
            // Vanilla uses a separately sized HashSet for simultaneous arrivals.
            Set<Target> arrivals = new HashSet<>(count);
            for (int i = 0; i < count; i++) {
                if (many.reached[i]) arrivals.add(many.targets[i]);
            }
            for (Target target : arrivals) {
                Path candidate = reconstructPathFast(target.getBestNode(), byTarget.get(target), true);
                if (best == null || candidate.getNodeCount() < best.getNodeCount()) best = candidate;
            }
            return best;
        }
        for (int i = 0; i < count; i++) {
            if (reached == 1 && !many.reached[i]) continue;
            Path candidate = reconstructPathFast(many.targets[i].getBestNode(), many.positions[i], reached == 1);
            if (reached == 1) return candidate;
            int order = best == null ? -1 : Double.compare(candidate.getDistToTarget(), best.getDistToTarget());
            if (order < 0 || (order == 0 && candidate.getNodeCount() < best.getNodeCount())) best = candidate;
        }
        return best;
    }

    private static Path reconstructPathFast(Node node, BlockPos position, boolean reached) {
        List<Node> nodes = new ArrayList<>();
        do {
            nodes.add(node);
            node = node.cameFrom;
        } while (node != null);
        Collections.reverse(nodes);
        return new Path(nodes, position, reached);
    }

    private static final class BrainScratch {
        BehaviorControl<?>[] buf = new BehaviorControl<?>[8];
        boolean inUse;
    }

    public static void tickEachRunningBehavior(Object self, ServerLevel level, LivingEntity entity) {
        if (STATS) EntityAiAccelState.brainTickCalls.increment();
        runBehaviors((BrainBridge) self, level, entity, level.getGameTime(), false);
    }

    public static void stopAll(Object self, ServerLevel level, LivingEntity entity) {
        if (STATS) EntityAiAccelState.brainStopAllCalls.increment();
        runBehaviors((BrainBridge) self, level, entity, entity.level().getGameTime(), true);
    }

    /** Capture the whole snapshot before invoking callbacks, even when a callback re-enters the brain. */
    @SuppressWarnings("unchecked")
    static void runBehaviors(BrainBridge brain, ServerLevel level, LivingEntity entity, long time, boolean stop) {
        BrainScratch scratch = (BrainScratch) brain.marrow$getBrainScratch();
        if (scratch == null) {
            scratch = new BrainScratch();
            brain.marrow$setBrainScratch(scratch);
        }
        Map<?, Map<?, Set<BehaviorControl<?>>>> priorities =
            (Map<?, Map<?, Set<BehaviorControl<?>>>>) brain.marrow$availableBehaviorsByPriority();
        ObjectArrayList<BehaviorControl<?>> nested = scratch.inUse ? new ObjectArrayList<>() : null;
        scratch.inUse = true;
        int count = 0;
        try {
            for (Map<?, Set<BehaviorControl<?>>> activities : priorities.values()) {
                for (Set<BehaviorControl<?>> behaviors : activities.values()) {
                    for (BehaviorControl<?> behavior : behaviors) {
                        if (behavior.getStatus() != Behavior.Status.RUNNING) continue;
                        if (nested != null) {
                            nested.add(behavior);
                        } else {
                            if (count == scratch.buf.length) scratch.buf = Arrays.copyOf(scratch.buf, count * 2);
                            scratch.buf[count] = behavior;
                        }
                        count++;
                    }
                }
            }
            for (int i = 0; i < count; i++) {
                BehaviorControl<LivingEntity> behavior =
                    (BehaviorControl<LivingEntity>) (nested == null ? scratch.buf[i] : nested.get(i));
                if (stop) behavior.doStop(level, entity, time);
                else behavior.tickOrStop(level, entity, time);
            }
        } finally {
            if (nested == null) {
                if (scratch.buf.length > 64) scratch.buf = new BehaviorControl<?>[8];
                else Arrays.fill(scratch.buf, 0, count, null);
                scratch.inUse = false;
            }
        }
    }

    public static int getEffectiveRange(Object self) {
        TrackedEntityBridge tracked = (TrackedEntityBridge) self;
        Entity entity = (Entity) tracked.marrow$entity();
        int range = tracked.marrow$range();
        List<Entity> passengers = entity.getPassengers();
        if (passengers.isEmpty()) {
            if (STATS) EntityAiAccelState.trackedRangeEmptyFastCalls.increment();
        } else {
            if (STATS) EntityAiAccelState.trackedRangePassengerCalls.increment();
            range = passengerRange(passengers, range);
        }
        return tracked.marrow$scaledRange(range);
    }

    private static int passengerRange(List<Entity> passengers, int range) {
        for (int i = 0; i < passengers.size(); i++) {
            Entity passenger = passengers.get(i);
            range = Math.max(range, passenger.getType().clientTrackingRange() * 16);
            List<Entity> nested = passenger.getPassengers();
            if (!nested.isEmpty()) range = passengerRange(nested, range);
        }
        return range;
    }

    public static boolean exists(Object self, BlockPos pos, Predicate<Holder<PoiType>> type) {
        PoiSection rawSection = load((PoiManagerBridge) self, SectionPos.asLong(pos)).orElse(null);
        if (rawSection != null && rawSection.getClass() == PoiSection.class
            && rawSection instanceof PoiSectionBridge section) {
            return poiSectionExists(section, pos, type);
        }
        if (rawSection != null) return rawSection.exists(pos, type);
        if (STATS) EntityAiAccelState.poiExistsCalls.increment();
        return false;
    }

    public static boolean poiSectionExists(Object self, BlockPos pos, Predicate<Holder<PoiType>> type) {
        if (STATS) EntityAiAccelState.poiExistsCalls.increment();
        Short2ObjectMap<?> records = (Short2ObjectMap<?>) ((PoiSectionBridge) self).marrow$records();
        PoiRecord record = (PoiRecord) records.get(SectionPos.sectionRelativePos(pos));
        Objects.requireNonNull(type);
        return record != null && type.test(record.getPoiType());
    }

    @SuppressWarnings("unchecked")
    private static Optional<PoiSection> load(PoiManagerBridge manager, long key) {
        return (Optional<PoiSection>) manager.marrow$getOrLoad(key);
    }

    @SuppressWarnings("unchecked")
    private static Map<Holder<PoiType>, Set<PoiRecord>> byType(PoiSectionBridge section) {
        return (Map<Holder<PoiType>, Set<PoiRecord>>) section.marrow$byType();
    }

    private static boolean inSquare(BlockPos pos, BlockPos origin, int radius) {
        return Math.abs(pos.getX() - origin.getX()) <= radius && Math.abs(pos.getZ() - origin.getZ()) <= radius;
    }

    public static long getCountInRange(Object self, Predicate<Holder<PoiType>> type, BlockPos origin,
                                       int radius, Occupancy occupancy) {
        return scan((PoiManagerBridge) self, type, origin, radius, occupancy, null);
    }

    public static Optional<BlockPos> find(Object self, Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter,
                                          BlockPos origin, int radius, Occupancy occupancy) {
        return position(selectPoi(self, type, Objects.requireNonNull(filter), origin, radius, occupancy, false));
    }

    public static Optional<BlockPos> findClosest(Object self, Predicate<Holder<PoiType>> type,
                                                 BlockPos origin, int radius, Occupancy occupancy) {
        return position(selectPoi(self, type, null, origin, radius, occupancy, true));
    }

    public static Optional<BlockPos> findClosest(Object self, Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter,
                                                 BlockPos origin, int radius, Occupancy occupancy) {
        return position(selectPoi(self, type, Objects.requireNonNull(filter), origin, radius, occupancy, true));
    }

    public static Optional<Pair<Holder<PoiType>, BlockPos>> findClosestWithType(
        Object self, Predicate<Holder<PoiType>> type, BlockPos origin, int radius, Occupancy occupancy
    ) {
        PoiRecord best = selectPoi(self, type, null, origin, radius, occupancy, true);
        return best == null ? Optional.empty() : Optional.of(Pair.of(best.getPoiType(), best.getPos()));
    }

    private static Optional<BlockPos> position(PoiRecord record) {
        return record == null ? Optional.empty() : Optional.of(record.getPos());
    }

    private static PoiRecord selectPoi(Object self, Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter,
                                       BlockPos origin, int radius, Occupancy occupancy, boolean closest) {
        Selection selection = new Selection(filter, closest);
        scan((PoiManagerBridge) self, type, origin, radius, occupancy, selection);
        return selection.best;
    }

    private static final class Selection {
        final Predicate<BlockPos> filter;
        final boolean closest;
        PoiRecord best;

        Selection(Predicate<BlockPos> filter, boolean closest) {
            this.filter = filter;
            this.closest = closest;
        }

        boolean accept(PoiRecord record, BlockPos pos, BlockPos origin) {
            if (filter != null && !filter.test(pos)) return false;
            // Any predicate callback can move a mutable origin. Compare both positions against its current value.
            if (best == null || Double.compare(pos.distSqr(origin), best.getPos().distSqr(origin)) < 0) {
                best = record;
            }
            return !closest;
        }
    }

    /** ChunkPos.rangeClosed advances X first. A null selection requests only the count. */
    private static long scan(PoiManagerBridge manager, Predicate<Holder<PoiType>> type, BlockPos origin,
                             int radius, Occupancy occupancy, Selection selection) {
        if (STATS) EntityAiAccelState.poiDirectTerminalCalls.increment();
        LevelHeightAccessor height = (LevelHeightAccessor) manager.marrow$levelHeightAccessor();
        int k = Math.floorDiv(radius, 16) + 1;
        int x = SectionPos.blockToSectionCoord(origin.getX());
        int z = SectionPos.blockToSectionCoord(origin.getZ());
        int minX = x - k, maxX = x + k;
        int minZ = z - k, maxZ = z + k;
        if (minX > maxX || minZ > maxZ) {
            Stream<PoiRecord> records = ((PoiManager) manager).getInRange(type, origin, radius, occupancy);
            if (selection == null) return records.count();
            records.anyMatch(record -> selection.accept(record, record.getPos(), origin));
            return 0;
        }
        int radiusSq = radius * radius;
        long count = 0;
        for (int cz = minZ; ; cz++) {
            for (int cx = minX; ; cx++) {
                int min = height.getMinSectionY();
                int max = height.getMaxSectionY();
                for (long y = min; y <= max; y++) {
                    PoiSection raw = load(manager, SectionPos.asLong(cx, (int) y, cz)).orElse(null);
                    if (raw == null) continue;
                    if (raw.getClass() != PoiSection.class || !(raw instanceof PoiSectionBridge section)) {
                        // The optional section patch may be absent even when the manager is patched.
                        try (Stream<PoiRecord> records = raw.getRecords(type, occupancy)) {
                            for (Iterator<PoiRecord> it = records.iterator(); it.hasNext();) {
                                PoiRecord record = it.next();
                                BlockPos pos = record.getPos();
                                if (!inSquare(pos, origin, radius)) continue;
                                double distance = pos.distSqr(origin);
                                if (!(distance <= radiusSq)) continue;
                                if (selection == null) count++;
                                else if (selection.accept(record, pos, origin)) return 0;
                            }
                        }
                        continue;
                    }
                    Predicate<? super PoiRecord> occupied = occupancy.getTest();
                    for (var entry : byType(section).entrySet()) {
                        if (!type.test(entry.getKey())) continue;
                        for (PoiRecord record : entry.getValue()) {
                            if (!occupied.test(record)) continue;
                            BlockPos pos = record.getPos();
                            if (!inSquare(pos, origin, radius)) continue;
                            double distance = pos.distSqr(origin);
                            if (!(distance <= radiusSq)) continue;
                            if (selection == null) count++;
                            else if (selection.accept(record, pos, origin)) return 0;
                        }
                    }
                }
                if (cx == maxX) break;
            }
            if (cz == maxZ) break;
        }
        return count;
    }

    public static Stream<PoiRecord> getInChunk(Object self, Predicate<Holder<PoiType>> type,
                                                ChunkPos chunk, Occupancy occupancy) {
        if (STATS) EntityAiAccelState.poiStreamCalls.increment();
        PoiManagerBridge manager = (PoiManagerBridge) self;
        LevelHeightAccessor height = (LevelHeightAccessor) manager.marrow$levelHeightAccessor();
        return IntStream.rangeClosed(height.getMinSectionY(), height.getMaxSectionY())
            .mapToObj(y -> load(manager, SectionPos.asLong(chunk.x(), y, chunk.z())))
            .filter(Optional::isPresent)
            .flatMap(section -> section.get().getRecords(type, occupancy));
    }
}
