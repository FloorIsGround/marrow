package com.marrow.mc264;

import com.marrow.hostcore.Mc264SimBlockAccelHooks;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.FlowingFluidBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.HopperBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.NeighborUpdaterBridge;
import com.marrow.hostcore.PerfAccelConfig;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.constantpool.MethodRefEntry;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.LavaFluid;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/** Pure search and cache checks on CI, plus differential runs against transformed vanilla with runtime dependencies. */
public final class SimBlockAccelParityTest {
    private static int checks;

    private SimBlockAccelParityTest() {}

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void gates() {
        check(SimBlockAccelState.simBlockAccel == SimBlockAccelState.FORCE, "startup override");
        check(SimBlockAccelState.parseDisableSet(" fluid_spread, HOPPER_FAST ,be_tick, neighbor_updater,,")
            .equals(Set.of("fluid_spread", "hopper_fast", "be_tick", "neighbor_updater")), "ablation names");
        check(SimBlockAccelState.parseDisableSet(null).isEmpty(), "default ablations");
        boolean saved = SimBlockAccelState.simBlockAccel;
        try {
            SimBlockAccelState.simBlockAccel = true;
            for (String profile : List.of("vanilla_parity", "off", "disabledMaster")) {
                PerfAccelConfig.resetFromSystemProperties();
                if (profile.equals("disabledMaster")) PerfAccelConfig.applyConfig("vessel.enabled", "false");
                else PerfAccelConfig.applyConfig("vessel.profile", profile);
                check(!SimBlockAccelState.isActive() && !SimBlockAccelState.isFluidSpreadEnabled()
                    && !SimBlockAccelState.isHopperFastEnabled() && !SimBlockAccelState.isNeighborUpdaterEnabled()
                    && !SimBlockAccelState.isBeTickEnabled(), profile);
            }
            SimBlockAccelState.resetStats();
            check(SimBlockAccelState.statsSummary().contains("beTickCompacted=0"), "stats reset");
        } finally {
            PerfAccelConfig.resetFromSystemProperties();
            SimBlockAccelState.simBlockAccel = saved;
        }
    }

