package com.marrow.hostcore;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.Set;

/** Client cache removal marks every section empty. Only the number of sections is needed. */
final class Mc264ColdClientHooks {
    static final Set<String> TARGETS = Mc264WorldgenAccelHooks.coldTargets(false);

    private Mc264ColdClientHooks() {}

    static String storageClass() {
        return Mc264Hooks.CLS_CLIENT_CHUNK_CACHE + "$Storage";
    }

    static byte[] patchStorage(byte[] bytes, ClassHierarchyResolver resolver) {
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        var model = cf.parse(bytes);
        var method = model.methods().stream()
            .filter(m -> m.methodName().equalsString("onChunkRemoved")
                && m.methodType().equalsString("(Lnet/minecraft/world/level/chunk/LevelChunk;)V"))
            .findFirst().orElseThrow();
        var instructions = method.code().orElseThrow().elementStream()
            .filter(Instruction.class::isInstance).map(Instruction.class::cast).toList();
        int reads = 0;
        int lengths = 0;
        int arraySlot = -1;
        for (Instruction insn : instructions) {
            if (insn instanceof InvokeInstruction inv
                    && Mc264WorldgenAccelHooks.CLS_LEVEL_CHUNK.equals(inv.owner().asInternalName())) {
                if (inv.name().equalsString("getSectionsCount")) return null;
                if (inv.name().equalsString("getSections")) {
                    reads++;
                    if (instructions.get(instructions.indexOf(insn) + 1) instanceof StoreInstruction store) {
                        arraySlot = store.slot();
                    }
                }
            }
            if (insn.opcode() == Opcode.ARRAYLENGTH) lengths++;
        }
        if (reads != 1 || lengths != 1 || arraySlot < 2) throw new IllegalStateException("Unexpected client removal loop");
        int slot = arraySlot;
        if (instructions.stream().filter(i -> i instanceof LoadInstruction l && l.slot() == slot).count() != 1
                || instructions.stream().filter(i -> i instanceof StoreInstruction st && st.slot() == slot).count() != 1) {
            throw new IllegalStateException("Unexpected client section local");
        }
        return cf.transformClass(model, ClassTransform.transformingMethods(m -> m == method,
            MethodTransform.transformingCode((code, el) -> {
                if (el instanceof InvokeInstruction inv && inv.name().equalsString("getSections")
                        && Mc264WorldgenAccelHooks.CLS_LEVEL_CHUNK.equals(inv.owner().asInternalName())) {
                    code.pop();
                } else if (el instanceof StoreInstruction st && st.slot() == slot
                        || el instanceof LoadInstruction ld && ld.slot() == slot
                        || el instanceof java.lang.classfile.instruction.LocalVariable var && var.slot() == slot) {
                    return;
                } else if (el instanceof Instruction insn && insn.opcode() == Opcode.ARRAYLENGTH) {
                    code.aload(1).invokevirtual(ClassDesc.ofInternalName(Mc264WorldgenAccelHooks.CLS_LEVEL_CHUNK),
                        "getSectionsCount", MethodTypeDesc.ofDescriptor("()I"));
                } else {
                    code.with(el);
                }
            })));
    }
}
