package com.marrow.hostcore;

import static com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.*;

import com.marrow.hostcore.HostCoreAgent.Mc264ClassTransformer;
import java.io.File;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

public final class Mc264EntityPhysicsAccelHooksTest {
    private static int checks;
    private static final String LEVEL = "net/minecraft/world/level/";
    private static final String SHAPE = "net/minecraft/world/phys/shapes/";
    private static final Set<String> TARGETS = Set.of(LEVEL + "entity/EntitySectionStorage",
        LEVEL + "BlockCollisions", LEVEL + "CollisionGetter", SHAPE + "VoxelShape",
        SHAPE + "CubeVoxelShape", SHAPE + "ArrayVoxelShape", SHAPE + "Shapes");
    private static final Map<String, Class<?>> BRIDGES = Map.of(
        CLS_ENTITY_SECTION_STORAGE, EntitySectionStorageBridge.class,
        CLS_BLOCK_COLLISIONS, BlockCollisionsBridge.class,
        CLS_VOXEL_SHAPE, VoxelShapeBridge.class,
        CLS_ARRAY_VOXEL_SHAPE, ArrayVoxelShapeBridge.class);

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static Mc264ClassTransformer transformer(boolean server) throws Exception {
        check(targetClasses(server).equals(TARGETS), "exact physics targets");
        for (String name : TARGETS) {
            check(isTargetClass(name, server) && patchClass(name, null, server, null) == null, name);
            check(Mc264Hooks.isTargetClass(name, server) == name.equals(CLS_BLOCK_COLLISIONS), "core overlap " + name);
            check(!Mc264LightAccelHooks.isTargetClass(name, server)
                && !Mc264StorageAccelHooks.isTargetClass(name, server)
                && !Mc264RenderAccelHooks.isTargetClass(name, server)
                && !Mc264TerrainHooks.isTargetClass(name, server)
                && !Mc264SceneHooks.isTargetClass(name, server)
                && !Mc264WorldgenAccelHooks.isTargetClass(name, server)
                && !Mc264FeatureAccelHooks.targetClasses(server).contains(name)
                && !Mc264NetSyncAccelHooks.isTargetClass(name, server)
                && !Mc264SimBlockAccelHooks.isTargetClass(name, server)
                && !Mc264TickAccelHooks.isTargetClass(name, server), "sibling overlap " + name);
        }
        for (String name : new String[] {null, "java/lang/String"}) {
            check(!isTargetClass(name, server) && patchClass(name, new byte[0], server, null) == null, "non-target");
        }
        var tx = new Mc264ClassTransformer(server, true, false, true, new HostDiagRing());
        var field = Mc264ClassTransformer.class.getDeclaredField("patchSets");
        field.setAccessible(true);
        var sets = ((List<?>) field.get(tx)).stream().map(Mc264ClassTransformer.PatchSet.class::cast)
            .filter(p -> p.name().equals(Mc264ClassTransformer.PATCH_SET_ENTITY_PHYSICS_ACCEL)).toList();
        check(sets.size() == 1 && !sets.getFirst().required() && sets.getFirst().targets().equals(TARGETS),
            "physics must be registered once and optional");
        return tx;
    }

    private static void descriptor(String desc) {
        for (String bad : List.of("Lnet/minecraft/", "Lcom/mojang/", "Lcom/marrow/bridge/", "Ljava/lang/reflect/",
                "Ljava/lang/invoke/MethodHandle;", "Ljava/lang/invoke/VarHandle;")) {
            check(!desc.contains(bad), "forbidden descriptor " + desc);
        }
    }

