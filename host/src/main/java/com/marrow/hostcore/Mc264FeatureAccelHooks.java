package com.marrow.hostcore;

import static java.lang.classfile.ClassFile.*;
import static java.lang.constant.ConstantDescs.*;

import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.util.*;

/** Offline transforms for single-threaded feature placement. All game types are symbolic. */
public final class Mc264FeatureAccelHooks {
    private Mc264FeatureAccelHooks() {}

    public interface RegionCacheBridge {
        Object marrow$getRegionCache();

        void marrow$setRegionCache(Object value);

        int marrow$writeRadius();
    }

    public interface FeaturePaletteBridge {
        Object marrow$featureData();
    }

    public interface FeaturePaletteDataBridge {
        Object marrow$featureStorage();

        Object marrow$featurePalette();
    }

    private static final String PREFIX = "com/marrow/hostcore/Mc264FeatureAccelHooks$";
    private static final String RUNTIME = "com/marrow/mc264/FeatureAccelRuntime";
    private static final ClassDesc RUNTIME_CLASS = d(RUNTIME),
            ORE = d(RUNTIME + "$Ore"),
            STATE = d("com/marrow/mc264/FeatureAccelState");
    private static final String LEVEL = "net/minecraft/world/level/",
            CHUNK = LEVEL + "chunk/",
            SERVER = "net/minecraft/server/level/",
            GEN = LEVEL + "levelgen/";

    private static final Map<String, String> TARGETS =
            Map.of(
                    SERVER + "WorldGenRegion",
                    "getBlockState|getFluidState",
                    LEVEL + "LevelReader",
                    "getBiome",
                    GEN + "feature/OreFeature",
                    "doPlace",
                    CHUNK + "PalettedContainer",
                    "-",
                    CHUNK + "PalettedContainer$Data",
                    "-",
                    CHUNK + "ChunkGenerator",
                    "applyBiomeDecoration",
                    GEN + "placement/FeaturePlacer",
                    "place|<init>");

    public static Set<String> targetClasses(boolean dedicatedServer) {
        return TARGETS.keySet();
    }

    private static ClassDesc d(String s) {
        return ClassDesc.ofInternalName(s);
    }

    private static MethodTypeDesc mt(String s) {
        return MethodTypeDesc.ofDescriptor(s);
    }

    private static void getter(
            ClassBuilder b, ClassDesc owner, String field, ClassDesc type, String name) {
        b.withMethodBody(
                name,
                MethodTypeDesc.of(CD_Object),
                ACC_PUBLIC | ACC_SYNTHETIC,
                x -> x.aload(0).getfield(owner, field, type).areturn());
    }

    public static byte[] patchClass(
            String n, byte[] bytes, boolean dedicatedServer, ClassHierarchyResolver resolver) {
        if (n == null || bytes == null || !TARGETS.containsKey(n)) return null;
        var cf =
                ClassFile.of(
                        ClassHierarchyResolverOption.of(
                                resolver == null
                                        ? ClassFileHooker.offlineResolver(null)
                                        : resolver));
        var model = cf.parse(bytes);
        var owner = d(n);
        String bridge =
                switch (n) {
                    case SERVER + "WorldGenRegion" -> PREFIX + "RegionCacheBridge";
                    case CHUNK + "PalettedContainer" -> PREFIX + "FeaturePaletteBridge";
                    case CHUNK + "PalettedContainer$Data" -> PREFIX + "FeaturePaletteDataBridge";
                    default -> null;
                };
        if (bridge != null
                && model.interfaces().stream().anyMatch(i -> i.asInternalName().equals(bridge)))
            return null;
        if (model.fields().stream().anyMatch(f -> f.fieldName().equalsString("marrow$anchor")))
            return null;
        for (var method : model.methods())
            if (method.code().isPresent())
                for (var element : method.code().get())
                    if (element instanceof InvokeInstruction v
                            && (v.owner().asSymbol().equals(RUNTIME_CLASS)
                                    || v.owner().asSymbol().equals(ORE))) return null;
        int[] hits = {0};
        var out =
                cf.transformClass(
                        model,
                        new ClassTransform() {
                            public void accept(ClassBuilder b, ClassElement e) {
                                if (e instanceof Interfaces && bridge != null) {
                                    var list = new ArrayList<ClassDesc>();
                                    model.interfaces().forEach(i -> list.add(i.asSymbol()));
                                    list.add(d(bridge));
                                    b.withInterfaceSymbols(list);
                                    return;
                                }
                                if (!(e instanceof MethodModel m)
                                        || !m.methodName().stringValue().matches(TARGETS.get(n))) {
                                    b.with(e);
                                    return;
                                }
                                b.transformMethod(
                                        m,
                                        MethodTransform.transformingCode(
                                                new FeatureCode(owner, m, hits)));
                            }

                            public void atEnd(ClassBuilder b) {
                                addBridges(b, n, owner);
                            }
                        });
        int expected =
                n.startsWith(CHUNK + "PalettedContainer")
                        ? 0
                        : n.equals(SERVER + "WorldGenRegion") || n.equals(CHUNK + "ChunkGenerator")
                                ? 2
                                : 1;
        if (n.endsWith("/FeaturePlacer")) expected = 2;
        if (hits[0] != expected)
            throw new IllegalStateException("Unexpected feature anchors in " + n + ": " + hits[0]);
        return out;
    }

