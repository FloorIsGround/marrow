package com.marrow.hostcore;

import static java.lang.classfile.ClassFile.ACC_ABSTRACT;
import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.classfile.ClassFile.ACC_SYNTHETIC;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.constant.MethodTypeDesc.of;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.Interfaces;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Optional 26.4.1 fluid, hopper, neighbor update and block entity tick hooks on both sides. */
public final class Mc264SimBlockAccelHooks {
    private Mc264SimBlockAccelHooks() {}

    public static final String STATE = "com/marrow/mc264/SimBlockAccelState";
    public static final String RUNTIME = "com/marrow/mc264/SimBlockAccelRuntime";

    private static final String LEVEL = "net/minecraft/world/level/";
    private static final String ENTITY = LEVEL + "block/entity/";
    public static final String CLS_FLOWING_FLUID = LEVEL + "material/FlowingFluid";
    public static final String CLS_HOPPER_BLOCK_ENTITY = ENTITY + "HopperBlockEntity";
    public static final String CLS_BASE_CONTAINER_BE = ENTITY + "BaseContainerBlockEntity";
    public static final String CLS_COMPOUND_CONTAINER = "net/minecraft/world/CompoundContainer";
    public static final String CLS_COLLECTING_NEIGHBOR_UPDATER = LEVEL + "redstone/CollectingNeighborUpdater";
    public static final String CLS_LEVEL = LEVEL + "Level";

    public interface FlowingFluidBridge {
        int marrow$getSlopeFindDistance(Object levelReader);
        int marrow$getDropOff(Object levelReader);
        boolean marrow$canConvertToSource(Object serverLevel);
        void marrow$spreadTo(Object levelAccessor, Object pos, Object state, Object dir, Object fluidState);
        boolean marrow$canPassThroughWall(Object dir, Object level, Object fromPos, Object fromState,
                                         Object toPos, Object toState);
    }

    public interface HopperBridge {
        Object marrow$items();
        int marrow$cooldownTime();
        void marrow$setCooldownTime(int cooldown);
        long marrow$tickedGameTime();
        void marrow$setTickedGameTime(long gameTime);
        boolean marrow$ejectItems(Object level, Object pos);
        void marrow$setChangedStatic(Object level, Object pos, Object state);
    }

    public interface BaseContainerBridge {
        Object marrow$getItemsDirect();
    }

    public interface CompoundContainerBridge {
        Object marrow$container1();
        Object marrow$container2();
    }

    public interface NeighborUpdaterBridge {
        Object marrow$level();
        int marrow$maxChained();
        Object marrow$stack();
        Object marrow$addedThisLayer();
        int marrow$count();
        void marrow$setCount(int count);
        Object marrow$debugListener();
        void marrow$runUpdates();
        Object marrow$newMultiUpdate(Object pos, Object block, Object orientation, Object skipDir, int idx);
    }

    public interface LevelBeTickBridge {
        Object marrow$blockEntityTickers();
        Object marrow$pendingBlockEntityTickers();
        void marrow$setTickingBlockEntities(boolean ticking);
    }

    private static final Map<String, String> BRIDGES = buildBridges();

