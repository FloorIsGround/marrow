package com.marrow.hostcore;

import com.marrow.hostcore.HostCoreAgent.Mc264ClassTransformer;
import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Verifies the optional hook table without requiring Minecraft on the host test classpath. */
public final class Mc264NetSyncAccelHooksTest {
    private static int checks;
    private static final ClassFile CF = ClassFile.of();
    private static final String STATE = "com/marrow/mc264/NetSyncAccelState";
    private static final String ACK = "onChunkBatchReceivedByClient";
    private static final String MAP = Mc264NetSyncAccelHooks.CLS_CHUNK_MAP;
    private static final Set<String> TARGETS = Set.of(MAP,
        "net/minecraft/server/network/PlayerChunkSender", "net/minecraft/server/level/ChunkTrackingView");

    private Mc264NetSyncAccelHooksTest() {}

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static void ownership(boolean server) {
        check(TARGETS.equals(Mc264NetSyncAccelHooks.targetClasses(server)), "target ownership");
        for (var core : List.of(Mc264Hooks.targetClasses(server, true, true),
            Mc264Hooks.targetClasses(server, false, false))) {
            check(TARGETS.stream().filter(core::contains).allMatch(MAP::equals), "unexpected core overlap");
        }
        for (var others : List.of(Mc264SimBlockAccelHooks.targetClasses(server), Mc264TickAccelHooks.targetClasses(server),
            Mc264EntityAiAccelHooks.targetClasses(server), Mc264EntityPhysicsAccelHooks.targetClasses(server),
            Mc264RenderAccelHooks.targetClasses(server),
            Mc264TerrainHooks.targetClasses(server), Mc264SceneHooks.targetClasses(server),
            Mc264LightAccelHooks.targetClasses(server), Mc264StorageAccelHooks.targetClasses(server),
            Mc264WorldgenAccelHooks.targetClasses(server), Mc264FeatureAccelHooks.targetClasses(server))) {
            check(Collections.disjoint(TARGETS, others), "unexpected overlap");
        }
        for (String name : TARGETS) {
            check(Mc264NetSyncAccelHooks.isTargetClass(name, server), name);
            check(Mc264NetSyncAccelHooks.patchClass(name, null, server, null) == null, "null bytes");
        }
        check(!Mc264NetSyncAccelHooks.isTargetClass(null, server), "null target");
        check(Mc264NetSyncAccelHooks.patchClass("unrelated", new byte[0], server, null) == null, "non-target");
    }

    private static Set<String> exports(ClassModel model) {
        var result = new HashSet<String>();
        int required = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        for (MethodModel m : model.methods()) {
            if ((m.flags().flagsMask() & required) == required) {
                result.add(m.methodName().stringValue() + m.methodType().stringValue());
            }
        }
        return result;
    }

