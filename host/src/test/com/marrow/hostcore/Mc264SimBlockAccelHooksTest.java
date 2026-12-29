package com.marrow.hostcore;

import static com.marrow.hostcore.Mc264SimBlockAccelHooks.*;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.classfile.ClassFile.ACC_SYNTHETIC;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** Checks the agent boundary and both sides of the 26.4.1 simulation patch contract. */
public final class Mc264SimBlockAccelHooksTest {
    private Mc264SimBlockAccelHooksTest() {}

    private static int checks;
    private static final String HOOK = "com/marrow/hostcore/Mc264SimBlockAccelHooks";
    private static final Map<String, String> BRIDGES = Map.of(
        CLS_FLOWING_FLUID, "FlowingFluidBridge",
        CLS_HOPPER_BLOCK_ENTITY, "HopperBridge",
        CLS_BASE_CONTAINER_BE, "BaseContainerBridge",
        CLS_COMPOUND_CONTAINER, "CompoundContainerBridge",
        CLS_COLLECTING_NEIGHBOR_UPDATER, "NeighborUpdaterBridge",
        CLS_LEVEL, "LevelBeTickBridge"
    );

    private static final String POS = "Lnet/minecraft/core/BlockPos;";
    private static final String DIR = "Lnet/minecraft/core/Direction;";
    private static final String BLOCK = "Lnet/minecraft/world/level/block/Block;";
    private static final String BS = "Lnet/minecraft/world/level/block/state/BlockState;";
    private static final String FLUID = "Lnet/minecraft/world/level/material/FluidState;";
    private static final String SERVER = "Lnet/minecraft/server/level/ServerLevel;";
    private static final String WORLD = "Lnet/minecraft/world/level/Level;";
    private static final String CONTAINER = "Lnet/minecraft/world/Container;";
    private static final String ITEM = "Lnet/minecraft/world/item/ItemStack;";
    private static final String ORIENTATION = "Lnet/minecraft/world/level/redstone/Orientation;";
    private static final String UPDATER = "L" + CLS_COLLECTING_NEIGHBOR_UPDATER + ";";
    private static final String FLOWING = "L" + CLS_FLOWING_FLUID + ";";
    private static final Map<String, Set<String>> CALLS = Map.of(
        CLS_FLOWING_FLUID, Set.of(
            "trySpreadToSidesFast(" + FLOWING + SERVER + POS + FLUID + BS + ")Z",
            "tryGetSpreadFast(" + FLOWING + SERVER + POS + BS + ")Ljava/util/Map;",
            "tryGetNewLiquidFast(" + FLOWING + SERVER + POS + BS + ")" + FLUID,
            "trySourceNeighborCountFast(" + FLOWING + "Lnet/minecraft/world/level/LevelReader;" + POS + ")I"),
        CLS_HOPPER_BLOCK_ENTITY, Set.of(
            "tryGetSlotsFast(" + CONTAINER + DIR + ")[I",
            "tryPushItemsTickFast(" + WORLD + POS + BS + "L" + CLS_HOPPER_BLOCK_ENTITY + ";)Z",
            "tryIsFullContainerFast(" + CONTAINER + DIR + ")I",
            "trySuckFromContainerFast(Lnet/minecraft/world/level/block/entity/Hopper;" + CONTAINER + ")I",
            "tryAddItemFast(" + CONTAINER + CONTAINER + ITEM + DIR + ")" + ITEM,
            "tryMoveInItemIsEmpty(" + CONTAINER + ITEM + ")Z",
            "fastGetChestContainer(Lnet/minecraft/world/level/block/ChestBlock;" + BS + WORLD + POS
                + "ZLnet/minecraft/world/level/block/entity/ChestBlockEntity;)" + CONTAINER),
        CLS_COLLECTING_NEIGHBOR_UPDATER, Set.of(
            "tryShapeUpdateFast(" + UPDATER + DIR + BS + POS + POS + "II)Z",
            "trySimpleNeighborChangedFast(" + UPDATER + POS + BLOCK + ORIENTATION + ")Z",
            "tryFullNeighborChangedFast(" + UPDATER + BS + POS + BLOCK + ORIENTATION + "Z)Z",
            "tryMultiNeighborUpdateFast(" + UPDATER + POS + BLOCK + DIR + ORIENTATION + ")Z"),
        CLS_LEVEL, Set.of("tryTickBlockEntitiesFast(" + WORLD + ")Z")
    );

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void ownership() {
        for (boolean server : new boolean[] { false, true }) {
            check(targetClasses(server).equals(BRIDGES.keySet()), "six simulation targets");
            for (String name : targetClasses(server)) {
                check(isTargetClass(name, server) && patchClass(name, null, server, null) == null, name);
                // Both block entities also receive container dirty tails from the required hook set.
                boolean shared = name.equals(CLS_HOPPER_BLOCK_ENTITY) || name.equals(CLS_BASE_CONTAINER_BE);
                check(Mc264Hooks.isTargetClass(name, server) == shared, "core overlap " + name);
                check(!Mc264RenderAccelHooks.isTargetClass(name, server)
                    && !Mc264StorageAccelHooks.isTargetClass(name, server)
                    && !Mc264WorldgenAccelHooks.isTargetClass(name, server)
                    && !Mc264LightAccelHooks.isTargetClass(name, server)
                    && !Mc264FeatureAccelHooks.targets(true).contains(name)
                    && !Mc264NetSyncAccelHooks.isTargetClass(name, server), "accelerator overlap " + name);
            }
            check(!isTargetClass(null, server) && !isTargetClass("java/lang/String", server), "non-target");
            check(patchClass(null, new byte[0], server, null) == null
                && patchClass("java/lang/String", new byte[0], server, null) == null, "ignore unrelated bytes");
        }
    }