    private static Map<String, String> buildBridges() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(CLS_FLOWING_FLUID, "FlowingFluidBridge");
        map.put(CLS_HOPPER_BLOCK_ENTITY, "HopperBridge");
        map.put(CLS_BASE_CONTAINER_BE, "BaseContainerBridge");
        map.put(CLS_COMPOUND_CONTAINER, "CompoundContainerBridge");
        map.put(CLS_COLLECTING_NEIGHBOR_UPDATER, "NeighborUpdaterBridge");
        map.put(CLS_LEVEL, "LevelBeTickBridge");
        return Collections.unmodifiableMap(map);
    }

    private static final ClassDesc RT = cd(RUNTIME);
    private static final ClassDesc POS = cd("net/minecraft/core/BlockPos");
    private static final ClassDesc DIR = cd("net/minecraft/core/Direction");
    private static final ClassDesc NON_NULL_LIST = cd("net/minecraft/core/NonNullList");
    private static final ClassDesc BLOCK = cd(LEVEL + "block/Block");
    private static final ClassDesc BLOCK_STATE = cd(LEVEL + "block/state/BlockState");
    private static final ClassDesc BLOCK_ENTITY = cd(ENTITY + "BlockEntity");
    private static final ClassDesc FLUID_STATE = cd(LEVEL + "material/FluidState");
    private static final ClassDesc WORLD = cd(CLS_LEVEL);
    private static final ClassDesc SERVER = cd("net/minecraft/server/level/ServerLevel");
    private static final ClassDesc READER = cd(LEVEL + "LevelReader");
    private static final ClassDesc GETTER = cd(LEVEL + "BlockGetter");
    private static final ClassDesc CONTAINER = cd("net/minecraft/world/Container");
    private static final ClassDesc ITEM = cd("net/minecraft/world/item/ItemStack");
    private static final ClassDesc HOPPER = cd(ENTITY + "Hopper");
    private static final ClassDesc CHEST = cd(LEVEL + "block/ChestBlock");
    private static final ClassDesc CHEST_BE = cd(ENTITY + "ChestBlockEntity");
    private static final ClassDesc ORIENTATION = cd(LEVEL + "redstone/Orientation");
    private static final ClassDesc MULTI = cd(CLS_COLLECTING_NEIGHBOR_UPDATER + "$MultiNeighborUpdate");
    private static final ClassDesc LIST = cd("java/util/List");

    private static ClassDesc cd(String name) {
        return ClassDesc.ofInternalName(name);
    }

    public static Set<String> targetClasses(boolean dedicatedServer) {
        return BRIDGES.keySet();
    }

    public static boolean isTargetClass(String internalName, boolean dedicatedServer) {
        return internalName != null && BRIDGES.containsKey(internalName);
    }

    /** Validate the entire target before emitting any bridge or changing a method body. */
    public static byte[] patchClass(
        String internalName, byte[] classBytes, boolean dedicatedServer, ClassHierarchyResolver resolver
    ) {
        if (classBytes == null || !isTargetClass(internalName, dedicatedServer)) return null;
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            resolver != null ? resolver : ClassFileHooker.offlineResolver(null)));
        ClassModel model = cf.parse(classBytes);
        ClassDesc bridge = cd("com/marrow/hostcore/Mc264SimBlockAccelHooks$" + BRIDGES.get(internalName));
        if (!model.thisClass().asInternalName().equals(internalName)
            || model.interfaces().stream().anyMatch(i -> i.asSymbol().equals(bridge))) return null;

        // An incomplete earlier transform must not double-install a fast path.
        for (var entry : model.constantPool()) {
            if (entry instanceof MemberRefEntry ref && ref.owner().asInternalName().equals(RUNTIME)) return null;
        }
        Patch patch = new Patch(model, bridge);
        switch (internalName) {
            case CLS_FLOWING_FLUID -> patch.fluid();
            case CLS_HOPPER_BLOCK_ENTITY -> patch.hopper();
            case CLS_BASE_CONTAINER_BE ->
                patch.forward("getItemsDirect", "getItems", of(NON_NULL_LIST), ACC_ABSTRACT);
            case CLS_COMPOUND_CONTAINER -> {
                patch.get("container1", "container1", CONTAINER);
                patch.get("container2", "container2", CONTAINER);
            }
            case CLS_COLLECTING_NEIGHBOR_UPDATER -> patch.neighbors();
            case CLS_LEVEL -> {
                patch.get("blockEntityTickers", "blockEntityTickers", LIST);
                patch.get("pendingBlockEntityTickers", "pendingBlockEntityTickers", LIST);
                patch.set("setTickingBlockEntities", "tickingBlockEntities", CD_boolean);
                patch.head("tickBlockEntities", of(CD_void), "tryTickBlockEntitiesFast");
            }
            default -> throw new AssertionError(internalName);
        }
        return patch.valid ? cf.transformClass(model, patch) : null;
    }

    private static final class Patch implements ClassTransform {
        private final ClassModel model;
        private final ClassDesc owner;
        private final ClassDesc bridge;
        private final List<Consumer<ClassBuilder>> members = new ArrayList<>();
        private final Map<MethodModel, CodeTransform> transforms = new HashMap<>();
        private boolean valid = true;

        Patch(ClassModel model, ClassDesc bridge) {
            this.model = model;
            this.owner = model.thisClass().asSymbol();
            this.bridge = bridge;
        }

        @Override
        public void accept(ClassBuilder b, ClassElement element) {
            if (element instanceof Interfaces) return;
            if (element instanceof MethodModel m && transforms.containsKey(m)) {
                b.transformMethod(m, MethodTransform.transformingCode(transforms.get(m)));
            } else {
                b.with(element);
            }
        }

        @Override
        public void atEnd(ClassBuilder b) {
            List<ClassDesc> interfaces = new ArrayList<>();
            model.interfaces().forEach(i -> interfaces.add(i.asSymbol()));
            interfaces.add(bridge);
            b.withInterfaceSymbols(interfaces);
            members.forEach(add -> add.accept(b));
        }

        private MethodModel method(String name, MethodTypeDesc type, int flags) {
            MethodModel match = null;
            for (MethodModel m : model.methods()) {
                if (!m.methodName().equalsString(name) || !m.methodTypeSymbol().equals(type)) continue;
                valid &= match == null && (m.flags().flagsMask() & (ACC_STATIC | ACC_ABSTRACT)) == flags
                    && m.code().isPresent() == ((flags & ACC_ABSTRACT) == 0);
                match = m;
            }
            valid &= match != null;
            return match;
        }

        private void member(String name, MethodTypeDesc type, Consumer<CodeBuilder> body) {
            String synthetic = "marrow$" + name;
            valid &= model.methods().stream().noneMatch(m -> m.methodName().equalsString(synthetic));
            members.add(b -> b.withMethodBody(synthetic, type, ACC_PUBLIC | ACC_SYNTHETIC, body));
        }

        private void field(String name, ClassDesc type, boolean writable) {
            int forbidden = ACC_STATIC | (writable ? ACC_FINAL : 0);
            var fields = model.fields().stream().filter(f -> f.fieldName().equalsString(name)).toList();
            valid &= fields.size() == 1 && fields.getFirst().fieldTypeSymbol().equals(type)
                && (fields.getFirst().flags().flagsMask() & forbidden) == 0;
        }

        private void get(String name, String field, ClassDesc type) {
            field(field, type, false);
            member(name, of(type.isPrimitive() ? type : CD_Object),
                c -> c.aload(0).getfield(owner, field, type).return_(TypeKind.from(type)));
        }

        private void set(String name, String field, ClassDesc type) {
            field(field, type, true);
            member(name, of(CD_void, type),
                c -> c.aload(0).loadLocal(TypeKind.from(type), 1).putfield(owner, field, type).return_());
        }

        // Forward erased arguments to vanilla, retaining virtual dispatch for fluid and container subclasses.
        private void forward(String target, MethodTypeDesc type, int flags) {
            forward(target, target, type, flags);
        }

        private void forward(String name, String target, MethodTypeDesc type, int flags) {
            method(target, type, flags);
            ClassDesc result = type.returnType();
            MethodTypeDesc erased = of(result.isPrimitive() ? result : CD_Object,
                Collections.nCopies(type.parameterCount(), CD_Object));
            member(name, erased, c -> {
                boolean isStatic = (flags & ACC_STATIC) != 0;
                if (!isStatic) c.aload(0);
                for (int i = 0; i < type.parameterCount(); i++) c.aload(i + 1).checkcast(type.parameterType(i));
                if (isStatic) c.invokestatic(owner, target, type);
                else c.invokevirtual(owner, target, type);
                c.return_(TypeKind.from(result));
            });
        }

        private void head(String name, MethodTypeDesc type, String hook) {
            boolean isStatic = owner.equals(cd(CLS_HOPPER_BLOCK_ENTITY));
            MethodModel target = method(name, type, isStatic ? ACC_STATIC : 0);
            MethodTypeDesc args = isStatic ? type : type.insertParameterTypes(0, owner);
            ClassDesc result = type.returnType();
            ClassDesc fastResult = result.equals(CD_void) ? CD_boolean : result.equals(CD_boolean) ? CD_int : result;
            transforms.put(target, new CodeTransform() {
                @Override
                public void atStart(CodeBuilder c) {
                    int slot = 0;
                    for (ClassDesc arg : args.parameterList()) {
                        TypeKind kind = TypeKind.from(arg);
                        c.loadLocal(kind, slot);
                        slot += kind.slotSize();
                    }
                    c.invokestatic(RT, hook, args.changeReturnType(fastResult));
                    Label vanilla = c.newLabel();
                    if (result.equals(CD_void)) {
                        c.ifeq(vanilla).return_().labelBinding(vanilla);
                    } else if (result.isPrimitive()) {
                        c.dup().iflt(vanilla);
                        if (result.equals(CD_boolean)) {
                            Label zero = c.newLabel();
                            c.ifeq(zero).iconst_1().ireturn().labelBinding(zero).iconst_0();
                        }
                        c.ireturn().labelBinding(vanilla).pop();
                    } else {
                        c.dup().ifnull(vanilla).areturn().labelBinding(vanilla).pop();
                    }
                }

                @Override
                public void accept(CodeBuilder c, CodeElement e) {
                    c.with(e);
                }
            });
        }

        private void fluid() {
            forward("getSlopeFindDistance", of(CD_int, READER), ACC_ABSTRACT);
            forward("getDropOff", of(CD_int, READER), ACC_ABSTRACT);
            forward("canConvertToSource", of(CD_boolean, SERVER), ACC_ABSTRACT);
            forward("spreadTo", of(CD_void, cd(LEVEL + "LevelAccessor"), POS, BLOCK_STATE, DIR, FLUID_STATE), 0);
            forward("canPassThroughWall",
                of(CD_boolean, DIR, GETTER, POS, BLOCK_STATE, POS, BLOCK_STATE), ACC_STATIC);

            head("spreadToSides", of(CD_void, SERVER, POS, FLUID_STATE, BLOCK_STATE), "trySpreadToSidesFast");
            head("getSpread", of(cd("java/util/Map"), SERVER, POS, BLOCK_STATE), "tryGetSpreadFast");
            head("getNewLiquid", of(FLUID_STATE, SERVER, POS, BLOCK_STATE), "tryGetNewLiquidFast");
            head("sourceNeighborCount", of(CD_int, READER, POS), "trySourceNeighborCountFast");
        }

        private static Predicate<Instruction> call(Opcode op, ClassDesc owner, String name, MethodTypeDesc type) {
            return i -> i instanceof InvokeInstruction inv && inv.opcode() == op
                && inv.owner().asSymbol().equals(owner) && inv.name().equalsString(name)
                && inv.typeSymbol().equals(type) && inv.isInterface() == (op == Opcode.INVOKEINTERFACE);
        }

        private static List<Instruction> instructions(MethodModel method) {
            if (method == null || method.code().isEmpty()) return List.of();
            return method.code().orElseThrow().elementStream()
                .filter(Instruction.class::isInstance).map(Instruction.class::cast).toList();
        }

        private static boolean load(Instruction i, int slot) {
            return i instanceof LoadInstruction l && l.typeKind() == TypeKind.REFERENCE && l.slot() == slot;
        }

        private static boolean store(Instruction i, int slot) {
            return i instanceof StoreInstruction s && s.typeKind() == TypeKind.REFERENCE && s.slot() == slot;
        }

        /** Validate the local producers without depending on debug tables or absolute byte offsets. */
        private void redirect(String methodName, MethodTypeDesc type, Predicate<Instruction> anchor,
                              Predicate<List<Instruction>> validPrefix, Consumer<CodeBuilder> emit) {
            MethodModel target = method(methodName, type, ACC_STATIC);
            List<Instruction> body = instructions(target);
            int hits = 0;
            for (int i = 0; i < body.size(); i++) {
                if (anchor.test(body.get(i))) {
                    hits++;
                    valid &= validPrefix.test(body.subList(0, i));
                }
            }
            valid &= hits == 1;
            transforms.put(target, (c, e) -> {
                if (e instanceof Instruction i && anchor.test(i)) emit.accept(c);
                else c.with(e);
            });
        }

        private void hopper() {
            get("items", "items", NON_NULL_LIST);
            get("cooldownTime", "cooldownTime", CD_int);
            set("setCooldownTime", "cooldownTime", CD_int);
            get("tickedGameTime", "tickedGameTime", CD_long);
            set("setTickedGameTime", "tickedGameTime", CD_long);
            MethodTypeDesc eject = of(CD_boolean, WORLD, POS, owner);
            method("ejectItems", eject, ACC_STATIC);
            member("ejectItems", of(CD_boolean, CD_Object, CD_Object), c ->
                c.aload(1).checkcast(WORLD).aload(2).checkcast(POS).aload(0)
                    .invokestatic(owner, "ejectItems", eject).ireturn());
            MethodTypeDesc changed = of(CD_void, WORLD, POS, BLOCK_STATE);
            MethodModel move = method("tryMoveItems",
                of(CD_boolean, WORLD, POS, BLOCK_STATE, owner, cd("java/util/function/BooleanSupplier")), ACC_STATIC);
            valid &= instructions(move).stream().filter(call(Opcode.INVOKESTATIC, owner, "setChanged", changed)).count() == 1;
            member("setChangedStatic", of(CD_void, CD_Object, CD_Object, CD_Object), c ->
                c.aload(1).checkcast(WORLD).aload(2).checkcast(POS).aload(3).checkcast(BLOCK_STATE)
                    .invokestatic(BLOCK_ENTITY, "setChanged", changed).return_());

            MethodTypeDesc slots = of(CD_int.arrayType(), CONTAINER, DIR);
            head("getSlots", slots, "tryGetSlotsFast");
            head("pushItemsTick", of(CD_void, WORLD, POS, BLOCK_STATE, owner), "tryPushItemsTickFast");
            head("isFullContainer", of(CD_boolean, CONTAINER, DIR), "tryIsFullContainerFast");
            head("addItem", of(ITEM, CONTAINER, CONTAINER, ITEM, DIR), "tryAddItemFast");

            redirect("suckInItems", of(CD_boolean, WORLD, HOPPER),
                call(Opcode.INVOKESTATIC, owner, "getSlots", slots), p -> {
                    int n = p.size();
                    return n >= 8 && call(Opcode.INVOKESTATIC, owner, "getSourceContainer",
                        of(CONTAINER, WORLD, HOPPER, POS, BLOCK_STATE)).test(p.get(n - 8))
                        && store(p.get(n - 7), 4) && load(p.get(n - 6), 4) && p.get(n - 5).opcode() == Opcode.IFNULL
                        && p.get(n - 4) instanceof FieldInstruction f && f.opcode() == Opcode.GETSTATIC
                        && f.owner().asSymbol().equals(DIR) && f.name().equalsString("DOWN") && f.typeSymbol().equals(DIR)
                        && store(p.get(n - 3), 5) && load(p.get(n - 2), 4) && load(p.get(n - 1), 5);
                }, c -> {
                    // Preserve both getSlots arguments underneath the fast result for the negative sentinel.
                    Label vanilla = c.newLabel();
                    c.aload(1).aload(4).invokestatic(RT, "trySuckFromContainerFast", of(CD_int, HOPPER, CONTAINER))
                        .dup().iflt(vanilla).ireturn().labelBinding(vanilla).pop()
                        .invokestatic(owner, "getSlots", slots);
                });

            redirect("tryMoveInItem", of(ITEM, CONTAINER, CONTAINER, ITEM, CD_int, DIR),
                call(Opcode.INVOKEINTERFACE, CONTAINER, "isEmpty", of(CD_boolean)),
                p -> p.size() >= 5 && load(p.get(0), 1) && p.get(1).opcode() == Opcode.ILOAD_3
                    && call(Opcode.INVOKEINTERFACE, CONTAINER, "getItem", of(ITEM, CD_int)).test(p.get(2))
                    && store(p.get(3), 5) && load(p.getLast(), 1)
                    && p.stream().filter(i -> store(i, 5)).count() == 1,
                c -> c.aload(5).invokestatic(RT, "tryMoveInItemIsEmpty", of(CD_boolean, CONTAINER, ITEM)));

            MethodTypeDesc chest = of(CONTAINER, CHEST, BLOCK_STATE, WORLD, POS, CD_boolean);
            redirect("getBlockContainer", of(CONTAINER, WORLD, POS, BLOCK_STATE),
                call(Opcode.INVOKESTATIC, CHEST, "getContainer", chest), p -> {
                    int n = p.size();
                    return n >= 15 && store(p.get(n - 15), 6) && load(p.get(n - 14), 6)
                        && p.get(n - 13) instanceof TypeCheckInstruction test && test.opcode() == Opcode.INSTANCEOF
                        && test.type().asSymbol().equals(CHEST_BE) && p.get(n - 12).opcode() == Opcode.IFEQ
                        && p.subList(n - 11, n).stream().noneMatch(i -> store(i, 6))
                        && load(p.get(n - 5), 7) && load(p.get(n - 4), 2) && load(p.get(n - 3), 0)
                        && load(p.get(n - 2), 1) && p.getLast().opcode() == Opcode.ICONST_1;
                }, c -> c.aload(6).checkcast(CHEST_BE).invokestatic(RT, "fastGetChestContainer",
                    chest.insertParameterTypes(chest.parameterCount(), CHEST_BE)));
        }

        private void neighbors() {
            get("level", "level", WORLD);
            get("maxChained", "maxChainedNeighborUpdates", CD_int);
            get("stack", "stack", cd("java/util/ArrayDeque"));
            get("addedThisLayer", "addedThisLayer", LIST);
            get("count", "count", CD_int);
            set("setCount", "count", CD_int);
            get("debugListener", "debugListener", cd("java/util/function/Consumer"));
            forward("runUpdates", of(CD_void), 0);

            MethodTypeDesc multi = of(CD_void, POS, BLOCK, DIR, ORIENTATION);
            MethodTypeDesc ctor = of(CD_void, POS, BLOCK, ORIENTATION, DIR);
            valid &= model.findAttribute(Attributes.nestMembers()).stream().flatMap(a -> a.nestMembers().stream())
                .filter(m -> m.asSymbol().equals(MULTI)).count() == 1;
            valid &= instructions(method("updateNeighborsAtExceptFromFacing", multi, 0)).stream()
                .filter(call(Opcode.INVOKESPECIAL, MULTI, "<init>", ctor)).count() == 1;
            // The outer updater is the nest host. Resume the vanilla update after the directions already visited.
            member("newMultiUpdate", of(CD_Object, CD_Object, CD_Object, CD_Object, CD_Object, CD_int), c ->
                c.new_(MULTI).dup().aload(1).checkcast(POS).aload(2).checkcast(BLOCK)
                    .aload(3).checkcast(ORIENTATION).aload(4).checkcast(DIR).invokespecial(MULTI, "<init>", ctor)
                    .dup().iload(5).putfield(MULTI, "idx", CD_int).areturn());

            head("shapeUpdate", of(CD_void, DIR, BLOCK_STATE, POS, POS, CD_int, CD_int), "tryShapeUpdateFast");
            head("neighborChanged", of(CD_void, POS, BLOCK, ORIENTATION), "trySimpleNeighborChangedFast");
            head("neighborChanged", of(CD_void, BLOCK_STATE, POS, BLOCK, ORIENTATION, CD_boolean),
                "tryFullNeighborChangedFast");
            head("updateNeighborsAtExceptFromFacing", multi, "tryMultiNeighborUpdateFast");
        }
    }
}
