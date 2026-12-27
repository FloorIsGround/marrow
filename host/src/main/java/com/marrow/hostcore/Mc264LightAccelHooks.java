package com.marrow.hostcore;

import com.marrow.hostcore.ClassFileHooker.Arg;
import com.marrow.hostcore.ClassFileHooker.Hook;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Interfaces;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Declarative JDK 25 {@link ClassFileHooker} hook table for Minecraft {@code 26.4.1}
 * lighting tick acceleration.
 *
 * <p>Kept strictly separate from {@link Mc264Hooks} and references zero Minecraft or LWJGL
 * types so {@link HostCoreAgent} can eagerly initialize it before registering its transformer.
 * Targets both client (integrated server) and dedicated server sides. All runtime hooks are
 * disabled by default on bare Marrow until {@code LightAccelState.lightAccel} is enabled.
 */
public final class Mc264LightAccelHooks {

    public static final String STATE = "com/marrow/mc264/LightAccelState";
    public static final String RUNTIME = "com/marrow/mc264/LightAccelRuntime";

    public static final String CLS_CHUNK_SKY_LIGHT_SOURCES =
        "net/minecraft/world/level/lighting/ChunkSkyLightSources";
    public static final String CLS_THREADED_LIGHT_ENGINE =
        "net/minecraft/server/level/ThreadedLevelLightEngine";

    /**
     * Synthetic state slot injected onto patched lighting classes so {@code LightAccelRuntime}
     * attaches per-instance state without global map lookups or reflection.
     */
    public interface LightStateHolder {
        Object marrow$getLightState();

        void marrow$setLightState(Object state);
    }

    private static final String FIELD_LIGHT_STATE = "marrow$lightState";
    private static final ClassDesc CD_RUNTIME = ClassDesc.ofInternalName(RUNTIME);
    private static final ClassDesc CD_STATE_HOLDER =
        ClassDesc.ofInternalName("com/marrow/hostcore/Mc264LightAccelHooks$LightStateHolder");

    private static final String D_BLOCK_GETTER = "Lnet/minecraft/world/level/BlockGetter;";
    private static final String D_BLOCK_POS = "Lnet/minecraft/core/BlockPos;";
    private static final String D_BLOCK_STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
    private static final String D_CHUNK_POS = "Lnet/minecraft/world/level/ChunkPos;";
    private static final String D_SECTION_POS = "Lnet/minecraft/core/SectionPos;";
    private static final String D_CHUNK_ACCESS = "Lnet/minecraft/world/level/chunk/ChunkAccess;";
    private static final String D_LIGHT_LAYER = "Lnet/minecraft/world/level/LightLayer;";
    private static final String D_DATA_LAYER = "Lnet/minecraft/world/level/chunk/DataLayer;";
    private static final String D_SKY_SOURCES = "L" + CLS_CHUNK_SKY_LIGHT_SOURCES + ";";
    private static final String D_TLLE = "L" + CLS_THREADED_LIGHT_ENGINE + ";";

    private static final String DESC_FIND_LOWEST_BELOW =
        "(" + D_BLOCK_GETTER + D_BLOCK_POS + D_BLOCK_STATE + ")I";

