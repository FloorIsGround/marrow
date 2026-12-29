package com.marrow.mc264;

import static com.marrow.mc264.EntityAiAccelParityTest.*;
import static net.minecraft.world.level.pathfinder.PathType.*;

import com.marrow.hostcore.Mc264EntityAiAccelHooks.PathFinderBridge;
import com.marrow.hostcore.Mc264EntityAiAccelHooks.WalkNodeEvaluatorBridge;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2BooleanMap;
import java.lang.reflect.Method;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;

/** Real evaluator entry points with deterministic level reads and a finite search graph. */
final class EntityAiPathParity {
    private EntityAiPathParity() {}

    private static final class Region extends PathNavigationRegion {
        int collisions;
        BlockState state;
        Map<BlockPos, BlockState> blocks;

        private Region() { super(null, null, null); }
        @Override public int getMinY() { return -64; }
        @Override public BlockState getBlockState(BlockPos pos) {
            if (blocks != null) return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            return state;
        }
        @Override public boolean noCollision(Entity entity, AABB box) {
            collisions++;
            return box.minX < 0;
        }
    }

    private static final class Cells extends PathfindingContext {
        final Map<BlockPos, PathType> types = new HashMap<>();

        Cells(Region level, Mob mob) { super(level, mob); }
        @Override public PathType getPathTypeFromState(int x, int y, int z) {
            return types.getOrDefault(new BlockPos(x, y, z), OPEN);
        }
    }

    private static class Walk extends WalkNodeEvaluator {
        Walk(Cells cells, Mob subject, int width, int height, int depth) {
            currentContext = cells;
            mob = subject;
            entityWidth = width;
            entityHeight = height;
            entityDepth = depth;
        }

        static PathType state(Region region) { return getPathTypeFromState(region, BlockPos.ZERO); }
        PathType cached() { return getCachedPathType(-5, -1, 6); }

        PathType evaluate(String label) {
            return parity(label, () -> getPathTypeOfMob(currentContext, 0, 0, 0, mob));
        }
    }

    static void run() throws Exception {
        var region = allocate(Region.class);
        states(region);
        Mob mob = allocate(Zombie.class);
        set(mob, Entity.class, "blockPosition", new BlockPos(10, 10, 10));
        set(mob, Mob.class, "pathfindingMalus", new EnumMap<PathType, Float>(PathType.class));
        var cells = new Cells(region, mob);
        terrain(cells);
        volumes(region, mob);
        dispatch(region, cells, mob);
        caches(region, cells, mob);
        searches();
    }

