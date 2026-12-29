package com.marrow.hostcore;

import static com.marrow.hostcore.Mc264EntityAiAccelHooks.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Interfaces;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.InterfaceMethodRefEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Verify every injected call against the actual runtime and both compositions with the core door hook. */
public final class Mc264EntityAiAccelHooksTest {
    private static final Path BASE = Path.of("host", "build", "core-classes-agent");
    private static final Map<String, List<String>> CALLS = Map.of(
        "net/minecraft/world/level/pathfinder/WalkNodeEvaluator", List.of("getCachedPathType", "hasCollisions",
            "isStandardWalkEvaluator", "getWalkPathTypeNoAlloc", "getPathTypeOfMob", "pathTypeValuesForState"),
        "net/minecraft/world/level/pathfinder/AmphibiousNodeEvaluator", List.of("getAmphibiousPathType"),
        "net/minecraft/world/level/pathfinder/PathFinder", List.of("findPath"),
        "net/minecraft/world/entity/ai/Brain", List.of("tickEachRunningBehavior", "stopAll"),
        "net/minecraft/world/entity/ai/village/poi/PoiManager", List.of("exists", "getInChunk",
            "getCountInRange", "find", "findClosest", "findClosest", "findClosestWithType"),
        "net/minecraft/world/entity/ai/village/poi/PoiSection", List.of("poiSectionExists"),
        "net/minecraft/server/level/ChunkMap$TrackedEntity", List.of("getEffectiveRange"));
    private static int checks;
    private final ClassHierarchyResolver resolver;
    private final ClassFile cf;

