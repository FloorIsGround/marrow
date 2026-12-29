package com.marrow.hostcore;

import com.marrow.hostcore.ClassFileHooker.FieldSpec;
import com.marrow.hostcore.ClassFileHooker.Hook;
import com.marrow.hostcore.ClassFileHooker.InvokeMatch;
import com.marrow.hostcore.ClassFileHooker.MethodSpec;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Optional server simulation hooks for both integrated and dedicated Minecraft 26.4.1 servers. */
public final class Mc264EntityAiAccelHooks {
    public static final String STATE = "com/marrow/mc264/EntityAiAccelState";
    public static final String RUNTIME = "com/marrow/mc264/EntityAiAccelRuntime";
    private static final String BRIDGE = "com/marrow/hostcore/Mc264EntityAiAccelHooks$";
    private static final String PF = "net/minecraft/world/level/pathfinder/";
    private static final String AI = "net/minecraft/world/entity/ai/";
    private static final String POI = AI + "village/poi/";
    public static final String CLS_WALK_NODE_EVALUATOR = PF + "WalkNodeEvaluator";
    public static final String CLS_AMPHIBIOUS_NODE_EVALUATOR = PF + "AmphibiousNodeEvaluator";
    public static final String CLS_PATH_FINDER = PF + "PathFinder";
    public static final String CLS_BRAIN = AI + "Brain";
    public static final String CLS_POI_MANAGER = POI + "PoiManager";
    public static final String CLS_POI_SECTION = POI + "PoiSection";
    public static final String CLS_TRACKED_ENTITY = "net/minecraft/server/level/ChunkMap$TrackedEntity";

    public interface WalkNodeEvaluatorBridge {
        Object marrow$pathTypesCache();
        Object marrow$collisionCache();
        Object marrow$currentContext();
        Object marrow$mob();
        int marrow$entityWidth();
        int marrow$entityHeight();
        int marrow$entityDepth();
        boolean marrow$canPassDoors();
        boolean marrow$canOpenDoors();
    }

    public interface PathFinderBridge {
        Object marrow$neighbors();
        int marrow$maxVisitedNodes();
        Object marrow$nodeEvaluator();
        Object marrow$openSet();
        Object marrow$captureDebug();
        float marrow$distance(Object a, Object b);
        Object marrow$getPfScratch();
        void marrow$setPfScratch(Object scratch);
        void marrow$setDebug(Object path, Object open, Object closed, Object targets);
    }

    public interface BrainBridge {
        Object marrow$availableBehaviorsByPriority();
        Object marrow$getBrainScratch();
        void marrow$setBrainScratch(Object scratch);
    }

    public interface PoiManagerBridge {
        Object marrow$levelHeightAccessor();
        Object marrow$getOrLoad(long sectionKey);
    }

    public interface PoiSectionBridge {
        Object marrow$byType();
        Object marrow$records();
    }

    public interface TrackedEntityBridge {
        Object marrow$entity();
        int marrow$range();
        int marrow$scaledRange(int range);
    }

    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String POS = "Lnet/minecraft/core/BlockPos;";
    private static final String MOB = "Lnet/minecraft/world/entity/Mob;";
    private static final String CONTEXT = "L" + PF + "PathfindingContext;";
    private static final String STANDARD_WALK = "(" + OBJECT + CONTEXT + ")Z";
    private static final String PATH_TYPE = "L" + PF + "PathType;";
    private static final String WALK_TYPE = "(" + CONTEXT + "III)" + PATH_TYPE;
    private static final String NODE = "L" + PF + "Node;";
    private static final String BEHAVIOR =
        "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V";
    private static final String PRED = "Ljava/util/function/Predicate;";
    private static final String OCC = "L" + CLS_POI_MANAGER + "$Occupancy;";
    private static final String EXISTS = "(" + POS + PRED + ")Z";
    private static final String RANGE = "(" + PRED + POS + "I" + OCC + ")";
    private static final String FILTERED = "(" + PRED + PRED + POS + "I" + OCC + ")";
    private static final String OPTIONAL = "Ljava/util/Optional;";
    private static final String STREAM = "Ljava/util/stream/Stream;";
    private static final String DEBUG = "(Ljava/util/List;Ljava/util/List;Ljava/util/Set;)V";
    private static final ClassDesc CD_STATE = ClassDesc.ofInternalName(STATE);
    private static final ClassDesc CD_RUNTIME = ClassDesc.ofInternalName(RUNTIME);

