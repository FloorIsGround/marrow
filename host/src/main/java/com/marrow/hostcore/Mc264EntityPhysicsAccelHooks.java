package com.marrow.hostcore;

import java.lang.classfile.AccessFlags;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.Interfaces;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Optional physics patches. All game types are symbolic until the transformed class runs. */
public final class Mc264EntityPhysicsAccelHooks {
    public static final String RUNTIME = "com/marrow/mc264/EntityPhysicsAccelRuntime";
    public static final String STATE = "com/marrow/mc264/EntityPhysicsAccelState";
    private static final String LEVEL = "net/minecraft/world/level/";
    private static final String SHAPE = "net/minecraft/world/phys/shapes/";
    public static final String CLS_ENTITY_SECTION_STORAGE = LEVEL + "entity/EntitySectionStorage";
    public static final String CLS_BLOCK_COLLISIONS = LEVEL + "BlockCollisions";
    public static final String CLS_COLLISION_GETTER = LEVEL + "CollisionGetter";
    public static final String CLS_VOXEL_SHAPE = SHAPE + "VoxelShape";
    public static final String CLS_CUBE_VOXEL_SHAPE = SHAPE + "CubeVoxelShape";
    public static final String CLS_ARRAY_VOXEL_SHAPE = SHAPE + "ArrayVoxelShape";
    public static final String CLS_SHAPES = SHAPE + "Shapes";
    private static final Set<String> TARGETS = Set.of(CLS_ENTITY_SECTION_STORAGE, CLS_BLOCK_COLLISIONS,
        CLS_COLLISION_GETTER, CLS_VOXEL_SHAPE, CLS_CUBE_VOXEL_SHAPE, CLS_ARRAY_VOXEL_SHAPE, CLS_SHAPES);

    public interface EntitySectionStorageBridge {
        Object marrow$sections();
        Object marrow$sectionIds();
    }

    public interface VoxelShapeBridge {
        Object marrow$shape();
        double marrow$get(Object axis, int index);
    }

    public interface ArrayVoxelShapeBridge {
        Object marrow$xs();
        Object marrow$ys();
        Object marrow$zs();
    }

    public interface BlockCollisionsBridge {
        Object marrow$box();
        Object marrow$context();
        Object marrow$pos();
        Object marrow$collisionGetter();
        boolean marrow$onlySuffocatingBlocks();
        Object marrow$resultProvider();
        Object marrow$endOfData();
        Object marrow$entityShape();
        void marrow$entityShape(Object value);
        Object marrow$cachedBlockGetter();
        void marrow$cachedBlockGetter(Object value);
        long marrow$cachedBlockGetterPos();
        void marrow$cachedBlockGetterPos(long value);
        int marrow$bcMode();
        void marrow$bcMode(int value);
        int marrow$minX();
        void marrow$minX(int value);
        int marrow$minY();
        void marrow$minY(int value);
        int marrow$minZ();
        void marrow$minZ(int value);
        int marrow$maxX();
        void marrow$maxX(int value);
        int marrow$maxY();
        void marrow$maxY(int value);
        int marrow$maxZ();
        void marrow$maxZ(int value);
        int marrow$curX();
        void marrow$curX(int value);
        int marrow$curY();
        void marrow$curY(int value);
        int marrow$curZ();
        void marrow$curZ(int value);
    }