    private static void addBridges(ClassBuilder b, String n, ClassDesc owner) {
        if (n.equals(CHUNK + "PalettedContainer"))
            getter(b, owner, "data", d(n + "$Data"), "marrow$featureData");
        if (n.endsWith("PalettedContainer$Data")) {
            getter(b, owner, "palette", d(CHUNK + "Palette"), "marrow$featurePalette");
            getter(
                    b,
                    owner,
                    "storage",
                    d("net/minecraft/util/BitStorage"),
                    "marrow$featureStorage");
        }
        if (n.equals(SERVER + "WorldGenRegion")) {
            b.withField("marrow$regionCache", CD_Object, ACC_PRIVATE | ACC_SYNTHETIC);
            getter(b, owner, "marrow$regionCache", CD_Object, "marrow$getRegionCache");
            b.withMethodBody(
                    "marrow$setRegionCache",
                    mt("(Ljava/lang/Object;)V"),
                    ACC_PUBLIC | ACC_SYNTHETIC,
                    x ->
                            x.aload(0)
                                    .aload(1)
                                    .putfield(owner, "marrow$regionCache", CD_Object)
                                    .return_());
            b.withMethodBody(
                    "marrow$writeRadius",
                    mt("()I"),
                    ACC_PUBLIC | ACC_SYNTHETIC,
                    x -> x.aload(0).getfield(owner, "writeRadius", CD_int).ireturn());
        }
        if (n.endsWith("/FeaturePlacer"))
            b.withField(
                    "marrow$anchor",
                    d(GEN + "VerticalAnchor$Context"),
                    ACC_PRIVATE | ACC_SYNTHETIC);
    }

    private static final class FeatureCode implements CodeTransform {
        private final ClassDesc owner;
        private final MethodModel m;
        private final String name;
        private final int[] hits;

        FeatureCode(ClassDesc owner, MethodModel m, int[] hits) {
            this.owner = owner;
            this.m = m;
            this.name = m.methodName().stringValue();
            this.hits = hits;
        }

        String terminal;
        Label done;

        public void atStart(CodeBuilder x) {
            if (name.equals("doPlace")) {
                var vanilla = x.newLabel();
                hits[0]++;
                x.invokestatic(STATE, "isOreFastEnabled", mt("()Z"))
                        .ifeq(vanilla)
                        .aload(1)
                        .invokestatic(ORE, "eligible", mt("(Ljava/lang/Object;)Z"))
                        .ifeq(vanilla)
                        .aload(0)
                        .aload(1)
                        .aload(2)
                        .dload(3)
                        .dload(5)
                        .dload(7)
                        .dload(9)
                        .dload(11)
                        .dload(13)
                        .iload(15)
                        .iload(16)
                        .iload(17)
                        .invokestatic(
                                ORE, "vein", m.methodTypeSymbol().insertParameterTypes(0, owner))
                        .ireturn()
                        .labelBinding(vanilla);
            }
            if (name.startsWith("get")) {
                hits[0]++;
                var vanilla = x.newLabel();
                x.invokestatic(STATE, "isRegionCacheEnabled", mt("()Z")).ifeq(vanilla);
                x.aload(0);
                if (name.equals("getBiome")) x.iload(1).iload(2).iload(3);
                else x.aload(1);
                var go = x.newLabel();
                x.invokestatic(
                                RUNTIME_CLASS,
                                name,
                                m.methodTypeSymbol().insertParameterTypes(0, CD_Object))
                        .dup()
                        .ifnull(go)
                        .areturn()
                        .labelBinding(go)
                        .pop()
                        .labelBinding(vanilla);
            }
        }