    private static final Set<String> TARGETS = Set.of(
        CLS_WALK_NODE_EVALUATOR, CLS_AMPHIBIOUS_NODE_EVALUATOR, CLS_PATH_FINDER,
        CLS_BRAIN, CLS_POI_MANAGER, CLS_POI_SECTION, CLS_TRACKED_ENTITY);

    private static final Map<String, List<Hook>> HOOKS = Map.of(
        CLS_WALK_NODE_EVALUATOR, List.of(Hook.redirectInvoke("getPathTypeFromState",
            "(Lnet/minecraft/world/level/BlockGetter;" + POS + ")" + PATH_TYPE,
            InvokeMatch.all(PF + "PathType", "values", "()[" + PATH_TYPE),
            RUNTIME, "pathTypeValuesForState", "()[" + PATH_TYPE)));

    private Mc264EntityAiAccelHooks() {}

    public static Set<String> targetClasses(boolean dedicatedServer) {
        return TARGETS;
    }

    public static boolean isTargetClass(String internalName, boolean dedicatedServer) {
        return internalName != null && TARGETS.contains(internalName);
    }

    public static List<Hook> hooksFor(String internalName, boolean dedicatedServer) {
        return internalName == null ? List.of() : HOOKS.getOrDefault(internalName, List.of());
    }