    private static void linkage() throws Exception {
        // Symbolic MC strings and javac lambda bootstrap descriptors are not static game dependencies.
        Path dir = Path.of("host/build/core-classes-agent/com/marrow/hostcore");
        try (var files = Files.newDirectoryStream(dir, "Mc264EntityPhysicsAccelHooks*.class")) {
            int count = 0;
            for (Path file : files) {
                count++;
                var model = ClassFile.of().parse(file);
                model.fields().forEach(f -> descriptor(f.fieldType().stringValue()));
                model.methods().forEach(m -> descriptor(m.methodType().stringValue()));
                for (var entry : model.constantPool()) {
                    if (entry instanceof ClassEntry c) {
                        String name = c.asInternalName();
                        check(!name.equals("java/lang/invoke/MethodHandle"), "MethodHandle linkage");
                        for (String bad : List.of("net/minecraft/", "com/mojang/", "com/marrow/bridge/",
                                "java/lang/reflect/", "java/lang/invoke/VarHandle")) {
                            check(!name.contains(bad), file + " links " + name);
                        }
                    } else if (entry instanceof MemberRefEntry ref) {
                        String owner = ref.owner().asInternalName();
                        if (!owner.equals("java/lang/invoke/LambdaMetafactory")
                                && !owner.equals("java/lang/runtime/ObjectMethods")) {
                            descriptor(ref.nameAndType().type().stringValue());
                        }
                        check(!ref.owner().asInternalName().startsWith("java/lang/invoke/MethodHandle"),
                            "method handle invocation");
                    }
                }
            }
            check(count > BRIDGES.size(), "scanned hook and nested classes");
        }
    }

    private static Set<String> exports() throws Exception {
        Set<String> methods = new HashSet<>();
        try (var stream = Mc264EntityPhysicsAccelHooksTest.class.getResourceAsStream("/" + RUNTIME + ".class")) {
            if (stream == null) return methods;
            var runtime = ClassFile.of().parse(stream.readAllBytes());
            redirects(runtime, "computeNextFast");
            for (var m : runtime.methods()) {
                if (m.flags().has(AccessFlag.PUBLIC) && m.flags().has(AccessFlag.STATIC)) {
                    methods.add(m.methodName().stringValue() + m.methodType().stringValue());
                }
            }
        }
        Class<?> state = Class.forName(STATE.replace('/', '.'));
        check(!state.getField("physicsAccel").getBoolean(null), "default off");
        for (String name : List.of("isActive", "isEntitySectionsEnabled", "isBlockCollisionsEnabled", "isVoxelShapesEnabled")) {
            check(Boolean.FALSE.equals(state.getMethod(name).invoke(null)), name);
        }
        var parse = state.getDeclaredMethod("parseDisableSet", String.class);
        parse.setAccessible(true);
        check(parse.invoke(null, (Object) null).equals(Set.of()), "null disable set");
        check(parse.invoke(null, " ,Physics, ENTITY_sections,physics,, ").equals(Set.of("physics", "entity_sections")),
            "case, whitespace, duplicates");
        var summary = state.getMethod("statsSummary");
        var reset = state.getMethod("resetStats");
        for (var field : state.getFields()) {
            if (field.getType() != LongAdder.class) continue;
            LongAdder counter = (LongAdder) field.get(null);
            counter.increment();
            check(summary.invoke(null).toString().contains(field.getName() + "=1"), field.getName());
            reset.invoke(null);
            check(counter.sum() == 0 && summary.invoke(null).toString().contains(field.getName() + "=0"), "reset");
        }
        return methods;
    }

    private static void rejectDrift(String name, byte[] raw, ClassFile cf, ClassHierarchyResolver resolver) {
        if (!List.of(CLS_ENTITY_SECTION_STORAGE, CLS_BLOCK_COLLISIONS, CLS_COLLISION_GETTER).contains(name)) return;
        byte[] broken = cf.transformClass(cf.parse(raw), (cb, e) -> {
            if (e instanceof FieldModel f && f.fieldName().equalsString("sections")) return;
            if (e instanceof java.lang.classfile.MethodModel m && (m.methodName().equalsString("<init>")
                    || m.methodName().equalsString("lambda$findSupportingBlock$0"))) {
                cb.transformMethod(m, MethodTransform.transformingCode((b, ins) -> {
                    if (ins instanceof InvokeInstruction i && i.owner().asInternalName().equals(CLS_SHAPES)
                            && i.name().equalsString("create")) b.pop().aconst_null();
                    else if (name.equals(CLS_COLLISION_GETTER) && ins instanceof java.lang.classfile.Instruction i
                            && i.opcode() == Opcode.ALOAD_0) b.aconst_null();
                    else b.with(ins);
                }));
            } else cb.with(e);
        });
        reject(name, broken, resolver, "anchor mismatch");
    }