    private static final String BOX = "Lnet/minecraft/world/phys/AABB;";
    private static final String AXIS = "Lnet/minecraft/core/Direction$Axis;";
    private static final String CYCLE = "Lnet/minecraft/core/AxisCycle;";
    private static final String ENTITY = "Lnet/minecraft/world/entity/Entity;";
    private static final String CONSUMER = "Lnet/minecraft/util/AbortableIterationConsumer;";
    private static final String TEST = "L" + LEVEL + "entity/EntityTypeTest;";
    private static final String VOXEL = "L" + CLS_VOXEL_SHAPE + ";";
    private static final String BLOCKS = "L" + CLS_BLOCK_COLLISIONS + ";";
    private static final String GETTER = "L" + CLS_COLLISION_GETTER + ";";
    private static final String CONTEXT = "L" + SHAPE + "CollisionContext;";
    private static final String POS = "Lnet/minecraft/core/BlockPos$MutableBlockPos;";
    private static final String LIST = "Lit/unimi/dsi/fastutil/doubles/DoubleList;";
    private static final String FUNCTION = "Ljava/util/function/BiFunction;";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String ITERABLE = "Ljava/lang/Iterable;";
    private static final ClassDesc RT = ClassDesc.ofInternalName(RUNTIME);
    private static final int BRIDGE_FLAGS = ClassFile.ACC_PUBLIC | ClassFile.ACC_SYNTHETIC;

    private Mc264EntityPhysicsAccelHooks() {}

    public static Set<String> targetClasses(boolean dedicatedServer) {
        return TARGETS;
    }

    public static boolean isTargetClass(String name, boolean dedicatedServer) {
        return name != null && TARGETS.contains(name);
    }