    private static byte[] read(ClassLoader loader, String name) throws IOException {
        try (InputStream in = loader.getResourceAsStream(name + ".class")) {
            if (in == null) throw new IOException("Missing class " + name);
            return in.readAllBytes();
        }
    }

    private static ClassModel hostClass(String name) throws IOException {
        return ClassFile.of().parse(read(Mc264SimBlockAccelHooksTest.class.getClassLoader(), name));
    }

    private static void isolation(ClassModel model, boolean host) {
        String cls = model.thisClass().asInternalName();
        List<String> banned = host
            ? List.of("net/minecraft/", "com/mojang/", "org/lwjgl/", "com/marrow/bridge/")
            : List.of("net/minecraft/client/", "com/mojang/blaze3d/", "com/mojang/renderpearl/", "org/lwjgl/");
        for (var entry : model.constantPool()) {
            if (entry instanceof ClassEntry c) {
                String type = c.asInternalName();
                check(banned.stream().noneMatch(type::contains) && !type.contains("java/lang/reflect/")
                    && !type.equals("java/lang/invoke/MethodHandle") && !type.contains("java/lang/invoke/VarHandle"), "forbidden class in " + cls + ": " + type);
            }
            // javac uses a Lookup bootstrap descriptor for lambdas and string concatenation.
            // Reject direct calls, including method references, independently of that metadata.
            if (entry instanceof MemberRefEntry ref) {
                String owner = ref.owner().asInternalName();
                String name = ref.name().stringValue();
                check(!owner.startsWith("java/lang/invoke/MethodHandle")
                    && !(owner.equals("java/lang/Class") && (name.equals("forName") || name.startsWith("getDeclared")
                        || name.startsWith("getMethod") || name.startsWith("getField") || name.startsWith("getConstructor"))),
                    "forbidden lookup in " + cls + ": " + owner + "." + name);
            }
        }
        for (var m : model.methods()) {
            check(banned.stream().noneMatch(m.methodType().stringValue()::contains), "method descriptor in " + cls);
        }
        for (var f : model.fields()) {
            check(banned.stream().noneMatch(f.fieldType().stringValue()::contains), "field descriptor in " + cls);
        }
    }

    private static Set<String> signatures(ClassModel model, int flags) {
        Set<String> signatures = new HashSet<>();
        for (MethodModel m : model.methods()) {
            if ((m.flags().flagsMask() & flags) == flags) {
                signatures.add(m.methodName().stringValue() + m.methodType().stringValue());
            }
        }
        return signatures;
    }

    private static void exports() throws Exception {
        ClassModel hook = hostClass(HOOK);
        isolation(hook, true);
        for (var entry : hook.findAttribute(Attributes.nestMembers()).orElseThrow().nestMembers()) {
            isolation(hostClass(entry.asInternalName()), true);
        }
        Path base = Path.of("host", "build", "core-classes-agent");
        Path runtime = base.resolve(RUNTIME + ".class");
        Path state = base.resolve(STATE + ".class");
        if (Files.isRegularFile(runtime)) {
            Set<String> exports = signatures(ClassFile.of().parse(runtime), ACC_PUBLIC | ACC_STATIC);
            for (Set<String> calls : CALLS.values()) {
                for (String sig : calls) check(exports.contains(sig), "missing runtime export " + sig);
            }
        }
        if (Files.isRegularFile(runtime) || Files.isRegularFile(state)) {
            try (var files = Files.list(runtime.getParent())) {
                for (Path file : files.filter(f -> f.getFileName().toString()
                        .matches("SimBlockAccel(State|Runtime)(\\$.*)?\\.class")).toList()) {
                    isolation(ClassFile.of().parse(file), false);
                }
            }
        }
        if (Files.isRegularFile(state)) gates(base);
    }

