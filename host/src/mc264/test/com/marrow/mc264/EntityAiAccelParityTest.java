package com.marrow.mc264;

import com.google.common.collect.ImmutableList;
import com.marrow.hostcore.Mc264EntityAiAccelHooks;
import com.marrow.hostcore.PerfAccelConfig;
import com.mojang.datafixers.util.Pair;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import net.minecraft.SharedConstants;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.PrimaryLevelData;

/** Gates run on the compile classpath. Only the child loads the instrumented Minecraft classes. */
public final class EntityAiAccelParityTest {
    private static int checks;
    private EntityAiAccelParityTest() {}

    static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    static <T> T parity(String label, Supplier<T> query) {
        EntityAiAccelState.aiAccel = false;
        T vanilla = query.get();
        EntityAiAccelState.aiAccel = true;
        T fast = query.get();
        checks++;
        if (!Objects.equals(vanilla, fast)) {
            throw new AssertionError(label + ": vanilla=" + vanilla + ", accelerated=" + fast);
        }
        return fast;
    }

    // Several real owners normally need an entire running server and disk storage. Initialize
    // only fields read by the methods under test, in this disposable child VM.
    static <T> T allocate(Class<T> type) {
        try {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            Field field = unsafe.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(type.getName(), e);
        }
    }

    static void set(Object target, Class<?> owner, String name, Object value) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(name, e);
        }
    }

    static Method method(Class<?> owner, String name, Class<?>... params) throws NoSuchMethodException {
        Method method = owner.getDeclaredMethod(name, params);
        method.setAccessible(true);
        return method;
    }

    private static final Map<String, String> GATES = Map.of(
        "path_eval", "isPathEvalEnabled",
        "path_finder", "isPathFinderEnabled",
        "ai_goals_brain", "isAiGoalsBrainEnabled",
        "poi_lookup", "isPoiLookupEnabled",
        "entity_tracking", "isEntityTrackingEnabled");

    private static void gates() throws Exception {
        check(EntityAiAccelState.aiAccel == EntityAiAccelState.FORCE, "default activation");
        check(EntityAiAccelState.parseDisableSet(null).isEmpty(), "null disable list");
        check(EntityAiAccelState.parseDisableSet("   ").isEmpty(), "blank disable list");
        check(EntityAiAccelState.parseDisableSet(" AI, ,path_EVAL,ai ").equals(Set.of("ai", "path_eval")),
            "case-insensitive ablation");
        boolean prior = EntityAiAccelState.aiAccel;
        try {
            EntityAiAccelState.aiAccel = false;
            check(!EntityAiAccelState.isActive(), "runtime off");
            EntityAiAccelState.aiAccel = true;
            boolean active = !EntityAiAccelState.EXPLICIT_OFF && !PerfAccelConfig.isVesselMasterOrParityDisabled();
            check(EntityAiAccelState.isActive() == active, "activation");
            for (String config : List.of("vessel.profile=vanilla_parity", "vessel.profile=off", "vessel.enabled=false")) {
                PerfAccelConfig.resetFromSystemProperties();
                String[] parts = config.split("=");
                PerfAccelConfig.applyConfig(parts[0], parts[1]);
                check(!EntityAiAccelState.isActive() && !EntityAiAccelState.isPathEvalEnabled()
                    && !EntityAiAccelState.isPathFinderEnabled() && !EntityAiAccelState.isAiGoalsBrainEnabled()
                    && !EntityAiAccelState.isPoiLookupEnabled() && !EntityAiAccelState.isEntityTrackingEnabled(), config);
            }
        } finally {
            EntityAiAccelState.aiAccel = prior;
            PerfAccelConfig.resetFromSystemProperties();
        }
        Set<String> keys = GATES.keySet();
        for (String token : keys) config("true", false, token, Set.of(token));
        config("true", false, " AI ", keys);
        config("true", false, "ALL", keys);
        config("true", false, "path_eval, poi_lookup", Set.of("path_eval", "poi_lookup"));
        config("", false, "", Set.of());
        config("", true, "unrelated", Set.of());
        config("false", true, "", keys);
    }

    // Class initialization latches the properties. Reload only the agent JAR for each combination.
    private static void config(String ai, boolean force, String disable, Set<String> off) throws Exception {
        var props = System.getProperties();
        var copy = (java.util.Properties) props.clone();
        copy.setProperty("marrow.accel.ai", ai);
        copy.setProperty("marrow.accel.force", Boolean.toString(force));
        copy.setProperty("marrow.accel.disable", disable);
        copy.setProperty("marrow.accel.stats", "false");
        copy.setProperty("marrow.vessel.enabled", "true");
        copy.setProperty("marrow.vessel.profile", "default");
        URL jar = EntityAiAccelState.class.getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new URLClassLoader(new URL[] { jar }, ClassLoader.getPlatformClassLoader())) {
            System.setProperties(copy);
            Class<?> state = Class.forName(EntityAiAccelState.class.getName(), true, loader);
            boolean on = ai.equals("true") || force && !ai.equals("false");
            check(state.getField("aiAccel").getBoolean(null) == on && state.getField("FORCE").getBoolean(null) == on,
                "force " + ai + "/" + force);
            state.getField("aiAccel").setBoolean(null, true);
            for (String key : GATES.keySet()) {
                boolean enabled = (boolean) state.getMethod(GATES.get(key)).invoke(null);
                check(enabled == !off.contains(key), key + " disabled by " + disable + ", ai=" + ai);
            }
        } finally {
            System.setProperties(props);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            EntityAiAccelState.resetStats();
            if (args[0].equals("managerOnly")) {
                EntityAiPoiParity.unbridged();
                check(Agent.patched.equals(Set.of(Mc264EntityAiAccelHooks.CLS_POI_MANAGER)), "manager only");
                System.out.println("[EntityAiAccelParityTest] manager only PASS (" + checks + " checks)");
                return;
            }
            EntityAiPathParity.run();
            EntityAiPoiParity.run();
            testGoals();
            testBrain();
            testTracking();
            check(Agent.patched.equals(Mc264EntityAiAccelHooks.targetClasses(true)), "transformed " + Agent.patched);
            String summary = EntityAiAccelState.statsSummary();
            EntityAiAccelState.printStatsOnce();
            for (Field field : EntityAiAccelState.class.getFields()) {
                if (field.getType() != LongAdder.class) continue;
                long count = ((LongAdder) field.get(null)).sum();
                check(count > 0 && summary.contains(field.getName() + "=" + count), field.getName());
            }
            EntityAiAccelState.resetStats();
            for (Field field : EntityAiAccelState.class.getFields()) {
                if (field.getType() == LongAdder.class) check(((LongAdder) field.get(null)).sum() == 0, field.getName());
            }
            System.out.println("[EntityAiAccelParityTest] runtime PASS (" + checks + " checks)");
            return;
        }
        gates();
        boolean runtime = EntityAiAccelParityTest.class.getResource("/com/mojang/logging/LogUtils.class") != null;
        if (runtime) {
            runWithAgent("transformed");
            runWithAgent("managerOnly");
        }
        System.out.println("[EntityAiAccelParityTest] PASS (" + checks + " checks, runtime=" + runtime + ")");
    }

    private static void runWithAgent(String mode) throws Exception {
        var jar = Files.createTempFile("entity-ai-test", ".jar");
        try {
            Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Premain-Class", Agent.class.getName());
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                out.finish();
            }
            int exit = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xverify:all", "--enable-native-access=ALL-UNNAMED", "-javaagent:" + jar + "=" + mode, "-Dmarrow.accel.ai=true",
                "-Dmarrow.accel.stats=true", "-cp", System.getProperty("java.class.path"),
                EntityAiAccelParityTest.class.getName(), mode).inheritIO().start().waitFor();
            check(exit == 0, "transformed child exited " + exit);
        } finally {
            Files.deleteIfExists(jar);
        }
    }

    public static final class Agent implements ClassFileTransformer {
        static final Set<String> patched = ConcurrentHashMap.newKeySet();

        private final boolean managerOnly;

        private Agent(boolean managerOnly) {
            this.managerOnly = managerOnly;
        }

        public static void premain(String args, Instrumentation inst) {
            inst.addTransformer(new Agent(args.equals("managerOnly")));
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] data) {
            if (managerOnly && !Mc264EntityAiAccelHooks.CLS_POI_MANAGER.equals(name)) return null;
            if (!Mc264EntityAiAccelHooks.isTargetClass(name, true)) return null;
            byte[] result = Mc264EntityAiAccelHooks.patchClass(name, data, true, ClassHierarchyResolver.ofResourceParsing(loader));
            if (result != null) patched.add(name);
            return result;
        }
    }

    // GoalSelector is intentionally unhooked; this guards vanilla EnumSet iterator snapshot semantics only.
    private static void testGoals() throws Exception {
        Method replace = method(GoalSelector.class, "goalCanBeReplacedForAllFlags", WrappedGoal.class, Map.class);
        var flags = EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK);
        Goal goal = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public EnumSet<Flag> getFlags() { return flags; }
        };
        var lock = new WrappedGoal(2, goal) {
            @Override public boolean canBeReplacedBy(WrappedGoal other) {
                return flags.remove(Goal.Flag.LOOK);
            }
        };
        var locks = Map.of(Goal.Flag.MOVE, lock, Goal.Flag.LOOK, lock);
        check(!(boolean) replace.invoke(null, new WrappedGoal(1, goal), locks) && !flags.contains(Goal.Flag.LOOK),
            "goal iterator retains the second flag");
    }

    private static final class Action implements BehaviorControl<LivingEntity> {
        final List<String> events;
        final String name;
        boolean running;
        Runnable onTick;

        Action(List<String> events, String name, boolean running) {
            this.events = events;
            this.name = name;
            this.running = running;
        }

        @Override public Behavior.Status getStatus() { return running ? Behavior.Status.RUNNING : Behavior.Status.STOPPED; }
        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
        @Override public String debugString() { return name; }
        @Override public boolean tryStart(ServerLevel level, LivingEntity entity, long time) {
            events.add("start" + name + time);
            running = true;
            return true;
        }
        @Override public void doStop(ServerLevel level, LivingEntity entity, long time) {
            events.add("stop" + name + time);
            running = false;
        }
        @Override public void tickOrStop(ServerLevel level, LivingEntity entity, long time) {
            events.add("tick" + name + time);
            if (onTick != null) onTick.run();
        }
    }

    private static ServerLevel level(long time) {
        ServerLevel level = allocate(ServerLevel.class);
        var data = allocate(PrimaryLevelData.class);
        set(data, PrimaryLevelData.class, "gameTime", time);
        set(level, Level.class, "levelData", data);
        return level;
    }

    @SuppressWarnings("deprecation")
    private static List<String> brainEvents() {
        var brain = new Brain<LivingEntity>();
        List<String> events = new ArrayList<>();
        ServerLevel level = level(42);
        LivingEntity entity = allocate(Zombie.class);
        set(entity, Entity.class, "level", level(77));
        Action a = new Action(events, "A", true);
        Action b = new Action(events, "B", true);
        Action c = new Action(events, "C", false);
        a.onTick = () -> {
            b.doStop(level, entity, 42);
            c.tryStart(level, entity, 42);
            brain.stopAll(level, entity);
        };
        brain.addActivity(Activity.PLAY, ImmutableList.of(Pair.of(3, c), Pair.of(2, b)), Set.of(), Set.of());
        brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(1, a)), Set.of(), Set.of());
        // Exceed the initial scratch capacity and verify later priorities keep their original order.
        var more = ImmutableList.<Pair<Integer, ? extends BehaviorControl<? super LivingEntity>>>builder();
        for (int i = 0; i < 9; i++) more.add(Pair.of(4 + i, new Action(events, "D" + i, true)));
        brain.addActivity(Activity.REST, more.build(), Set.of(), Set.of());
        brain.tick(level, entity);
        int count = events.size();
        brain.tick(level, entity);
        check(events.size() == count, "stopped behaviors leaked into next snapshot");
        return events;
    }

    @SuppressWarnings("deprecation")
    private static void testBrain() {
        var callbacks = parity("brain subclass", () -> {
            List<String> log = new ArrayList<>();
            var action = new Action(log, "override", true);
            var brain = new Brain<LivingEntity>() {
                @Override public List<BehaviorControl<? super LivingEntity>> getRunningBehaviors() {
                    return List.of(action);
                }
            };
            LivingEntity entity = allocate(Zombie.class);
            set(entity, Entity.class, "level", level(77));
            brain.tick(level(42), entity);
            brain.stopAll(level(42), entity);
            return log;
        });
        check(callbacks.equals(List.of("tickoverride42", "stopoverride77")), "overridden behavior snapshot");
        var events = parity("brain snapshot", EntityAiAccelParityTest::brainEvents);
        check(events.subList(0, 5).equals(List.of("tickA42", "stopB42", "startC42", "stopA77", "stopC77"))
            && events.contains("tickB42") && !events.contains("tickC42") && events.getLast().equals("tickD842"),
            "nested snapshot " + events);
    }

    private static Entity passenger(EntityType<?> type, Entity... children) {
        Entity entity = allocate(Zombie.class);
        set(entity, Entity.class, "type", type);
        set(entity, Entity.class, "passengers", ImmutableList.copyOf(children));
        return entity;
    }

    private static void testTracking() throws Exception {
        Class<?> tracked = Class.forName(Mc264EntityAiAccelHooks.CLS_TRACKED_ENTITY.replace('/', '.'));
        Method effective = method(tracked, "getEffectiveRange");
        Method scaled = method(tracked, "scaledRange", int.class);
        Object entry = allocate(tracked);
        ChunkMap map = allocate(ChunkMap.class);
        ServerLevel world = level(0);
        set(world, ServerLevel.class, "server", allocate(GameTestServer.class));
        set(map, ChunkMap.class, "level", world);
        set(entry, tracked, "this$0", map);
        Entity lower = passenger(EntityTypes.ITEM);
        Entity higher = passenger(EntityTypes.ENDER_DRAGON);
        int high = higher.getType().clientTrackingRange() * 16;
        int base = lower.getType().clientTrackingRange() * 16 + 1;
        check(high > base, "distinct tracking ranges");
        set(entry, tracked, "range", base);
        Entity root = passenger(EntityTypes.ZOMBIE);
        set(entry, tracked, "entity", root);
        var cases = List.of(List.<Entity>of(), List.of(lower), List.of(higher),
            List.of(passenger(EntityTypes.ITEM, higher)),
            List.of(lower, passenger(EntityTypes.ITEM, passenger(EntityTypes.ITEM, higher))));
        for (int i = 0; i < cases.size(); i++) {
            set(root, Entity.class, "passengers", ImmutableList.copyOf(cases.get(i)));
            long empty = EntityAiAccelState.trackedRangeEmptyFastCalls.sum();
            long occupied = EntityAiAccelState.trackedRangePassengerCalls.sum();
            EntityAiAccelState.aiAccel = false;
            Object vanilla = effective.invoke(entry);
            EntityAiAccelState.aiAccel = true;
            Object fast = effective.invoke(entry);
            check(vanilla.equals(fast) && fast.equals(scaled.invoke(entry, i < 2 ? base : high)), "passengers " + i);
            check(EntityAiAccelState.trackedRangeEmptyFastCalls.sum() == empty + (i == 0 ? 1 : 0)
                && EntityAiAccelState.trackedRangePassengerCalls.sum() == occupied + (i == 0 ? 0 : 1), "tracking stats " + i);
        }
    }
}