    public static byte[] patchClass(String name, byte[] bytes, boolean dedicatedServer,
                                    ClassHierarchyResolver resolver) {
        if (bytes == null || !isTargetClass(name, dedicatedServer)) return null;
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            resolver == null ? ClassFileHooker.offlineResolver(null) : resolver));
        ClassModel model = cf.parse(bytes);
        require(model.thisClass().asInternalName().equals(name), name);
        Patch patch = new Patch(model);
        patch.prepare(name);
        if (patch.alreadyPatched()) return null;
        return cf.transformClass(model, patch);
    }

    private static MethodTypeDesc type(String descriptor) {
        return MethodTypeDesc.ofDescriptor(descriptor);
    }

    private static void require(boolean found, String anchor) {
        if (!found) throw new IllegalStateException("Physics patch anchor mismatch: " + anchor);
    }

    private static CodeTransform head(Consumer<CodeBuilder> emit) {
        return new CodeTransform() {
            @Override public void atStart(CodeBuilder b) { emit.accept(b); }
            @Override public void accept(CodeBuilder b, CodeElement e) { b.with(e); }
        };
    }

    private record Slot(String name, String descriptor, boolean writable) {
        void emit(ClassBuilder cb, ClassDesc owner) {
            boolean injected = name.startsWith("marrow$");
            String method = injected ? name : "marrow$" + name;
            ClassDesc field = ClassDesc.ofDescriptor(descriptor);
            if (injected) cb.withField(name, field, ClassFile.ACC_PRIVATE | ClassFile.ACC_SYNTHETIC);
            String exposed = descriptor.startsWith("L") ? OBJECT : descriptor;
            TypeKind kind = TypeKind.from(field);
            cb.withMethodBody(method, type("()" + exposed), BRIDGE_FLAGS,
                b -> b.aload(0).getfield(owner, name, field).return_(kind));
            if (writable) {
                cb.withMethodBody(method, type("(" + exposed + ")V"), BRIDGE_FLAGS, b -> {
                    b.aload(0).loadLocal(kind, 1);
                    if (!descriptor.equals(exposed)) b.checkcast(field);
                    b.putfield(owner, name, field).return_();
                });
            }
        }
    }

    private static final class Patch implements ClassTransform {
        private final ClassModel model;
        private final ClassDesc owner;
        private final List<Slot> slots = new ArrayList<>();
        private final Map<MethodModel, CodeTransform> edits = new HashMap<>();
        private ClassDesc bridge;

        Patch(ClassModel model) {
            this.model = model;
            owner = model.thisClass().asSymbol();
        }

        MethodModel method(String name, String desc, boolean isStatic) {
            return model.methods().stream().filter(m -> m.methodName().equalsString(name)
                && m.methodType().equalsString(desc) && m.code().isPresent()
                && ((m.flags().flagsMask() & ClassFile.ACC_STATIC) != 0) == isStatic)
                .findFirst().orElseThrow(() -> new IllegalStateException(owner + "." + name + desc));
        }

        void fieldCheck(String name, String desc, boolean writable) {
            require(model.fields().stream().anyMatch(f -> f.fieldName().equalsString(name)
                && f.fieldType().equalsString(desc) && (f.flags().flagsMask() & ClassFile.ACC_STATIC) == 0
                && (!writable || name.equals("entityShape") || (f.flags().flagsMask() & ClassFile.ACC_FINAL) == 0)),
                owner + "." + name);
        }

        void field(String name, String desc, boolean writable) {
            fieldCheck(name, desc, writable);
            slots.add(new Slot(name, desc, writable));
        }

        boolean alreadyPatched() {
            boolean hasBridge = bridge != null && model.interfaces().stream().anyMatch(i -> i.asSymbol().equals(bridge));
            boolean any = hasBridge;
            boolean complete = bridge == null || hasBridge;
            for (MethodModel m : edits.keySet()) {
                List<String> calls = instructions(m).stream()
                    .filter(e -> e instanceof InvokeInstruction i && i.owner().asSymbol().equals(RT))
                    .map(e -> {
                        InvokeInstruction inv = (InvokeInstruction) e;
                        return inv.name().stringValue() + inv.type().stringValue();
                    }).toList();
                any |= !calls.isEmpty();
                List<String> expected = switch (m.methodName().stringValue()) {
                    case "forEachAccessibleNonEmptySection" -> List.of(
                        "forEachAccessibleNonEmptySectionFast(" + owner.descriptorString() + BOX + CONSUMER + ")Z");
                    case "getEntities" -> List.of(m.methodTypeSymbol().parameterCount() == 3
                        ? "getTypedEntitiesFast(" + owner.descriptorString() + TEST + BOX + CONSUMER + ")Z"
                        : "getEntitiesFast(" + owner.descriptorString() + BOX + CONSUMER + ")Z");
                    case "findSupportingBlock" -> List.of("supportingBlockProvider()" + FUNCTION);
                    case "<init>" -> List.of(
                        "initialEntityShape(" + BOX + ")" + VOXEL,
                        "onBlockCollisionsInit(" + BLOCKS + BOX + ")V");
                    case "computeNext" -> List.of(
                        "computeNextFast(" + BLOCKS + ")" + OBJECT,
                        "resolveEntityShape(" + BLOCKS + ")" + VOXEL);
                    case "getCoords" -> List.of("cubeGetCoordsFast(" + owner.descriptorString() + AXIS + ")" + LIST);
                    case "findIndex" -> List.of("findIndexFast(" + VOXEL + AXIS + "D)I");
                    case "collideX" -> List.of(
                        "canFastCollideX(" + VOXEL + BOX + ")Z",
                        "collideXFast(" + VOXEL + CYCLE + BOX + "D)D");
                    case "collide" -> List.of(
                        "canFastCollideIterable(" + ITERABLE + ")Z",
                        "collideListFast(" + AXIS + BOX + ITERABLE + "D)D");
                    default -> throw new IllegalStateException(m.methodName().stringValue());
                };
                complete &= calls.equals(expected);
            }
            for (Slot slot : slots) {
                String name = slot.name();
                if (name.startsWith("marrow$")) {
                    if (hasBridge) fieldCheck(name, slot.descriptor(), true);
                    else require(model.fields().stream().noneMatch(f -> f.fieldName().equalsString(slot.name())), name);
                } else name = "marrow$" + name;
                String exposed = slot.descriptor().startsWith("L") ? OBJECT : slot.descriptor();
                if (hasBridge) {
                    method(name, "()" + exposed, false);
                    if (slot.writable()) method(name, "(" + exposed + ")V", false);
                }
            }
            if (hasBridge) {
                if (owner.equals(ClassDesc.ofInternalName(CLS_BLOCK_COLLISIONS))) {
                    method("marrow$endOfData", "()" + OBJECT, false);
                    require(model.fields().stream().anyMatch(f -> f.fieldName().equalsString("entityShape")
                        && (f.flags().flagsMask() & ClassFile.ACC_FINAL) == 0), "entityShape non-final");
                } else if (owner.equals(ClassDesc.ofInternalName(CLS_VOXEL_SHAPE))) {
                    method("marrow$get", "(" + OBJECT + "I)D", false);
                }
            }
            if (!any) return false;
            require(complete, owner + " partial patch");
            return true;
        }

        void prepare(String name) {
            switch (name) {
                case CLS_ENTITY_SECTION_STORAGE -> {
                    bridge = EntitySectionStorageBridge.class.describeConstable().orElseThrow();
                    field("sections", "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;", false);
                    field("sectionIds", "Lit/unimi/dsi/fastutil/longs/LongSortedSet;", false);
                    query("forEachAccessibleNonEmptySection", "forEachAccessibleNonEmptySectionFast", false);
                    query("getEntities", "getEntitiesFast", false);
                    query("getEntities", "getTypedEntitiesFast", true);
                }
                case CLS_ARRAY_VOXEL_SHAPE -> {
                    bridge = ArrayVoxelShapeBridge.class.describeConstable().orElseThrow();
                    for (String axis : List.of("xs", "ys", "zs")) field(axis, LIST, false);
                }
                case CLS_BLOCK_COLLISIONS -> blocks();
                case CLS_COLLISION_GETTER -> supportingBlock();
                case CLS_CUBE_VOXEL_SHAPE -> edits.put(method("getCoords", "(" + AXIS + ")" + LIST, false),
                    head(b -> {
                        Label fallback = b.newLabel();
                        b.aload(0).aload(1).invokestatic(RT, "cubeGetCoordsFast",
                            type("(" + owner.descriptorString() + AXIS + ")" + LIST))
                            .dup().ifnull(fallback).areturn().labelBinding(fallback).pop();
                    }));
                case CLS_VOXEL_SHAPE -> {
                    bridge = VoxelShapeBridge.class.describeConstable().orElseThrow();
                    field("shape", "L" + SHAPE + "DiscreteVoxelShape;", false);
                    method("get", "(" + AXIS + "I)D", false);
                    edits.put(method("findIndex", "(" + AXIS + "D)I", false), head(b -> {
                        Label fallback = b.newLabel();
                        b.aload(0).aload(1).dload(2).invokestatic(RT, "findIndexFast", type("(" + VOXEL + AXIS + "D)I"))
                            .dup().ldc(Integer.MIN_VALUE).if_icmpeq(fallback).ireturn().labelBinding(fallback).pop();
                    }));
                    edits.put(method("collideX", "(" + CYCLE + BOX + "D)D", false), head(b -> {
                        Label fallback = b.newLabel();
                        b.aload(0).aload(2).invokestatic(RT, "canFastCollideX", type("(" + VOXEL + BOX + ")Z"))
                            .ifeq(fallback).aload(0).aload(1).aload(2).dload(3).invokestatic(RT, "collideXFast",
                                type("(" + VOXEL + CYCLE + BOX + "D)D")).dreturn().labelBinding(fallback);
                    }));
                }
                case CLS_SHAPES -> {
                    String desc = "(" + AXIS + BOX + ITERABLE + "D)D";
                    edits.put(method("collide", desc, true), head(b -> {
                        Label fallback = b.newLabel();
                        b.aload(2).invokestatic(RT, "canFastCollideIterable", type("(" + ITERABLE + ")Z"))
                            .ifeq(fallback).aload(0).aload(1).aload(2).dload(3)
                            .invokestatic(RT, "collideListFast", type(desc)).dreturn().labelBinding(fallback);
                    }));
                }
                default -> throw new IllegalStateException(name);
            }
        }

        void query(String name, String hook, boolean typed) {
            String args = (typed ? TEST : "") + BOX + CONSUMER;
            edits.put(method(name, "(" + args + ")V", false), head(b -> {
                Label fallback = b.newLabel();
                b.aload(0).aload(1).aload(2);
                if (typed) b.aload(3);
                b.invokestatic(RT, hook, type("(" + owner.descriptorString() + args + ")Z"))
                    .ifeq(fallback).return_().labelBinding(fallback);
            }));
        }

        private static List<Instruction> instructions(MethodModel m) {
            return m.code().orElseThrow().elementStream().filter(Instruction.class::isInstance)
                .map(Instruction.class::cast).toList();
        }

        private static boolean call(CodeElement e, Opcode op, String owner, String name, String desc) {
            return e instanceof InvokeInstruction i && i.opcode() == op && i.owner().asInternalName().equals(owner)
                && i.name().equalsString(name) && i.type().equalsString(desc);
        }

        void supportingBlock() {
            String lambda = "lambda$findSupportingBlock$0";
            String signature = "(" + POS + VOXEL + ")Lnet/minecraft/core/BlockPos;";
            List<Instruction> body = instructions(method(lambda, signature, true));
            require(body.size() == 2 && body.get(0).opcode() == Opcode.ALOAD_0
                && body.get(1).opcode() == Opcode.ARETURN, lambda);
            MethodModel find = method("findSupportingBlock", "(" + ENTITY + BOX + ")Ljava/util/Optional;", false);
            List<Instruction> code = instructions(find);
            String factory = "()" + FUNCTION;
            if (code.stream().anyMatch(e -> call(e, Opcode.INVOKESTATIC, RUNTIME, "supportingBlockProvider", factory))) {
                edits.put(find, CodeTransform.ACCEPT_ALL);
                return;
            }
            int found = 0;
            for (int n = 0; n < code.size(); n++) {
                if (code.get(n) instanceof InvokeDynamicInstruction indy && indy.type().equalsString(factory)) {
                    boolean targetsLambda = indy.bootstrapArgs().stream().anyMatch(
                        arg -> arg instanceof DirectMethodHandleDesc mh
                            && mh.owner().equals(owner)
                            && mh.methodName().equals(lambda)
                            && mh.lookupDescriptor().equals(signature));
                    require(targetsLambda && indy.name().equalsString("apply") && n + 1 < code.size()
                        && call(code.get(n + 1), Opcode.INVOKESPECIAL, CLS_BLOCK_COLLISIONS, "<init>",
                            "(" + GETTER + ENTITY + BOX + "Z" + FUNCTION + ")V"), lambda);
                    found++;
                }
            }
            require(found == 1, "findSupportingBlock provider");
            edits.put(find, (b, e) -> {
                if (e instanceof InvokeDynamicInstruction i && i.type().equalsString(factory)) {
                    b.invokestatic(RT, "supportingBlockProvider", type(factory));
                } else b.with(e);
            });
        }

        private boolean entityShapeRead(CodeElement e) {
            return e instanceof FieldInstruction f && f.opcode() == Opcode.GETFIELD
                && f.owner().asSymbol().equals(owner) && f.name().equalsString("entityShape")
                && f.type().equalsString(VOXEL);
        }

        void blocks() {
            bridge = BlockCollisionsBridge.class.describeConstable().orElseThrow();
            field("box", BOX, false);
            field("context", CONTEXT, false);
            field("pos", POS, false);
            field("entityShape", VOXEL, true);
            field("collisionGetter", GETTER, false);
            field("onlySuffocatingBlocks", "Z", false);
            field("resultProvider", FUNCTION, false);
            field("cachedBlockGetter", "L" + LEVEL + "BlockGetter;", true);
            field("cachedBlockGetterPos", "J", true);
            for (String name : List.of("bcMode", "minX", "minY", "minZ", "maxX", "maxY", "maxZ",
                                       "curX", "curY", "curZ")) {
                slots.add(new Slot("marrow$" + name, "I", true));
            }

            MethodModel init = method("<init>", "(" + GETTER + CONTEXT + BOX + "Z" + FUNCTION + ")V", false);
            MethodModel next = method("computeNext", "()" + OBJECT, false);
            String create = "(" + BOX + ")" + VOXEL;
            edits.put(init, (b, e) -> {
                if (call(e, Opcode.INVOKESTATIC, CLS_SHAPES, "create", create)) {
                    b.invokestatic(RT, "initialEntityShape", type(create));
                } else {
                    if (e instanceof Instruction i && i.opcode() == Opcode.RETURN) {
                        b.aload(0).aload(3).invokestatic(RT, "onBlockCollisionsInit", type("(" + BLOCKS + BOX + ")V"));
                    }
                    b.with(e);
                }
            });
            edits.put(next, new CodeTransform() {
                @Override public void atStart(CodeBuilder b) {
                    Label vanilla = b.newLabel();
                    b.aload(0).getfield(owner, "marrow$bcMode", ClassDesc.ofDescriptor("I")).ifeq(vanilla)
                        .aload(0).invokestatic(RT, "computeNextFast", type("(" + BLOCKS + ")" + OBJECT))
                        .areturn().labelBinding(vanilla);
                }

                @Override public void accept(CodeBuilder b, CodeElement e) {
                    if (entityShapeRead(e)) b.invokestatic(RT, "resolveEntityShape", type("(" + BLOCKS + ")" + VOXEL));
                    else b.with(e);
                }
            });
            if (alreadyPatched()) return;
            List<Instruction> ctor = instructions(init);
            require(ctor.stream().filter(e -> call(e, Opcode.INVOKESTATIC, CLS_SHAPES, "create", create)).count() == 1
                && ctor.stream().filter(e -> e.opcode() == Opcode.RETURN).count() == 1, "BlockCollisions constructor");
            List<Instruction> code = instructions(next);
            require(code.stream().filter(this::entityShapeRead).count() == 1
                && code.stream().filter(e -> call(e, Opcode.INVOKEVIRTUAL, CLS_BLOCK_COLLISIONS,
                    "endOfData", "()" + OBJECT)).count() == 1, "computeNext");
        }

        @Override public void accept(ClassBuilder cb, ClassElement e) {
            if (e instanceof Interfaces && bridge != null) return;
            if (e instanceof MethodModel m && edits.containsKey(m)) {
                cb.transformMethod(m, MethodTransform.transformingCode(edits.get(m)));
            } else if (e instanceof FieldModel f && f.fieldName().equalsString("entityShape")
                       && owner.equals(ClassDesc.ofInternalName(CLS_BLOCK_COLLISIONS))) {
                cb.transformField(f, (fb, fe) -> {
                    if (fe instanceof AccessFlags flags) fb.withFlags(flags.flagsMask() & ~ClassFile.ACC_FINAL);
                    else fb.with(fe);
                });
            } else cb.with(e);
        }

        @Override public void atEnd(ClassBuilder cb) {
            if (bridge == null) return;
            List<ClassDesc> interfaces = new ArrayList<>();
            model.interfaces().forEach(i -> interfaces.add(i.asSymbol()));
            interfaces.add(bridge);
            cb.withInterfaceSymbols(interfaces);
            for (Slot slot : slots) slot.emit(cb, owner);
            if (owner.equals(ClassDesc.ofInternalName(CLS_BLOCK_COLLISIONS))) {
                cb.withMethodBody("marrow$endOfData", type("()" + OBJECT), BRIDGE_FLAGS,
                    b -> b.aload(0).invokevirtual(owner, "endOfData", type("()" + OBJECT)).areturn());
            } else if (owner.equals(ClassDesc.ofInternalName(CLS_VOXEL_SHAPE))) {
                cb.withMethodBody("marrow$get", type("(" + OBJECT + "I)D"), BRIDGE_FLAGS,
                    b -> b.aload(0).aload(1).checkcast(ClassDesc.ofDescriptor(AXIS)).iload(2)
                        .invokevirtual(owner, "get", type("(" + AXIS + "I)D")).dreturn());
            }
        }
    }
}