        public void accept(CodeBuilder x, CodeElement a) {

            if (name.equals("<init>")) initializeAnchor(x, a);
            // Preserve vanilla streams for ablation. In 26.4.1 locals 20 and 25 hold
            // the destination IntSet and StepFeatureData.
            if (name.equals("applyBiomeDecoration") && a instanceof InvokeInstruction v) {
                if (terminal != null && v.name().equalsString(terminal)) {
                    x.with(a).labelBinding(done);
                    terminal = null;
                    hits[0]++;
                    return;
                }
                if (v.name().equalsString("stream")
                        && (v.owner().asInternalName().equals("net/minecraft/core/Registry")
                                || v.owner()
                                        .asInternalName()
                                        .equals("net/minecraft/core/HolderSet"))) {
                    var vanilla = x.newLabel();
                    done = x.newLabel();
                    x.invokestatic(STATE, "isDecoCacheEnabled", mt("()Z")).ifeq(vanilla);
                    if (v.owner().asInternalName().endsWith("/Registry")) {
                        x.invokestatic(
                                RUNTIME_CLASS,
                                "structures",
                                mt("(Lnet/minecraft/core/Registry;)Ljava/util/Map;"));
                        terminal = "collect";
                    } else {
                        x.aload(20)
                                .aload(25)
                                .aload(0)
                                .invokestatic(
                                        RUNTIME_CLASS,
                                        "merge",
                                        mt(
                                                "(Lnet/minecraft/core/HolderSet;Lit/unimi/dsi/fastutil/ints/IntSet;L"
                                                        + LEVEL
                                                        + "biome/FeatureSorter$StepFeatureData;L"
                                                        + CHUNK
                                                        + "ChunkGenerator;)V"));
                        terminal = "forEach";
                    }
                    x.goto_(done).labelBinding(vanilla);
                }
            }
            if (name.equals("place")) {
                var pc = d(GEN + "placement/PlacementContext");
                var anchor = d(GEN + "VerticalAnchor$Context");
                if (a instanceof NewObjectInstruction v && v.className().asSymbol().equals(pc)) {
                    var vanilla = x.newLabel();
                    done = x.newLabel();
                    x.invokestatic(STATE, "isDecoCacheEnabled", mt("()Z"))
                            .ifeq(vanilla)
                            .aload(0)
                            .getfield(owner, "marrow$anchor", anchor)
                            .ifnull(vanilla)
                            .new_(pc)
                            .dup()
                            .aload(0)
                            .getfield(owner, "marrow$anchor", anchor)
                            .aload(0)
                            .getfield(owner, "level", d(LEVEL + "WorldGenLevel"))
                            .aload(0)
                            .getfield(owner, "generator", d(CHUNK + "ChunkGenerator"))
                            .aload(5)
                            .invokespecial(
                                    pc,
                                    "<init>",
                                    mt(
                                            "(L"
                                                    + GEN
                                                    + "VerticalAnchor$Context;L"
                                                    + LEVEL
                                                    + "WorldGenLevel;L"
                                                    + CHUNK
                                                    + "ChunkGenerator;Ljava/util/Optional;)V"))
                            .goto_(done)
                            .labelBinding(vanilla);
                }
                if (a instanceof InvokeInstruction v
                        && v.owner().asSymbol().equals(pc)
                        && v.name().equalsString("<init>")) {
                    x.with(a).labelBinding(done);
                    hits[0]++;
                    return;
                }
            }
            x.with(a);
        }

        private void initializeAnchor(CodeBuilder x, CodeElement a) {
            var anchor = d(GEN + "VerticalAnchor$Context");
            if (a instanceof ReturnInstruction) {
                hits[0]++;
                var skip = x.newLabel();
                x.invokestatic(STATE, "isDecoCacheEnabled", mt("()Z"))
                        .ifeq(skip)
                        .aload(0)
                        .aload(0)
                        .getfield(owner, "generator", d(CHUNK + "ChunkGenerator"))
                        .aload(0)
                        .getfield(owner, "level", d(LEVEL + "WorldGenLevel"))
                        .invokestatic(
                                anchor,
                                "from",
                                mt(
                                        "(L"
                                                + CHUNK
                                                + "ChunkGenerator;L"
                                                + LEVEL
                                                + "LevelHeightAccessor;)L"
                                                + GEN
                                                + "VerticalAnchor$Context;"))
                        .putfield(owner, "marrow$anchor", anchor)
                        .labelBinding(skip);
            }
        }
    }
}