    private static void states(Region region) {
        var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA,
            List.of(ServerPacksSource.createVanillaPackSource().fullResources()))) {
            for (var pending : TagLoader.loadTagsForExistingRegistries(resources, registries)) pending.apply();
        }
        check(PathType.values().length == 27, "path type count");
        EntityAiAccelState.aiAccel = false;
        check(Arrays.equals(EntityAiAccelRuntime.pathTypeValuesForState(), PathType.values()), "vanilla values");
        EntityAiAccelState.aiAccel = true;
        var tagged = List.of(OPEN, DROP_DOWN, POWDER_SNOW, RAIL, DAMAGING, LEAVES, STICKY, AVOID_IN_AIR, DAMAGE_CAUTIOUS);
        check(Arrays.asList(EntityAiAccelRuntime.pathTypeValuesForState()).equals(tagged), "tag order");
        var observed = EnumSet.noneOf(PathType.class);
        var types = PathType.values();
        int states = 0;
        for (var block : BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                states++;
                for (PathType type : types) {
                    if (type.isForState(state)) {
                        observed.add(type);
                        if (!tagged.contains(type)) throw new AssertionError(type + " unexpectedly matched " + state);
                    }
                }
                region.state = state;
                EntityAiAccelState.aiAccel = false;
                PathType vanilla = Walk.state(region);
                EntityAiAccelState.aiAccel = true;
                PathType fast = Walk.state(region);
                check(vanilla == fast, vanilla == fast ? "" : state + ": " + vanilla + " != " + fast);
            }
        }
        check(observed.equals(EnumSet.copyOf(tagged)), "bound path tags " + observed);
        check(EntityAiAccelState.pathTypeValuesCalls.sum() == states + 1L, "one accelerated lookup per state");
        System.out.println("[EntityAiAccelParityTest] classified " + states + " block states");
    }

    private static void terrain(Cells cells) {
        var walk = new WalkNodeEvaluator();
        var amphibian = new AmphibiousNodeEvaluator(false);
        for (PathType below : PathType.values()) {
            cells.types.clear();
            cells.types.put(BlockPos.ZERO.below(), below);
            for (PathType neighbor : List.of(OPEN, DAMAGING, FIRE, LAVA, WATER, DAMAGE_CAUTIOUS)) {
                cells.types.put(BlockPos.ZERO.east(), neighbor);
                PathType land = parity("floor " + below + "/" + neighbor, () -> walk.getPathType(cells, 0, 0, 0));
                check(land == parity("amphibious floor " + below + "/" + neighbor,
                    () -> amphibian.getPathType(cells, 0, 0, 0)), "non-water center");
            }
        }
        cells.types.clear();
        int min = cells.level().getMinY();
        cells.types.put(new BlockPos(0, min - 1, 0), FIRE);
        check(parity("min Y", () -> walk.getPathType(cells, 0, min, 0)) == OPEN, "ignore below world");
        for (PathType center : PathType.values()) {
            cells.types.put(BlockPos.ZERO, center);
            PathType land = parity("center " + center, () -> walk.getPathType(cells, 0, 0, 0));
            check(land == parity("amphibious center " + center, () -> amphibian.getPathType(cells, 0, 0, 0)),
                "clear neighbors " + center);
        }
        cells.types.put(BlockPos.ZERO, WATER);
        for (Direction direction : Direction.values()) {
            BlockPos side = BlockPos.ZERO.relative(direction);
            cells.types.put(side, BLOCKED);
            check(parity("border " + direction, () -> amphibian.getPathType(cells, 0, 0, 0)) == WATER_BORDER,
                "water border " + direction);
            cells.types.remove(side);
        }
    }

    private static WalkNodeEvaluator exactWalk(Mob subject, int width, int height, int depth) {
        var evaluator = new WalkNodeEvaluator();
        set(evaluator, NodeEvaluator.class, "mob", subject);
        set(evaluator, NodeEvaluator.class, "entityWidth", width);
        set(evaluator, NodeEvaluator.class, "entityHeight", height);
        set(evaluator, NodeEvaluator.class, "entityDepth", depth);
        return evaluator;
    }

    private static PathType evalExact(String label, WalkNodeEvaluator evaluator, PathfindingContext ctx, Mob mob) {
        long before = EntityAiAccelState.pathEvalMobCalls.sum();
        PathType result = parity(label, () -> evaluator.getPathTypeOfMob(ctx, 0, 0, 0, mob));
        check(EntityAiAccelState.pathEvalMobCalls.sum() == before + 1, label + " must hit accelerated pathEvalMob");
        return result;
    }

    private static void volumes(Region region, Mob mob) {
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        region.blocks = blocks;
        try {
            var standard = new PathfindingContext(region, mob);
            var unit = exactWalk(mob, 1, 1, 1);
            BlockState woodClosed = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false);
            BlockState woodOpen = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true);
            BlockState ironClosed = Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false);
            for (boolean pass : new boolean[] { false, true }) {
                for (boolean open : new boolean[] { false, true }) {
                    unit.setCanPassDoors(pass);
                    unit.setCanOpenDoors(open);
                    for (BlockState door : List.of(woodClosed, woodOpen, ironClosed)) {
                        blocks.clear();
                        blocks.put(BlockPos.ZERO, door);
                        evalExact("door " + door + "/" + pass + "/" + open, unit, standard, mob);
                    }
                }
            }
            blocks.clear();
            blocks.put(BlockPos.ZERO, Blocks.RAIL.defaultBlockState());
            for (BlockPos rail : List.of(mob.blockPosition(), mob.blockPosition().below())) {
                blocks.put(rail, Blocks.RAIL.defaultBlockState());
                check(evalExact("on rail " + rail, unit, standard, mob) == RAIL, "passable rail");
                blocks.remove(rail);
            }
            check(evalExact("off rail", unit, standard, mob) == UNPASSABLE_RAIL, "unpassable rail");

            var tall = exactWalk(mob, 1, 2, 1);
            blocks.put(BlockPos.ZERO.above(), Blocks.OAK_FENCE.defaultBlockState());
            check(evalExact("fence over rail", tall, standard, mob) == FENCE, "fence precedence");

            blocks.clear();
            blocks.put(BlockPos.ZERO, Blocks.FIRE.defaultBlockState());
            blocks.put(BlockPos.ZERO.above(), Blocks.WATER.defaultBlockState());
            mob.setPathfindingMalus(WATER, -2);
            mob.setPathfindingMalus(FIRE, -1);
            check(evalExact("negative", tall, standard, mob) == WATER, "first negative by ordinal");
            mob.setPathfindingMalus(WATER, 5);
            mob.setPathfindingMalus(FIRE, 5);
            check(evalExact("tie", tall, standard, mob) == FIRE, "last positive tie by ordinal");

            blocks.clear();
            blocks.put(new BlockPos(0, -1, 1), Blocks.STONE.defaultBlockState());
            var deep = exactWalk(mob, 1, 1, 2);
            check(evalExact("zero tie", deep, standard, mob) == OPEN, "open origin");

            check(evalExact("zero width", exactWalk(mob, 0, 1, 1), standard, mob) == BLOCKED, "empty volume");

            blocks.clear();
            blocks.put(new BlockPos(1, 1, 1), Blocks.FIRE.defaultBlockState());
            var large = exactWalk(mob, 2, 2, 2);
            mob.setPathfindingMalus(BIG_MOBS_CLOSE_TO_DANGER, 1);
            check(evalExact("large", large, standard, mob) == BIG_MOBS_CLOSE_TO_DANGER, "big mob danger");
            mob.setPathfindingMalus(BIG_MOBS_CLOSE_TO_DANGER, 5);
            check(evalExact("threshold", large, standard, mob) == FIRE, "big mob threshold");
        } finally {
            region.blocks = null;
        }
    }

    private static void dispatch(Region region, Cells cells, Mob mob) {
        region.state = Blocks.STONE.defaultBlockState();
        var standard = new PathfindingContext(region, mob);
        for (var evaluator : List.of(new WalkNodeEvaluator(), new AmphibiousNodeEvaluator(false), new FlyNodeEvaluator())) {
            set(evaluator, NodeEvaluator.class, "mob", mob);
            for (String field : List.of("entityWidth", "entityHeight", "entityDepth")) {
                set(evaluator, NodeEvaluator.class, field, 1);
            }
            long before = EntityAiAccelState.pathEvalMobCalls.sum();
            parity("standard evaluator", () -> evaluator.getPathTypeOfMob(standard, 0, 0, 0, mob));
            parity("custom context", () -> evaluator.getPathTypeOfMob(cells, 0, 0, 0, mob));
            check(EntityAiAccelState.pathEvalMobCalls.sum() == before + 1, "standard context only");
        }
        Walk volume = new Walk(cells, mob, 1, 1, 1) {
            @Override public Set<PathType> getPathTypeWithinMobBB(PathfindingContext ctx, int x, int y, int z) {
                return EnumSet.of(STICKY);
            }
        };
        check(parity("volume override", () -> volume.getPathTypeOfMob(standard, 0, 0, 0, mob)) == STICKY,
            "virtual volume result");
        Walk doors = new Walk(cells, mob, 1, 1, 1) {
            @Override public PathType getPathType(PathfindingContext ctx, int x, int y, int z) {
                setCanPassDoors(true);
                return DOOR_OPEN;
            }
        };
        check(parity("door callback order", () -> {
            doors.setCanPassDoors(false);
            return doors.getPathTypeOfMob(standard, 0, 0, 0, mob);
        }) == DOOR_OPEN, "door state read after callback");
        check(parity("amphibious center reads", () -> {
            var ctx = new PathfindingContext(region, mob) {
                int reads;
                @Override public PathType getPathTypeFromState(int x, int y, int z) {
                    return ++reads == 1 ? BLOCKED : FIRE;
                }
            };
            PathType result = new AmphibiousNodeEvaluator(false).getPathType(ctx, 0, 0, 0);
            check(ctx.reads == 2, "non-water center read twice");
            return result;
        }) == FIRE, "second lookup supplies result");
    }

    @SuppressWarnings("unchecked")
    private static void caches(Region region, Cells cells, Mob mob) throws Exception {
        Method collision = method(WalkNodeEvaluator.class, "hasCollisions", AABB.class);
        for (boolean fast : new boolean[] { false, true }) {
            EntityAiAccelState.aiAccel = fast;
            int[] computations = { 0 };
            Walk walk = new Walk(cells, mob, 1, 1, 1) {
                @Override public PathType getPathTypeOfMob(PathfindingContext ctx, int x, int y, int z, Mob subject) {
                    computations[0]++;
                    return WALKABLE;
                }
            };
            check(walk.cached() == WALKABLE && walk.cached() == WALKABLE && computations[0] == 1, "cached path");
            for (PathType def : new PathType[] { null, FIRE }) {
                Walk nullable = new Walk(cells, mob, 1, 1, 1) {
                    @Override public PathType getPathTypeOfMob(PathfindingContext ctx, int x, int y, int z, Mob subject) {
                        computations[0]++;
                        return null;
                    }
                };
                computations[0] = 0;
                var bridge = (WalkNodeEvaluatorBridge) nullable;
                ((Long2ObjectMap<PathType>) bridge.marrow$pathTypesCache()).defaultReturnValue(def);
                check(nullable.cached() == null && nullable.cached() == null && computations[0] == 1,
                    "null cache entry with default " + def);
            }
            var cache = (Object2BooleanMap<AABB>) ((WalkNodeEvaluatorBridge) walk).marrow$collisionCache();
            cache.defaultReturnValue(true);
            int before = region.collisions;
            for (int x : new int[] { -1, 1 }) {
                for (int repeat = 0; repeat < 2; repeat++) {
                    var box = new AABB(x, 0, 0, x + 1, 1, 1);
                    check((boolean) collision.invoke(walk, box) == (x > 0), "collision " + x);
                }
            }
            check(region.collisions == before + 2, "both collision outcomes cached");
        }
    }

    private static final class Maze extends WalkNodeEvaluator {
        private static final List<String> ROWS = List.of(
            ".......", ".###.#.", ".#...#.", "...#...", ".#.#.#.", ".###.#.", ".....#.");
        int doneCalls;
        int starts;
        boolean nullStart;
        boolean duplicate;

        @Override public void prepare(PathNavigationRegion region, Mob subject) { nodes.clear(); }
        @Override public void done() { doneCalls++; }
        @Override public Node getStart() { starts++; return nullStart ? null : getNode(0, 0, 0); }
        @Override public Target getTarget(double x, double y, double z) {
            return duplicate ? new Target(0, 0, 0) : new Target((int) x, (int) y, (int) z);
        }
        @Override public int getNeighbors(Node[] out, Node node) {
            int count = 0;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                int x = node.x + side.getStepX();
                int z = node.z + side.getStepZ();
                if (x < 0 || x >= 7 || z < 0 || z >= 7 || ROWS.get(z).charAt(x) == '#') continue;
                Node next = getNode(x, 0, z);
                if (next.closed) continue;
                next.costMalus = x == 2 && z == 0 ? 6.5f : 0;
                out[count++] = next;
            }
            return count;
        }
    }

    private static void searches() {
        Maze maze = new Maze();
        var options = List.of(new BlockPos(6, 0, 0), new BlockPos(0, 0, 6), new BlockPos(3, 0, 3),
            new BlockPos(6, 0, 6), new BlockPos(4, 0, 2));
        for (int limit : new int[] { 1, 7, 100 }) {
            for (boolean custom : new boolean[] { false, true }) {
                PathFinder finder = custom ? new PathFinder(maze, limit) {
                    @Override protected float distance(Node from, Node to) { return 2.0f * from.distanceToXZ(to); }
                } : new PathFinder(maze, limit);
                for (int size : new int[] { 0, 1, 2, 3, 5, 2 }) {
                    var targets = new LinkedHashSet<>(options.subList(0, size));
                    for (int accuracy : new int[] { 0, 1, 6 }) {
                        for (float range : new float[] { 1, 6, 64 }) {
                            for (boolean debug : new boolean[] { false, true }) {
                                finder.setCaptureDebug(() -> debug);
                                compareSearch(maze, finder, targets, range, accuracy, debug);
                            }
                        }
                    }
                }
            }
        }
        PathFinder finder = new PathFinder(maze, 32);
        nestedSearches(maze, finder, options);
        int done = maze.doneCalls;
        var pair = new LinkedHashSet<>(options.subList(0, 2));
        String duplicate = null;
        for (boolean fast : new boolean[] { false, true }) {
            EntityAiAccelState.aiAccel = fast;
            maze.nullStart = true;
            check(finder.findPath(null, null, pair, 10, 0, 1) == null && maze.doneCalls == done, "null start");
            Set<BlockPos> unreadable = new AbstractSet<>() {
                @Override public Iterator<BlockPos> iterator() { throw new AssertionError("early iterator"); }
                @Override public int size() { throw new AssertionError("early size"); }
                @Override public boolean isEmpty() { throw new AssertionError("early isEmpty"); }
            };
            check(finder.findPath(null, null, unreadable, 10, 0, 1) == null, "null start ignores positions");
            check(finder.findPath(null, null, null, 10, 0, 1) == null, "null start ignores null positions");
            maze.nullStart = false;
            int starts = maze.starts;
            try {
                finder.findPath(null, null, null, 10, 0, 1);
                throw new AssertionError("null positions accepted");
            } catch (NullPointerException expected) {
                check(maze.starts == starts + 1 && maze.doneCalls == done, "null positions after start");
            }
            maze.duplicate = true;
            try {
                finder.findPath(null, null, pair, 10, 0, 1);
                throw new AssertionError("accepted duplicate target");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().startsWith("Duplicate key ") && maze.doneCalls == done, "duplicate target");
                if (fast) check(expected.getMessage().equals(duplicate), "duplicate diagnostic");
                duplicate = expected.getMessage();
            }
        }
    }

    private static void nestedSearches(Maze maze, PathFinder finder, List<BlockPos> options) {
        var outer = new LinkedHashSet<>(options.subList(0, 3));
        var inner = new LinkedHashSet<>(options.subList(3, 5));
        var bridge = (PathFinderBridge) finder;
        for (int size : new int[] { 2, 5 }) {
            int before = maze.doneCalls;
            parity("reentrant search " + size, () -> {
                finder.setCaptureDebug(() -> {
                    finder.setCaptureDebug(() -> false);
                    var positions = size == 2 ? inner : new LinkedHashSet<>(options);
                    Object scratch = bridge.marrow$getPfScratch();
                    Path nested = finder.findPath(null, null, positions, 32, 0, 1);
                    check(positions.contains(nested.getTarget()) && bridge.marrow$getPfScratch() == scratch,
                        "nested search keeps owner scratch");
                    return true;
                });
                Path path = finder.findPath(null, null, outer, 32, 0, 1);
                check(outer.contains(path.getTarget()), "outer target retained");
                return List.of(path.getTarget(), path.canReach(), path.getNodeCount(), path.debugData());
            });
            check(maze.doneCalls == before + 4, "nested done");
        }
        Object retained = bridge.marrow$getPfScratch();
        Set<BlockPos> large = new LinkedHashSet<>();
        for (int i = 0; i < 65; i++) large.add(new BlockPos(i, 0, 0));
        finder.findPath(null, null, large, 32, 0, 1);
        check(retained != null && bridge.marrow$getPfScratch() == retained, "large search is temporary");
    }

    private static void compareSearch(Maze maze, PathFinder finder, Set<BlockPos> targets, float range,
                                      int accuracy, boolean debug) {
        int before = maze.doneCalls;
        long multi = EntityAiAccelState.pathFinderMultiTargetCalls.sum();
        EntityAiAccelState.aiAccel = false;
        Path vanilla = finder.findPath(null, null, targets, range, accuracy, 1);
        EntityAiAccelState.aiAccel = true;
        Path fast = finder.findPath(null, null, targets, range, accuracy, 1);
        String label = targets + " range=" + range + " accuracy=" + accuracy + " debug=" + debug;
        check(maze.doneCalls == before + 2, "done " + label);
        if (targets.isEmpty()) {
            check(vanilla == null && fast == null, "empty " + label);
            check(EntityAiAccelState.pathFinderMultiTargetCalls.sum() == multi + 1, "empty target search");
            return;
        }
        check(vanilla.sameAs(fast) && vanilla.canReach() == fast.canReach()
            && vanilla.getTarget().equals(fast.getTarget()) && vanilla.getDistToTarget() == fast.getDistToTarget(), label);
        check(Objects.equals(vanilla.debugData(), fast.debugData()) && (fast.debugData() != null) == debug, label);
        if (debug && targets.size() == 1) {
            for (Path path : List.of(vanilla, fast)) {
                var nodes = path.debugData().targetNodes();
                check(nodes.remove(nodes.iterator().next()) && nodes.isEmpty(), "mutable debug target");
            }
        }
        for (int i = 0; i < vanilla.getNodeCount(); i++) {
            Node a = vanilla.getNode(i);
            Node b = fast.getNode(i);
            check(a.g == b.g && a.h == b.h && a.f == b.f && a.costMalus == b.costMalus
                && a.walkedDistance == b.walkedDistance, "node " + i + ": " + label);
        }
    }
}