    private static void gates(Path base) throws Exception {
        Properties original = System.getProperties();
        try {
            // Reload startup constants independently without changing any state in the agent's loader.
            for (String token : List.of("bare", "explicit_off", "all", "sim_blocks", "fluid_spread",
                    "hopper_fast", "neighbor_updater", "be_tick", "enabled")) {
                Properties props = new Properties();
                props.putAll(original);
                props.stringPropertyNames().stream().filter(k -> k.startsWith("marrow.")).forEach(props::remove);
                if (token.equals("enabled")) props.setProperty("marrow.accel.sim_blocks", "true");
                else if (!token.equals("bare")) props.setProperty("marrow.accel.force", "true");
                if (token.equals("explicit_off")) props.setProperty("marrow.accel.sim_blocks", "off");
                props.setProperty("marrow.accel.disable", "unused, " + token.toUpperCase(java.util.Locale.ROOT) + " ");
                System.setProperties(props);
                try (var loader = new URLClassLoader(new URL[] { base.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
                    Class<?> state = loader.loadClass(STATE.replace('/', '.'));
                    boolean active = !Set.of("bare", "explicit_off", "all", "sim_blocks").contains(token);
                    check(state.getField("EXPLICIT_OFF").getBoolean(null) == token.equals("explicit_off"), token);
                    check(state.getMethod("isActive").invoke(null).equals(active), "master " + token);
                    for (var entry : Map.of("fluid_spread", "isFluidSpreadEnabled", "hopper_fast", "isHopperFastEnabled",
                            "neighbor_updater", "isNeighborUpdaterEnabled", "be_tick", "isBeTickEnabled").entrySet()) {
                        check(state.getMethod(entry.getValue()).invoke(null).equals(active && !entry.getKey().equals(token)),
                            "gate " + entry + " with " + token);
                    }
                    if (token.equals("bare") || token.equals("explicit_off")) {
                        check(!state.getField("simBlockAccel").getBoolean(null), "disabled on " + token);
                        state.getMethod("syncFromVessel", boolean.class).invoke(null, true);
                        check(state.getMethod("isActive").invoke(null).equals(token.equals("bare")), "Vessel " + token);
                    }
                    if (token.equals("enabled")) {
                        var config = loader.loadClass("com.marrow.hostcore.PerfAccelConfig")
                            .getMethod("applyConfig", String.class, String.class);
                        config.invoke(null, "vessel.profile", "vanilla_parity");
                        check(state.getMethod("isActive").invoke(null).equals(false), "parity disables");
                        config.invoke(null, "vessel.profile", "balanced");
                        check(state.getMethod("isActive").invoke(null).equals(true), "balanced enables");
                        config.invoke(null, "vessel.enabled", "false");
                        check(state.getMethod("isActive").invoke(null).equals(false), "master disables");
                    }
                }
            }
        } finally {
            System.setProperties(original);
        }
    }

    private static void verify(ClassFile cf, String name, byte[] bytes, boolean composed) throws IOException {
        check(bytes != null, "no transform for " + name);
        var errors = cf.verify(bytes);
        check(errors.isEmpty(), "verification failed for " + name + ": " + errors);
        ClassModel patched = cf.parse(bytes);
        String bridge = HOOK + "$" + BRIDGES.get(name);
        check(patched.interfaces().stream().filter(i -> i.asInternalName().equals(bridge)).count() == 1, bridge);
        check(signatures(patched, ACC_PUBLIC | ACC_SYNTHETIC).containsAll(signatures(hostClass(bridge), ACC_PUBLIC)),
            "missing bridge methods for " + bridge);
        List<String> calls = new ArrayList<>();
        Set<String> dirty = new HashSet<>();
        for (MethodModel m : patched.methods()) {
            if (m.code().isEmpty()) continue;
            for (var e : m.code().orElseThrow()) {
                if (!(e instanceof InvokeInstruction inv)) continue;
                if (inv.owner().asInternalName().equals(RUNTIME)) {
                    check(inv.opcode() == Opcode.INVOKESTATIC, "static runtime calls");
                    calls.add(inv.name().stringValue() + inv.type().stringValue());
                } else if (inv.owner().asInternalName().equals(Mc264Hooks.ADAPTER)
                        && inv.name().equalsString("onContainerBlockEntityChanged")) {
                    dirty.add(m.methodName().stringValue());
                }
            }
        }
        Set<String> expected = CALLS.getOrDefault(name, Set.of());
        check(calls.size() == expected.size() && calls.containsAll(expected), "runtime calls on " + name + ": " + calls);
        if (composed) {
            Set<String> tails = name.equals(CLS_HOPPER_BLOCK_ENTITY)
                ? Set.of("removeItem", "setItem") : Set.of("removeItemNoUpdate", "clearContent");
            check(dirty.equals(tails), "dirty tails preserved on " + name + ": " + dirty);
        }
    }

    private static void mutations(ClassFile cf, ClassHierarchyResolver resolver, String cls, byte[] raw) {
        ClassModel model = cf.parse(raw);
        String field = switch (cls) {
            case CLS_HOPPER_BLOCK_ENTITY -> "tickedGameTime";
            case CLS_COMPOUND_CONTAINER -> "container2";
            case CLS_COLLECTING_NEIGHBOR_UPDATER -> "stack";
            case CLS_LEVEL -> "pendingBlockEntityTickers";
            default -> "";
        };
        String method = cls.equals(CLS_FLOWING_FLUID) ? "getSpread" : "getItems";
        ClassTransform remove = ClassTransform.dropping(e -> field.isEmpty()
            ? e instanceof MethodModel m && m.methodName().equalsString(method)
            : e instanceof FieldModel f && f.fieldName().equalsString(field));
        byte[] missing = cf.transformClass(model, remove);
        check(patchClass(cls, missing, false, resolver) == null, "missing anchor " + cls);
        ClassTransform duplicate = (b, e) -> {
            b.with(e);
            if (field.isEmpty() ? e instanceof MethodModel m && m.methodName().equalsString(method)
                    : e instanceof FieldModel f && f.fieldName().equalsString(field)) b.with(e);
        };
        check(patchClass(cls, cf.transformClass(model, duplicate), false, resolver) == null, "duplicate anchor " + cls);
        if (cls.equals(CLS_LEVEL)) {
            ClassTransform partial = ClassTransform.transformingMethodBodies(
                m -> m.methodName().equalsString("tickBlockEntities"), (c, e) -> {
                    if (e instanceof ReturnInstruction) {
                        c.aload(0).invokestatic(ClassDesc.ofInternalName(RUNTIME),
                            "tryTickBlockEntitiesFast", MethodTypeDesc.ofDescriptor("(" + WORLD + ")Z")).pop();
                    }
                    c.with(e);
                });
            check(patchClass(cls, cf.transformClass(model, partial), false, resolver) == null, "partial runtime hook");
        }
        if (!cls.equals(CLS_HOPPER_BLOCK_ENTITY)) return;
        for (var anchor : Map.of("suckInItems", "getSlots", "tryMoveInItem", "isEmpty",
                "getBlockContainer", "getContainer").entrySet()) {
            ClassTransform rename = ClassTransform.transformingMethodBodies(
                m -> m.methodName().equalsString(anchor.getKey()), (c, e) -> {
                    if (e instanceof InvokeInstruction i && i.name().equalsString(anchor.getValue())
                            && (i.owner().asInternalName().equals(CLS_HOPPER_BLOCK_ENTITY)
                                || i.owner().asInternalName().equals("net/minecraft/world/Container")
                                || i.owner().asInternalName().equals("net/minecraft/world/level/block/ChestBlock"))) {
                        c.invoke(i.opcode(), i.owner().asSymbol(), "mutated", i.typeSymbol(), i.isInterface());
                    } else c.with(e);
                });
            check(patchClass(cls, cf.transformClass(model, rename), false, resolver) == null, "missing call " + anchor);
        }
        ClassTransform twice = ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("suckInItems"),
            (c, e) -> {
                if (e instanceof InvokeInstruction i && i.name().equalsString("getSlots")) c.dup2().with(i).pop();
                c.with(e);
            });
        check(patchClass(cls, cf.transformClass(model, twice), false, resolver) == null, "duplicate getSlots");
        ClassTransform wrongLocal = ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("tryMoveInItem"),
            (c, e) -> {
                if (e instanceof LoadInstruction l && l.opcode() == Opcode.ALOAD_1) c.aload(0);
                else c.with(e);
            });
        check(patchClass(cls, cf.transformClass(model, wrongLocal), false, resolver) == null, "unexpected destination");
    }