    private static void safety() throws IOException, ClassNotFoundException {
        Path base = Path.of("host/build/core-classes-agent/com/marrow");
        try (var paths = Files.list(base.resolve("hostcore"))) {
            for (Path path : paths.filter(p -> p.getFileName().toString().startsWith("Mc264NetSyncAccelHooks")).toList()) {
                for (var entry : CF.parse(path).constantPool()) {
                    if (entry instanceof ClassEntry c) {
                        String name = c.asInternalName();
                        check(!name.startsWith("net/minecraft/") && !name.startsWith("com/mojang/")
                            && !name.startsWith("com/marrow/bridge/"), "early linkage " + name);
                    }
                }
            }
        }
        Path mc = base.resolve("mc264");
        if (!Files.isDirectory(mc)) return;
        try (var paths = Files.list(mc)) {
            var files = paths.filter(p -> p.getFileName().toString().startsWith("NetSyncAccel")).toList();
            check(files.size() >= 4, "state, runtime and both selectors compiled");
            for (Path path : files) {
                String raw = Files.readString(path, StandardCharsets.ISO_8859_1);
                for (String forbidden : List.of("net/minecraft/client/", "com/mojang/blaze3d/",
                    "com/mojang/renderpearl/", "org/lwjgl/", "java/lang/reflect/", "java/lang/invoke/VarHandle",
                    "privateLookupIn", "sun/misc/Unsafe", "jdk/internal/misc/Unsafe")) {
                    check(!raw.contains(forbidden), path + " references " + forbidden);
                }
                // Compiler-generated lambdas have bootstrap descriptors. Check actual member accesses.
                for (var entry : CF.parse(path).constantPool()) {
                    if (entry instanceof MemberRefEntry ref) {
                        check(!ref.owner().asInternalName().startsWith("java/lang/invoke/MethodHandle"),
                            "forbidden lookup in " + path);
                    }
                }
            }
        }
        ClassModel runtime = CF.parse(mc.resolve("NetSyncAccelRuntime.class"));
        Set<String> methods = exports(runtime);
        String view = "Lnet/minecraft/server/level/ChunkTrackingView;";
        for (String sig : List.of(
            "onUpdateChunkTracking(Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/server/level/ServerPlayer;)Z",
            "onCollectChunksToSend(Lnet/minecraft/server/network/PlayerChunkSender;"
                + "Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;",
            "onTrackingViewDifference(" + view + view + "Ljava/util/function/Consumer;Ljava/util/function/Consumer;)Z")) {
            check(methods.contains(sig), "missing " + sig);
        }
        check(exports(CF.parse(mc.resolve("NetSyncAccelState.class"))).containsAll(
            Set.of("statsSummary()Ljava/lang/String;", "resetStats()V", "isActive()Z", "localMaxChunksPerTick()F")),
            "state API");
        new StateProbe().run();
    }

    // The adapter is optional at host compile time. Link its public API only when present.
    private static final class StateProbe extends ClassLoader {
        void run() throws ClassNotFoundException {
            ClassDesc state = ClassDesc.ofInternalName(STATE);
            String probe = "com.marrow.hostcore.NetSyncStateProbe";
            byte[] bytes = CF.build(ClassDesc.of(probe), cb -> cb.withMethodBody("<clinit>",
                MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_STATIC, code -> code
                    .getstatic(state, "EXPLICIT_OFF", ClassDesc.ofDescriptor("Z"))
                    .getstatic(state, "FORCE", ClassDesc.ofDescriptor("Z"))
                    .getstatic(state, "netSyncAccel", ClassDesc.ofDescriptor("Z"))
                    .invokestatic(state, "isActive", MethodTypeDesc.ofDescriptor("()Z"))
                    .invokestatic(state, "statsSummary", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"))
                    .iconst_1().invokestatic(state, "syncFromVessel", MethodTypeDesc.ofDescriptor("(Z)V"))
                    .invokestatic(state, "isForwardPresendEnabled", MethodTypeDesc.ofDescriptor("()Z"))
                    .iconst_0().invokestatic(state, "syncFromVessel", MethodTypeDesc.ofDescriptor("(Z)V"))
                    .invokestatic(ClassDesc.of(Mc264NetSyncAccelHooksTest.class.getName()), "checkState",
                        MethodTypeDesc.ofDescriptor("(ZZZZLjava/lang/String;Z)V")).return_()));
            defineClass(probe, bytes, 0, bytes.length);
            Class.forName(probe, true, this);
        }
    }

    public static void checkState(boolean off, boolean force, boolean enabled, boolean active, String stats, boolean forward) {
        if (!Boolean.getBoolean("marrow.accel.net_sync.forward_presend")) check(!forward, "Vessel cannot opt in");
        String property = System.getProperty("marrow.accel.net_sync");
        check(off == PerfAccelConfig.isExplicitlyFalse(property), "explicit opt-out");
        check(force == (!off && (Boolean.parseBoolean(property) || Boolean.getBoolean("marrow.accel.force"))),
            "force gate");
        check(enabled == force, "default off on bare Marrow");
        check(active == (force && !PerfAccelConfig.isVesselMasterOrParityDisabled()), "profile gate");
        check(stats.startsWith("netSyncAccel=" + enabled)
            && stats.contains("sender(") && stats.contains("tracking("), stats);
    }

