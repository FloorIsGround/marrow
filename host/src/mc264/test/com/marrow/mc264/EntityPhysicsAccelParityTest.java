package com.marrow.mc264;

import static com.marrow.mc264.EntityPhysicsAccelRuntime.*;
import static com.marrow.mc264.EntityPhysicsAccelState.*;

import com.marrow.hostcore.ClassFileHooker;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.BlockCollisionsBridge;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.VoxelShapeBridge;
import com.marrow.hostcore.Mc264Hooks;
import com.marrow.hostcore.PerfAccelConfig;
import it.unimi.dsi.fastutil.doubles.AbstractDoubleList;
import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.IntPredicate;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.core.AxisCycle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.SliceShape;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class EntityPhysicsAccelParityTest {
    private static int checks;
    private static final double EPS = 1e-7;
    private static final double[] EDGE = {0.0, -0.0, EPS, -EPS, Math.nextUp(EPS), Math.nextDown(EPS),
        Math.nextDown(-EPS), Math.nextUp(-EPS), Double.MIN_VALUE, -Double.MIN_VALUE, Double.NaN,
        Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, -1, 1, Math.nextUp(1.0), Math.nextDown(1.0),
        1 - EPS, 1 + EPS, 0.5, -2, 2};

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static void exact(double expected, double actual, String what) {
        checks++;
        if (Double.doubleToRawLongBits(expected) != Double.doubleToRawLongBits(actual)) {
            throw new AssertionError(what + " expected " + expected + " got " + actual);
        }
    }

    // Vec3i and Mth static initialization needs Netty codecs and logging absent on CI.
    // Copy just the self-contained vanilla methods from the supplied jar, without <clinit>.
    private static MethodHandle vanilla(String path, String name, MethodType type) throws Exception {
        var cf = ClassFile.of();
        try (var in = EntityPhysicsAccelParityTest.class.getResourceAsStream("/net/minecraft/" + path + ".class")) {
            var method = cf.parse(in.readAllBytes()).methods().stream().filter(m -> m.methodName().equalsString(name)
                && m.methodType().equalsString(type.descriptorString())).findFirst().orElseThrow();
            byte[] bytes = cf.build(ClassDesc.of("com.marrow.mc264.PhysicsOracle"), b -> b.with(method));
            var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
            return lookup.findStatic(lookup.lookupClass(), name, type);
        }
    }

    private static MethodHandle pack;
    private static MethodHandle binary;

    private static long asLong(int x, int y, int z) throws Throwable {
        return (long) pack.invokeExact(x, y, z);
    }

    private static int search(int n, IntPredicate predicate) throws Throwable {
        return (int) binary.invokeExact(0, n, predicate) - 1;
    }

    private static void sections() throws Throwable {
        Random random = new Random(2641001);
        int[] edge = {-17, -16, -2, -1, 0, 1, 15, 16, 17};
        for (int x : new int[] {-2097152, 2097150, 2097151}) {
            for (int y : new int[] {-524288, 524287}) {
                for (int z : new int[] {-2097152, 2097151}) {
                    check(sectionKey(x, y, z) == asLong(x, y, z), "extreme key");
                    check(representable(x, y, z, x, y, z) == (x != 2097151), "exclusive X upper bound");
                }
            }
        }
        check(!representable(-2097153, 0, 0, 1, 1, 1) && !representable(0, -524289, 0, 1, 1, 1)
            && !representable(0, 0, -2097153, 1, 1, 1) && !representable(0, 0, 0, 1, 524288, 1)
            && !representable(0, 0, 0, 1, 1, 2097152), "overflow");
        for (int n = 0; n < 50_000; n++) {
            int x = n < edge.length ? edge[n] : random.nextInt(-20, 21);
            int y = random.nextInt(-20, 21), z = random.nextInt(-20, 21);
            int dx = random.nextInt(1, 6), dy = random.nextInt(1, 6), dz = random.nextInt(1, 6);
            if (n % 7 == 0) { x = y = z = -1; dx = dy = dz = 3; }
            if (n % 7 == 1) dx = dy = dz = 1;
            if (n % 7 == 2) dx = dy = dz = 5;
            int endY = y + dy - 1, endZ = z + dz - 1;
            check(representable(x, y, z, x + dx - 1, endY, endZ), "ordinary bounds");
            var ids = new LongAVLTreeSet();
            var hidden = new LongOpenHashSet();
            var empty = new LongOpenHashSet();
            for (int i = x; i < x + dx; i++) {
                ids.add(asLong(i, y - 1, z));
                ids.add(asLong(i, y, endZ + 1));
                for (int j = y; j <= endY; j++) for (int k = z; k <= endZ; k++) {
                    if (n % 2 == 0 && random.nextInt(5) != 0) continue;
                    long key = asLong(i, j, k);
                    ids.add(key);
                    if (random.nextInt(5) == 0) hidden.add(key);
                    if (random.nextInt(5) == 0) empty.add(key);
                }
            }
            var expected = new LongArrayList();
            for (int i = x; i < x + dx; i++) {
                var it = ids.subSet(asLong(i, 0, 0), asLong(i, -1, -1) + 1).iterator();
                while (it.hasNext()) {
                    long key = it.nextLong();
                    int j = (int) (key << 44 >> 44), k = (int) (key << 22 >> 42);
                    if (j >= y && j <= endY && k >= z && k <= endZ && !hidden.contains(key) && !empty.contains(key)) {
                        expected.add(key);
                    }
                }
            }
            for (int stop = 0; stop <= expected.size(); stop++) {
                int count = 0;
                scan:
                for (int i = x; i < x + dx; i++) for (int k = 0; k < dz; k++) for (int j = 0; j < dy; j++) {
                    long key = sectionKey(i, packedCoordinate(y, endY, j), packedCoordinate(z, endZ, k));
                    if (!ids.contains(key) || hidden.contains(key) || empty.contains(key)) continue;
                    check(count < expected.size() && key == expected.getLong(count), "section order");
                    if (count++ == stop) break scan;
                }
                check(count == Math.min(stop + 1, expected.size()), "abort prefix");
            }
        }
    }

    private static final class Trace extends AbstractDoubleList implements VoxelShapeBridge {
        final double[] points;
        int calls;
        Trace(int size) { points = new double[size + 1]; }
        @Override public int size() { return points.length; }
        @Override public double getDouble(int i) { calls = calls * 32 + i + 1; return points[i]; }
        @Override public Object marrow$shape() { throw new AssertionError(); }
        @Override public double marrow$get(Object axis, int i) { return getDouble(i); }

        void compare(double value) throws Throwable {
            calls = 0;
            int expected = search(size(), i -> value < getDouble(i));
            int trace = calls;
            calls = 0;
            check(searchIndex(size() - 1, value, this, null, null) == expected && calls == trace, "list lookup");
            calls = 0;
            check(searchIndex(size() - 1, value, null, this, null) == expected && calls == trace, "bridge lookup");
        }
    }

    private static int index(boolean cube, double v, double low, double high) throws Throwable {
        if (cube) return (int) Math.floor(Math.clamp(v, -1.0, 1.0));
        return search(2, i -> v < (i == 0 ? low : high));
    }

    private static void numeric() throws Throwable {
        Random random = new Random(2641002);
        for (int size : new int[] {0, 1, 2, 3, 4, 8, 16}) {
            Trace trace = new Trace(size);
            for (int order : new int[] {1, 0, -1}) {
                for (int i = 0; i <= size; i++) trace.points[i] = order * (i - size * 0.5);
                for (double knot : trace.points) {
                    trace.compare(knot);
                    trace.compare(Math.nextDown(knot));
                    trace.compare(Math.nextUp(knot));
                }
                for (double v : EDGE) trace.compare(v);
                for (int i = 0; i < 50_000; i++) trace.compare(Double.longBitsToDouble(random.nextLong()));
            }
        }
        for (boolean cube : new boolean[] {true, false}) {
            for (int i = 0; i < 100_000; i++) {
                double low = cube || i % 2 == 0 ? 0 : random.nextDouble(-3, 3);
                double high = cube || i % 2 == 0 ? 1 : low + random.nextDouble(0.01, 2);
                double min = i % 3 == 0 ? random.nextDouble(-4, 4) : EDGE[i % EDGE.length];
                double max = i % 3 == 0 ? min + random.nextDouble(2) : EDGE[(i / EDGE.length) % EDGE.length];
                if (min > max) { double tmp = min; min = max; max = tmp; }
                double move = i % 5 == 0 ? random.nextDouble(-5, 5) : EDGE[(i / (EDGE.length * EDGE.length)) % EDGE.length];
                check(unitIndex(cube, min, low, high) == index(cube, min, low, high), "unit index");
                int first = index(cube, min + EPS, low, high);
                int last = index(cube, max - EPS, low, high);
                check(overlapsUnit(cube, min, max, low, high) == (Math.max(0, first) < Math.min(1, last + 1)),
                    "orthogonal overlap");
                double expected = move;
                if (Math.abs(move) < EPS) expected = 0;
                else if (move > 0 && last + 1 == 0 && low - max >= -EPS) expected = Math.min(low - max, move);
                else if (move < 0 && first - 1 == 0 && high - min <= EPS) expected = Math.max(high - min, move);
                exact(expected, clipUnit(cube, min, max, low, high, move), "unit clip");
            }
        }
    }

    private static void gates() {
        boolean saved = physicsAccel;
        try {
            check(!saved && !isActive() && !isEntitySectionsEnabled() && !isBlockCollisionsEnabled()
                && !isVoxelShapesEnabled(), "default off");
            check(parseDisableSet(" Entity_sections, BLOCK_collisions,voxel_shapes,,entity_sections ")
                .equals(Set.of("entity_sections", "block_collisions", "voxel_shapes")), "ablation tokens");
            physicsAccel = true;
            for (String value : List.of("vanilla_parity", "off", "false")) {
                PerfAccelConfig.resetFromSystemProperties();
                check(isActive() && isEntitySectionsEnabled() && isBlockCollisionsEnabled() && isVoxelShapesEnabled(),
                    "enabled before " + value);
                PerfAccelConfig.applyConfig(value.equals("false") ? "vessel.enabled" : "vessel.profile", value);
                check(!isActive() && !isEntitySectionsEnabled() && !isBlockCollisionsEnabled()
                    && !isVoxelShapesEnabled(), value);
            }
        } finally {
            physicsAccel = saved;
            PerfAccelConfig.resetFromSystemProperties();
        }
    }

    private static void ablations() throws Exception {
        String old = System.getProperty("marrow.accel.disable");
        String oldPhys = System.getProperty("marrow.accel.physics");
        String oldForce = System.getProperty("marrow.accel.force");
        try {
            for (String token : List.of("entity_sections", "block_collisions", "voxel_shapes", "physics", "all")) {
                System.setProperty("marrow.accel.disable", token);
                Class<?> state = new PatchedLoader(false).loadClass(EntityPhysicsAccelState.class.getName());
                state.getField("physicsAccel").setBoolean(null, true);
                boolean all = token.equals("all") || token.equals("physics");
                for (var gate : Map.of("entity_sections", "isEntitySectionsEnabled",
                        "block_collisions", "isBlockCollisionsEnabled", "voxel_shapes", "isVoxelShapesEnabled").entrySet()) {
                    boolean enabled = (boolean) state.getMethod(gate.getValue()).invoke(null);
                    check(enabled == (!all && !token.equals(gate.getKey())), "ablation " + token + " " + gate.getKey());
                }
            }
            System.clearProperty("marrow.accel.disable");
            // Explicit opt-out overrides global -Dmarrow.accel.force=true.
            System.setProperty("marrow.accel.physics", "false");
            System.setProperty("marrow.accel.force", "true");
            Class<?> offState = new PatchedLoader(false).loadClass(EntityPhysicsAccelState.class.getName());
            check(offState.getField("EXPLICIT_OFF").getBoolean(null), "explicit off");
            check(!offState.getField("FORCE").getBoolean(null), "explicit off overrides force");
            check(!(boolean) offState.getMethod("isActive").invoke(null), "explicit off inactive");

            // Explicit opt-in enables FORCE and isActive without global force.
            System.setProperty("marrow.accel.physics", "true");
            System.clearProperty("marrow.accel.force");
            Class<?> onState = new PatchedLoader(false).loadClass(EntityPhysicsAccelState.class.getName());
            check(!onState.getField("EXPLICIT_OFF").getBoolean(null), "explicit on not off");
            check(onState.getField("FORCE").getBoolean(null), "explicit on force");
            check((boolean) onState.getMethod("isActive").invoke(null), "explicit on active");

            // Global -Dmarrow.accel.force=true enables FORCE when physics property is unset.
            System.clearProperty("marrow.accel.physics");
            System.setProperty("marrow.accel.force", "true");
            Class<?> forceState = new PatchedLoader(false).loadClass(EntityPhysicsAccelState.class.getName());
            check(!forceState.getField("EXPLICIT_OFF").getBoolean(null), "global force not off");
            check(forceState.getField("FORCE").getBoolean(null), "global force");
            check((boolean) forceState.getMethod("isActive").invoke(null), "global force active");
        } finally {
            if (old == null) System.clearProperty("marrow.accel.disable");
            else System.setProperty("marrow.accel.disable", old);
            if (oldPhys == null) System.clearProperty("marrow.accel.physics");
            else System.setProperty("marrow.accel.physics", oldPhys);
            if (oldForce == null) System.clearProperty("marrow.accel.force");
            else System.setProperty("marrow.accel.force", oldForce);
        }
    }

    public static void main(String[] args) throws Throwable {
        gates();
        ablations();
        pack = vanilla("core/SectionPos", "asLong", MethodType.methodType(long.class, int.class, int.class, int.class));
        binary = vanilla("util/Mth", "binarySearch", MethodType.methodType(int.class, int.class, int.class, IntPredicate.class));
        numeric();
        sections();
        ClassLoader cl = EntityPhysicsAccelParityTest.class.getClassLoader();
        boolean live = cl.getResource("org/apache/commons/lang3/StringEscapeUtils.class") != null
            && cl.getResource("org/slf4j/LoggerFactory.class") != null
            && cl.getResource("io/netty/handler/codec/ByteToMessageDecoder.class") != null;
        int pureChecks = checks;
        int runtimeChecks = live ? runPatched() : 0;
        System.out.println("[EntityPhysicsAccelParityTest] PASS (" + pureChecks + " pure checks, " + runtimeChecks
            + " live checks" + (live ? ")" : ", skipped Bootstrap on slim CP)"));
    }

    // Keep the entire game and adapter in one namespace, including package-private nested classes.
    private static final class PatchedLoader extends ClassLoader {
        private final java.lang.classfile.ClassHierarchyResolver resolver = ClassFileHooker.resolverFor(this);
        final Set<String> transformed = new java.util.HashSet<>();

        private final boolean shapesOnly;

        PatchedLoader(boolean shapesOnly) {
            this.shapesOnly = shapesOnly;
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("net.minecraft.") && !name.startsWith("com.marrow.mc264.")
                    && !name.startsWith("com.mojang.math.") && !name.startsWith("com.mojang.blaze3d.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    String key = name.replace('.', '/');
                    try (var in = getResourceAsStream(key + ".class")) {
                        if (in == null) throw new ClassNotFoundException(name);
                        byte[] bytes = in.readAllBytes();
                        if (shapesOnly ? key.equals(Mc264EntityPhysicsAccelHooks.CLS_SHAPES)
                                : Mc264EntityPhysicsAccelHooks.isTargetClass(key, false)) {
                            if (Mc264Hooks.isTargetClass(key, false)) {
                                bytes = Mc264Hooks.patchClass(key, bytes, false, resolver);
                            }
                            bytes = Mc264EntityPhysicsAccelHooks.patchClass(key, bytes, false, resolver);
                            transformed.add(key);
                        }
                        c = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }
    }

    private static int runPatched() throws Exception {
        PatchedLoader loader = new PatchedLoader(false);
        Thread thread = Thread.currentThread();
        ClassLoader saved = thread.getContextClassLoader();
        String oldStats = System.setProperty("marrow.accel.stats", "true");
        try {
            thread.setContextClassLoader(loader);
            int result = (int) loader.loadClass(Live.class.getName()).getMethod("run").invoke(null);
            if (!loader.transformed.equals(Mc264EntityPhysicsAccelHooks.targetClasses(false))) {
                throw new AssertionError("transformed " + loader.transformed);
            }
            var partial = new PatchedLoader(true);
            thread.setContextClassLoader(partial);
            int extra = (int) partial.loadClass(Live.class.getName()).getMethod("partial").invoke(null);
            if (!partial.transformed.equals(Set.of(Mc264EntityPhysicsAccelHooks.CLS_SHAPES))) {
                throw new AssertionError("partial transformation " + partial.transformed);
            }
            return result + extra + 2;
        } finally {
            thread.setContextClassLoader(saved);
            if (oldStats == null) System.clearProperty("marrow.accel.stats");
            else System.setProperty("marrow.accel.stats", oldStats);
        }
    }

    public static final class Live {
        private static void mutableList(AABB box, boolean snapshot) {
            List<VoxelShape> list = snapshot ? new CopyOnWriteArrayList<>() : new ArrayList<>();
            List<Integer> visits = new ArrayList<>();
            for (int i : List.of(0, 1)) {
                list.add(new SliceShape(Shapes.block(), Axis.X, 0) {
                    @Override public double collide(Axis axis, AABB bounds, double movement) {
                        visits.add(i);
                        if (i == 0) {
                            if (snapshot) list.set(1, Shapes.block());
                            else list.add(Shapes.block());
                        }
                        return movement;
                    }
                });
            }
            try {
                double result = Shapes.collide(Axis.X, box, list, 0.5);
                check(snapshot && visits.equals(List.of(0, 1)), "snapshot visits " + visits);
                exact(0.5, result, "snapshot movement");
            } catch (ConcurrentModificationException expected) {
                check(!snapshot && visits.equals(List.of(0)), "fail-fast visits " + visits);
            }
        }

        private static void customShapes() {
            var box = new AABB(-1, 0.1, 0.1, 0, 0.9, 0.9);
            for (boolean fast : new boolean[] {false, true}) {
                physicsAccel = fast;
                exact(0.0, Shapes.collide(null, null, List.of(Shapes.block()), -0.0), "zero before null access");
                exact(-0.0, Shapes.empty().collide(Axis.X, box, -0.0), "empty signed zero");
                mutableList(box, true);
                mutableList(box, false);
                var bounds = new AABB(-1, 0.1, 0.1, 0, 0.9, 0.9) {
                    final List<String> calls = new ArrayList<>();
                    @Override public double min(Axis axis) {
                        calls.add("min" + axis);
                        return super.min(axis);
                    }
                    @Override public double max(Axis axis) {
                        calls.add("max" + axis);
                        return axis == Axis.X ? -0.25 : super.max(axis);
                    }
                };
                for (boolean list : new boolean[] {false, true}) {
                    bounds.calls.clear();
                    double result = list ? Shapes.collide(Axis.X, bounds, List.of(Shapes.block()), 0.5)
                        : Shapes.block().collide(Axis.X, bounds, 0.5);
                    exact(0.25, result, "virtual bounds");
                    check(bounds.calls.size() == 6 && bounds.calls.containsAll(
                        List.of("minx", "maxx", "miny", "maxy", "minz", "maxz")), "bounds " + bounds.calls);
                }
                var discrete = new DiscreteVoxelShape(1, 1, 1) {
                    int calls;
                    @Override public boolean isFull(int x, int y, int z) { return true; }
                    @Override public void fill(int x, int y, int z) { throw new AssertionError(); }
                    @Override public int firstFull(Axis axis) { return 0; }
                    @Override public int lastFull(Axis axis) { return 1; }
                    @Override public boolean isFullWide(AxisCycle cycle, int x, int y, int z) {
                        calls++;
                        return false;
                    }
                };
                var cube = new CubeVoxelShape(discrete);
                exact(0.5, cube.collide(Axis.X, box, 0.5), "virtual discrete shape");
                check(discrete.calls == 1, "isFullWide calls " + discrete.calls);
            }
        }

        private static void edgeBlocks() {
            var box = new AABB(0.1, 0.1, 0.1, 0.9, 0.9, 0.9);
            var nan = new AABB(Double.NaN, 0.1, 0.1, 0.9, 0.9, 0.9);
            List<BlockPos> vanillaReads = new ArrayList<>();
            List<BlockPos> vanillaHits = new ArrayList<>();
            for (boolean fast : new boolean[] {false, true}) {
                physicsAccel = fast;
                World world = new World();
                world.chunk = null;
                check(!new BlockCollisions<>(world, (CollisionContext) null, box, false, POS_ONLY_PROVIDER).hasNext(),
                    "null context on missing chunks");
                try {
                    new BlockCollisions<>(world, CollisionContext.empty(), null, false, POS_ONLY_PROVIDER);
                    throw new AssertionError("accepted null box");
                } catch (NullPointerException expected) {
                    var frame = expected.getStackTrace()[0];
                    check(frame.getClassName().equals(Shapes.class.getName()) && frame.getMethodName().equals("create"),
                        "null box at " + frame);
                }
                world.chunk = world;
                world.states.put(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
                List<BlockPos> hits = new ArrayList<>();
                new BlockCollisions<>(world, CollisionContext.empty(), nan, false, POS_ONLY_PROVIDER)
                    .forEachRemaining(pos -> hits.add(pos.immutable()));
                if (!fast) {
                    vanillaReads.addAll(world.reads);
                    vanillaHits.addAll(hits);
                } else check(!vanillaReads.isEmpty() && vanillaReads.equals(world.reads) && vanillaHits.equals(hits),
                    "NaN box cursor and hits");

                var shape = new SliceShape(Shapes.block(), Axis.X, 0) {
                    int moves;
                    @Override public boolean isEmpty() { return true; }
                    @Override public VoxelShape move(Vec3i offset) {
                        moves++;
                        return Shapes.block().move(offset);
                    }
                };
                var context = new net.minecraft.world.phys.shapes.EntityCollisionContext(false, false, 0,
                        net.minecraft.world.item.ItemStack.EMPTY, false, null) {
                    @Override public VoxelShape getCollisionShape(BlockState state, CollisionGetter getter, BlockPos pos) {
                        return pos.equals(BlockPos.ZERO) ? shape : Shapes.empty();
                    }
                };
                var it = new BlockCollisions<>(world, context, box, false, POS_ONLY_PROVIDER);
                check(it.next().equals(BlockPos.ZERO) && !it.hasNext() && shape.moves == 1, "move before empty check");
            }
        }

        private static LevelChunkSection section() {
            return new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
        }

        private static void chunks() throws Exception {
            var world = new World();
            var chunk = (LevelChunk) allocate(LevelChunk.class);
            world.chunk = chunk;
            var height = ChunkAccess.class.getDeclaredField("levelHeightAccessor");
            height.setAccessible(true);
            height.set(chunk, world);
            var sections = ChunkAccess.class.getDeclaredField("sections");
            sections.setAccessible(true);
            sections.set(chunk, new LevelChunkSection[world.getSectionsCount()]);
            int index = chunk.getSectionIndex(5);
            var box = new AABB(5.1, 5.1, 5.1, 6.9, 5.9, 5.9);
            for (boolean fast : new boolean[] {false, true}) {
                var first = section();
                chunk.getSections()[index] = first;
                long before = skippedAirRuns.sum();
                check(scan(world, box, false, false, fast, true).isEmpty()
                    && (skippedAirRuns.sum() > before) == fast, "in-bounds empty section");
                first.setBlockState(5, 5, 5, Blocks.STONE.defaultBlockState());
                var second = section();
                second.setBlockState(6, 5, 5, Blocks.STONE.defaultBlockState());
                var it = new BlockCollisions<>(world, CollisionContext.empty(), box, false, (pos, shape) -> {
                    chunk.getSections()[index] = second;
                    return pos.immutable();
                });
                check(it.next().equals(new BlockPos(5, 5, 5)) && it.next().equals(new BlockPos(6, 5, 5))
                    && !it.hasNext(), "section swap between hits");
                chunk.getSections()[index] = null;
                try {
                    new BlockCollisions<>(world, CollisionContext.empty(), box, false, POS_ONLY_PROVIDER).hasNext();
                    throw new AssertionError("null section treated as air");
                } catch (ReportedException expected) {
                    check(expected.getCause() instanceof NullPointerException, "null section report " + expected);
                }
            }
        }

        public static int partial() {
            physicsAccel = false;
            var box = new AABB(-1, 0.1, 0.1, 0, 0.9, 0.9);
            var list = List.of(Shapes.block());
            double expected = Shapes.collide(Axis.X, box, list, 0.5);
            physicsAccel = true;
            exact(expected, Shapes.collide(Axis.X, box, list, 0.5), "Shapes alone");
            return checks;
        }

        public static int run() throws Exception {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            boolean saved = physicsAccel;
            try {
                resetStats();
                shapes();
                customShapes();
                Level level = bareLevel();
                storage(level);
                blocks(level);
                edgeBlocks();
                chunks();
                check(directQueries.sum() > 0 && boundedQueries.sum() > 0 && fastCursors.sum() > 0
                    && supportCubeShortcuts.sum() > 0 && lazyShapes.sum() > 0 && cachedRanges.sum() > 0
                    && indexSearches.sum() > 0 && boxCollisions.sum() > 0 && listCollisions.sum() > 0, statsSummary());
                return checks;
            } finally {
                physicsAccel = saved;
            }
        }

        // As in Mc264StackSerializerTest, only Level's entity ID allocator is needed.
        private static Level bareLevel() throws Exception {
            return (Level) allocate(Class.forName("net.minecraft.client.multiplayer.ClientLevel"));
        }

        private static Object allocate(Class<?> type) throws Exception {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            var field = unsafe.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type);
        }

        private static void shapes() throws Exception {
            physicsAccel = false;
            var block = Shapes.block();
            var slab = Shapes.box(0, 0, 0, 1, 0.5, 1);
            var stairs = Shapes.or(slab, Shapes.box(0, 0.5, 0, 0.5, 1, 1));
            var moved = block.move(-1.25, 0.5, 2);
            var shapes = List.of(block, Shapes.empty(), moved, slab, stairs, new SliceShape(stairs, Axis.X, 0),
                Shapes.create(new AABB(-0.3, -0.2, 0.22, 1.3, 1.1, 2.5)), Shapes.box(0.3, 0, 0.3, 0.7, 1.5, 0.7));
            var index = VoxelShape.class.getDeclaredMethod("findIndex", Axis.class, double.class);
            var collideX = VoxelShape.class.getDeclaredMethod("collideX", AxisCycle.class, AABB.class, double.class);
            index.setAccessible(true);
            collideX.setAccessible(true);
            List<List<VoxelShape>> lists = List.of(List.of(), List.of(block), List.of(moved), List.of(moved, slab, block), shapes);
            for (Axis axis : Axis.values()) {
                physicsAccel = false;
                var vanilla = block.getCoords(axis);
                physicsAccel = true;
                var cached = block.getCoords(axis);
                check(cached == block.getCoords(axis) && cached.equals(vanilla), "cached coordinates");
                for (double value : EDGE) {
                    for (var shape : shapes) {
                        physicsAccel = false;
                        int expected = (int) index.invoke(shape, axis, value);
                        physicsAccel = true;
                        check(expected == (int) index.invoke(shape, axis, value), "live index");
                    }
                    for (var box : List.of(new AABB(-1, 0.1, 0.1, 0, 0.8, 0.8),
                            new AABB(0.2, -1, 0.2, 0.9, -EPS, 0.9), new AABB(0.1, 0.1, 1, 0.9, 0.9, 2),
                            new AABB(-1, 0.7, 1, -0.5, 1, 1.9), new AABB(0.2, 0.2, 0.2, 0.8, 0.8, 0.8))) {
                        AxisCycle cycle = AxisCycle.values()[axis.ordinal()];
                        for (var shape : shapes) {
                            physicsAccel = false;
                            double expected = shape.collide(axis, box, value);
                            double cycled = (double) collideX.invoke(shape, cycle, box, value);
                            physicsAccel = true;
                            exact(expected, shape.collide(axis, box, value), "shape collision");
                            exact(cycled, (double) collideX.invoke(shape, cycle, box, value), "cycled collision");
                        }
                        for (var list : lists) {
                            physicsAccel = false;
                            double expected = Shapes.collide(axis, box, list, value);
                            physicsAccel = true;
                            exact(expected, Shapes.collide(axis, box, list, value), "list collision");
                        }
                    }
                }
            }
        }

        private static ArmorStand stand(Level level, int id, double x, double y, double z) {
            var stand = new ArmorStand(EntityTypes.ARMOR_STAND, level);
            stand.setId(id);
            stand.setPos(x, y, z);
            return stand;
        }

        private static List<Integer> query(Level level, AABB box, int kind, int stop, boolean mutate, boolean fast) {
            physicsAccel = fast;
            var store = new EntitySectionStorage<>(EntityAccess.class, key -> Visibility.TRACKED);
            int id = 0;
            for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
                if (x == 1 && y == 0 && z == 0 && mutate) continue;
                var section = store.getOrCreateSection(SectionPos.asLong(x, y, z));
                if (++id % 7 == 0) continue;
                if (id % 5 == 0) section.updateChunkStatus(Visibility.HIDDEN);
                section.add(stand(level, id, x * 16 + 8, y * 16 + 8, z * 16 + 8));
            }
            List<Integer> hits = new ArrayList<>();
            AbortableIterationConsumer<EntityAccess> visit = entity -> {
                hits.add(entity.getId());
                if (mutate && hits.size() == 1) {
                    store.getOrCreateSection(SectionPos.asLong(1, 0, 0)).add(stand(level, 99, 24, 8, 8));
                }
                return Continuation.abortIf(hits.size() == stop);
            };
            dispatch(store, box, kind, visit);
            return hits;
        }

        private static void dispatch(EntitySectionStorage<EntityAccess> store, AABB box, int kind,
                AbortableIterationConsumer<EntityAccess> visit) {
            switch (kind) {
                case 0 -> store.forEachAccessibleNonEmptySection(box, section ->
                    visit.accept(section.getEntities().findFirst().orElseThrow()));
                case 1 -> store.getEntities(box, visit);
                case 2 -> store.getEntities(EntityTypeTest.forClass(ArmorStand.class), box, visit::accept);
                default -> throw new AssertionError();
            }
        }

        private static void lookahead(Level level, int kind, List<Integer> initial, boolean emptyLast,
                List<Integer> insert, boolean remove, List<Integer> expected) {
            for (boolean fast : new boolean[] {false, true}) {
                physicsAccel = fast;
                var store = new EntitySectionStorage<>(EntityAccess.class, key -> Visibility.TRACKED);
                for (int y : initial) {
                    var section = store.getOrCreateSection(SectionPos.asLong(0, y, 0));
                    if (!emptyLast || y != initial.getLast()) section.add(stand(level, y + 1, 8, 16 * y + 8, 8));
                }
                List<Integer> hits = new ArrayList<>();
                long before = directQueries.sum();
                dispatch(store, new AABB(6, 5, 6, 10, 76, 10), kind, entity -> {
                    int sectionY = SectionPos.blockToSectionCoord(entity.blockPosition().getY());
                    hits.add(sectionY);
                    if (sectionY == 0) {
                        if (remove) store.remove(SectionPos.asLong(0, 2, 0));
                        for (int y : insert) store.getOrCreateSection(SectionPos.asLong(0, y, 0))
                            .add(stand(level, y + 1, 8, 16 * y + 8, 8));
                    }
                    return Continuation.abortIf(false);
                });
                check(hits.equals(expected) && (directQueries.sum() > before) == fast,
                    "lookahead kind=" + kind + " fast=" + fast + " expected=" + expected + " got=" + hits);
            }
        }

        private static void storage(Level level) {
            for (int kind = 0; kind < 3; kind++) {
                lookahead(level, kind, List.of(0, 2), false, List.of(1), false, List.of(0, 2));
                lookahead(level, kind, List.of(0, 2, 4), false, List.of(1, 3), false, List.of(0, 2, 3, 4));
                lookahead(level, kind, List.of(0), false, List.of(1), false, List.of(0));
                lookahead(level, kind, List.of(0, 2), false, List.of(), true, List.of(0));
                lookahead(level, kind, List.of(0, 2), true, List.of(1), false, List.of(0));
            }
            for (AABB box : List.of(new AABB(-12, -12, -12, 28, 28, 28), new AABB(-80, -80, 4, 80, 80, 48),
                    new AABB(-80, -80, -80, 80, 80, 80), new AABB(-100, -30, 4, 100, 60, 10),
                    new AABB(-100, 5, 4, 100, 90, 10))) {
                for (int kind = 0; kind < 3; kind++) for (int stop : new int[] {0, 2}) {
                    for (boolean mutate : new boolean[] {false, true}) {
                        var expected = query(level, box, kind, stop, mutate, false);
                        check(!expected.isEmpty() && expected.equals(query(level, box, kind, stop, mutate, true)),
                            "storage " + box + " mode " + kind);
                        if (mutate && stop == 0) check(expected.contains(99), "later X mutation");
                    }
                }
            }
            double x = 2097151 * 16.0 + 8;
            var box = new AABB(x, 5, 5, x + 1, 6, 6);
            var invertedY = new AABB(x, 40, 5, x + 1, 1, 6);
            for (boolean fast : new boolean[] {false, true}) {
                long before = directQueries.sum() + boundedQueries.sum();
                try {
                    query(level, box, 0, 0, false, fast);
                    throw new AssertionError("expected vanilla wrapped subset exception");
                } catch (IllegalArgumentException expected) {
                    check(before == directQueries.sum() + boundedQueries.sum(), "last positive X falls back");
                }
                // Empty store and inverted Y/Z at x = 2097151 must also match vanilla's IllegalArgumentException.
                physicsAccel = fast;
                var emptyStore = new EntitySectionStorage<>(EntityAccess.class, key -> Visibility.TRACKED);
                for (AABB extreme : List.of(box, invertedY)) {
                    long b2 = directQueries.sum() + boundedQueries.sum();
                    try {
                        emptyStore.forEachAccessibleNonEmptySection(extreme, s -> Continuation.CONTINUE);
                        throw new AssertionError("expected vanilla wrapped subset exception on empty store");
                    } catch (IllegalArgumentException expected) {
                        check(b2 == directQueries.sum() + boundedQueries.sum(), "empty/inverted x=2097151 fallback");
                    }
                }
            }
        }

        private static final class World implements CollisionGetter {
            final Map<BlockPos, BlockState> states = new HashMap<>();
            final List<BlockPos> reads = new ArrayList<>();
            BlockGetter chunk = this;
            int missing;
            @Override public BlockGetter getChunkForCollisions(int x, int z) {
                if (x == 1) { missing++; return null; }
                return chunk;
            }
            @Override public BlockState getBlockState(BlockPos p) {
                reads.add(p.immutable());
                return states.getOrDefault(p, Blocks.AIR.defaultBlockState());
            }
            @Override public BlockEntity getBlockEntity(BlockPos p) { return null; }
            @Override public FluidState getFluidState(BlockPos p) { return getBlockState(p).getFluidState(); }
            @Override public int getMinY() { return -64; }
            @Override public int getHeight() { return 384; }
            @Override public WorldBorder getWorldBorder() { throw new AssertionError(); }
            @Override public List<VoxelShape> getEntityCollisions(Entity e, AABB box) { return List.of(); }
        }

        private static List<BlockPos> scan(World world, AABB box, boolean suffocate, boolean shortcut,
                boolean fast, boolean lazy) {
            physicsAccel = fast;
            BiFunction<BlockPos.MutableBlockPos, VoxelShape, BlockPos> provider = shortcut ? POS_ONLY_PROVIDER
                : (p, shape) -> {
                    check(!shape.isEmpty() && shape.bounds().intersects(box), "translated shape");
                    return p.immutable();
                };
            var it = new BlockCollisions<>(world, CollisionContext.empty(), box, suffocate, provider);
            var bridge = (BlockCollisionsBridge) it;
            check((bridge.marrow$entityShape() == null) == fast, "initial shape");
            List<BlockPos> hits = new ArrayList<>();
            long before = lazyShapes.sum();
            Object materialized = null;
            while (it.hasNext()) {
                hits.add(it.next().immutable());
                if (materialized != null) check(bridge.marrow$entityShape() == materialized, "shape reused");
                materialized = bridge.marrow$entityShape();
            }
            if (fast) {
                check((bridge.marrow$entityShape() == null) == lazy, "lazy shape");
                check(lazyShapes.sum() - before == (lazy ? 0 : 1), "materialization count");
            }
            return hits;
        }

        private static void blocks(Level level) {
            World world = new World();
            var box = new AABB(0.1, 0.1, 0.1, 16.2, 0.9, 0.9);
            check(scan(world, box, false, false, true, true).isEmpty(), "air");
            world.states.put(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
            world.states.put(new BlockPos(1, 0, 0), Blocks.STONE.defaultBlockState());
            check(scan(world, box, false, false, true, true).size() == 2, "full cubes");
            var support = new AABB(0.1, 0.1, 0.1, 1.9, 0.9, 0.9);
            for (double x : new double[] {0.4, 1, 1.7}) {
                var entity = stand(level, 1, x, 1, 0.5);
                physicsAccel = false;
                var expected = world.findSupportingBlock(entity, support);
                physicsAccel = true;
                check(expected.orElseThrow().equals(new BlockPos(x < 1 ? 0 : 1, 0, 0))
                    && expected.equals(world.findSupportingBlock(entity, support)), "support distance/tie");
            }
            world.states.put(new BlockPos(2, 0, 0), Blocks.STONE_SLAB.defaultBlockState());
            world.states.put(new BlockPos(3, 0, 0), Blocks.OAK_STAIRS.defaultBlockState());
            world.states.put(new BlockPos(4, -1, 0), Blocks.OAK_FENCE.defaultBlockState());
            world.states.put(new BlockPos(5, -1, -1), Blocks.MOVING_PISTON.defaultBlockState());
            for (boolean suffocate : new boolean[] {false, true}) {
                for (boolean shortcut : new boolean[] {false, true}) {
                    world.reads.clear();
                    var expected = scan(world, box, suffocate, shortcut, false, false);
                    var reads = List.copyOf(world.reads);
                    world.reads.clear();
                    check(expected.equals(scan(world, box, suffocate, shortcut, true, suffocate)), "collision order");
                    check(reads.equals(world.reads) && reads.contains(new BlockPos(5, -1, -1))
                        && !reads.contains(new BlockPos(-1, -1, -1)) && world.missing > 0, "cursor edges and chunks");
                    if (!suffocate) check(expected.contains(new BlockPos(4, -1, 0)), "large fence");
                }
            }
        }
    }
}