    private static void caches() {
        var grid = new SimBlockAccelRuntime.FluidGrid();
        boolean[] seen = new boolean[121];
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                int i = SimBlockAccelRuntime.FluidGrid.index(x, z);
                check(i == (x + 5) * 11 + z + 5 && !seen[i], "grid alias");
                seen[i] = true;
            }
        }
        check(SimBlockAccelRuntime.FluidGrid.index(0, 6) < 0
            && SimBlockAccelRuntime.FluidGrid.index(-6, 0) < 0, "out of range probe");
        Arrays.fill(grid.stateGen, 1);
        Arrays.fill(grid.holeGen, 1);
        grid.gen = -1;
        grid.advance();
        check(grid.gen == 1 && Arrays.equals(grid.stateGen, new int[121])
            && Arrays.equals(grid.holeGen, new int[121]), "generation wrap");
        for (int n = 0; n <= 54; n++) {
            int[] slots = SimBlockAccelRuntime.slots(n);
            check(slots == SimBlockAccelRuntime.slots(n) && slots.length == n, "slot cache identity");
            for (int i = 0; i < n; i++) check(slots[i] == i, "slot order");
        }
        check(SimBlockAccelRuntime.slots(55) == null && SimBlockAccelRuntime.slots(-1) == null, "slot fallback");
        // Regression for P3: oversized (>54) non-worldly container size must be read only once.
        boolean savedAccel = SimBlockAccelState.simBlockAccel;
        try {
            SimBlockAccelState.simBlockAccel = true;
            int[] sizeCalls = {0};
            Container dynamicSize = (Container) Proxy.newProxyInstance(Container.class.getClassLoader(),
                new Class<?>[] {Container.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getContainerSize")) return ++sizeCalls[0] == 1 ? 55 : 54;
                    throw new UnsupportedOperationException(m.getName());
                });
            int[] oversize = SimBlockAccelRuntime.tryGetSlotsFast(dynamicSize, null);
            check(sizeCalls[0] == 1 && oversize != null && oversize.length == 55
                && oversize[0] == 0 && oversize[54] == 54, "single size read on oversized container");
        } finally {
            SimBlockAccelState.simBlockAccel = savedAccel;
        }
    }

    // A byte cell encodes an obstacle, a source, a hole, or a non-replaceable flowing neighbor.
    private static final int[] STEP = {-1, 11, 1, -11};

    private static int distance(byte[] cells, int from, int back, int depth, int limit, boolean prune) {
        int best = 1000;
        for (int d = 0; d < 4; d++) {
            if (d == back) continue;
            int next = from + STEP[d];
            if ((cells[next] & 3) != 0) continue;
            if ((cells[next] & 4) != 0) return depth;
            if (depth < limit && (!prune || depth + 1 < best)) {
                int childMax = prune ? Math.min(limit, best - 1) : limit;
                best = Math.min(best, distance(cells, next, d ^ 2, depth + 1, childMax, prune));
            }
        }
        return best;
    }

    private static int winners(byte[] cells, int limit, boolean prune) {
        int best = 1000;
        int mask = 0;
        for (int d = 0; d < 4; d++) {
            int next = 60 + STEP[d];
            if ((cells[next] & 3) != 0) continue;
            int dist = 0;
            if ((cells[next] & 4) == 0) {
                if (prune && best == 0) continue;
                dist = distance(cells, next, d ^ 2, 1, prune ? Math.min(limit, best) : limit, prune);
            }
            if (dist < best) mask = 0;
            if (dist <= best) {
                if ((cells[next] & 8) == 0) mask |= 1 << d;
                best = dist;
            }
        }
        return mask;
    }

    private static void pruning() {
        Random random = new Random(264101);
        byte[] cells = new byte[121];
        check(winners(cells, 4, true) == 15, "no reachable hole ties all directions");
        for (int sample = 0; sample < 4096; sample++) {
            for (int i = 0; i < cells.length; i++) {
                cells[i] = (byte) (random.nextInt(6) == 0 ? 1 : random.nextInt(9) == 0 ? 2
                    : (random.nextInt(8) == 0 ? 4 : 0) | (random.nextInt(6) == 0 ? 8 : 0));
            }
            int limit = (sample & 1) == 0 ? 4 : 2;
            check(winners(cells, limit, true) == winners(cells, limit, false), "pruning sample " + sample);
        }
    }

    // Verify all emitted calls against the compiled runtime without initializing any Minecraft class.
    private static void bridgeDescriptors() throws IOException {
        ClassLoader loader = SimBlockAccelParityTest.class.getClassLoader();
        ClassFile cf = ClassFile.of();
        String runtime = Mc264SimBlockAccelHooks.RUNTIME;
        Set<String> signatures = new java.util.HashSet<>();
        try (InputStream in = loader.getResourceAsStream(runtime + ".class")) {
            check(in != null, "runtime bytecode");
            for (var method : cf.parse(in.readAllBytes()).methods()) {
                if (method.flags().has(java.lang.reflect.AccessFlag.STATIC)
                    && method.flags().has(java.lang.reflect.AccessFlag.PUBLIC)) {
                    signatures.add(method.methodName().stringValue() + method.methodType().stringValue());
                }
            }
        }
        var resolver = ClassHierarchyResolver.ofResourceParsing(loader);
        for (String target : Mc264SimBlockAccelHooks.targetClasses(true)) {
            try (InputStream in = loader.getResourceAsStream(target + ".class")) {
                check(in != null, target);
                byte[] patch = Mc264SimBlockAccelHooks.patchClass(target, in.readAllBytes(), true, resolver);
                check(patch != null, "dedicated patch " + target);
                for (var entry : cf.parse(patch).constantPool()) {
                    if (entry instanceof MethodRefEntry ref && ref.owner().asInternalName().equals(runtime)) {
                        String signature = ref.name().stringValue() + ref.type().stringValue();
                        check(signatures.remove(signature), "unmatched runtime call " + signature);
                    }
                }
            }
        }
        check(signatures.isEmpty(), "missing hooks " + signatures);
    }

    private static boolean hasBootstrapRuntimeDeps() {
        ClassLoader loader = SimBlockAccelParityTest.class.getClassLoader();
        return loader.getResource("org/slf4j/LoggerFactory.class") != null
            && loader.getResource("com/mojang/logging/LogUtils.class") != null
            && loader.getResource("joptsimple/OptionParser.class") != null;
    }

    // A plain java invocation should exercise the real bridges too. Load fresh game classes with the same
    // patcher as the agent and use the dynamic gate to execute the original bytecode for each reference run.
    private static final class PatchedLoader extends URLClassLoader {
        PatchedLoader(URL[] urls) {
            super(urls, ClassLoader.getPlatformClassLoader());
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            String internal = name.replace('.', '/');
            if (!name.startsWith("net.minecraft.")) return super.findClass(name);
            try (InputStream in = getResourceAsStream(internal + ".class")) {
                if (in == null) throw new ClassNotFoundException(name);
                if (!Mc264SimBlockAccelHooks.isTargetClass(internal, false)) {
                    byte[] original = in.readAllBytes();
                    return defineClass(name, original, 0, original.length);
                }
                byte[] bytes = Mc264SimBlockAccelHooks.patchClass(internal, in.readAllBytes(), false,
                    ClassHierarchyResolver.ofResourceParsing(this));
                check(bytes != null, "patch failed for " + name);
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    private static int runPatched() throws Throwable {
        String[] paths = System.getProperty("java.class.path").split(File.pathSeparator);
        URL[] urls = new URL[paths.length];
        for (int i = 0; i < paths.length; i++) urls[i] = new File(paths[i]).toURI().toURL();
        Thread thread = Thread.currentThread();
        ClassLoader saved = thread.getContextClassLoader();
        var out = System.out;
        var err = System.err;
        try (PatchedLoader loader = new PatchedLoader(urls)) {
            thread.setContextClassLoader(loader);
            Class<?> suite = loader.loadClass(SimBlockAccelParityTest.class.getName());
            return (int) suite.getMethod("live").invoke(null);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        } finally {
            thread.setContextClassLoader(saved);
            System.setOut(out);
            System.setErr(err);
        }
    }

    public static void main(String[] args) throws Throwable {
        gates();
        caches();
        pruning();
        bridgeDescriptors();
        boolean full = hasBootstrapRuntimeDeps();
        if (full) {
            if (FlowingFluidBridge.class.isAssignableFrom(FlowingFluid.class)) live();
            else checks += runPatched();
        }
        System.out.println("[SimBlockAccelParityTest] PASS (" + checks + " checks, bootstrap=" + full + ")");
    }

    public static int live() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        boolean saved = SimBlockAccelState.simBlockAccel;
        try {
            SimBlockAccelState.simBlockAccel = true;
            if (SimBlockAccelState.isFluidSpreadEnabled()) Live.fluids();
            if (SimBlockAccelState.isHopperFastEnabled()) Live.hoppers();
            if (SimBlockAccelState.isNeighborUpdaterEnabled()) Live.neighbors();
            if (SimBlockAccelState.isBeTickEnabled()) Live.tickers();
        } finally {
            SimBlockAccelState.simBlockAccel = saved;
        }
        return checks;
    }

    private static final class Live {
        private static final BlockPos ORIGIN = new BlockPos(-17, 64, 32);
        private static final BlockState AIR = Blocks.AIR.defaultBlockState();
        private static final BlockState STONE = Blocks.STONE.defaultBlockState();

        private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            Field field = unsafe.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type));
        }

        private static void set(Object obj, Class<?> owner, String name, Object value) throws ReflectiveOperationException {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(obj, value);
        }

        private static Method method(Class<?> owner, String name, Class<?>... types) throws ReflectiveOperationException {
            Method method = owner.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method;
        }

        private static final class World extends ServerLevel {
            Map<BlockPos, BlockState> blocks;
            Map<BlockPos, BlockEntity> entities;
            List<BlockPos> writes;
            TickRateManager rate;
            GameRules rules;
            FeatureFlagSet flags;
            RandomSource rng;
            EnvironmentAttributeSystem attributes;
            WorldBorder border;
            BlockState fallback;
            boolean loaded;
            boolean ticking;
            Runnable onRead;
            int serverLookups;

            World() { super(null, null, null, null, null, null, null, false); }

            static World create() throws ReflectiveOperationException {
                World w = allocate(World.class);
                w.blocks = new HashMap<>();
                w.entities = new HashMap<>();
                w.writes = new ArrayList<>();
                w.rate = new TickRateManager();
                w.flags = FeatureFlags.DEFAULT_FLAGS;
                w.rules = new GameRules(w.flags);
                w.rng = RandomSource.create(1234);
                w.attributes = EnvironmentAttributeSystem.builder().build();
                w.border = new WorldBorder();
                w.fallback = AIR;
                w.loaded = true;
                w.ticking = true;
                return w;
            }

            @Override public BlockState getBlockState(BlockPos pos) {
                if (onRead != null) onRead.run();
                return blocks.getOrDefault(pos, fallback);
            }
            @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return entities.get(pos); }
            @Override public boolean setBlockAndUpdate(BlockPos pos, BlockState state) {
                check(!(pos instanceof BlockPos.MutableBlockPos), "spread target must be immutable");
                writes.add(pos);
                blocks.put(pos, state);
                return true;
            }
            @Override public net.minecraft.server.MinecraftServer getServer() {
                serverLookups++;
                return null;
            }
            @Override public boolean isClientSide() { return false; }
            @Override public long getGameTime() { return 42L; }
            @Override public WorldBorder getWorldBorder() { return border; }
            @Override public RandomSource getRandom() { return rng; }
            @Override public int getMinY() { return -64; }
            @Override public int getHeight() { return 384; }
            @Override public GameRules getGameRules() { return rules; }
            @Override public FeatureFlagSet enabledFeatures() { return flags; }
            @Override public EnvironmentAttributeSystem environmentAttributes() { return attributes; }
            @Override public boolean shouldTickBlocksAt(long packed) { return ticking; }
            @Override public boolean areEntitiesLoaded(long packed) { return loaded; }
            @Override public TickRateManager tickRateManager() { return rate; }
            @Override public void blockEntityChanged(BlockPos pos) {}
            @Override public void updateNeighbourForOutputSignal(BlockPos pos, Block block) {}
        }

        @SuppressWarnings("deprecation")
        static void fluids() throws Exception {
            check(Fluids.WATER.getClass() == WaterFluid.class && Fluids.LAVA.getClass() == LavaFluid.class,
                "fluid class audit");
            Method bind = method(Holder.Reference.class, "bindTags", Collection.class);
            // Bootstrap alone has no data pack tags. Give the fixture air and liquid blocks passable tags.
            for (Block block : List.of(Blocks.AIR, Blocks.WATER, Blocks.LAVA)) {
                bind.invoke(block.builtInRegistryHolder(), List.of(BlockTags.WASHED_AWAY_BY_FLUIDS));
            }
            bind.invoke(Blocks.STONE.builtInRegistryHolder(), List.of());
            bind.invoke(Fluids.WATER.builtInRegistryHolder(), List.of(net.minecraft.tags.FluidTags.WATER));
            bind.invoke(Fluids.LAVA.builtInRegistryHolder(), List.of(net.minecraft.tags.FluidTags.LAVA));
            Method spread = method(FlowingFluid.class, "getSpread", ServerLevel.class, BlockPos.class, BlockState.class);
            Method liquid = method(FlowingFluid.class, "getNewLiquid", ServerLevel.class, BlockPos.class, BlockState.class);
            Method count = method(FlowingFluid.class, "sourceNeighborCount", LevelReader.class, BlockPos.class);
            Method sides = method(FlowingFluid.class, "spreadToSides", ServerLevel.class, BlockPos.class,
                FluidState.class, BlockState.class);
            World world = World.create();
            Random random = new Random(264145);
            List<Direction> order = List.of(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST);
            for (FlowingFluid fluid : List.of(Fluids.WATER, Fluids.LAVA)) {
                check(fluid instanceof FlowingFluidBridge, "missing fluid bridge");
                BlockState source = fluid.getSource().createLegacyBlock();
                BlockState flowing = fluid.getFlowing(3).createLegacyBlock();
                for (int trial = 0; trial < 640; trial++) {
                    world.blocks.clear();
                    for (int x = -5; x <= 5; x++) {
                        for (int z = -5; z <= 5; z++) {
                            BlockPos p = ORIGIN.offset(x, 0, z);
                            if (trial != 0) {
                                BlockState cell = switch (random.nextInt(12)) {
                                    case 0, 1 -> STONE;
                                    case 2 -> source;
                                    case 3 -> flowing;
                                    default -> AIR;
                                };
                                if (cell != AIR) world.blocks.put(p, cell);
                            }
                            if (trial == 0 || random.nextInt(7) != 0) world.blocks.put(p.below(), STONE);
                        }
                    }
                    world.blocks.put(ORIGIN, source);
                    if ((trial & 3) == 1) world.blocks.put(ORIGIN.above(), flowing);
                    SimBlockAccelState.simBlockAccel = false;
                    Object expected = spread.invoke(fluid, world, ORIGIN, source);
                    Object newState = liquid.invoke(fluid, world, ORIGIN, source);
                    int sources = (int) count.invoke(fluid, world, ORIGIN);
                    SimBlockAccelState.simBlockAccel = true;
                    Map<Direction, FluidState> actual = SimBlockAccelRuntime.tryGetSpreadFast(fluid, world, ORIGIN, source);
                    check(expected.equals(actual), "spread " + trial + " expected " + expected + " got " + actual);
                    check(newState == SimBlockAccelRuntime.tryGetNewLiquidFast(fluid, world, ORIGIN, source), "new liquid");
                    check(sources == SimBlockAccelRuntime.trySourceNeighborCountFast(fluid, world, ORIGIN), "sources");
                    if (trial == 0) {
                        check(new ArrayList<>(actual.keySet()).equals(order), "enum order");
                        SimBlockAccelState.simBlockAccel = false;
                        sides.invoke(fluid, world, ORIGIN, fluid.getSource(), source);
                        List<BlockPos> writes = List.copyOf(world.writes);
                        check(writes.equals(order.stream().map(ORIGIN::relative).toList()), "vanilla spread order");
                        writes.forEach(world.blocks::remove);
                        world.writes.clear();
                        SimBlockAccelState.simBlockAccel = true;
                        check(SimBlockAccelRuntime.trySpreadToSidesFast(fluid, world, ORIGIN, fluid.getSource(), source)
                            && writes.equals(world.writes), "spread write order");
                        world.writes.clear();
                    }
                }
                world.onRead = () -> {
                    world.onRead = null;
                    check(SimBlockAccelRuntime.tryGetSpreadFast(fluid, world, ORIGIN, source) == null, "nested spread");
                    throw new IllegalStateException("probe");
                };
                try {
                    SimBlockAccelRuntime.tryGetSpreadFast(fluid, world, ORIGIN, source);
                    throw new AssertionError("lost read failure");
                } catch (IllegalStateException expected) {
                    check("probe".equals(expected.getMessage()), "read failure");
                }
                check(SimBlockAccelRuntime.tryGetSpreadFast(fluid, world, ORIGIN, source) != null, "scratch reusable");
                world.onRead = () -> {
                    world.onRead = null;
                    check(SimBlockAccelRuntime.tryGetNewLiquidFast(fluid, world, ORIGIN, source) == null, "nested liquid");
                };
                SimBlockAccelRuntime.tryGetNewLiquidFast(fluid, world, ORIGIN, source);
            }
            FlowingFluid custom = allocate(Mc264Fluids.MarrowFlowingFluid.class);
            check(SimBlockAccelRuntime.tryGetSpreadFast(custom, world, ORIGIN, AIR) == null
                && !SimBlockAccelRuntime.trySpreadToSidesFast(custom, world, ORIGIN, Fluids.WATER.getSource(), AIR)
                && SimBlockAccelRuntime.tryGetNewLiquidFast(custom, world, ORIGIN, AIR) == null
                && SimBlockAccelRuntime.trySourceNeighborCountFast(custom, world, ORIGIN) == -1, "Marrow fallback");

            // Regression for P1: if getNewLiquid observes a state mutation at target before isHole,
            // SpreadContext must read the updated block state rather than a pre-seeded copy.
            for (boolean fast : new boolean[] {false, true}) {
                world.blocks.clear();
                for (int x = -5; x <= 5; x++) {
                    for (int z = -5; z <= 5; z++) {
                        world.blocks.put(ORIGIN.offset(x, -1, z), STONE);
                    }
                }
                world.blocks.put(ORIGIN, Fluids.WATER.getSource().createLegacyBlock());
                world.blocks.remove(ORIGIN.north().below());
                world.blocks.remove(ORIGIN.east().below());
                int[] reads = {0};
                world.onRead = () -> {
                    if (++reads[0] == 2) world.blocks.put(ORIGIN.north(), STONE);
                };
                SimBlockAccelState.simBlockAccel = fast;
                Object map = spread.invoke(Fluids.WATER, world, ORIGIN, Fluids.WATER.getSource().createLegacyBlock());
                world.onRead = null;
                check(((Map<?, ?>) map).keySet().equals(Set.of(Direction.EAST)),
                    "mutation during getNewLiquid fast=" + fast + " map=" + map);
            }
        }

        private static final BlockState HOPPER = Blocks.HOPPER.defaultBlockState();
        private static final BlockState CHEST = Blocks.CHEST.defaultBlockState();
        private static final BlockState BARREL = Blocks.BARREL.defaultBlockState();

        private static HopperBlockEntity hopper() {
            return new HopperBlockEntity(ORIGIN, HOPPER);
        }

        private static Container storage(int kind) {
            return switch (kind) {
                case 0 -> new ChestBlockEntity(ORIGIN, CHEST);
                case 1 -> new TrappedChestBlockEntity(ORIGIN, Blocks.TRAPPED_CHEST.defaultBlockState());
                case 2 -> new BarrelBlockEntity(ORIGIN, BARREL);
                case 3 -> new CompoundContainer(storage(0), storage(0));
                case 4 -> hopper();
                default -> new SimpleContainer(6);
            };
        }

        private static List<String> contents(Container container) {
            List<String> stacks = new ArrayList<>();
            for (int i = 0; i < container.getContainerSize(); i++) stacks.add(container.getItem(i).toString());
            return stacks;
        }

        private static final class CustomChest extends ChestBlockEntity {
            int unpacks;
            CustomChest() { super(ORIGIN, CHEST); }
            @Override public void unpackLootTable(net.minecraft.world.entity.player.Player player) {
                unpacks++;
                super.unpackLootTable(player);
            }
        }

        @SuppressWarnings("deprecation")
        static void hoppers() throws Exception {
            var stack64 = net.minecraft.core.component.DataComponentMap.builder()
                .set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 64).build();
            Items.STONE.builtInRegistryHolder().bindComponents(stack64);
            Items.DIRT.builtInRegistryHolder().bindComponents(stack64);
            Method slots = method(HopperBlockEntity.class, "getSlots", Container.class, Direction.class);
            Method full = method(HopperBlockEntity.class, "isFullContainer", Container.class, Direction.class);
            for (int n = 0; n <= 55; n++) {
                Container c = new SimpleContainer(n);
                int[] a = (int[]) slots.invoke(null, c, Direction.DOWN);
                int[] b = (int[]) slots.invoke(null, c, Direction.UP);
                check((a == b) == (n <= 54) && a.length == n, "transformed slot cache " + n);
                for (int i = 0; i < n; i++) check(a[i] == i, "ordered slots");
            }
            CustomChest custom = new CustomChest();
            ChestBlockEntity loot = new ChestBlockEntity(ORIGIN, CHEST);
            loot.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
            World lootWorld = World.create();
            loot.setLevel(lootWorld);
            ShulkerBoxBlockEntity box = new ShulkerBoxBlockEntity(ORIGIN, Blocks.SHULKER_BOX.defaultBlockState());
            check(SimBlockAccelRuntime.tryGetSlotsFast(box, Direction.DOWN) == null
                && SimBlockAccelRuntime.tryIsFullContainerFast(box, Direction.DOWN) == -1, "worldly routing");
            check(!SimBlockAccelRuntime.tryMoveInItemIsEmpty(box, ItemStack.EMPTY), "audited shulker");
            for (Container c : List.of(custom, loot, new CompoundContainer(storage(0), loot),
                new CompoundContainer(custom, storage(0)), new SimpleContainer(4), box)) {
                check(SimBlockAccelRuntime.trySuckFromContainerFast(hopper(), c) == -1
                    && SimBlockAccelRuntime.tryAddItemFast(null, c, new ItemStack(Items.STONE), null) == null,
                    "unaudited transfer");
                if (c != box) check(SimBlockAccelRuntime.tryMoveInItemIsEmpty(c, ItemStack.EMPTY), "isEmpty fallback");
            }
            check(custom.unpacks == 2 && loot.getLootTable() != null, "loot callbacks on custom and pending containers");
            check(lootWorld.serverLookups == 2, "both loot checks called unpackLootTable");
            custom.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
            check(SimBlockAccelRuntime.tryIsFullContainerFast(custom, null) == 0 && custom.unpacks == 3,
                "custom getItem and unpack");
            HopperBlockEntity h = hopper();
            check(SimBlockAccelRuntime.tryMoveInItemIsEmpty(h, ItemStack.EMPTY), "empty hopper");
            h.setItem(4, new ItemStack(Items.STONE));
            check(!SimBlockAccelRuntime.tryMoveInItemIsEmpty(h, ItemStack.EMPTY)
                && !SimBlockAccelRuntime.tryMoveInItemIsEmpty(h, h.getItem(4)), "occupied hopper");
            for (int kind = 0; kind < 6; kind++) {
                Container c = storage(kind);
                if (kind < 4) check(!SimBlockAccelRuntime.tryMoveInItemIsEmpty(c, ItemStack.EMPTY), "storage skip");
                int n = c.getContainerSize();
                for (int i = 0; i < n; i++) c.setItem(i, new ItemStack(Items.STONE, 64));
                for (int gap : new int[] {-1, 0, n - 1}) {
                    if (gap >= 0) c.getItem(gap).shrink(1);
                    SimBlockAccelState.simBlockAccel = false;
                    boolean expected = (boolean) full.invoke(null, c, Direction.DOWN);
                    SimBlockAccelState.simBlockAccel = true;
                    check(SimBlockAccelRuntime.tryIsFullContainerFast(c, Direction.DOWN) == (expected ? 1 : 0),
                        "isFullContainer " + kind);
                    if (gap >= 0) c.getItem(gap).grow(1);
                }
                for (int scenario = 0; scenario < 5; scenario++) {
                    check(transfer(kind, scenario, false).equals(transfer(kind, scenario, true)),
                        "transfer kind " + kind + " scenario " + scenario);
                }
            }
            for (int time : new int[] {41, 42, 43}) {
                for (boolean enabled : new boolean[] {false, true}) {
                    SimBlockAccelState.simBlockAccel = enabled;
                    HopperBlockEntity source = hopper();
                    HopperBlockEntity dest = hopper();
                    ((HopperBridge) source).marrow$setTickedGameTime(42);
                    ((HopperBridge) dest).marrow$setTickedGameTime(time);
                    HopperBlockEntity.addItem(source, dest, new ItemStack(Items.STONE), null);
                    check(((HopperBridge) dest).marrow$cooldownTime() == (time < 42 ? 8 : 7), "cooldown " + time);
                }
            }
            for (int cooldown : new int[] {-1, 1, 2, 8}) {
                for (boolean enabled : new boolean[] {false, true}) {
                    check(push(cooldown, enabled, false).equals(push(cooldown, enabled, true)), "push/pull parity");
                }
            }
            chests();
        }

        private static List<Object> transfer(int kind, int scenario, boolean fast) throws Exception {
            SimBlockAccelState.simBlockAccel = fast;
            Container c = storage(kind);
            int n = c.getContainerSize();
            for (int i = 0; i < n; i++) {
                if (scenario == 0 || scenario == 4) c.setItem(i, new ItemStack(Items.STONE, 64));
                if (scenario == 1 && i < n - 1) c.setItem(i, new ItemStack(Items.DIRT, 64));
            }
            if (scenario == 1) c.setItem(n - 2, new ItemStack(Items.STONE, 61));
            if (scenario == 2 || scenario == 3) c.setItem(n - 1, new ItemStack(Items.DIRT, scenario - 1));
            if (scenario == 4) c.getItem(n - 1).shrink(2);
            HopperBlockEntity dest = hopper();
            if (scenario == 2 || scenario == 3) {
                for (int i = 0; i < 5; i++) dest.setItem(i, new ItemStack(Items.STONE, 64));
            }
            boolean moved = false;
            if (fast && kind < 5) {
                int result = SimBlockAccelRuntime.trySuckFromContainerFast(dest, c);
                check(result >= 0, "audited source");
                moved = result == 1;
            } else {
                Method take = method(HopperBlockEntity.class, "tryTakeInItemFromSlot",
                    net.minecraft.world.level.block.entity.Hopper.class, Container.class, int.class, Direction.class);
                for (int i = 0; i < n && !moved; i++) moved = (boolean) take.invoke(null, dest, c, i, Direction.DOWN);
            }
            List<String> afterTake = contents(c);
            ItemStack incoming = new ItemStack(Items.STONE, 10);
            ItemStack remainder = fast && kind < 4
                ? SimBlockAccelRuntime.tryAddItemFast(null, c, incoming, Direction.DOWN)
                : HopperBlockEntity.addItem(null, c, incoming, Direction.DOWN);
            return List.of(moved, afterTake, contents(dest), contents(c), remainder.toString(), remainder == ItemStack.EMPTY);
        }

        private static List<Object> push(int cooldown, boolean enabled, boolean fast) throws Exception {
            SimBlockAccelState.simBlockAccel = fast;
            World w = World.create();
            HopperBlockEntity hopper = hopper();
            HopperBridge hb = (HopperBridge) hopper;
            hb.marrow$setCooldownTime(cooldown);
            hopper.setItem(0, new ItemStack(Items.STONE));
            BarrelBlockEntity above = new BarrelBlockEntity(ORIGIN.above(), BARREL);
            above.setItem(26, new ItemStack(Items.DIRT));
            BarrelBlockEntity below = new BarrelBlockEntity(ORIGIN.below(), BARREL);
            for (BarrelBlockEntity barrel : List.of(above, below)) {
                w.blocks.put(barrel.getBlockPos(), BARREL);
                w.entities.put(barrel.getBlockPos(), barrel);
            }
            HopperBlockEntity.pushItemsTick(w, ORIGIN, HOPPER.setValue(HopperBlock.ENABLED, enabled), hopper);
            if (enabled && cooldown <= 1) {
                check(above.isEmpty() && !below.isEmpty() && hopper.getItem(0).is(Items.DIRT), "eject then suck");
            }
            return List.of(contents(hopper), contents(above), contents(below), hb.marrow$cooldownTime(),
                hb.marrow$tickedGameTime());
        }

        private static void chests() throws Exception {
            World w = World.create();
            for (boolean trapped : new boolean[] {false, true}) {
                ChestBlock block = (ChestBlock) (trapped ? Blocks.TRAPPED_CHEST : Blocks.CHEST);
                for (Direction facing : Direction.Plane.HORIZONTAL) {
                    for (ChestType type : ChestType.values()) {
                        BlockState state = block.defaultBlockState().setValue(ChestBlock.TYPE, type)
                            .setValue(ChestBlock.FACING, facing);
                        ChestBlockEntity existing = (ChestBlockEntity) block.newBlockEntity(ORIGIN, state);
                        existing.setItem(0, new ItemStack(Items.STONE));
                        BlockPos other = ORIGIN.relative(ChestBlock.getConnectedDirection(state));
                        BlockState partner = state.setValue(ChestBlock.TYPE,
                            type == ChestType.RIGHT ? ChestType.LEFT : ChestType.RIGHT);
                        for (int mode = 0; mode < 6; mode++) {
                            w.blocks.clear();
                            w.entities.clear();
                            w.entities.put(ORIGIN, existing);
                            w.blocks.put(ORIGIN, state);
                            w.blocks.put(other, switch (mode) {
                                case 1 -> AIR;
                                case 2 -> state;
                                case 3 -> partner.setValue(ChestBlock.FACING, facing.getOpposite());
                                case 4 -> partner.setValue(ChestBlock.TYPE, ChestType.SINGLE);
                                default -> partner;
                            });
                            if (mode != 5) w.entities.put(other, block.newBlockEntity(other, partner));
                            SimBlockAccelState.simBlockAccel = false;
                            Container expected = ChestBlock.getContainer(block, state, w, ORIGIN, true);
                            SimBlockAccelState.simBlockAccel = true;
                            Container got = SimBlockAccelRuntime.fastGetChestContainer(block, state, w, ORIGIN, true, existing);
                            check((expected == existing) == (got == existing) && contents(expected).equals(contents(got)),
                                "chest " + trapped + " " + type + " " + facing + " mode " + mode);
                        }
                    }
                }
            }
        }

        // toShortString is evaluated only on the first rejected addAndRun, even with logging disabled.
        private static final class LogPos extends BlockPos {
            final List<String> trace;
            LogPos(int x, List<String> trace) {
                super(x, 65, 20);
                this.trace = trace;
            }
            @Override public String toShortString() {
                trace.add("skipped " + getX());
                return super.toShortString();
            }
        }

        private static final class TraceState extends BlockState {
            final List<String> trace = new ArrayList<>();
            CollectingNeighborUpdater updater;
            int nestedAt;
            int calls;
            boolean fail;
            boolean debugDuring;

            TraceState() { super(Blocks.STONE, new Property<?>[0], new Comparable<?>[0]); }

            private void record(BlockPos pos, String update) {
                trace.add(update + " " + pos.getX() + "/" + pos.getY() + "/" + pos.getZ()
                    + " mutable=" + (pos instanceof BlockPos.MutableBlockPos));
                if (++calls == nestedAt) {
                    if (debugDuring) updater.setDebugListener(p -> trace.add("debug " + p.asLong()));
                    for (int i = 1; i <= 3; i++) updater.neighborChanged(new LogPos(i, trace), Blocks.STONE, null);
                    if (fail) throw new IllegalStateException("neighbor failure");
                }
            }

            @Override public void handleNeighborChanged(Level level, BlockPos pos, Block block,
                                                         Orientation orientation, boolean moved) {
                record(pos, "neighbor " + moved + " " + (orientation == null ? -1 : orientation.getIndex()));
            }

            @Override public BlockState updateShape(LevelReader level, ScheduledTickAccess ticks, BlockPos pos,
                                                    Direction dir, BlockPos source, BlockState state, RandomSource rng) {
                record(pos, "shape " + dir + " " + (source instanceof BlockPos.MutableBlockPos));
                return this;
            }
        }

        private enum Update { SIMPLE, FULL, SHAPE, MULTI }

        private static List<String> trace(World w, Update kind, int max, Direction skip, boolean experimental,
                                          int debug, int nestedAt, boolean fail, boolean fast) {
            SimBlockAccelState.simBlockAccel = fast;
            TraceState state = new TraceState();
            w.fallback = state;
            w.rng = RandomSource.create(264);
            w.flags = experimental ? FeatureFlags.DEFAULT_FLAGS.join(FeatureFlagSet.of(FeatureFlags.REDSTONE_EXPERIMENTS))
                : FeatureFlags.DEFAULT_FLAGS;
            CollectingNeighborUpdater updater = new CollectingNeighborUpdater(w, max);
            state.updater = updater;
            state.nestedAt = nestedAt;
            state.debugDuring = debug == 2;
            state.fail = fail;
            if (debug == 1) updater.setDebugListener(p -> state.trace.add("debug " + p.asLong()));
            BlockPos pos = max == 0 ? new LogPos(0, state.trace) : ORIGIN.mutable();
            try {
                switch (kind) {
                    case SIMPLE -> updater.neighborChanged(pos, Blocks.STONE, null);
                    case FULL -> updater.neighborChanged(state, pos, Blocks.STONE, null, true);
                    case SHAPE -> updater.shapeUpdate(Direction.UP, AIR, pos, ORIGIN.above().mutable(), 2, 32);
                    case MULTI -> updater.updateNeighborsAtExceptFromFacing(pos, Blocks.STONE, skip, null);
                }
                check(!fail, "expected neighbor failure");
            } catch (ReportedException e) {
                check(fail && e.getCause() instanceof IllegalStateException, "neighbor crash wrapping");
                state.trace.add("failed");
            }
            NeighborUpdaterBridge nb = (NeighborUpdaterBridge) updater;
            check(nb.marrow$count() == 0 && ((List<?>) nb.marrow$addedThisLayer()).isEmpty()
                && ((ArrayDeque<?>) nb.marrow$stack()).isEmpty(), "root cleanup");
            if (fail) {
                state.fail = false;
                updater.neighborChanged(ORIGIN, Blocks.STONE, null);
                check(state.calls == nestedAt + 1, "reuse after failure");
            }
            state.trace.add("rng " + w.rng.nextInt());
            return state.trace;
        }

        static void neighbors() throws Exception {
            World w = World.create();
            for (Update kind : Update.values()) {
                for (int max : new int[] {-1, 0, 1, 2, 10}) {
                    List<String> vanilla = trace(w, kind, max, null, false, 0, 1, false, false);
                    List<String> fast = trace(w, kind, max, null, false, 0, 1, false, true);
                    check(vanilla.equals(fast), kind + " limit " + max + " " + fast);
                    long skipped = fast.stream().filter(s -> s.startsWith("skipped ")).count();
                    check(skipped == (max >= 0 && max <= 2 ? 1 : 0), "first skipped only");
                    if (skipped != 0) check(fast.contains("skipped " + max), "skipped position");
                }
                check(trace(w, kind, 10, null, false, 0, 1, true, false)
                    .equals(trace(w, kind, 10, null, false, 0, 1, true, true)), "throwing " + kind);
                for (int debug = 0; debug < 3; debug++) {
                    check(trace(w, kind, -1, null, true, debug, 1, false, false)
                        .equals(trace(w, kind, -1, null, true, debug, 1, false, true)), "debug " + debug);
                }
            }
            List<Direction> skips = new ArrayList<>(Arrays.asList(Direction.values()));
            skips.add(null);
            for (boolean experimental : new boolean[] {false, true}) {
                for (Direction skip : skips) {
                    for (int step = 0; step <= 6; step++) {
                        int debug = step % 2 == 0 ? 2 : 0;
                        List<String> vanilla = trace(w, Update.MULTI, 10, skip, experimental, debug, step, false, false);
                        List<String> fast = trace(w, Update.MULTI, 10, skip, experimental, debug, step, false, true);
                        check(vanilla.equals(fast), "multi " + skip + " step " + step + " " + fast + " vs " + vanilla);
                    }
                }
            }
        }

        private record Entry(int id, boolean removed, List<Integer> trace, Runnable action) implements TickingBlockEntity {
            @Override public boolean isRemoved() { return removed; }
            @Override public BlockPos getPos() { return ORIGIN; }
            @Override public String getType() { return Integer.toString(id); }
            @Override public void tick() {
                trace.add(id);
                if (action != null) action.run();
            }
        }

        private static void install(World w, List<TickingBlockEntity> list, List<TickingBlockEntity> pending)
            throws ReflectiveOperationException {
            set(w, Level.class, "blockEntityTickers", list);
            set(w, Level.class, "pendingBlockEntityTickers", pending);
        }

        private static List<Object> compact(int percent, boolean frozen, boolean fail, boolean fast) throws Exception {
            SimBlockAccelState.simBlockAccel = fast;
            World w = World.create();
            w.rate.setFrozen(frozen);
            w.rate.tick();
            List<Integer> trace = new ArrayList<>();
            List<TickingBlockEntity> list = new ArrayList<>();
            List<TickingBlockEntity> pending = new ArrayList<>();
            install(w, list, pending);
            for (int i = 0; i < 100; i++) {
                boolean removed = percent == 100 || (percent == 50 && i % 2 == 0);
                Runnable action = null;
                if (i == 3) action = () -> w.addBlockEntityTicker(new Entry(100, false, trace, null));
                if (i == 41 && fail) action = () -> { throw new IllegalStateException("tick failure"); };
                (i < 90 ? list : pending).add(new Entry(i, removed, trace, action));
            }
            try {
                w.tickBlockEntities();
                check(!fail, "lost ticker exception");
            } catch (IllegalStateException e) {
                check(fail && "tick failure".equals(e.getMessage()), "unexpected tick failure");
            }
            Field ticking = Level.class.getDeclaredField("tickingBlockEntities");
            ticking.setAccessible(true);
            check(ticking.getBoolean(w) == fail, "ticking flag");
            List<String> retained = list.stream().map(TickingBlockEntity::getType).toList();
            if (fail) check(retained.size() == 79 && retained.get(20).equals("41")
                && retained.get(21).equals("42"), "retain throwing and unvisited entries");
            else check(retained.size() == 100 - percent && trace.size() == (frozen ? 0 : 100 - percent), "compaction");
            return List.of(trace, retained, pending.stream().map(TickingBlockEntity::getType).toList());
        }

        private static final class Chunk extends LevelChunk {
            Chunk() { super(null, (ChunkPos) null); }
            @Override public BlockState getBlockState(BlockPos pos) { return getLevel().getBlockState(pos); }
        }

        private static TickingBlockEntity newTicker(String suffix, Object... args) throws ReflectiveOperationException {
            Class<?> type = Class.forName(LevelChunk.class.getName() + "$" + suffix);
            var ctor = type.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            return (TickingBlockEntity) ctor.newInstance(args);
        }

        private static List<String> bound(boolean fast) throws Exception {
            SimBlockAccelState.simBlockAccel = fast;
            World w = World.create();
            Chunk chunk = allocate(Chunk.class);
            set(chunk, LevelChunk.class, "level", w);
            chunk.setFullStatus(() -> FullChunkStatus.BLOCK_TICKING);
            w.blocks.put(ORIGIN, CHEST);
            ChestBlockEntity be = new ChestBlockEntity(ORIGIN, CHEST);
            be.setLevel(w);
            List<String> trace = new ArrayList<>();
            BlockEntityTicker<ChestBlockEntity> callback = (level, pos, state, entity) -> {
                check(level == w && pos.equals(ORIGIN) && state == CHEST && entity == be, "ticker arguments");
                trace.add("tick");
            };
            TickingBlockEntity ticker = newTicker("BoundTickingBlockEntity", chunk, be, callback);
            Field loggedField = ticker.getClass().getDeclaredField("loggedInvalidBlockState");
            loggedField.setAccessible(true);
            check(!loggedField.getBoolean(ticker), "initial latch");
            check(Profiler.get() == InactiveProfiler.INSTANCE, "inactive profiler");
            ticker.tick();
            check(trace.equals(List.of("tick")), "inactive tick");
            w.blocks.put(ORIGIN, STONE);
            int[] stateReads = {0};
            w.onRead = () -> stateReads[0]++;
            ticker.tick();
            w.onRead = null;
            check(loggedField.getBoolean(ticker) && stateReads[0] == 1,
                "set invalid latch with single read (" + stateReads[0] + ")");
            stateReads[0] = 0;
            w.onRead = () -> stateReads[0]++;
            ticker.tick();
            w.onRead = null;
            check(loggedField.getBoolean(ticker) && trace.size() == 1 && stateReads[0] == 1,
                "invalid latch stays set with single read (" + stateReads[0] + ")");
            w.blocks.put(ORIGIN, CHEST);
            ticker.tick();
            check(!loggedField.getBoolean(ticker) && trace.size() == 2, "valid clears latch");
            w.loaded = false;
            ticker.tick();
            w.loaded = true;
            chunk.setFullStatus(() -> FullChunkStatus.FULL);
            ticker.tick();
            chunk.setFullStatus(() -> FullChunkStatus.BLOCK_TICKING);
            check(trace.size() == 2, "chunk gates");

            ProfilerFiller profiler = (ProfilerFiller) Proxy.newProxyInstance(ProfilerFiller.class.getClassLoader(),
                new Class<?>[] {ProfilerFiller.class}, (proxy, method, args) -> {
                    if (method.getName().equals("push")) trace.add("push " + ((Supplier<?>) args[0]).get());
                    else if (method.getName().equals("pop")) trace.add("pop");
                    return null;
                });
            try (var _ = Profiler.use(profiler)) {
                stateReads[0] = 0;
                w.onRead = () -> stateReads[0]++;
                ticker.tick();
                w.onRead = null;
            }
            check(stateReads[0] == 1, "active profiler single read (" + stateReads[0] + ")");
            check(trace.subList(2, trace.size()).equals(List.of("push " + ticker.getType(), "tick", "pop")),
                "active profiler " + trace);

            w.blocks.put(ORIGIN, STONE);
            try (var _ = Profiler.use(profiler)) {
                ticker.tick();
            }
            check(loggedField.getBoolean(ticker)
                && trace.subList(5, trace.size()).equals(List.of("push " + ticker.getType(), "pop")),
                "invalid tick must have one profiler zone");
            w.blocks.put(ORIGIN, CHEST);
            List<TickingBlockEntity> list = new ArrayList<>();
            install(w, list, new ArrayList<>());
            TickingBlockEntity wrapper = newTicker("RebindableTickingBlockEntityWrapper", ticker);
            Method rebind = method(wrapper.getClass(), "rebind", TickingBlockEntity.class);
            BlockEntityTicker<ChestBlockEntity> replacement = (level, pos, state, entity) -> trace.add("rebound");
            TickingBlockEntity other = newTicker("BoundTickingBlockEntity", chunk, be, replacement);
            list.add(new Entry(1, true, new ArrayList<>(), null));
            list.add(wrapper);
            list.add(new Entry(2, false, new ArrayList<>(), () -> {
                try {
                    rebind.invoke(wrapper, other);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            }));
            list.add(wrapper);
            w.tickBlockEntities();
            check(list.get(0) == wrapper && list.get(2) == wrapper
                && trace.subList(7, trace.size()).equals(List.of("tick", "rebound")), "rebind while ticking");
            w.ticking = false;
            w.tickBlockEntities();
            check(trace.size() == 9, "inactive chunk");
            BlockEntityTicker<ChestBlockEntity> broken = (level, pos, state, entity) -> {
                throw new IllegalArgumentException("broken ticker");
            };
            try {
                newTicker("BoundTickingBlockEntity", chunk, be, broken).tick();
                throw new AssertionError("expected crash report");
            } catch (ReportedException e) {
                check(e.getCause() instanceof IllegalArgumentException && "Ticking block entity".equals(e.getReport().getTitle()),
                    "bound crash report");
            }
            return trace;
        }

        static void tickers() throws Exception {
            for (int removed : new int[] {0, 50, 100}) {
                for (boolean frozen : new boolean[] {false, true}) {
                    check(compact(removed, frozen, false, false).equals(compact(removed, frozen, false, true)),
                        "list order " + removed + " frozen=" + frozen);
                }
            }
            check(compact(50, false, true, false).equals(compact(50, false, true, true)), "exception survivors");
            check(bound(false).equals(bound(true)), "bound ticker trace");
            World w = World.create();
            install(w, new java.util.LinkedList<>(), new ArrayList<>());
            check(!SimBlockAccelRuntime.tryTickBlockEntitiesFast(w), "foreign list fallback");
        }
    }
}