    private Mc264EntityAiAccelHooksTest(ClassLoader loader, Map<String, byte[]> originals) {
        // A cached client.jar may have no fastutil JAR beside it. Use the original
        // InterfaceMethodref tags to classify missing interfaces before the offline
        // resolver treats all remaining unknown types as direct subclasses of Object.
        Set<ClassDesc> interfaces = new HashSet<>();
        for (byte[] bytes : originals.values()) {
            for (var entry : ClassFile.of().parse(bytes).constantPool()) {
                if (entry instanceof InterfaceMethodRefEntry ref) interfaces.add(ref.owner().asSymbol());
            }
        }
        resolver = ClassFileHooker.offlineResolver(ClassHierarchyResolver.ofResourceParsing(loader)
            .orElse(cd -> interfaces.contains(cd) ? ClassHierarchyResolver.ClassHierarchyInfo.ofInterface() : null));
        cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void ownership() {
        check(targetClasses(false).equals(targetClasses(true)), "target sides");
        check(targetClasses(true).size() == 7 && targetClasses(true).equals(CALLS.keySet()), "exact target set");
        for (boolean server : new boolean[] { false, true }) {
            for (String excluded : List.of("net/minecraft/world/entity/ai/goal/GoalSelector", "net/minecraft/world/entity/Entity")) {
                check(!targetClasses(server).contains(excluded) && patchClass(excluded, new byte[0], server, null) == null,
                    excluded + " must be untouched");
            }
            check(!isTargetClass(null, server) && patchClass("other", new byte[0], server, null) == null, "non-targets");
            for (String name : CALLS.keySet()) {
                check(isTargetClass(name, server) && patchClass(name, null, server, null) == null, name);
                check(Mc264Hooks.isTargetClass(name, server) == name.equals(CLS_WALK_NODE_EVALUATOR), "core: " + name);
            }
            for (Set<String> other : List.of(Mc264RenderAccelHooks.targetClasses(server),
                Mc264TerrainHooks.targetClasses(server), Mc264SceneHooks.targetClasses(server),
                Mc264LightAccelHooks.targetClasses(server), Mc264StorageAccelHooks.targetClasses(server),
                Mc264WorldgenAccelHooks.targetClasses(server), Mc264FeatureAccelHooks.targetClasses(server),
                Mc264NetSyncAccelHooks.targetClasses(server), Mc264SimBlockAccelHooks.targetClasses(server),
                Mc264TickAccelHooks.targetClasses(server), Mc264EntityPhysicsAccelHooks.targetClasses(server))) {
                check(Collections.disjoint(targetClasses(server), other), "unexpected overlap: " + other);
            }
        }
    }

    private static void isolation(String owner, boolean hook) throws IOException {
        Path top = BASE.resolve(owner);
        String prefix = top.getFileName().toString();
        check(Files.isRegularFile(BASE.resolve(owner + ".class")), owner);
        try (var files = Files.list(top.getParent())) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches(prefix + "(\\$.*)?[.]class")).toList()) {
                ClassModel model = ClassFile.of().parse(file);
                // Hook strings name Minecraft targets. Only symbolic references create linkage.
                Set<String> types = new HashSet<>();
                model.fields().forEach(f -> types.add(f.fieldType().stringValue()));
                model.methods().forEach(m -> types.add(m.methodType().stringValue()));
                for (var entry : model.constantPool()) {
                    if (entry instanceof ClassEntry cls) types.add(cls.asInternalName());
                    if (entry instanceof MemberRefEntry ref) {
                        String cls = ref.owner().asInternalName();
                        String method = ref.name().stringValue();
                        // Compiler-generated bootstrap signatures use MethodHandle and Lookup.
                        if (!cls.equals("java/lang/invoke/LambdaMetafactory")
                            && !cls.equals("java/lang/runtime/ObjectMethods")
                            && !cls.equals("java/lang/invoke/StringConcatFactory")) {
                            types.add(ref.type().stringValue());
                        }
                        check(!cls.startsWith("java/lang/invoke/MethodHandle") &&
                            !(cls.equals("java/lang/Class") && (method.startsWith("getDeclared")
                                || method.startsWith("getMethod") || method.startsWith("getField")
                                || method.startsWith("getConstructor") || method.equals("forName"))),
                            file + " reflective access: " + cls + "." + method);
                    }
                }
                for (String type : types) {
                    check(!type.contains("java/lang/reflect/") && !type.contains("java/lang/invoke/VarHandle")
                        && !type.contains("java/lang/invoke/MethodHandle;") && !type.equals("java/lang/invoke/MethodHandle"),
                        file + " forbidden type: " + type);
                    if (!hook) check(!type.contains("net/minecraft/client/") && !type.contains("com/mojang/blaze3d/")
                        && !type.contains("org/lwjgl/"), file + " client linkage: " + type);
                    if (hook) check(!type.contains("net/minecraft/") && !type.contains("com/mojang/")
                        && !type.contains("org/lwjgl/") && !type.contains("com/marrow/bridge/")
                        && !type.contains("com/marrow/mc264/"), file + " static linkage: " + type);
                }
            }
        }
    }

    private static Set<String> exports(String name) throws IOException {
        Set<String> methods = new HashSet<>();
        for (MethodModel m : ClassFile.of().parse(BASE.resolve(name + ".class")).methods()) {
            int flags = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
            if ((m.flags().flagsMask() & flags) == flags) {
                methods.add(m.methodName().stringValue() + m.methodType().stringValue());
            }
        }
        return methods;
    }

    private void verify(String name, byte[] result, boolean server, Set<String> runtime, Set<String> state) {
        check(result != null, name);
        var errors = ClassFileHooker.verify(result, resolver);
        check(errors.isEmpty(), name + errors);
        check(patchClass(name, result, server, resolver) == null, name + " reapplied");
        List<String> calls = new ArrayList<>();
        String gate = switch (name) {
            case CLS_WALK_NODE_EVALUATOR, CLS_AMPHIBIOUS_NODE_EVALUATOR -> "isPathEvalEnabled";
            case CLS_PATH_FINDER -> "isPathFinderEnabled";
            case CLS_BRAIN -> "isAiGoalsBrainEnabled";
            case CLS_POI_MANAGER, CLS_POI_SECTION -> "isPoiLookupEnabled";
            case CLS_TRACKED_ENTITY -> "isEntityTrackingEnabled";
            default -> throw new AssertionError(name);
        };
        int gates = 0;
        for (MethodModel m : cf.parse(result).methods()) {
            if (m.code().isEmpty()) continue;
            for (var element : m.code().get()) {
                if (!(element instanceof InvokeInstruction i)) continue;
                String signature = i.name().stringValue() + i.type().stringValue();
                if (i.owner().asInternalName().equals(RUNTIME)) {
                    if (runtime != null) check(runtime.contains(signature), name + " unresolved runtime method " + signature);
                    calls.add(i.name().stringValue());
                } else if (i.owner().asInternalName().equals(STATE)) {
                    check(signature.equals(gate + "()Z"), name + " wrong gate " + signature);
                    gates++;
                    if (state != null) check(state.contains(signature), name + " unresolved gate " + signature);
                }
            }
        }
        check(calls.stream().sorted().toList().equals(CALLS.get(name).stream().sorted().toList()),
            name + " runtime calls " + calls);
        int extraCalls = name.equals(CLS_WALK_NODE_EVALUATOR) ? 2 : 0; // values redirect and evaluator guard
        check(gates == calls.size() - extraCalls, name + " gates " + gates);
    }

    private void verifyDoor(byte[] result) {
        MethodModel method = cf.parse(result).methods().stream()
            .filter(m -> m.methodName().equalsString("getPathTypeFromState")).findFirst().orElseThrow();
        var calls = method.code().orElseThrow().elementStream().filter(InvokeInstruction.class::isInstance)
            .map(i -> ((InvokeInstruction) i).name().stringValue()).toList();
        check(calls.getFirst().equals("overridePathDoorType"), "door override must remain first");
        check(calls.contains("pathTypeValuesForState") && !calls.contains("values"), "path type redirect");
    }

    private void rejectPartial(String name, byte[] partial) {
        try {
            patchClass(name, partial, true, resolver);
            throw new AssertionError(name + " accepted a partial patch");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().equals("Partial or corrupted patch on " + name), "partial patch diagnostic");
        }
    }

    private void transform(ClassLoader loader, Map<String, byte[]> originals, Set<String> runtime, Set<String> state) {
        var client = new HostCoreAgent.Mc264ClassTransformer(false, false, true, true, new HostDiagRing());
        var dedicated = new HostCoreAgent.Mc264ClassTransformer(true, false, true, true, new HostDiagRing());
        for (String name : CALLS.keySet()) {
            byte[] original = originals.get(name);
            ClassModel model = cf.parse(original);
            for (boolean server : new boolean[]{ false, true }) {
                byte[] patched = patchClass(name, original, server, resolver);
                verify(name, patched, server, runtime, state);
                byte[] registered = (server ? dedicated : client).transform(loader, name, null, null, original);
                verify(name, registered, server, runtime, state);
                if (name.equals(CLS_WALK_NODE_EVALUATOR)) {
                    byte[] first = Mc264Hooks.patchClass(name, original, server, resolver);
                    for (byte[] both : new byte[][] {
                        patchClass(name, first, server, resolver),
                        Mc264Hooks.patchClass(name, patched, server, resolver)
                    }) {
                        verify(name, both, server, runtime, state);
                        verifyDoor(both);
                    }
                }
            }
            if (name.equals(CLS_BRAIN)) {
                ClassDesc bridge = ClassDesc.ofInternalName(
                    "com/marrow/hostcore/Mc264EntityAiAccelHooks$BrainBridge");
                byte[] partial = cf.transformClass(model, (cb, element) -> {
                    if (element instanceof Interfaces) cb.withInterfaceSymbols(bridge);
                    else cb.with(element);
                });
                rejectPartial(name, partial);
                byte[] patched = patchClass(name, original, true, resolver);
                rejectPartial(name, cf.transformClass(cf.parse(patched), (cb, element) -> {
                    if (!(element instanceof Interfaces)) cb.with(element);
                }));
                rejectPartial(name, cf.transformClass(cf.parse(patched), (cb, element) -> {
                    if (!(element instanceof java.lang.classfile.FieldModel fm
                        && fm.fieldName().equalsString("marrow$brainScratch"))) cb.with(element);
                }));
            }
            byte[] drift = cf.transformClass(model, (cb, element) -> {
                if (!(element instanceof MethodModel)) cb.with(element);
            });
            try {
                patchClass(name, drift, true, resolver);
                throw new AssertionError(name + " accepted missing anchors");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains(name), "diagnostic names target");
            }
        }
        for (var tx : List.of(client, dedicated)) {
            check(tx.transformedCount() == CALLS.size(), "registered patch set coverage");
            check(tx.failureCount() == 0 && !tx.hasPatchSetFailure(
                HostCoreAgent.Mc264ClassTransformer.PATCH_SET_ENTITY_AI_ACCEL), "transform failure: " + tx.firstFailure());
        }
    }

    public static void main(String[] args) throws IOException {
        ownership();
        isolation("com/marrow/hostcore/Mc264EntityAiAccelHooks", true);
        String cp = System.getenv("MARROW_MC264_CP");
        boolean adapter = cp != null && !cp.isBlank();
        if (adapter || Files.isRegularFile(BASE.resolve(RUNTIME + ".class"))) {
            isolation(RUNTIME, false);
            isolation(STATE, false);
            adapter = true;
        }
        String env = System.getenv("MARROW_MC264_JAR");
        Path jar = Path.of("host", "build", "mc-cache", "26.4.1", "client.jar");
        if (env != null && !env.isBlank() && Files.isRegularFile(Path.of(env.trim()))) jar = Path.of(env.trim());
        List<URL> urls = new ArrayList<>();
        if (Files.isRegularFile(jar)) urls.add(jar.toUri().toURL());
        if (cp != null && !cp.isBlank()) {
            for (String entry : cp.split(Pattern.quote(File.pathSeparator))) {
                if (entry.isBlank()) continue;
                Path p = Path.of(entry.trim());
                if (Files.exists(p)) urls.add(p.toUri().toURL());
            }
        }
        int verified = 0;
        if (!urls.isEmpty()) {
            try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new))) {
                if (loader.getResource(CLS_WALK_NODE_EVALUATOR + ".class") != null) {
                    Map<String, byte[]> originals = new java.util.HashMap<>();
                    for (String name : CALLS.keySet()) {
                        try (InputStream in = loader.getResourceAsStream(name + ".class")) {
                            check(in != null, "missing target " + name);
                            originals.put(name, in.readAllBytes());
                        }
                    }
                    new Mc264EntityAiAccelHooksTest(loader, originals).transform(loader, originals,
                        adapter ? exports(RUNTIME) : null, adapter ? exports(STATE) : null);
                    verified = CALLS.size();
                }
            }
        }
        System.out.println("[Mc264EntityAiAccelHooksTest] PASS (" + checks
            + " checks, real264ClassesVerified=" + verified + ")");
    }
}
