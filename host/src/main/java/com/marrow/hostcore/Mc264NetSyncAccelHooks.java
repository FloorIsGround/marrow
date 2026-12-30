package com.marrow.hostcore;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.Interfaces;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.ConstantDynamicEntry;
import java.lang.classfile.constantpool.ConstantValueEntry;
import java.lang.classfile.constantpool.DynamicConstantPoolEntry;
import java.lang.classfile.constantpool.LoadableConstantEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.DiscontinuedInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Optional 26.4.1 server synchronization hooks, shared by both launch modes. */
public final class Mc264NetSyncAccelHooks {
    public static final String RUNTIME = "com/marrow/mc264/NetSyncAccelRuntime";
    public static final String CLS_PLAYER_CHUNK_SENDER = "net/minecraft/server/network/PlayerChunkSender";
    public static final String CLS_CHUNK_TRACKING_VIEW = "net/minecraft/server/level/ChunkTrackingView";

    public interface PlayerChunkSenderBridge {
        Object marrow$pendingChunks();
        boolean marrow$memoryConnection();
        float marrow$batchQuota();
    }

    public interface ChunkMapTrackingBridge {
        int marrow$getPlayerViewDistance(Object player);
        void marrow$applyChunkTrackingView(Object player, Object view);
        Object marrow$level();
    }

    private static final String PLAYER = "Lnet/minecraft/server/level/ServerPlayer;";
    private static final String DISTANCE = "(" + PLAYER + ")I";
    private static final String APPLY = "(" + PLAYER + "L" + CLS_CHUNK_TRACKING_VIEW + ";)V";
    public static final String CLS_CHUNK_MAP = "net/minecraft/server/level/ChunkMap";
    private static final String POS = "net/minecraft/world/level/ChunkPos";
    private static final String LONG_SET = "it/unimi/dsi/fastutil/longs/LongSet";
    private static final String CONSUMER = "Ljava/util/function/Consumer;";
    private static final String COLLECT = "(L" + CLS_CHUNK_MAP + ";L" + POS + ";)Ljava/util/List;";
    private static final String DIFFERENCE =
        "(L" + CLS_CHUNK_TRACKING_VIEW + ";L" + CLS_CHUNK_TRACKING_VIEW + ";" + CONSUMER + CONSUMER + ")V";
    private static final int BRIDGE_FLAGS = ClassFile.ACC_PUBLIC | ClassFile.ACC_SYNTHETIC;

    private record Target(String name, String descriptor, int flags, String digest, ClassDesc bridge,
                          Map<String, String> fields) {}

    // SHA-256 over the symbolic instruction and exception streams in Minecraft 26.4.1.
    private static final String ACK = "onChunkBatchReceivedByClient";
    private static final String ACK_DIGEST = "b7bfde4e26158515af4df4b779944402675301340d62f8b1b359c93807fc62ce";
    private static final Map<String, Target> TARGETS = Map.of(
        CLS_CHUNK_MAP, new Target("updateChunkTracking", "(" + PLAYER + ")V", ClassFile.ACC_PRIVATE,
            "2cd2ca255fb341f274ef41e19fe5bb8fa26001f84af543aa8e935ce3cfef5858",
            ChunkMapTrackingBridge.class.describeConstable().orElseThrow(),
            Map.of("level", "Lnet/minecraft/server/level/ServerLevel;")),
        CLS_PLAYER_CHUNK_SENDER, new Target("collectChunksToSend", COLLECT, ClassFile.ACC_PRIVATE,
            "9620770a904a8e10d7e160215e959dad6754b04865b79d8be2b7a81f6ddbd608",
            PlayerChunkSenderBridge.class.describeConstable().orElseThrow(),
            Map.of("pendingChunks", "L" + LONG_SET + ";", "memoryConnection", "Z", "batchQuota", "F")),
        CLS_CHUNK_TRACKING_VIEW, new Target("difference", DIFFERENCE, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
            "8d94b6dde992553dddeadd72961b5ede2f1158cdc295c674e43af4539b50b1ab",
            null, Map.of())
    );

    private Mc264NetSyncAccelHooks() {}

    public static Set<String> targetClasses(boolean dedicatedServer) {
        return TARGETS.keySet();
    }

