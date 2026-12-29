package com.marrow.mc264;

import com.marrow.hostcore.ClassFileHooker;
import com.marrow.hostcore.Mc264Hooks;
import com.marrow.hostcore.Mc264TickAccelHooks;
import com.marrow.hostcore.PerfAccelConfig;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

/** Verify real classfiles on the slim CI classpath and run scheduler parity with launcher dependencies. */
public final class TickAccelParityTest {
    private static int checks;

    private TickAccelParityTest() {}

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static void classFiles() throws Exception {
        ClassLoader loader = TickAccelParityTest.class.getClassLoader();
        ClassHierarchyResolver resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
        var anchors = Map.of(
            Mc264TickAccelHooks.CLS_SERVER_LEVEL, "getBlockRandomPos",
            Mc264TickAccelHooks.CLS_LEVEL_TICKS, "setValue",
            Mc264TickAccelHooks.CLS_LEVEL_CHUNK_TICKS, "UNIQUE_TICK_HASH",
            Mc264TickAccelHooks.CLS_NATURAL_SPAWNER, "afterSpawn",
            Mc264TickAccelHooks.CLS_SPAWN_STATE, "canSpawnForCategoryLocal");
        for (boolean dedicated : new boolean[] {true, false}) {
            check(Mc264TickAccelHooks.targetClasses(dedicated).equals(anchors.keySet()), "target set");
            for (var entry : anchors.entrySet()) {
                String name = entry.getKey();
                byte[] raw;
                try (var stream = loader.getResourceAsStream(name + ".class")) {
                    raw = stream.readAllBytes();
                }
                byte[] core = Mc264Hooks.patchClass(name, raw, dedicated, resolver);
                for (byte[] input : core == null ? new byte[][] {raw} : new byte[][] {raw, core}) {
                    byte[] out = Mc264TickAccelHooks.patchClass(name, input, dedicated, resolver);
                    check(out != null, "missing patch " + name);
                    var errors = ClassFileHooker.verify(out, resolver);
                    check(errors.isEmpty(), name + " " + errors);
                    check(Mc264TickAccelHooks.patchClass(name, out, dedicated, resolver) == null, "second patch " + name);
                    if (dedicated && input == raw && name.equals(Mc264TickAccelHooks.CLS_SERVER_LEVEL)) {
                        positions(out);
                    }
                    // Corrupt only the UTF8 constant's first character, retaining the classfile layout.
                    byte[] drift = input.clone();
                    int index = new String(drift, StandardCharsets.ISO_8859_1).indexOf(entry.getValue());
                    check(index >= 0, "anchor absent " + name);
                    drift[index] = '!';
                    check(Mc264TickAccelHooks.patchClass(name, drift, dedicated, resolver) == null, "accepted drift " + name);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            live(args[0], Path.of(args[1]));
            return;
        }
        check(TickAccelState.parseDisableSet(" TICKS_POS , ticks_probe, , ticks_pos ")
            .equals(Set.of("ticks_pos", "ticks_probe")), "ablation tokens");
        if (!TickAccelState.FORCE) {
            check(!TickAccelState.isActive(), "default off");
            check(TickAccelRuntime.newTickPositionSet(ScheduledTick.UNIQUE_TICK_HASH).getClass()
                == ObjectOpenCustomHashSet.class, "vanilla set");
        }
        classFiles();
        ClassLoader loader = TickAccelParityTest.class.getClassLoader();
        for (String dep : List.of("io/netty/handler/codec/DecoderException", "com/mojang/jtracy/TracyClient",
                                 "com/mojang/logging/LogUtils", "org/slf4j/LoggerFactory")) {
            if (loader.getResource(dep + ".class") == null) {
                check(System.getenv().getOrDefault("MARROW_MC264_RUNTIME_CP", "").isBlank(), "missing runtime " + dep);
                System.out.println("[TickAccelParityTest] PASS (" + checks + " checks, classfiles and LCG, compile-only CP)");
                return;
            }
        }
        Path dir = Files.createTempDirectory("marrow-tick-test");
        Path agent = dir.resolve("agent.jar");
        Path vanilla = dir.resolve("vanilla");
        Path actual = dir.resolve("patched");
        try {
            Manifest mf = new Manifest();
            mf.getMainAttributes().putValue("Manifest-Version", "1.0");
            mf.getMainAttributes().putValue("Premain-Class", Agent.class.getName());
            try (var out = new JarOutputStream(Files.newOutputStream(agent), mf)) {
                out.finish();
            }
            child("vanilla", agent, vanilla);
            for (String mode : List.of("on", "ticks_future", "ticks_probe", "no_stats", "no_bridge")) {
                child(mode, agent, actual);
                long mismatch = Files.mismatch(vanilla, actual);
                check(mismatch == -1, mode + " scheduler diverged at byte " + mismatch);
                Files.delete(actual);
            }
        } finally {
            Files.deleteIfExists(actual);
            Files.deleteIfExists(vanilla);
            Files.deleteIfExists(agent);
            Files.deleteIfExists(dir);
        }
        System.out.println("[TickAccelParityTest] PASS (" + checks
            + " parent checks, classfiles, LCG, 6 verified JVMs, all five live features)");
    }

    private static void child(String mode, Path agent, Path trace) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-ea", "--enable-native-access=ALL-UNNAMED"));
        if (!mode.equals("vanilla")) {
            command.add("-javaagent:" + agent + "=" + mode);
            command.add("-Dmarrow.accel.ticks=true");
            command.add("-Dmarrow.accel.stats=" + !mode.equals("no_stats"));
            if (mode.startsWith("ticks_")) command.add("-Dmarrow.accel.disable=" + mode);
        }
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), TickAccelParityTest.class.getName(),
            mode, trace.toString()));
        int status = new ProcessBuilder(command).inheritIO().start().waitFor();
        check(status == 0 && Files.size(trace) > 0, mode + " child failed");
    }

    // Execute the actual injected arithmetic on the slim classpath. Replace the receiver field
    // with a seed parameter and export the three section-local stores through an int array.
    private static void positions(byte[] patched) throws Exception {
        ClassFile cf = ClassFile.of();
        var code = cf.parse(patched).methods().stream().filter(m -> m.methodName().equalsString("tickChunk"))
            .findFirst().orElseThrow().code().orElseThrow().elementStream()
            .filter(Instruction.class::isInstance).map(Instruction.class::cast).toList();
        var owner = ClassDesc.of("com.marrow.mc264.Sample");
        byte[] bytes = cf.build(owner, cb -> cb.withMethodBody("sample", MethodTypeDesc.ofDescriptor("(I[I)I"),
            ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, b -> {
                int outputs = 0;
                boolean copying = false;
                for (Instruction i : code) {
                    if (i instanceof FieldInstruction f && f.name().equalsString("randValue")) {
                        copying = true;
                        if (i.opcode() == Opcode.GETFIELD) b.iload(0);
                        else b.istore(0);
                    } else if (copying) {
                        if (i.opcode() == Opcode.DUP_X1) b.dup();
                        else if (i instanceof StoreInstruction store) {
                            b.with(store).aload(1).loadConstant(outputs++).iload(store.slot()).iastore();
                            if (outputs == 3) break;
                        } else b.with(i);
                    }
                }
                check(outputs == 3, "missing sample arithmetic");
                b.iload(0).ireturn();
            }));
        var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
        var sample = lookup.findStatic(lookup.lookupClass(), "sample", MethodType.methodType(int.class, int.class, int[].class));
        var random = new Random(2641);
        int[] coords = new int[3];
        for (int seed : new int[] {Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 0, 1}) {
            for (int i = 0; i < 200_000; i++) {
                int x = random.nextInt(), y = -64, z = i % 2 == 0 ? Integer.MAX_VALUE : random.nextInt();
                int next;
                try {
                    next = (int) sample.invokeExact(seed, coords);
                } catch (Throwable failure) {
                    throw new AssertionError("LCG execution", failure);
                }
                seed = 3 * seed + 1013904223;
                int bits = seed >> 2;
                check(next == seed && x + coords[0] == x + (bits & 15)
                    && y + coords[1] == y + ((bits >> 16) & 15)
                    && z + coords[2] == z + ((bits >> 8) & 15), "LCG parity");
            }
        }
    }

    public static final class Agent implements ClassFileTransformer {
        static final Set<String> patched = new HashSet<>();
        private static boolean skipBridge;

        public static void premain(String args, Instrumentation inst) {
            skipBridge = "no_bridge".equals(args);
            inst.addTransformer(new Agent());
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] in) {
            if (skipBridge && Mc264TickAccelHooks.CLS_SPAWN_STATE.equals(name)) return null;
            boolean server = Mc264TickAccelHooks.CLS_SERVER_LEVEL.equals(name);
            boolean lava = "net/minecraft/world/level/material/LavaFluid".equals(name);
            if (!lava && !Mc264TickAccelHooks.isTargetClass(name, true)) return null;
            var resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
            byte[] out = in;
            if (!lava) {
                if (Mc264Hooks.isTargetClass(name, true)) {
                    out = Mc264Hooks.patchClass(name, out, true, resolver);
                    if (out == null) return null;
                }
                out = Mc264TickAccelHooks.patchClass(name, out, true, resolver);
                if (out == null) return null;
                patched.add(name);
            }
            if (!lava && !server && !name.equals(Mc264TickAccelHooks.CLS_NATURAL_SPAWNER)) return out;
            // Observe the callback boundary without simulating fire spread or spawning a world.
            var cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
            var test = ClassDesc.of(World.class.getName());
            String callback = server ? "tickPrecipitation" : lava ? "randomTick" : "spawnCategoryForChunk";
            return cf.transformClass(cf.parse(out), (cb, e) -> {
                if (e instanceof MethodModel m && m.methodName().equalsString(callback)) {
                    cb.transformMethod(m, (mb, element) -> {
                        if (!(element instanceof CodeModel)) mb.with(element);
                        else if (server) mb.withCode(b -> b.aload(1)
                            .invokestatic(test, "precipitation", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)V"))
                            .return_());
                        else if (lava) mb.withCode(b -> b.aload(2).aload(3)
                            .invokestatic(test, "lavaTick", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;Ljava/lang/Object;)V"))
                            .return_());
                        else mb.withCode(b -> b.aload(3).aload(4)
                            .invokestatic(test, "spawn", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;Ljava/lang/Object;)V"))
                            .return_());
                    });
                } else if (e instanceof MethodModel m && m.methodName().equalsString("spawnForChunk")) {
                    cb.transformMethod(m, java.lang.classfile.MethodTransform.transformingCode((b, i) -> {
                        b.with(i);
                        if (i instanceof InvokeDynamicInstruction) {
                            b.invokestatic(test, "capture", MethodTypeDesc.ofDescriptor("()V"));
                        }
                    }));
                } else cb.with(e);
            });
        }
    }

    private static long counted(long value) {
        return TickAccelState.STATS ? value : 0;
    }

    private static void collections() throws Exception {
        Field table = field(ObjectOpenCustomHashSet.class, "key");
        var slow = new ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH);
        var fast = new TickAccelRuntime.TickPositionSet(ScheduledTick.UNIQUE_TICK_HASH);
        var ticks = new ArrayList<ScheduledTick<String>>();
        String[] types = {"type", new String("type")};
        var priorities = TickPriority.values();
        for (int i = 0; i < 1024; i++) {
            BlockPos pos = new BlockPos(-31 * i, i, 0);
            var tick = new ScheduledTick<>(types[i % 2], pos, i % 4, priorities[i % priorities.length], i % 5);
            ticks.add(tick);
            check(slow.add(tick) == fast.add(tick) && !fast.add(tick), "duplicate");
            check(Arrays.equals((Object[]) table.get(slow), (Object[]) table.get(fast)), "growth slots");
            check(fast.containsPosType(pos.mutable(), tick.type()), "mutable probe");
            check(!fast.containsPosType(pos, types[1 - i % 2]), "type identity");
        }
        check(Arrays.equals(slow.toArray(), fast.toArray()), "growth layout");
        for (var tick : ticks) {
            check(slow.remove(tick) && fast.remove(tick) && !fast.containsPosType(tick.pos(), tick.type()), "remove");
            check(Arrays.equals((Object[]) table.get(slow), (Object[]) table.get(fast)), "shrink slots");
            if (fast.size() % 64 == 0) check(Arrays.equals(slow.toArray(), fast.toArray()), "shrink layout");
        }
    }

    private static void scheduler() {
        var delivered = new ArrayList<String>();
        var level = new LevelTicks<String>(key -> true);
        var chunk = new LevelChunkTicks<String>();
        level.addContainer(ChunkPos.ZERO, chunk);
        var pos = BlockPos.ZERO;
        level.tick(0, 1, (p, t) -> delivered.add(t));
        level.tick(1, 1, (p, t) -> delivered.add(t));
        check(TickAccelState.futureSkips.sum() == counted(1), "empty floor");
        TickAccelState.tickAccel = false;
        level.schedule(new ScheduledTick<>("later", pos, Long.MAX_VALUE, 0));
        level.schedule(new ScheduledTick<>("first", pos, 5, 1));
        TickAccelState.tickAccel = true;
        check(level.hasScheduledTick(pos, "first"), "disabled scheduling");
        level.tick(2, 2, (p, t) -> delivered.add(t));
        level.tick(4, 2, (p, t) -> delivered.add(t));
        check(delivered.isEmpty() && TickAccelState.futureSkips.sum() == counted(2), "future floor");
        level.schedule(new ScheduledTick<>("second", pos, 5, 2));
        level.tick(5, 2, (p, t) -> {
            delivered.add(t);
            check(level.willTickThisTick(pos, "second") == t.equals("first"), "remaining tick membership");
        });
        level.tick(Long.MAX_VALUE, 1, (p, t) -> delivered.add(t));
        check(delivered.equals(List.of("first", "second", "later")), "deadline and tie order");
        check(!level.willTickThisTick(pos, "later"), "cleanup");
    }

    private static void dirtyScans() throws Exception {
        Field depth = field(LevelTicks.class, "marrow$scanDepth");
        Field valid = field(LevelTicks.class, "marrow$minValid");
        var delivered = new ArrayList<String>();
        var failure = new IllegalStateException("tickCheck failure");
        class Check implements java.util.function.LongPredicate {
            final LevelTicks<String> level = new LevelTicks<>(this);
            int calls;

            @Override
            public boolean test(long key) {
                switch (++calls) {
                    case 1 -> throw failure;
                    case 2 -> level.tick(-1, 1, (p, t) -> delivered.add(t));
                    case 3 -> level.schedule(new ScheduledTick<>("earlier", BlockPos.ZERO, Long.MIN_VALUE, 0));
                    default -> { return true; }
                }
                return false;
            }
        }
        var check = new Check();
        var level = check.level;
        var chunk = new LevelChunkTicks<String>();
        chunk.schedule(new ScheduledTick<>("due", BlockPos.ZERO, 10, 0));
        level.addContainer(ChunkPos.ZERO, chunk);
        TickAccelState.resetStats();
        try {
            level.tick(10, 1, (p, t) -> delivered.add(t));
            throw new AssertionError("lost exception");
        } catch (IllegalStateException ex) {
            check(ex == failure, "preserve exception");
            check(depth.getInt(level) == 0 && !valid.getBoolean(level), "failed scan reset");
        }
        level.tick(10, 1, (p, t) -> delivered.add(t));
        check(depth.getInt(level) == 0 && !valid.getBoolean(level), "nested scan reset");
        level.tick(1, 1, (p, t) -> delivered.add(t));
        check(TickAccelState.futureSkips.sum() == 0, "nested scan published a floor");
        level.tick(2, 1, (p, t) -> delivered.add(t));
        check(TickAccelState.futureSkips.sum() == counted(1), "depth did not recover");
        level.tick(10, 1, (p, t) -> delivered.add(t));
        check(depth.getInt(level) == 0 && !valid.getBoolean(level), "reentrant schedule invalidated floor");
        level.tick(Long.MIN_VALUE, 1, (p, t) -> delivered.add(t));
        level.tick(10, 1, (p, t) -> delivered.add(t));
        check(delivered.equals(List.of("earlier", "due")), "reentrant write lost a deadline");
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void npe(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            checks++;
        }
    }

    private static final class ProbePos extends BlockPos {
        int calls;
        IllegalStateException failure;

        ProbePos() { super(7, 8, 9); }

        @Override
        public BlockPos immutable() {
            calls++;
            if (failure != null) throw failure;
            return BlockPos.ZERO;
        }
    }

    private static void expectFailure(IllegalStateException failure, Runnable action) {
        try {
            action.run();
            throw new AssertionError("lost " + failure.getMessage());
        } catch (IllegalStateException thrown) {
            check(thrown == failure, "exception identity");
        }
    }

    private static void emptyProbes() {
        class Type {
            int calls;
            IllegalStateException failure;

            @Override public int hashCode() {
                calls++;
                if (failure != null) throw failure;
                return 17;
            }
        }
        var level = new LevelTicks<Object>(key -> true);
        var chunk = new LevelChunkTicks<Object>();
        level.addContainer(ChunkPos.ZERO, chunk);
        for (var probe : List.<BiPredicate<BlockPos, Object>>of(
                level::willTickThisTick, chunk::hasScheduledTick, level::hasScheduledTick)) {
            TickAccelState.resetStats();
            var pos = new ProbePos();
            var type = new Type();
            check(!probe.test(pos, type) && pos.calls == 1 && type.calls == 1, "empty custom position");
            check(!probe.test(BlockPos.ZERO, type) && type.calls == 2, "empty standard position");
            check(TickAccelState.probes.sum() == counted(TickAccelState.isProbeEnabled() ? 1 : 0),
                "count only standard probe");
            type.failure = new IllegalStateException("hash");
            expectFailure(type.failure, () -> probe.test(BlockPos.ZERO, type));
            expectFailure(type.failure, () -> probe.test(pos, type));
            check(type.calls == 4 && pos.calls == 2, "throwing hash runs once per probe");
            pos.failure = new IllegalStateException("immutable");
            expectFailure(pos.failure, () -> probe.test(pos, type));
            check(type.calls == 4 && pos.calls == 3, "immutable precedes hash");
            npe(() -> probe.test(null, type));
            npe(() -> probe.test(BlockPos.ZERO, null));
        }
    }

    private static void toggles() throws Exception {
        Field depth = field(LevelTicks.class, "marrow$scanDepth");
        Field valid = field(LevelTicks.class, "marrow$minValid");
        Field dirty = field(LevelTicks.class, "marrow$scanDirty");
        Field min = field(LevelTicks.class, "marrow$minNextTick");
        var delivered = new ArrayList<String>();
        var failure = new IllegalStateException("disabled scan");
        var level = new LevelTicks<String>(key -> {
            if (!TickAccelState.tickAccel) throw failure;
            TickAccelState.tickAccel = false;
            return false;
        });
        var chunk = new LevelChunkTicks<String>();
        chunk.schedule(new ScheduledTick<>("later", BlockPos.ZERO, 8, 0));
        TickAccelState.tickAccel = false;
        level.addContainer(ChunkPos.ZERO, chunk);
        level.schedule(new ScheduledTick<>("early", BlockPos.ZERO, 4, 1));
        level.tick(1, 1, (p, t) -> delivered.add(t));
        expectFailure(failure, () -> level.tick(4, 1, (p, t) -> delivered.add(t)));
        check(!valid.getBoolean(level) && !dirty.getBoolean(level) && depth.getInt(level) == 0
            && min.getLong(level) == 0, "disabled writes and scans leave cache untouched");
        TickAccelState.tickAccel = true;
        level.tick(2, 1, (p, t) -> delivered.add(t));
        check(valid.getBoolean(level) && min.getLong(level) == 4, "enabled scan publishes deadline");
        TickAccelState.tickAccel = false;
        level.schedule(new ScheduledTick<>("first", BlockPos.ZERO, 3, 2));
        check(!valid.getBoolean(level) && dirty.getBoolean(level), "disabled write invalidates existing deadline");
        level.tick(2, 1, (p, t) -> delivered.add(t));
        check(!valid.getBoolean(level) && dirty.getBoolean(level) && min.getLong(level) == 4,
            "disabled scan does not republish");
        TickAccelState.tickAccel = true;
        level.tick(3, 1, (p, t) -> delivered.add(t));
        check(!TickAccelState.tickAccel && delivered.isEmpty() && !valid.getBoolean(level)
            && depth.getInt(level) == 0, "disable during scan prevents publication");
        TickAccelState.tickAccel = true;
        level.tick(2, 1, (p, t) -> delivered.add(t));
        check(valid.getBoolean(level) && min.getLong(level) == 3, "reactivation observes the earlier deadline");

        // Observe the actual fastutil caller even when both algorithms give identical results.
        class Type {
            boolean vanilla;

            @Override public int hashCode() {
                vanilla = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().equals(ObjectOpenCustomHashSet.class.getName())));
                return 42;
            }
        }
        var set = TickAccelRuntime.newTickPositionSet(ScheduledTick.UNIQUE_TICK_HASH);
        var type = new Type();
        var tick = new ScheduledTick<>(type, BlockPos.ZERO, 0, 0);
        for (boolean enabled : new boolean[] {true, false, true}) {
            TickAccelState.tickAccel = enabled;
            check(set.add(tick) && type.vanilla != enabled, "add follows runtime gate");
            type.vanilla = enabled;
            check(set.remove(tick) && type.vanilla != enabled, "remove follows runtime gate");
        }
        try {
            PerfAccelConfig.applyConfig("vessel.profile", "vanilla_parity");
            check(set.add(tick) && type.vanilla, "parity profile delegates add");
            type.vanilla = false;
            check(set.remove(tick) && type.vanilla, "parity profile delegates remove");
        } finally {
            PerfAccelConfig.resetFromSystemProperties();
        }
    }

    private static <T> void replay(DataOutputStream trace, T first, T second, String mode) throws Exception {
        boolean patched = !mode.equals("vanilla");
        boolean probe = patched && !mode.equals("ticks_probe");
        boolean future = patched && !mode.equals("ticks_future");
        TickAccelState.resetStats();
        var denied = new ChunkPos(-1, -1);
        boolean[] eligible = {false};
        List<Long> examined = new ArrayList<>();
        var level = new LevelTicks<T>(key -> {
            examined.add(key);
            return eligible[0] || key != denied.pack();
        });
        var origin = new LevelChunkTicks<T>();
        level.addContainer(ChunkPos.ZERO, origin);
        check(field(LevelTicks.class, "containersToTick").get(level).getClass()
            == PriorityQueue.class, "container factory");
        check(field(LevelChunkTicks.class, "tickQueue").get(origin).getClass()
            == PriorityQueue.class, "chunk factory");
        for (Object set : List.of(field(LevelTicks.class, "toRunThisTickSet").get(level),
                                  field(LevelChunkTicks.class, "ticksPerPosition").get(origin))) {
            check(set.getClass() == (probe ? TickAccelRuntime.TickPositionSet.class : ObjectOpenCustomHashSet.class),
                "probe factory");
        }

        List<BlockPos> deliveries = new ArrayList<>();
        java.util.function.BiConsumer<BlockPos, T> record = (pos, type) -> {
            check(type == first || type == second, "type identity");
            deliveries.add(pos);
            try {
                trace.writeLong(pos.asLong());
                trace.writeBoolean(type == first);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };
        var neg = new BlockPos(-1, -1, -1);
        var positive = new BlockPos(16, 3, 0);
        var before = new LevelChunkTicks<>(List.of(new SavedTick<>(first, neg, 2, TickPriority.NORMAL)));
        var after = new LevelChunkTicks<>(List.of(new SavedTick<>(second, positive, 2, TickPriority.NORMAL)));
        before.unpack(3);
        level.addContainer(denied, before);
        level.addContainer(ChunkPos.containing(positive), after);
        after.unpack(3);
        level.tick(0, 1, record);
        level.tick(1, 1, record);
        check(TickAccelState.futureSkips.sum() == counted(future ? 1 : 0), "future ablation");
        level.tick(5, 10, record);
        check(deliveries.equals(List.of(positive)) && level.hasScheduledTick(neg.mutable(), first), "denied and unpacked");
        eligible[0] = true;
        level.tick(5, 10, record);
        check(deliveries.equals(List.of(positive, neg)), "denied becomes eligible");
        level.removeContainer(denied);
        before.schedule(new ScheduledTick<>(second, neg, -100, 0));
        level.tick(6, 10, record);
        check(!level.hasScheduledTick(neg, second) && deliveries.size() == 2, "detached");
        level.addContainer(denied, before);
        level.tick(6, 10, record);
        check(deliveries.size() == 3 && deliveries.getLast().equals(neg), "reloaded");

        var zero = BlockPos.ZERO;
        var mutable = zero.mutable();
        var custom = new ProbePos();
        level.schedule(new ScheduledTick<>(first, zero, 7, 1));
        level.schedule(new ScheduledTick<>(second, zero, 7, 2));
        check(level.hasScheduledTick(mutable, first), "mutable membership");
        mutable.set(1, 1, 1);
        check(!level.hasScheduledTick(mutable, first), "mutated miss");
        mutable.set(zero);
        check(level.hasScheduledTick(custom, first) && custom.calls == 1, "custom immutable probe");
        npe(() -> level.hasScheduledTick(null, first));
        npe(() -> origin.hasScheduledTick(null, first));
        npe(() -> level.hasScheduledTick(zero, null));
        npe(() -> level.willTickThisTick(null, first));
        npe(() -> level.willTickThisTick(zero, null));
        level.tick(7, 2, (pos, type) -> {
            record.accept(pos, type);
            if (type == first) {
                check(level.willTickThisTick(mutable, second), "remaining mutable");
                check(level.willTickThisTick(custom, second) && custom.calls == 2, "remaining custom");
                npe(() -> level.willTickThisTick(null, second));
                npe(() -> level.willTickThisTick(zero, null));
                level.schedule(new ScheduledTick<>(first, neg, Long.MIN_VALUE, -1));
            }
        });
        check(!level.willTickThisTick(mutable, second) && level.hasScheduledTick(neg, first), "callback scheduling");
        level.tick(Long.MIN_VALUE, 1, record);
        check(deliveries.size() == 6 && deliveries.getLast().equals(neg), "earlier callback deadline");
        check((TickAccelState.probes.sum() > 0) == (probe && TickAccelState.STATS), "probe ablation");

        for (int i = 0; i < 16; i++) {
            level.schedule(new ScheduledTick<>(i % 2 == 0 ? first : second, new BlockPos(i, 0, 0), 9, i % 3));
        }
        level.copyArea(new BoundingBox(0, 0, 0, 15, 0, 0), new Vec3i(1, 0, 0));
        check(level.count() == 32 && level.hasScheduledTick(new BlockPos(16, 0, 0), second), "overlapping copy");
        level.clearArea(new BoundingBox(3, 0, 0, 7, 0, 0));
        check(level.count() == 22, "area removal");
        level.tick(9, 65537, record);
        check(level.count() == 0 && deliveries.size() == 28, "area drain");

        // Fill both sides of the 65536 boundary. Repeated priorities and orders force ties
        // within each chunk and between distinct containers, including packed key zero.
        var positions = List.of(ChunkPos.ZERO, denied, new ChunkPos(1, 0), new ChunkPos(-1, 0));
        level.addContainer(positions.getLast(), new LevelChunkTicks<>());
        var priorities = TickPriority.values();
        int total = 1 + 65536 + 65537;
        for (int i = 0; i < total; i++) {
            int j = i >>> 2;
            var pos = positions.get(i & 3).getBlockAt(j & 15, (j >>> 8) - 64, (j >>> 4) & 15);
            level.schedule(new ScheduledTick<>((j & 1) == 0 ? first : second, pos, 10,
                priorities[j % priorities.length], j % 11));
        }
        for (int cap : new int[] {0, 1, 65536, 65537}) {
            int start = deliveries.size();
            level.tick(10, cap, record);
            total -= cap;
            check(deliveries.size() - start == cap && level.count() == total, "cap " + cap);
            trace.writeInt(level.count());
        }
        trace.writeInt(examined.size());
        for (long key : examined) trace.writeLong(key);
    }

    private static void reentrantPack() {
        var saved = new SavedTick<>("pending", BlockPos.ZERO, 2, TickPriority.NORMAL);
        var added = new ScheduledTick<>("during copy", BlockPos.ZERO, 10, 0);
        class Pending extends java.util.AbstractList<SavedTick<String>> {
            LevelChunkTicks<String> chunk;
            @Override public int size() { return 1; }
            @Override public SavedTick<String> get(int index) { return saved; }
            @Override public Object[] toArray() {
                chunk.schedule(added);
                return super.toArray();
            }
        }
        var pending = new Pending();
        pending.chunk = new LevelChunkTicks<>(pending);
        TickAccelState.resetStats();
        check(pending.chunk.pack(7).equals(List.of(saved, added.toSavedTick(7))), "schedule during pending copy");
        check(TickAccelState.smallPacks.sum() == 0, "pending copy must use vanilla");
    }

    private static void packs() {
        var saved = new SavedTick<>("pending", BlockPos.ZERO, -7, TickPriority.HIGH);
        List<List<SavedTick<String>>> cases = Arrays.asList(null, List.of(), List.of(saved), List.of(saved, saved));
        long[] times = {0, Long.MIN_VALUE, Long.MAX_VALUE, (long) Integer.MAX_VALUE + 1};
        for (boolean enabled : new boolean[] {true, false}) {
            TickAccelState.tickAccel = enabled;
            for (var pending : cases) {
                for (int size : new int[] {0, 1, 2, 10}) {
                    var chunk = pending == null ? new LevelChunkTicks<String>() : new LevelChunkTicks<>(pending);
                    var live = new ArrayList<ScheduledTick<String>>();
                    for (int i = 0; i < size; i++) {
                        var tick = new ScheduledTick<>("live", new BlockPos(i, 1, 0),
                            times[(i + 1) % times.length], TickPriority.LOW, -i);
                        chunk.schedule(tick);
                        live.addFirst(tick);
                    }
                    for (long now : times) {
                        var expected = new ArrayList<SavedTick<String>>();
                        if (pending != null) expected.addAll(pending);
                        for (var t : live) {
                            expected.add(new SavedTick<>(t.type(), t.pos(), (int) (t.triggerTick() - now), t.priority()));
                        }
                        TickAccelState.resetStats();
                        var a = chunk.pack(now);
                        var b = chunk.pack(now);
                        check(a.getClass() == ArrayList.class && a != b && a != pending && a.equals(expected), "pack order/delay");
                        a.clear();
                        a.add(saved);
                        check(b.equals(expected) && chunk.pack(now).equals(expected), "pack alias");
                        check(TickAccelState.smallPacks.sum() == counted(enabled && pending == null && size <= 1 ? 3 : 0),
                            "pack fallback");
                    }
                }
            }
        }
        TickAccelState.tickAccel = true;
    }

    private static void live(String mode, Path trace) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(trace)))) {
            replay(out, Blocks.STONE, Blocks.DIRT, mode);
            replay(out, Fluids.WATER, Fluids.LAVA, mode);
        }
        emptyProbes();
        reentrantPack();
        if (mode.equals("no_bridge")) World.unbridged();
        if (mode.equals("on") || mode.equals("no_stats")) {
            check(TickAccelState.STATS == mode.equals("on"), "stats mode");
            TickAccelState.resetStats();
            collections();
            scheduler();
            dirtyScans();
            toggles();
            packs();
            World.run();
            check(Agent.patched.equals(Mc264TickAccelHooks.targetClasses(true)), "live patches " + Agent.patched);
        }
        System.out.println("[TickAccelParityTest] " + mode + " " + checks + " live checks");
    }

    /** Only loaded in the verified launcher JVM. Allocate world shells without starting a server. */
    public static final class World {
        private static final List<BlockPos> blocks = new ArrayList<>();
        private static final List<BlockPos> fluids = new ArrayList<>();
        private static final List<BlockPos> reads = new ArrayList<>();
        private static final List<BlockPos> precipitationHits = new ArrayList<>();
        private static int captures;
        private static final List<Object> callbacks = new ArrayList<>();

        private static <T> T shell(Class<T> type) throws Exception {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field(unsafe, "theUnsafe").get(null), type));
        }

        private static final class CustomLevel extends ServerLevel {
            int calls;

            CustomLevel() { super(null, null, null, null, null, null, null, false); }

            @Override
            public BlockPos getBlockRandomPos(int x, int y, int z, int mask) {
                calls++;
                BlockPos pos = super.getBlockRandomPos(x, y, z, mask);
                return new BlockPos(pos.getX() ^ 1, pos.getY(), pos.getZ());
            }
        }

        private static final class Chunk extends LevelChunk {
            Section[] samples;

            Chunk() { super(null, (ChunkPos) null); }

            @Override public ChunkPos getPos() { return new ChunkPos(-13, -21); }
            @Override public LevelChunkSection[] getSections() { return samples; }
            @Override public int getMinY() { return -64; }
        }

        private static final class Section extends LevelChunkSection {
            BlockState state;

            Section() { super((PalettedContainerFactory) null); }

            @Override public boolean isRandomlyTicking() { return true; }

            @Override
            public BlockState getBlockState(int x, int y, int z) {
                reads.add(new BlockPos(x, y, z));
                return state;
            }
        }

        private static final class TickingBlock extends BlockState {
            private final Section replace;
            private IllegalStateException failure;

            TickingBlock(Section replace) {
                super(Blocks.STONE, new Property<?>[0], new Comparable<?>[0]);
                this.replace = replace;
            }

            @Override public boolean isRandomlyTicking() { return true; }

            @Override
            public FluidState getFluidState() {
                return (replace == null ? Fluids.EMPTY : Fluids.LAVA).defaultFluidState();
            }

            @Override
            public void randomTick(ServerLevel level, BlockPos pos, RandomSource random) {
                blocks.add(pos);
                if (failure != null) throw failure;
                if (replace != null) {
                    replace.state = Blocks.AIR.defaultBlockState();
                }
            }
        }

        public static void precipitation(Object pos) {
            precipitationHits.add((BlockPos) pos);
        }

        public static void lavaTick(Object pos, Object state) {
            check(((FluidState) state).getType() == Fluids.LAVA, "lava callback");
            fluids.add((BlockPos) pos);
        }

        private static void samples(ServerLevel level, Chunk chunk, boolean enabled) throws Exception {
            TickAccelState.tickAccel = enabled;
            TickAccelState.resetStats();
            reads.clear();
            blocks.clear();
            fluids.clear();
            precipitationHits.clear();
            int count = 8;
            int seed = Integer.MAX_VALUE;
            var rand = field(Level.class, "randValue");
            rand.setInt(level, seed);
            int[] rolls = {0};
            RandomSource random = (RandomSource) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[] {RandomSource.class}, (proxy, method, args) -> {
                    check(method.getName().equals("nextInt") && args[0].equals(48), "precipitation roll");
                    return ++rolls[0] == 3 ? 0 : 1;
                });
            field(Level.class, "random").set(level, random);
            chunk.samples = new Section[4];
            for (int i = 0; i < chunk.samples.length; i++) chunk.samples[i] = shell(Section.class);
            chunk.samples[0].state = new TickingBlock(null);
            chunk.samples[1].state = Blocks.LAVA.defaultBlockState();
            check(!chunk.samples[1].isRandomlyTickingFluids()
                && chunk.samples[1].state.getFluidState().isRandomlyTicking(), "stale fluid counter");
            chunk.samples[2].state = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
            check(chunk.samples[2].state.getFluidState().getType() == Fluids.WATER
                && !chunk.samples[2].state.getFluidState().isRandomlyTicking(), "non-ticking waterlogged slab");
            Section both = chunk.samples[3];
            both.state = new TickingBlock(both);
            var events = new ArrayList<String>();
            ProfilerFiller profiler = (ProfilerFiller) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[] {ProfilerFiller.class}, (proxy, method, args) -> {
                    events.add(method.getName() + (args == null ? "" : "/" + args[0]));
                    return null;
                });
            try (var _ = Profiler.use(profiler)) {
                level.tickChunk(chunk, count);
            }
            seed = seed * 3 + 1013904223;
            int rain = seed >> 2;
            int rainX = (rain & 15) ^ (level instanceof CustomLevel ? 1 : 0);
            check(rolls[0] == count && precipitationHits.equals(List.of(
                chunk.getPos().getBlockAt(rainX, (rain >> 16) & 15, (rain >> 8) & 15))), "precipitation position");
            var expectedEvents = new ArrayList<>(List.of("startTick", "push/iceandsnow", "popPush/tickBlocks"));
            var expectedBlocks = new ArrayList<BlockPos>();
            var expectedFluids = new ArrayList<BlockPos>();
            int samples = count * chunk.samples.length;
            check(reads.size() == samples, "one lookup per sample");
            for (int i = 0; i < samples; i++) {
                expectedEvents.add("push/randomTick");
                expectedEvents.add("pop");
                seed = seed * 3 + 1013904223;
                int bits = seed >> 2;
                int x = (bits & 15) ^ (level instanceof CustomLevel ? 1 : 0);
                int y = (bits >> 16) & 15, z = (bits >> 8) & 15;
                check(reads.get(i).equals(new BlockPos(x, y, z)), "section coordinates");
                BlockPos pos = chunk.getPos().getBlockAt(x, -64 + (i / count) * 16 + y, z);
                if (i < count || i == 3 * count) expectedBlocks.add(pos);
                // LiquidBlock forwards its own random tick to lava before the fluid callback.
                if (i >= count && i < 2 * count) {
                    expectedFluids.add(pos);
                    expectedFluids.add(pos);
                } else if (i == 3 * count) expectedFluids.add(pos);
            }
            expectedEvents.add("pop");
            expectedEvents.add("endTick");
            check(events.equals(expectedEvents), "profiler balance " + events);
            check(blocks.equals(expectedBlocks), "block callbacks via server policy " + blocks);
            check(fluids.equals(expectedFluids), "fluid callbacks from original state " + fluids);
            check(both.state.isAir() && blocks.getLast() == fluids.getLast(), "shared position after replacement");
            check(rand.getInt(level) == seed, "final randValue");
            boolean fast = enabled && TickAccelState.STATS && level.getClass() == ServerLevel.class;
            check(TickAccelState.posSamples.sum() == (fast ? samples : 0), "sample gate");
            check(TickAccelState.posMaterialized.sum() == (fast ? 2 * count + 1 : 0), "one materialization per hit");
            if (level instanceof CustomLevel custom) check(custom.calls == samples + 1, "virtual sampler preserved");

            var throwing = new TickingBlock(chunk.samples[0]);
            throwing.failure = new IllegalStateException("block callback");
            chunk.samples[0].state = throwing;
            events.clear();
            try (var _ = Profiler.use(profiler)) {
                expectFailure(throwing.failure, () -> level.tickChunk(chunk, 2));
            }
            check(blocks.size() == expectedBlocks.size() + 1 && fluids.equals(expectedFluids)
                && reads.size() == samples + 1 && rand.getInt(level) == seed * 3 + 1013904223,
                "throwing block stops before fluid and next sample");
            check(events.equals(List.of("startTick", "push/iceandsnow", "popPush/tickBlocks", "push/randomTick", "endTick")),
                "throwing callback profiler trace " + events);
        }

        public static void capture() { captures++; }

        public static void spawn(Object predicate, Object after) {
            check(predicate instanceof NaturalSpawner.SpawnPredicate && after instanceof NaturalSpawner.AfterSpawnCallback,
                "callback types");
            callbacks.add(predicate);
            callbacks.add(after);
        }

        private static NaturalSpawner.SpawnState state(boolean allow) throws Exception {
            var state = shell(NaturalSpawner.SpawnState.class);
            field(NaturalSpawner.SpawnState.class, "localMobCapCalculator").set(state, new LocalMobCapCalculator(null) {
                @Override public boolean canSpawn(MobCategory category, ChunkPos pos) { return allow; }
            });
            return state;
        }

        private static void spawning(ServerLevel level, Chunk chunk) throws Exception {
            TickAccelState.resetStats();
            var categories = List.of(MobCategory.MONSTER, MobCategory.CREATURE);
            var denied = state(false);
            NaturalSpawner.spawnForChunk(level, chunk, denied, categories);
            var empty = (Mc264TickAccelHooks.SpawnStateBridge) denied;
            check(captures == 0 && callbacks.isEmpty() && empty.marrow$getSpawnPredicate() == null
                && empty.marrow$getAfterSpawnCallback() == null, "cap denial makes no captures");
            var a = state(true);
            var b = state(true);
            var first = (Mc264TickAccelHooks.SpawnStateBridge) a;
            var second = (Mc264TickAccelHooks.SpawnStateBridge) b;
            NaturalSpawner.spawnForChunk(level, chunk, a, categories);
            check(captures == 2 && callbacks.size() == 4 && TickAccelState.spawnHits.sum() == counted(2), "one pair per state");
            check(first.marrow$getSpawnPredicate() == callbacks.get(0) && first.marrow$getAfterSpawnCallback() == callbacks.get(1)
                && callbacks.get(0) == callbacks.get(2) && callbacks.get(1) == callbacks.get(3), "cached deliveries");
            NaturalSpawner.spawnForChunk(level, chunk, b, categories);
            check(captures == 4 && second.marrow$getSpawnPredicate() == callbacks.get(4)
                && second.marrow$getAfterSpawnCallback() == callbacks.get(5)
                && callbacks.get(4) != callbacks.get(0) && callbacks.get(5) != callbacks.get(1), "independent captures");
            NaturalSpawner.spawnForChunk(level, chunk, a, categories);
            check(captures == 4 && TickAccelState.spawnHits.sum() == counted(8) && callbacks.get(8) == callbacks.get(0)
                && callbacks.get(9) == callbacks.get(1), "reuse across calls");
            TickAccelState.tickAccel = false;
            NaturalSpawner.spawnForChunk(level, chunk, a, categories);
            check(captures == 8 && TickAccelState.spawnHits.sum() == counted(8) && callbacks.size() == 16
                && callbacks.get(12) != callbacks.get(0) && callbacks.get(13) != callbacks.get(1), "disabled bindings");
            TickAccelState.tickAccel = true;
        }

        static void unbridged() throws Exception {
            var level = shell(ServerLevel.class);
            var chunk = shell(Chunk.class);
            var state = state(true);
            check(TickAccelState.isSpawnEnabled() && !Mc264TickAccelHooks.SpawnStateBridge.class.isInstance(state),
                "unpatched SpawnState");
            NaturalSpawner.spawnForChunk(level, chunk, state, List.of(MobCategory.MONSTER, MobCategory.CREATURE));
            check(captures == 4 && callbacks.size() == 4 && TickAccelState.spawnHits.sum() == 0,
                "unbridged state binds both callbacks per category");
        }

        static void run() throws Exception {
            var level = shell(ServerLevel.class);
            var chunk = shell(Chunk.class);
            samples(level, chunk, true);
            samples(level, chunk, false);
            samples(shell(CustomLevel.class), chunk, true);
            spawning(level, chunk);
        }
    }
}