    private static final Map<String, List<Hook>> HOOKS = Map.of(
        CLS_THREADED_LIGHT_ENGINE, List.of(
            Hook.headVeto("checkBlock", "(" + D_BLOCK_POS + ")V",
                RUNTIME, "onThreadedCheckBlock", "(" + D_TLLE + D_BLOCK_POS + ")Z",
                Arg.THIS, Arg.aload(1)),
            Hook.headVeto("tryScheduleUpdate", "()V",
                RUNTIME, "onThreadedTryScheduleUpdate", "(" + D_TLLE + ")Z",
                Arg.THIS),
            Hook.headVeto("runUpdate", "()V",
                RUNTIME, "onThreadedRunUpdate", "(" + D_TLLE + ")Z",
                Arg.THIS),
            Hook.head("updateChunkStatus", "(" + D_CHUNK_POS + ")V",
                RUNTIME, "onThreadedChunkBarrier", "(" + D_TLLE + D_CHUNK_POS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("updateSectionStatus", "(" + D_SECTION_POS + "Z)V",
                RUNTIME, "onThreadedSectionBarrier", "(" + D_TLLE + D_SECTION_POS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("propagateLightSources", "(" + D_CHUNK_POS + ")V",
                RUNTIME, "onThreadedChunkBarrier", "(" + D_TLLE + D_CHUNK_POS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("setLightEnabled", "(" + D_CHUNK_POS + "Z)V",
                RUNTIME, "onThreadedChunkBarrier", "(" + D_TLLE + D_CHUNK_POS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("queueSectionData", "(" + D_LIGHT_LAYER + D_SECTION_POS + D_DATA_LAYER + ")V",
                RUNTIME, "onThreadedSectionBarrier", "(" + D_TLLE + D_SECTION_POS + ")V",
                Arg.THIS, Arg.aload(2)),
            Hook.head("retainData", "(" + D_CHUNK_POS + "Z)V",
                RUNTIME, "onThreadedChunkBarrier", "(" + D_TLLE + D_CHUNK_POS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("initializeLight", "(" + D_CHUNK_ACCESS + "Z)Ljava/util/concurrent/CompletableFuture;",
                RUNTIME, "onThreadedChunkAccessBarrier", "(" + D_TLLE + D_CHUNK_ACCESS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("lightChunk", "(" + D_CHUNK_ACCESS + "Z)Ljava/util/concurrent/CompletableFuture;",
                RUNTIME, "onThreadedChunkAccessBarrier", "(" + D_TLLE + D_CHUNK_ACCESS + ")V",
                Arg.THIS, Arg.aload(1)),
            Hook.head("waitForPendingTasks", "(II)Ljava/util/concurrent/CompletableFuture;",
                RUNTIME, "onThreadedCoordsBarrier", "(" + D_TLLE + "II)V",
                Arg.THIS, Arg.iload(1), Arg.iload(2))
        )
    );

    private static final Set<String> ALL_TARGETS = Set.of(
        CLS_CHUNK_SKY_LIGHT_SOURCES,
        CLS_THREADED_LIGHT_ENGINE
    );

    private Mc264LightAccelHooks() {}

    /** Returns the immutable set of internal class names targeted on both client and dedicated server. */
    public static Set<String> targetClasses(boolean dedicatedServer) {
        return ALL_TARGETS;
    }

    /** Returns {@code true} when {@code internalName} is patched by this hook set. */
    public static boolean isTargetClass(String internalName, boolean dedicatedServer) {
        return internalName != null && ALL_TARGETS.contains(internalName);
    }

    /** Returns the declarative {@link Hook} entries for {@code internalName}. */
    public static List<Hook> hooksFor(String internalName, boolean dedicatedServer) {
        if (internalName == null) {
            return List.of();
        }
        return HOOKS.getOrDefault(internalName, List.of());
    }

    /**
     * Patches a single Minecraft {@code 26.4.1} lighting classfile.
     *
     * @return patched classfile bytes, or {@code null} when {@code internalName} is not targeted
     *         or {@code classBytes} is {@code null}
     * @throws IllegalStateException if a required target method or bytecode anchor is missing
     */
    public static byte[] patchClass(
        String internalName,
        byte[] classBytes,
        boolean dedicatedServer,
        ClassHierarchyResolver resolver
    ) {
        if (internalName == null || classBytes == null || !ALL_TARGETS.contains(internalName)) {
            return null;
        }
        ClassHierarchyResolver eff = resolver != null ? resolver : ClassFileHooker.offlineResolver(null);
        return switch (internalName) {
            case CLS_CHUNK_SKY_LIGHT_SOURCES -> patchChunkSkyLightSources(classBytes, eff);
            case CLS_THREADED_LIGHT_ENGINE -> patchThreadedLightEngine(classBytes, eff);
            default -> null;
        };
    }

    private static void require(boolean cond, String cls, String detail) {
        if (!cond) {
            throw new IllegalStateException("Mc264LightAccelHooks: missing anchor in " + cls + ": " + detail);
        }
    }

    private static boolean hasInterface(ClassModel model, String internalName) {
        for (ClassEntry ce : model.interfaces()) {
            if (internalName.equals(ce.asInternalName())) {
                return true;
            }
        }
        return false;
    }

    private static void emitInterfacesWith(ClassBuilder cb, Interfaces existing, ClassDesc extra) {
        List<ClassDesc> list = new ArrayList<>(existing.interfaces().size() + 1);
        for (ClassEntry ce : existing.interfaces()) {
            list.add(ce.asSymbol());
        }
        if (!list.contains(extra)) {
            list.add(extra);
        }
        cb.withInterfaceSymbols(list);
    }

    private static void emitStateHolderMembers(ClassBuilder cb, ClassDesc self) {
        cb.withField(FIELD_LIGHT_STATE, ConstantDescs.CD_Object, ClassFile.ACC_PRIVATE);
        cb.withMethodBody(
            "marrow$getLightState",
            MethodTypeDesc.of(ConstantDescs.CD_Object),
            ClassFile.ACC_PUBLIC,
            code -> {
                code.aload(0);
                code.getfield(self, FIELD_LIGHT_STATE, ConstantDescs.CD_Object);
                code.areturn();
            }
        );
        cb.withMethodBody(
            "marrow$setLightState",
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object),
            ClassFile.ACC_PUBLIC,
            code -> {
                code.aload(0);
                code.aload(1);
                code.putfield(self, FIELD_LIGHT_STATE, ConstantDescs.CD_Object);
                code.return_();
            }
        );
    }

    private static byte[] addStateHolder(byte[] classBytes, String internalName, ClassHierarchyResolver resolver) {
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        ClassModel model = cf.parse(classBytes);
        if (hasInterface(model, CD_STATE_HOLDER.descriptorString().substring(1, CD_STATE_HOLDER.descriptorString().length() - 1))) {
            return classBytes;
        }
        ClassDesc self = ClassDesc.ofInternalName(internalName);
        boolean[] sawIfaces = { false };
        return cf.transformClass(model, new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                if (ce instanceof Interfaces inf) {
                    sawIfaces[0] = true;
                    emitInterfacesWith(cb, inf, CD_STATE_HOLDER);
                    return;
                }
                cb.with(ce);
            }

            @Override
            public void atEnd(ClassBuilder cb) {
                if (!sawIfaces[0]) {
                    cb.withInterfaceSymbols(CD_STATE_HOLDER);
                }
                emitStateHolderMembers(cb, self);
            }
        });
    }

    private static byte[] patchChunkSkyLightSources(byte[] classBytes, ClassHierarchyResolver resolver) {
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        ClassModel model = cf.parse(classBytes);
        MethodTypeDesc hookDesc = MethodTypeDesc.ofDescriptor(
            "(" + D_SKY_SOURCES + D_BLOCK_GETTER + D_BLOCK_POS + D_BLOCK_STATE + ")I"
        );
        boolean[] matched = { false };
        byte[] out = cf.transformClass(model, ClassTransform.transformingMethods(
            mm -> "findLowestSourceBelow".equals(mm.methodName().stringValue())
                && DESC_FIND_LOWEST_BELOW.equals(mm.methodType().stringValue()),
            MethodTransform.transformingCode(new CodeTransform() {
                @Override
                public void atStart(CodeBuilder code) {
                    matched[0] = true;
                    code.aload(0);
                    code.aload(1);
                    code.aload(2);
                    code.aload(3);
                    code.invokestatic(CD_RUNTIME, "findLowestSourceBelow", hookDesc);
                    code.dup();
                    code.loadConstant(Integer.MIN_VALUE);
                    Label fallthrough = code.newLabel();
                    code.if_icmpeq(fallthrough);
                    code.ireturn();
                    code.labelBinding(fallthrough);
                    code.pop();
                }

                @Override
                public void accept(CodeBuilder code, CodeElement el) {
                    code.with(el);
                }
            })
        ));
        require(matched[0], CLS_CHUNK_SKY_LIGHT_SOURCES, "findLowestSourceBelow" + DESC_FIND_LOWEST_BELOW);
        return out;
    }

    private static byte[] patchThreadedLightEngine(byte[] classBytes, ClassHierarchyResolver resolver) {
        byte[] hooked = ClassFileHooker.apply(classBytes, HOOKS.get(CLS_THREADED_LIGHT_ENGINE), List.of(), resolver);
        return addStateHolder(hooked, CLS_THREADED_LIGHT_ENGINE, resolver);
    }
}