    private static URL[] classpath() throws IOException {
        Set<Path> paths = new LinkedHashSet<>();
        for (String key : List.of("MARROW_MC264_JAR", "MARROW_MC264_CP", "MARROW_MC264_RUNTIME_CP")) {
            String env = System.getenv(key);
            if (env == null || env.isBlank()) continue;
            for (String part : env.split(Pattern.quote(File.pathSeparator))) {
                if (!part.isBlank() && Files.exists(Path.of(part.trim()))) paths.add(Path.of(part.trim()));
            }
        }
        Path cached = Path.of("host", "build", "mc-cache", "26.4.1", "client.jar");
        if (Files.isRegularFile(cached)) paths.add(cached);
        List<URL> urls = new ArrayList<>();
        for (Path p : paths) urls.add(p.toUri().toURL());
        return urls.toArray(URL[]::new);
    }

    /** Define the whole signed redstone package together so the patched nest shares one loader and signer set. */
    private static boolean exerciseNest(URL[] urls, byte[] patched) throws Exception {
        String outer = CLS_COLLECTING_NEIGHBOR_UPDATER.replace('/', '.');
        try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(NeighborUpdaterBridge.class.getName())) return NeighborUpdaterBridge.class;
                if (!name.startsWith("net.minecraft.world.level.redstone.")) return super.findClass(name);
                try {
                    byte[] bytes = name.equals(outer) ? patched : read(this, name.replace('.', '/'));
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        }) {
            // The standalone client jar has no third-party dependencies on the hostcore test classpath.
            for (String dependency : List.of("com/mojang/logging/LogUtils", "com/mojang/serialization/Codec",
                    "it/unimi/dsi/fastutil/Hash", "org/slf4j/Logger", "org/joml/Vector3f")) {
                if (loader.getResource(dependency + ".class") == null) return false;
            }
            Class<?> updater = loader.loadClass(outer);
            Class<?> level = loader.loadClass(CLS_LEVEL.replace('/', '.'));
            NeighborUpdaterBridge instance = (NeighborUpdaterBridge) updater.getConstructor(level, int.class)
                .newInstance(null, 73);
            check(instance.marrow$maxChained() == 73, "live updater getter");
            Object update = instance.marrow$newMultiUpdate(null, null, null, null, 4);
            check(update.getClass().getNestHost() == updater, "real MultiNeighborUpdate nest");
            Field idx = update.getClass().getDeclaredField("idx");
            check(idx.trySetAccessible() && idx.getInt(update) == 4, "private idx set by nestmate putfield");
            return true;
        }
    }

    private static int realClasses() throws Exception {
        URL[] urls = classpath();
        try (var loader = new URLClassLoader(urls, Mc264SimBlockAccelHooksTest.class.getClassLoader())) {
            if (loader.getResource(CLS_FLOWING_FLUID + ".class") == null) return 0;
            ClassHierarchyResolver resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
            ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
            for (boolean server : new boolean[] { false, true }) {
                var tx = new HostCoreAgent.Mc264ClassTransformer(server, false, true, true, new HostDiagRing());
                for (String name : targetClasses(server)) {
                    byte[] raw = read(loader, name);
                    byte[] patched = patchClass(name, raw, server, resolver);
                    verify(cf, name, patched, false);
                    check(patchClass(name, patched, server, resolver) == null, "idempotency " + name);
                    boolean shared = Mc264Hooks.isTargetClass(name, server);
                    verify(cf, name, tx.transform(loader, name, null, null, raw), shared);
                    if (shared) {
                        byte[] core = Mc264Hooks.patchClass(name, raw, server, resolver);
                        verify(cf, name, patchClass(name, core, server, resolver), true);
                        verify(cf, name, Mc264Hooks.patchClass(name, patched, server, resolver), true);
                    }
                    if (!server) {
                        mutations(cf, resolver, name, raw);
                        if (name.equals(CLS_COLLECTING_NEIGHBOR_UPDATER)) {
                            System.out.println("[Mc264SimBlockAccelHooksTest] live nestmate check="
                                + (exerciseNest(urls, patched) ? "passed" : "skipped (missing libraries)"));
                        }
                    }
                }
                check(tx.failureCount() == 0 && tx.transformedCount() == BRIDGES.size(), "transformer " + tx.failures());
                check(tx.patchedRequiredClasses().equals(Set.of(CLS_BASE_CONTAINER_BE, CLS_HOPPER_BLOCK_ENTITY)),
                    "simulation patches stay optional");
            }
            return targetClasses(false).size();
        }
    }

    public static void main(String[] args) throws Exception {
        ownership();
        exports();
        int verified = realClasses();
        System.out.println("[Mc264SimBlockAccelHooksTest] PASS (" + checks + " checks, real264ClassesVerified="
            + verified + ")");
    }
}