    private static void rejectPartial(String name, byte[] patched, ClassFile cf, ClassHierarchyResolver resolver) {
        String missing = switch (name) {
            case CLS_BLOCK_COLLISIONS -> "marrow$endOfData";
            case CLS_VOXEL_SHAPE -> "marrow$get";
            default -> null;
        };
        if (missing == null) return;
        reject(name, cf.transformClass(cf.parse(patched), (cb, e) -> {
            if (!(e instanceof java.lang.classfile.MethodModel m && m.methodName().equalsString(missing))) cb.with(e);
        }), resolver, missing);
    }

    private static void rejectBootstrap(byte[] raw, ClassFile cf, ClassHierarchyResolver resolver) {
        byte[] broken = cf.transformClass(cf.parse(raw), (cb, e) -> {
            if (e instanceof java.lang.classfile.MethodModel m && m.methodName().equalsString("findSupportingBlock")) {
                cb.transformMethod(m, MethodTransform.transformingCode((b, ins) -> {
                    if (ins instanceof InvokeDynamicInstruction indy && indy.name().equalsString("apply")) {
                        var args = indy.bootstrapArgs().toArray(ConstantDesc[]::new);
                        var target = (DirectMethodHandleDesc) args[1];
                        args[1] = MethodHandleDesc.ofMethod(target.kind(), target.owner(), "wrongTarget",
                            MethodTypeDesc.ofDescriptor(target.lookupDescriptor()));
                        b.invokedynamic(DynamicCallSiteDesc.of(indy.bootstrapMethod(), "apply", indy.typeSymbol(), args));
                    } else b.with(ins);
                }));
            } else cb.with(e);
        });
        reject(CLS_COLLISION_GETTER, broken, resolver, "anchor mismatch");
    }