    public static byte[] patchClass(
        String internalName, byte[] classBytes, boolean dedicatedServer, ClassHierarchyResolver resolver
    ) {
        if (classBytes == null || !isTargetClass(internalName, dedicatedServer)) {
            return null;
        }
        ClassHierarchyResolver eff = resolver != null ? resolver : ClassFileHooker.offlineResolver(null);
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(eff));
        ClassModel model = cf.parse(classBytes);
        if (!model.thisClass().asInternalName().equals(internalName)) {
            throw new IllegalStateException("Unexpected class for " + internalName);
        }
        Patch patch = new Patch(model);
        switch (internalName) {
            case CLS_WALK_NODE_EVALUATOR -> walk(patch);
            case CLS_AMPHIBIOUS_NODE_EVALUATOR ->
                patch.guard("isPathEvalEnabled", "getPathType", WALK_TYPE, "getAmphibiousPathType", 0);
            case CLS_PATH_FINDER -> pathFinder(patch);
            case CLS_BRAIN -> {
                patch.bridge("BrainBridge");
                patch.getter("availableBehaviorsByPriority", "Ljava/util/Map;");
                patch.scratch("brainScratch", "BrainScratch");
                patch.guard("isAiGoalsBrainEnabled", "tickEachRunningBehavior", BEHAVIOR);
                patch.guard("isAiGoalsBrainEnabled", "stopAll", BEHAVIOR);
            }
            case CLS_POI_MANAGER -> poiManager(patch);
            case CLS_POI_SECTION -> {
                patch.bridge("PoiSectionBridge");
                patch.getter("byType", "Ljava/util/Map;");
                patch.getter("records", "Lit/unimi/dsi/fastutil/shorts/Short2ObjectMap;");
                patch.guard("isPoiLookupEnabled", "exists", EXISTS, "poiSectionExists", 0);
            }
            case CLS_TRACKED_ENTITY -> {
                patch.bridge("TrackedEntityBridge");
                patch.getter("entity", "Lnet/minecraft/world/entity/Entity;");
                patch.getter("range", "I");
                patch.requireMethod("scaledRange", "(I)I", false);
                patch.method("scaledRange", "(I)I", c -> c.aload(0).iload(1)
                    .invokevirtual(patch.self, "scaledRange", MethodTypeDesc.ofDescriptor("(I)I")).ireturn());
                patch.guard("isEntityTrackingEnabled", "getEffectiveRange", "()I");
            }
            default -> throw new IllegalStateException(internalName);
        }
        List<Hook> hooks = hooksFor(internalName, dedicatedServer);
        if (patch.alreadyApplied(hooks)) return null;
        for (Hook hook : hooks) {
            MethodModel method = patch.requireMethod(hook.methodName(), hook.methodDesc(), true);
            long count = method.code().orElseThrow().elementStream()
                .filter(e -> e instanceof InvokeInstruction i && i.opcode() == Opcode.INVOKESTATIC
                    && hook.match().matchesSignature(i)).count();
            patch.require(count == 1, hook.methodName() + " -> " + hook.match().name());
        }
        byte[] bridged = ClassFileHooker.apply(classBytes, hooks, patch.fields, patch.interfaces, patch.methods, eff);
        return cf.transformClass(bridged == null ? model : cf.parse(bridged), (cb, element) -> {
            if (element instanceof MethodModel mm) {
                Guard guard = patch.guards.get(mm.methodName().stringValue() + mm.methodType().stringValue());
                if (guard != null) {
                    cb.transformMethod(mm, MethodTransform.transformingCode(guard));
                    return;
                }
            }
            cb.with(element);
        });
    }

    private static void walk(Patch p) {
        p.bridge("WalkNodeEvaluatorBridge");
        p.getter("pathTypesCache", "pathTypesByPosCacheByMob", "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;");
        p.getter("collisionCache", "Lit/unimi/dsi/fastutil/objects/Object2BooleanMap;");
        p.inheritedGetter("currentContext", CONTEXT);
        p.inheritedGetter("mob", MOB);
        for (String axis : List.of("entityWidth", "entityHeight", "entityDepth")) {
            p.inheritedGetter(axis, "I");
        }
        for (String flag : List.of("canPassDoors", "canOpenDoors")) {
            p.requireCall(p.name, flag, "()Z");
            p.method(flag, "()Z", c -> c.aload(0)
                .invokevirtual(p.self, flag, MethodTypeDesc.ofDescriptor("()Z")).ireturn());
        }
        p.guard("isPathEvalEnabled", "getCachedPathType", "(III)" + PATH_TYPE);
        p.guard("isPathEvalEnabled", "hasCollisions", "(Lnet/minecraft/world/phys/AABB;)Z");
        p.guard("isPathEvalEnabled", "getPathType", WALK_TYPE, "getWalkPathTypeNoAlloc", 0);
        p.guard("isPathEvalEnabled", "getPathTypeOfMob", "(" + CONTEXT + "III" + MOB + ")" + PATH_TYPE);
    }

    private static void pathFinder(Patch p) {
        p.bridge("PathFinderBridge");
        p.getter("neighbors", "[" + NODE);
        p.getter("maxVisitedNodes", "I");
        p.getter("nodeEvaluator", "L" + PF + "NodeEvaluator;");
        p.getter("openSet", "L" + PF + "BinaryHeap;");
        p.getter("captureDebug", "Ljava/util/function/BooleanSupplier;");
        p.scratch("pfScratch", "PfScratch");
        ClassDesc node = ClassDesc.ofDescriptor(NODE);
        String distance = "(" + NODE + NODE + ")F";
        p.requireMethod("distance", distance, false);
        p.method("distance", "(" + OBJECT + OBJECT + ")F", c -> c.aload(0)
            .aload(1).checkcast(node).aload(2).checkcast(node)
            .invokevirtual(p.self, "distance", MethodTypeDesc.ofDescriptor(distance)).freturn());
        // Path.setDebug is package-private. Invoke it from PathFinder's own package.
        p.requireCall(PF + "Path", "setDebug", DEBUG);
        ClassDesc path = ClassDesc.ofInternalName(PF + "Path");
        p.method("setDebug", "(" + OBJECT.repeat(4) + ")V", c -> c.aload(1).checkcast(path)
            .aload(2).checkcast(ConstantDescs.CD_List).aload(3).checkcast(ConstantDescs.CD_List)
            .aload(4).checkcast(ConstantDescs.CD_Set)
            .invokevirtual(path, "setDebug", MethodTypeDesc.ofDescriptor(DEBUG)).return_());
        p.guard("isPathFinderEnabled", "findPath",
            "(Lnet/minecraft/world/level/PathNavigationRegion;" + MOB + "Ljava/util/Set;FIF)L" + PF + "Path;");
    }

    private static void poiManager(Patch p) {
        p.bridge("PoiManagerBridge");
        p.inheritedGetter("levelHeightAccessor", "Lnet/minecraft/world/level/LevelHeightAccessor;");
        p.requireCall(p.name, "getOrLoad", "(J)" + OPTIONAL);
        p.method("getOrLoad", "(J)" + OBJECT, c -> c.aload(0).lload(1)
            .invokevirtual(p.self, "getOrLoad", MethodTypeDesc.ofDescriptor("(J)" + OPTIONAL)).areturn());
        String gate = "isPoiLookupEnabled";
        p.guard(gate, "exists", EXISTS);
        p.guard(gate, "getInChunk", "(" + PRED + "Lnet/minecraft/world/level/ChunkPos;" + OCC + ")" + STREAM);
        p.radius("getCountInRange", RANGE + "J", 3);
        p.radius("find", FILTERED + OPTIONAL, 4);
        p.radius("findClosest", RANGE + OPTIONAL, 3);
        p.radius("findClosest", FILTERED + OPTIONAL, 4);
        p.radius("findClosestWithType", RANGE + OPTIONAL, 3);
    }

    /** Resolve all anchors against the input, before adding any members or redirects. */
    private static final class Patch {
        final ClassModel model;
        final String name;
        final ClassDesc self;
        final List<FieldSpec> fields = new ArrayList<>();
        final List<MethodSpec> methods = new ArrayList<>();
        final List<String> interfaces = new ArrayList<>();
        final Map<String, Guard> guards = new HashMap<>();

        Patch(ClassModel model) {
            this.model = model;
            name = model.thisClass().asInternalName();
            self = model.thisClass().asSymbol();
        }

        boolean alreadyApplied(List<Hook> hooks) {
            var bridges = model.interfaces().stream().map(i -> i.asInternalName())
                .filter(i -> i.startsWith(BRIDGE)).toList();
            Map<String, List<String>> actual = new HashMap<>();
            for (MethodModel method : model.methods()) {
                if (method.code().isEmpty()) continue;
                for (CodeElement element : method.code().get()) {
                    if (!(element instanceof InvokeInstruction call)) continue;
                    String owner = call.owner().asInternalName();
                    if (!owner.equals(RUNTIME) && !owner.equals(STATE)) continue;
                    String site = method.methodName().stringValue() + method.methodType().stringValue();
                    actual.computeIfAbsent(site, key -> new ArrayList<>())
                        .add(owner + "." + call.name().stringValue() + call.type().stringValue());
                }
            }
            boolean hasMethods = methods.stream().anyMatch(spec -> model.methods().stream()
                .anyMatch(m -> m.methodName().equalsString(spec.name())));
            boolean hasFields = fields.stream().anyMatch(spec -> model.fields().stream()
                .anyMatch(f -> f.fieldName().equalsString(spec.name())));
            if (bridges.isEmpty() && actual.isEmpty() && !hasMethods && !hasFields) return false;

            // Check each call site, so a duplicate cannot conceal a missing overload or gate.
            Map<String, List<String>> expected = new HashMap<>();
            guards.forEach((site, guard) -> {
                List<String> calls = new ArrayList<>();
                calls.add(STATE + "." + guard.gate + "()Z");
                if (guard.checkWalk()) calls.add(RUNTIME + ".isStandardWalkEvaluator" + STANDARD_WALK);
                calls.add(RUNTIME + "." + guard.target + guard.runtimeType().descriptorString());
                expected.put(site, calls);
            });
            for (Hook hook : hooks) {
                expected.put(hook.methodName() + hook.methodDesc(),
                    List.of(RUNTIME + "." + hook.targetName() + hook.targetDesc()));
            }
            if (!bridges.equals(interfaces) || !actual.equals(expected)
                || !methods.stream().allMatch(spec -> model.methods().stream().anyMatch(m ->
                    m.methodName().equalsString(spec.name()) && m.methodType().equalsString(spec.desc())))
                || !fields.stream().allMatch(spec -> model.fields().stream().anyMatch(f ->
                    f.fieldName().equalsString(spec.name()) && f.fieldType().equalsString(spec.desc())))) {
                throw new IllegalStateException("Partial or corrupted patch on " + name);
            }
            return true;
        }

        void require(boolean ok, String anchor) {
            if (!ok) {
                throw new IllegalStateException("Missing or drifted anchor " + name + "." + anchor);
            }
        }

        MethodModel requireMethod(String method, String desc, boolean isStatic) {
            return model.methods().stream().filter(m -> m.methodName().equalsString(method)
                && m.methodType().equalsString(desc) && m.code().isPresent()
                && ((m.flags().flagsMask() & ClassFile.ACC_STATIC) != 0) == isStatic)
                .findFirst().orElseThrow(() -> new IllegalStateException(
                    "Missing or drifted method " + name + "." + method + desc));
        }

        void requireCall(String owner, String method, String desc) {
            InvokeMatch match = InvokeMatch.all(owner, method, desc);
            require(model.methods().stream().flatMap(m -> m.code().stream()).flatMap(c -> c.elementStream())
                .anyMatch(e -> e instanceof InvokeInstruction i && i.opcode() == Opcode.INVOKEVIRTUAL
                    && match.matchesSignature(i)), method + desc);
        }

        void requireField(String field, String desc, boolean isStatic) {
            require(model.fields().stream().anyMatch(f -> f.fieldName().equalsString(field)
                && f.fieldType().equalsString(desc)
                && ((f.flags().flagsMask() & ClassFile.ACC_STATIC) != 0) == isStatic), field + ":" + desc);
        }

        void bridge(String simpleName) {
            interfaces.add(BRIDGE + simpleName);
        }

        void method(String method, String desc, Consumer<CodeBuilder> body) {
            methods.add(new MethodSpec(ClassFile.ACC_PUBLIC | ClassFile.ACC_SYNTHETIC, "marrow$" + method, desc, body));
        }

        void getter(String field, String desc) {
            getter(field, field, desc);
        }

        void getter(String method, String field, String desc) {
            requireField(field, desc, false);
            emitGetter(method, field, desc);
        }

        void inheritedGetter(String field, String desc) {
            require(model.methods().stream().flatMap(m -> m.code().stream()).flatMap(c -> c.elementStream())
                .anyMatch(e -> e instanceof FieldInstruction f && f.opcode() == Opcode.GETFIELD
                    && f.owner().asInternalName().equals(name) && f.name().equalsString(field)
                    && f.type().equalsString(desc)), field + ":" + desc);
            emitGetter(field, field, desc);
        }

        void emitGetter(String method, String field, String desc) {
            ClassDesc type = ClassDesc.ofDescriptor(desc);
            method(method, "()" + (type.isPrimitive() ? desc : OBJECT),
                c -> c.aload(0).getfield(self, field, type).return_(TypeKind.from(type)));
        }

        void scratch(String field, String suffix) {
            String slot = "marrow$" + field;
            fields.add(new FieldSpec(ClassFile.ACC_PRIVATE | ClassFile.ACC_SYNTHETIC, slot, OBJECT));
            emitGetter("get" + suffix, slot, OBJECT);
            method("set" + suffix, "(" + OBJECT + ")V",
                c -> c.aload(0).aload(1).putfield(self, slot, ConstantDescs.CD_Object).return_());
        }

        void radius(String method, String desc, int radiusSlot) {
            guard("isPoiLookupEnabled", method, desc, method, radiusSlot);
        }

        void guard(String gate, String method, String desc) {
            guard(gate, method, desc, method, 0);
        }

        void guard(String gate, String method, String desc, String target, int radiusSlot) {
            requireMethod(method, desc, false);
            guards.put(method + desc, new Guard(name, gate, MethodTypeDesc.ofDescriptor(desc), target, radiusSlot));
        }
    }

    /** Keep the original method body, including any other patches, as the disabled branch. */
    private record Guard(String owner, String gate, MethodTypeDesc type, String target, int radiusSlot)
        implements CodeTransform {
        private boolean checkWalk() {
            return target.equals("getPathTypeOfMob");
        }

        private MethodTypeDesc runtimeType() {
            return target.equals("getWalkPathTypeNoAlloc") ? type : type.insertParameterTypes(0, ConstantDescs.CD_Object);
        }

        @Override
        public void atStart(CodeBuilder code) {
            Label vanilla = code.newLabel();
            code.invokestatic(CD_STATE, gate, MethodTypeDesc.of(ConstantDescs.CD_boolean)).ifeq(vanilla);
            if (radiusSlot != 0) {
                code.iload(radiusSlot).iflt(vanilla);
            }
            if (checkWalk()) {
                code.aload(0).aload(1).invokestatic(CD_RUNTIME, "isStandardWalkEvaluator",
                    MethodTypeDesc.ofDescriptor(STANDARD_WALK)).ifeq(vanilla);
            }
            if (owner.equals(CLS_BRAIN) || owner.equals(CLS_POI_SECTION)
                || (owner.equals(CLS_POI_MANAGER) && !target.equals("getInChunk"))) {
                code.aload(0).invokevirtual(ConstantDescs.CD_Object, "getClass",
                    MethodTypeDesc.of(ConstantDescs.CD_Class)).ldc(ClassDesc.ofInternalName(owner)).if_acmpne(vanilla);
            }
            if (!target.equals("getWalkPathTypeNoAlloc")) code.aload(0);
            int slot = 1;
            for (ClassDesc parameter : type.parameterList()) {
                TypeKind kind = TypeKind.from(parameter);
                code.loadLocal(kind, slot);
                slot += kind.slotSize();
            }
            code.invokestatic(CD_RUNTIME, target, runtimeType()).return_(TypeKind.from(type.returnType()));
            code.labelBinding(vanilla);
        }

        @Override
        public void accept(CodeBuilder code, CodeElement element) {
            code.with(element);
        }
    }
}