    private static int verifyJar() throws Exception {
        var urls = new ArrayList<URL>();
        String jar = System.getenv("MARROW_MC264_JAR");
        if (jar != null && !jar.isBlank()) urls.add(Path.of(jar).toUri().toURL());
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) urls.add(Path.of(trimmed).toUri().toURL());
            }
        }
        if (urls.isEmpty()) return 0;
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new))) {
            var resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
            ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
            for (boolean server : new boolean[] {false, true}) {
                var tx = new Mc264ClassTransformer(server, false, true, true, new HostDiagRing());
                for (String name : TARGETS) {
                    byte[] raw;
                    try (var in = loader.getResourceAsStream(name + ".class")) {
                        check(in != null, "missing " + name);
                        raw = in.readAllBytes();
                    }
                    if (name.equals(MAP)) {
                        byte[] standalone = Mc264NetSyncAccelHooks.patchClass(name, raw, server, resolver);
                        check(standalone != null && cf.verify(standalone).isEmpty(), "standalone map");
                        check(Mc264NetSyncAccelHooks.patchClass(name, standalone, server, resolver) == null, "map repeat");
                    }
                    byte[] patched = tx.transform(loader, name, null, null, raw);
                    check(patched != null, "transform " + name);
                    var errors = cf.verify(patched);
                    check(errors.isEmpty(), name + " " + errors);
                    check(Mc264NetSyncAccelHooks.patchClass(name, patched, server, resolver) == null, "idempotent");
                    ClassModel model = cf.parse(patched);
                    String target = name.equals(Mc264NetSyncAccelHooks.CLS_PLAYER_CHUNK_SENDER)
                        ? "collectChunksToSend" : name.equals(MAP) ? "updateChunkTracking" : "difference";
                    MethodModel m = model.methods().stream().filter(x -> x.methodName().equalsString(target))
                        .findFirst().orElseThrow();
                    check(m.code().orElseThrow().elementStream().filter(e -> e instanceof InvokeInstruction call
                        && call.owner().asInternalName().equals(Mc264NetSyncAccelHooks.RUNTIME)).count() == 1,
                        "one runtime call in " + target);
                    ClassFile stripped = cf.withOptions(ClassFile.DebugElementsOption.DROP_DEBUG,
                        ClassFile.LineNumbersOption.DROP_LINE_NUMBERS, ClassFile.ConstantPoolSharingOption.NEW_POOL);
                    byte[] repacked = stripped.transformClass(stripped.parse(raw), ClassTransform.ACCEPT_ALL);
                    check(Mc264NetSyncAccelHooks.patchClass(name, repacked, server, resolver) != null,
                        "ignore debug metadata and pool layout " + target);
                    byte[] changed = mutate(cf, raw, target);
                    check(cf.verify(changed).isEmpty(), "valid mutation " + target);
                    check(Mc264NetSyncAccelHooks.patchClass(name, changed, server, resolver) == null,
                        "reject mutated " + target);
                    if (name.equals(Mc264NetSyncAccelHooks.CLS_PLAYER_CHUNK_SENDER)) {
                        MethodModel ack = model.methods().stream().filter(x -> x.methodName().equalsString(ACK)
                            && x.methodType().equalsString("(F)V")).findFirst().orElseThrow();
                        var instructions = ack.code().orElseThrow();
                        check(instructions.elementStream().filter(e -> e instanceof InvokeInstruction call
                            && call.owner().asInternalName().equals(STATE)
                            && call.name().equalsString("localMaxChunksPerTick")).count() == 1, "one local limit");
                        check(instructions.elementStream().filter(e -> e instanceof InvokeInstruction call
                            && call.owner().asInternalName().equals("java/lang/Math")
                            && call.name().equalsString("clamp")).count() == 1, "original clamp");
                        byte[] changedLimit = mutate(cf, raw, ACK);
                        check(cf.verify(changedLimit).isEmpty(), "valid clamp mutation");
                        check(Mc264NetSyncAccelHooks.patchClass(name, changedLimit, server, resolver) == null,
                            "reject sender if feedback changes");
                        check(Mc264NetSyncAccelHooks.patchClass(name,
                            replace(raw, ACK, "X" + ACK.substring(1)), server, resolver) == null, "missing feedback");
                        for (String field : List.of("memoryConnection", "batchQuota", "pendingChunks")) {
                            check(model.methods().stream().anyMatch(x -> x.methodName().equalsString("marrow$" + field)),
                                "sender bridge " + field);
                        }
                    }
                    int bridges = name.equals(Mc264NetSyncAccelHooks.CLS_CHUNK_TRACKING_VIEW) ? 0 : 3;
                    if (name.equals(MAP)) {
                        for (String hook : List.of("onChunkMapInit", "onServerFullChunkStatusChange", "onServerBiomesChanged")) {
                            check(model.methods().stream().flatMap(method -> method.code().stream())
                                .flatMap(code -> code.elementStream()).anyMatch(e -> e instanceof InvokeInstruction call
                                    && call.name().equalsString(hook)), hook);
                        }
                    }
                    check(model.methods().stream().filter(x -> x.methodName().stringValue().startsWith("marrow$")
                        && (x.flags().flagsMask() & ClassFile.ACC_SYNTHETIC) != 0).count() == bridges, "bridges");
                    String desc = m.methodType().stringValue();
                    String wrong = desc.replaceFirst("net/minecraft", "net/minecrafX");
                    byte[] mismatch = replace(raw, desc, wrong);
                    check(Mc264NetSyncAccelHooks.patchClass(name, mismatch, server, resolver) == null, "wrong descriptor " + target);
                    String anchor = target.equals("collectChunksToSend") ? "getChunkToSend" : name.equals(MAP) ? "chunkPosition" : "squareIntersects";
                    check(Mc264NetSyncAccelHooks.patchClass(name, replace(raw, anchor, "X" + anchor.substring(1)), server, resolver)
                        == null, "missing anchor " + anchor);
                }
                check(tx.failureCount() == 0 && tx.transformedCount() == 3 && tx.patchedRequiredClasses().equals(Set.of(MAP)),
                    "optional transforms " + tx.failures());
            }
        }
        return TARGETS.size();
    }

    private static byte[] mutate(ClassFile cf, byte[] raw, String target) {
        boolean[] changed = {false};
        byte[] result = cf.transformClass(cf.parse(raw), ClassTransform.transformingMethodBodies(
            m -> m.methodName().equalsString(target), (code, e) -> {
                if (!changed[0] && target.equals(ACK) && e instanceof ConstantInstruction c
                    && Float.valueOf(64.0f).equals(c.constantValue())) {
                    code.ldc(63.0f);
                } else if (!changed[0] && target.equals("collectChunksToSend") && e instanceof BranchInstruction b
                    && b.opcode() == Opcode.IF_ICMPGT) {
                    code.if_icmple(b.target());
                } else if (!changed[0] && target.equals("updateChunkTracking") && e instanceof BranchInstruction b
                    && b.opcode() == Opcode.IF_ICMPNE) {
                    code.if_icmpeq(b.target());
                } else if (!changed[0] && target.equals("difference") && e instanceof InvokeInstruction call
                    && call.owner().asInternalName().equals("java/lang/Math") && call.name().equalsString("min")) {
                    code.invokestatic(call.owner().asSymbol(), "max", call.typeSymbol());
                } else {
                    code.with(e);
                    return;
                }
                changed[0] = true;
            }));
        check(changed[0], "mutation applied " + target);
        return result;
    }

    private static byte[] replace(byte[] raw, String from, String to) {
        String bytes = new String(raw, StandardCharsets.ISO_8859_1);
        check(bytes.contains(from) && from.length() == to.length() && !from.equals(to), "fixture " + from);
        return bytes.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    public static void main(String[] args) throws Exception {
        ownership(false);
        ownership(true);
        safety();
        int verified = verifyJar();
        System.out.println("[Mc264NetSyncAccelHooksTest] PASS (" + checks
            + " checks, real264ClassesVerified=" + verified + ")");
    }
}