    private static void reject(String name, byte[] broken, ClassHierarchyResolver resolver, String diagnostic) {
        try {
            patchClass(name, broken, false, resolver);
            throw new AssertionError("accepted missing anchor " + name);
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains(diagnostic), expected.toString());
        }
    }

    private static void inspect(String name, ClassModel model, Set<String> exports, Set<String> seen) {
        if (BRIDGES.containsKey(name)) {
            var bridge = BRIDGES.get(name);
            check(model.interfaces().stream().anyMatch(i -> i.asInternalName().equals(bridge.getName().replace('.', '/'))),
                "missing " + bridge);
            for (var method : bridge.getDeclaredMethods()) {
                String desc = java.lang.invoke.MethodType.methodType(method.getReturnType(), method.getParameterTypes())
                    .descriptorString();
                check(model.methods().stream().anyMatch(m -> m.methodName().equalsString(method.getName())
                    && m.methodType().equalsString(desc) && m.flags().has(AccessFlag.PUBLIC)), method.toString());
            }
        }
        if (name.equals(CLS_BLOCK_COLLISIONS)) {
            check(model.fields().stream().anyMatch(f -> f.fieldName().equalsString("entityShape")
                && !f.flags().has(AccessFlag.FINAL)), "entityShape writable");
        }
        for (var method : model.methods()) {
            if (method.code().isEmpty()) continue;
            for (var e : method.code().get()) {
                if (e instanceof InvokeInstruction i && i.owner().asInternalName().equals(RUNTIME)) {
                    String sig = i.name().stringValue() + i.type().stringValue();
                    check(i.opcode() == Opcode.INVOKESTATIC && (exports.isEmpty() || exports.contains(sig)), sig);
                    seen.add(i.name().stringValue());
                }
            }
        }
    }

    private static void redirects(ClassModel model, String method) {
        for (var redirect : Map.of(Mc264Hooks.BLOCK_EXTRAS, "hasLargeCollisionShape",
                Mc264Hooks.ENTITY_TRAITS, "filterPhaseCollisionShape").entrySet()) {
            check(model.methods().stream().filter(m -> m.methodName().equalsString(method))
                .flatMap(m -> m.code().orElseThrow().elementStream()).anyMatch(e -> e instanceof InvokeInstruction i
                    && i.owner().asInternalName().equals(redirect.getKey()) && i.name().equalsString(redirect.getValue())),
                "lost redirect " + redirect);
        }
    }

    private static int verify(boolean server, Set<String> exports) throws Exception {
        var tx = transformer(server);
        List<URL> urls = new ArrayList<>();
        String env = System.getenv("MARROW_MC264_JAR");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isRegularFile(p)) urls.add(p.toUri().toURL());
        } else {
            Path cached = Path.of("host/build/mc-cache/26.4.1/client.jar");
            if (Files.isRegularFile(cached)) urls.add(cached.toUri().toURL());
        }
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) urls.add(Path.of(trimmed).toUri().toURL());
            }
        }
        if (urls.isEmpty()) return 0;
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new))) {
            if (loader.getResource(CLS_ENTITY_SECTION_STORAGE + ".class") == null) return 0;
            var resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
            var cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
            Set<String> seen = new HashSet<>();
            for (String name : TARGETS) {
                byte[] raw;
                try (var in = loader.getResourceAsStream(name + ".class")) { raw = in.readAllBytes(); }
                byte[] patched = patchClass(name, raw, server, resolver);
                check(patched != null && cf.verify(patched).isEmpty(), "verify " + name);
                check(patchClass(name, patched, server, resolver) == null, "retransform " + name);
                inspect(name, cf.parse(patched), exports, seen);
                if (!server) {
                    rejectDrift(name, raw, cf, resolver);
                    rejectPartial(name, patched, cf, resolver);
                    if (name.equals(CLS_COLLISION_GETTER)) rejectBootstrap(raw, cf, resolver);
                }
                if (name.equals(CLS_BLOCK_COLLISIONS)) {
                    byte[] core = Mc264Hooks.patchClass(name, raw, server, resolver);
                    byte[] both = patchClass(name, core, server, resolver);
                    check(cf.verify(both).isEmpty() && patchClass(name, both, server, resolver) == null, "composition");
                    redirects(cf.parse(both), "computeNext");
                }
                byte[] result = tx.transform(loader, name, null, null, raw);
                check(result != null && cf.verify(result).isEmpty()
                    && patchClass(name, result, server, resolver) == null, "transformer " + name);
            }
            check(seen.equals(Set.of("forEachAccessibleNonEmptySectionFast", "getEntitiesFast", "getTypedEntitiesFast",
                "initialEntityShape", "onBlockCollisionsInit", "resolveEntityShape", "computeNextFast",
                "supportingBlockProvider", "cubeGetCoordsFast", "findIndexFast", "canFastCollideX",
                "collideXFast", "canFastCollideIterable", "collideListFast")), "callbacks " + seen);
            check(tx.failedPatchSets().isEmpty(), "transformer failures " + tx.failedPatchSets());
            return TARGETS.size();
        }
    }

    public static void main(String[] args) throws Exception {
        linkage();
        var exports = exports();
        int verified = verify(false, exports) + verify(true, exports);
        System.out.println("[Mc264EntityPhysicsAccelHooksTest] PASS (" + checks + " checks, class/side pairs=" + verified + ")");
    }
}