    public static boolean isTargetClass(String name, boolean dedicatedServer) {
        return name != null && TARGETS.containsKey(name);
    }

    /** Reject changed layouts or code and partial or repeated installs. */
    public static byte[] patchClass(String name, byte[] bytes, boolean dedicatedServer,
                                    ClassHierarchyResolver resolver) {
        if (bytes == null || !isTargetClass(name, dedicatedServer)) return null;
        Target target = TARGETS.get(name);
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            resolver == null ? ClassFileHooker.offlineResolver(null) : resolver));
        ClassModel model = cf.parse(bytes);
        if (!model.thisClass().asInternalName().equals(name)
            || ((model.flags().flagsMask() & ClassFile.ACC_INTERFACE) != 0) != name.equals(CLS_CHUNK_TRACKING_VIEW)
            || model.interfaces().stream().anyMatch(i -> i.asSymbol().equals(target.bridge))) return null;
        for (var field : target.fields.entrySet()) {
            if (model.fields().stream().noneMatch(f -> f.fieldName().equalsString(field.getKey())
                && f.fieldType().equalsString(field.getValue())
                && (f.flags().flagsMask() & ClassFile.ACC_STATIC) == 0)) {
                return null;
            }
        }
        boolean map = name.equals(CLS_CHUNK_MAP);
        boolean sender = name.equals(CLS_PLAYER_CHUNK_SENDER);
        boolean distance = false, apply = false;
        MethodModel ack = null;
        MethodModel method = null;
        for (MethodModel m : model.methods()) {
            String n = m.methodName().stringValue();
            if (map) {
                if (n.equals("marrow$getPlayerViewDistance") || n.equals("marrow$applyChunkTrackingView")) return null;
                if (m.flags().flagsMask() == ClassFile.ACC_PRIVATE) {
                    distance |= n.equals("getPlayerViewDistance") && m.methodType().equalsString(DISTANCE);
                    apply |= n.equals("applyChunkTrackingView") && m.methodType().equalsString(APPLY);
                }
            }
            if (n.startsWith("marrow$") && target.fields.containsKey(n.substring("marrow$".length()))) return null;
            if (sender && n.equals(ACK) && m.methodType().equalsString("(F)V")) {
                if (ack != null || m.flags().flagsMask() != ClassFile.ACC_PUBLIC || !matches(m, ACK_DIGEST)) return null;
                ack = m;
            }
            if (n.equals(target.name) && m.methodType().equalsString(target.descriptor)) {
                if (method != null || m.flags().flagsMask() != target.flags || !matches(m, target.digest)) return null;
                method = m;
            }
        }
        if (method == null || (sender && ack == null) || (map && !(distance && apply))) return null;
        MethodModel matched = method, acknowledgement = ack;
        return cf.transformClass(model, new ClassTransform() {
            @Override public void accept(ClassBuilder cb, ClassElement element) {
                if (element == matched) {
                    cb.transformMethod(matched, MethodTransform.transformingCode(new Head(name)));
                } else if (element == acknowledgement) {
                    cb.transformMethod(acknowledgement, MethodTransform.transformingCode(
                        Mc264NetSyncAccelHooks::replaceLocalLimit));
                } else if (!(element instanceof Interfaces) || target.bridge == null) {
                    cb.with(element);
                }
            }

            @Override public void atEnd(ClassBuilder cb) {
                if (target.bridge == null) return;
                var interfaces = new ArrayList<ClassDesc>();
                model.interfaces().forEach(i -> interfaces.add(i.asSymbol()));
                interfaces.add(target.bridge);
                cb.withInterfaceSymbols(interfaces);
                ClassDesc owner = model.thisClass().asSymbol();
                if (map) {
                    ClassDesc player = ClassDesc.ofDescriptor(PLAYER);
                    cb.withMethodBody("marrow$getPlayerViewDistance", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)I"),
                        BRIDGE_FLAGS, code -> code.aload(0).aload(1).checkcast(player)
                            .invokevirtual(owner, "getPlayerViewDistance", MethodTypeDesc.ofDescriptor(DISTANCE)).ireturn());
                    cb.withMethodBody("marrow$applyChunkTrackingView",
                        MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;Ljava/lang/Object;)V"), BRIDGE_FLAGS,
                        code -> code.aload(0).aload(1).checkcast(player).aload(2)
                            .checkcast(ClassDesc.ofInternalName(CLS_CHUNK_TRACKING_VIEW))
                            .invokevirtual(owner, "applyChunkTrackingView", MethodTypeDesc.ofDescriptor(APPLY)).return_());
                }
                target.fields.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                    String field = entry.getKey();
                    ClassDesc type = ClassDesc.ofDescriptor(entry.getValue());
                    ClassDesc result = type.isPrimitive() ? type : ConstantDescs.CD_Object;
                    cb.withMethodBody("marrow$" + field, MethodTypeDesc.of(result), BRIDGE_FLAGS,
                        code -> code.aload(0).getfield(owner, field, type)
                            .return_(java.lang.classfile.TypeKind.from(result)));
                });
            }
        });
    }

    // The verified acknowledgement contains one 64.0f literal, the upper operand of Math.clamp.
    private static void replaceLocalLimit(CodeBuilder code, CodeElement element) {
        if (element instanceof ConstantInstruction c && Float.valueOf(64.0f).equals(c.constantValue())) {
            code.aload(0).getfield(ClassDesc.ofInternalName(CLS_PLAYER_CHUNK_SENDER), "memoryConnection",
                ConstantDescs.CD_boolean).ifThenElse(
                    local -> local.invokestatic(ClassDesc.of("com.marrow.mc264.NetSyncAccelState"),
                        "localMaxChunksPerTick", MethodTypeDesc.of(ConstantDescs.CD_float)),
                    remote -> remote.with(element));
        } else {
            code.with(element);
        }
    }

    private static boolean matches(MethodModel method, String digest) {
        return method.code().map(code -> digest.equals(fingerprint(code))).orElse(false);
    }

    // Length-prefixed strings and fixed-width integers keep operand boundaries unambiguous.
    // Assign indices to instructions only. Debug information and pool numbering are irrelevant.
    private static String fingerprint(CodeModel code) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), hash));
            Map<Label, Integer> indices = new HashMap<>();
            List<Instruction> instructions = new ArrayList<>();
            for (CodeElement e : code) {
                if (e instanceof LabelTarget label) indices.put(label.label(), instructions.size());
                if (e instanceof Instruction i) instructions.add(i);
            }
            out.writeInt(instructions.size());
            for (Instruction i : instructions) {
                // A pool rebuild can move a constant across the one-byte index boundary.
                out.writeUTF((i.opcode() == Opcode.LDC ? Opcode.LDC_W : i.opcode()).name());
                switch (i) {
                    case LoadInstruction load -> out.writeInt(load.slot());
                    case StoreInstruction store -> out.writeInt(store.slot());
                    case IncrementInstruction inc -> {
                        out.writeInt(inc.slot());
                        out.writeInt(inc.constant());
                    }
                    case ConstantInstruction.ArgumentConstantInstruction c -> out.writeInt(c.constantValue());
                    case ConstantInstruction.LoadConstantInstruction c -> constant(out, c.constantEntry());
                    case FieldInstruction field -> member(out, field.field());
                    case InvokeInstruction call -> {
                        member(out, call.method());
                        out.writeBoolean(call.isInterface());
                    }
                    case InvokeDynamicInstruction call -> dynamic(out, call.invokedynamic());
                    case TypeCheckInstruction check -> out.writeUTF(check.type().asSymbol().descriptorString());
                    case NewObjectInstruction obj -> out.writeUTF(obj.className().asSymbol().descriptorString());
                    case NewPrimitiveArrayInstruction array ->
                        out.writeUTF(array.typeKind().upperBound().arrayType().descriptorString());
                    case NewReferenceArrayInstruction array ->
                        out.writeUTF(array.componentType().asSymbol().arrayType().descriptorString());
                    case NewMultiArrayInstruction array -> {
                        out.writeUTF(array.arrayType().asSymbol().descriptorString());
                        out.writeInt(array.dimensions());
                    }
                    case BranchInstruction branch -> out.writeInt(indices.get(branch.target()));
                    case TableSwitchInstruction table -> {
                        out.writeInt(table.lowValue());
                        out.writeInt(table.highValue());
                        targets(out, indices, table.defaultTarget(), table.cases());
                    }
                    case LookupSwitchInstruction lookup -> targets(out, indices, lookup.defaultTarget(), lookup.cases());
                    case DiscontinuedInstruction.JsrInstruction jsr -> out.writeInt(indices.get(jsr.target()));
                    case DiscontinuedInstruction.RetInstruction ret -> out.writeInt(ret.slot());
                    default -> { } // Intrinsic constants and other operand-free opcodes.
                }
            }
            out.writeInt(code.exceptionHandlers().size());
            for (var handler : code.exceptionHandlers()) {
                out.writeInt(indices.get(handler.tryStart()));
                out.writeInt(indices.get(handler.tryEnd()));
                out.writeInt(indices.get(handler.handler()));
                out.writeUTF(handler.catchType().map(ClassEntry::asInternalName).orElse(""));
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void targets(DataOutputStream out, Map<Label, Integer> indices, Label fallback,
                                List<SwitchCase> cases) throws IOException {
        out.writeInt(indices.get(fallback));
        out.writeInt(cases.size());
        for (SwitchCase c : cases) {
            out.writeInt(c.caseValue());
            out.writeInt(indices.get(c.target()));
        }
    }

    private static void member(DataOutputStream out, MemberRefEntry ref) throws IOException {
        out.writeInt(ref.tag());
        out.writeUTF(ref.owner().asInternalName());
        out.writeUTF(ref.name().stringValue());
        out.writeUTF(ref.type().stringValue());
    }

    private static void dynamic(DataOutputStream out, DynamicConstantPoolEntry entry) throws IOException {
        out.writeUTF(entry.name().stringValue());
        out.writeUTF(entry.type().stringValue());
        var bootstrap = entry.bootstrap();
        constant(out, bootstrap.bootstrapMethod());
        out.writeInt(bootstrap.arguments().size());
        for (var arg : bootstrap.arguments()) constant(out, arg);
    }

    // Read the symbolic bootstrap data only. Never resolve a constant or run its bootstrap.
    private static void constant(DataOutputStream out, LoadableConstantEntry entry) throws IOException {
        out.writeInt(entry.tag());
        switch (entry) {
            case MethodHandleEntry handle -> {
                out.writeInt(handle.kind());
                member(out, handle.reference());
            }
            case MethodTypeEntry type -> out.writeUTF(type.descriptor().stringValue());
            case ClassEntry type -> out.writeUTF(type.asSymbol().descriptorString());
            case ConstantDynamicEntry dynamic -> dynamic(out, dynamic);
            case ConstantValueEntry value -> {
                switch (value.constantValue()) {
                    case Float f -> out.writeInt(Float.floatToRawIntBits(f));
                    case Double d -> out.writeLong(Double.doubleToRawLongBits(d));
                    default -> out.writeUTF(value.constantValue().toString());
                }
            }
        }
    }

    private record Head(String owner) implements CodeTransform {
        @Override public void accept(CodeBuilder code, CodeElement element) {
            code.with(element);
        }

        @Override public void atStart(CodeBuilder code) {
            Label vanilla = code.newLabel();
            ClassDesc runtime = ClassDesc.ofInternalName(RUNTIME);
            code.aload(0).aload(1);
            switch (owner) {
                case CLS_CHUNK_MAP -> code.invokestatic(runtime, "onUpdateChunkTracking",
                    MethodTypeDesc.ofDescriptor("(L" + owner + ";" + PLAYER + ")Z"))
                    .ifeq(vanilla).return_().labelBinding(vanilla);
                case CLS_PLAYER_CHUNK_SENDER -> code.aload(2).invokestatic(runtime, "onCollectChunksToSend",
                    MethodTypeDesc.ofDescriptor("(L" + owner + ";" + COLLECT.substring(1)))
                    .dup().ifnull(vanilla).areturn().labelBinding(vanilla).pop();
                case CLS_CHUNK_TRACKING_VIEW -> code.aload(2).aload(3).invokestatic(runtime,
                    "onTrackingViewDifference", MethodTypeDesc.ofDescriptor(DIFFERENCE.replace(")V", ")Z")))
                    .ifeq(vanilla).return_().labelBinding(vanilla);
                default -> throw new AssertionError(owner);
            }
        }
    }
}
