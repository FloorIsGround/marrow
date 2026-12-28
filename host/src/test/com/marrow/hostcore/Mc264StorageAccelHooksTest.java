package com.marrow.hostcore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Verifies {@link Mc264StorageAccelHooks} against real Minecraft {@code 26.4.1} bytecode
 * (both client and dedicated server sides), checks disjoint target ownership, idempotency,
 * volatile injected field flags, exported helper signatures, zero client-only and zero
 * reflection/MethodHandle/VarHandle references, and {@code StorageAccelState} default-off behavior.
 */
public final class Mc264StorageAccelHooksTest {
    private static int checks;

    private Mc264StorageAccelHooksTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static Path findMc264Jar() {
        String env = System.getenv("MARROW_MC264_JAR");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
                if (part.isBlank()) continue;
                Path p = Path.of(part.trim());
                if (Files.isRegularFile(p) && p.getFileName().toString().contains("minecraft-26.4.1")) {
                    return p;
                }
            }
        }
        Path cached = Path.of("host", "build", "mc-cache", "26.4.1", "client.jar");
        return Files.isRegularFile(cached) ? cached : null;
    }

    private static List<JarFile> openClasspathJars(Path primaryJar) throws IOException {
        List<JarFile> jars = new ArrayList<>();
        jars.add(new JarFile(primaryJar.toFile()));
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
                if (part.isBlank()) continue;
                Path p = Path.of(part.trim());
                if (Files.isRegularFile(p) && p.toString().endsWith(".jar") && !p.equals(primaryJar)) {
                    jars.add(new JarFile(p.toFile()));
                }
            }
        }
        return jars;
    }

    private static ClassHierarchyResolver resolverForJars(List<JarFile> jars) {
        ClassHierarchyResolver fromJars = ClassHierarchyResolver.ofResourceParsing((ClassDesc cd) -> {
            String desc = cd.descriptorString();
            if (!desc.startsWith("L") || !desc.endsWith(";")) {
                return null;
            }
            String entryName = desc.substring(1, desc.length() - 1) + ".class";
            for (JarFile jf : jars) {
                JarEntry e = jf.getJarEntry(entryName);
                if (e != null) {
                    try {
                        return jf.getInputStream(e);
                    } catch (IOException ex) {
                        return null;
                    }
                }
            }
            return null;
        });
        return ClassFileHooker.offlineResolver(fromJars.orElse(ClassHierarchyResolver.defaultResolver()));
    }

    private static Set<String> publicStaticMethods(Path classFile) throws IOException {
        ClassModel cm = ClassFile.of().parse(Files.readAllBytes(classFile));
        Set<String> out = new HashSet<>();
        for (MethodModel mm : cm.methods()) {
            if (mm.flags().has(AccessFlag.PUBLIC) && mm.flags().has(AccessFlag.STATIC)) {
                out.add(mm.methodName().stringValue() + mm.methodType().stringValue());
            }
        }
        return out;
    }

    private static boolean hasInterface(ClassModel model, String internalName) {
        for (ClassEntry ce : model.interfaces()) {
            if (internalName.equals(ce.asInternalName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasVolatileField(ClassModel model, String fieldName) {
        for (FieldModel fm : model.fields()) {
            if (fieldName.equals(fm.fieldName().stringValue())) {
                return fm.flags().has(AccessFlag.VOLATILE);
            }
        }
        return false;
    }

    private static void testTargetsAndDisjointOwnership() {
        Set<String> clientTargets = Mc264StorageAccelHooks.targetClasses(false);
        Set<String> serverTargets = Mc264StorageAccelHooks.targetClasses(true);
        check(clientTargets.equals(serverTargets), "client and dedicated server share the same storage targets");
        check(clientTargets.size() == 4, "exactly 4 storage accel targets");
        check(clientTargets.contains(Mc264StorageAccelHooks.CLS_REGION_FILE_STORAGE), "targets RegionFileStorage");
        check(clientTargets.contains(Mc264StorageAccelHooks.CLS_REGION_FILE), "targets RegionFile");
        check(clientTargets.contains(Mc264StorageAccelHooks.CLS_REGION_FILE_VERSION), "targets RegionFileVersion");
        check(clientTargets.contains(Mc264StorageAccelHooks.CLS_IO_WORKER), "targets IOWorker");

        for (String cls : clientTargets) {
            check(Mc264StorageAccelHooks.isTargetClass(cls, false), "isTargetClass client: " + cls);
            check(Mc264StorageAccelHooks.isTargetClass(cls, true), "isTargetClass server: " + cls);
            check(Mc264StorageAccelHooks.patchClass(cls, null, false, null) == null, "null bytes -> null: " + cls);
            check(!Mc264Hooks.isTargetClass(cls, false), "disjoint from Mc264Hooks (client): " + cls);
            check(!Mc264Hooks.isTargetClass(cls, true), "disjoint from Mc264Hooks (server): " + cls);
            check(!Mc264RenderAccelHooks.isTargetClass(cls, false), "disjoint from Mc264RenderAccelHooks: " + cls);
            check(!Mc264TerrainHooks.isTargetClass(cls, false), "disjoint from Mc264TerrainHooks: " + cls);
            check(!Mc264SceneHooks.isTargetClass(cls, false), "disjoint from Mc264SceneHooks: " + cls);
            check(!Mc264LightAccelHooks.isTargetClass(cls, false), "disjoint from Mc264LightAccelHooks: " + cls);
        }

        check(!Mc264StorageAccelHooks.isTargetClass(null, false), "null name -> false");
        check(!Mc264StorageAccelHooks.isTargetClass("java/lang/String", false), "non-target -> false");
        check(Mc264StorageAccelHooks.patchClass("java/lang/String", new byte[4], false, null) == null,
            "non-target patchClass -> null");
    }

    private static void testExportedSignaturesAndServerSafety() throws Exception {
        Path base = Path.of("host", "build", "core-classes-agent");
        Path stateCls = base.resolve("com/marrow/mc264/StorageAccelState.class");
        Path rtCls = base.resolve("com/marrow/mc264/StorageAccelRuntime.class");
        if (!Files.isRegularFile(stateCls) || !Files.isRegularFile(rtCls)) {
            return;
        }
        Set<String> rtExports = publicStaticMethods(rtCls);
        for (String target : Mc264StorageAccelHooks.targetClasses(false)) {
            for (ClassFileHooker.Hook h : Mc264StorageAccelHooks.hooksFor(target, false)) {
                check(Mc264StorageAccelHooks.RUNTIME.equals(h.targetOwner()),
                    "hook owner is StorageAccelRuntime: " + h.targetOwner());
                String sig = h.targetName() + h.targetDesc();
                check(rtExports.contains(sig), "StorageAccelRuntime exports public static " + sig);
            }
        }
        for (String sig : List.of(
            "onRegionBeforeWrite(Lnet/minecraft/world/level/chunk/storage/RegionFile;Ljava/nio/ByteBuffer;)V",
            "onWriteHeaderInWrite(Lnet/minecraft/world/level/chunk/storage/RegionFile;Lnet/minecraft/world/level/ChunkPos;)V",
            "shouldDeferCommitOp(Lnet/minecraft/world/level/chunk/storage/RegionFile;Lnet/minecraft/world/level/ChunkPos;)Z",
            "onFreeSectorsInWrite(Lnet/minecraft/world/level/chunk/storage/RegionBitmap;IILnet/minecraft/world/level/chunk/storage/RegionFile;)V",
            "onRegionAfterWrite(Lnet/minecraft/world/level/chunk/storage/RegionFile;)V"
        )) {
            check(rtExports.contains(sig), "StorageAccelRuntime exports " + sig);
        }

        // Zero client-only, reflection, or VarHandle/MethodHandle references in all production classes.
        List<Path> prodClasses = new ArrayList<>();
        prodClasses.add(stateCls);
        prodClasses.add(rtCls);
        try (Stream<Path> walk = Files.list(base.resolve("com/marrow/mc264"))) {
            walk.filter(p -> {
                String fn = p.getFileName().toString();
                return (fn.startsWith("StorageAccelRuntime$") || fn.startsWith("StorageAccelState$"))
                    && fn.endsWith(".class");
            }).forEach(prodClasses::add);
        }
        check(prodClasses.size() >= 4, "discovered nested StorageAccel production classes: " + prodClasses.size());
        for (Path clsPath : prodClasses) {
            String ascii = new String(Files.readAllBytes(clsPath), StandardCharsets.ISO_8859_1);
            for (String forbidden : List.of(
                "net/minecraft/client/",
                "com/mojang/blaze3d/",
                "com/mojang/renderpearl/",
                "org/lwjgl/",
                "java/lang/reflect/",
                "java/lang/invoke/VarHandle",
                "privateLookupIn",
                "findVirtual",
                "findGetter",
                "findSetter",
                "findVarHandle",
                "sun/misc/Unsafe"
            )) {
                check(!ascii.contains(forbidden), clsPath.getFileName() + " must not reference " + forbidden);
            }
        }

        Class<?> sas = Class.forName("com.marrow.mc264.StorageAccelState");
        Field storageAccel = sas.getField("storageAccel");
        Field force = sas.getField("FORCE");
        if (!force.getBoolean(null)) {
            check(!storageAccel.getBoolean(null), "storageAccel defaults to false on bare Marrow");
        }
        Method summary = sas.getMethod("statsSummary");
        String s = (String) summary.invoke(null);
        check(s != null && s.contains("storageAccel=") && s.contains("header(") && s.contains("force("),
            "statsSummary formats state");
    }

    private static int testRealMc264Jar() throws Exception {
        Path mcJar = findMc264Jar();
        if (mcJar == null) {
            return 0;
        }
        int verified = 0;
        List<JarFile> jars = openClasspathJars(mcJar);
        try {
            JarFile primary = jars.get(0);
            ClassHierarchyResolver resolver = resolverForJars(jars);
            ClassFile verifier = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));

            for (boolean dedicatedServer : new boolean[] { false, true }) {
                for (String internal : Mc264StorageAccelHooks.targetClasses(dedicatedServer)) {
                    JarEntry entry = primary.getJarEntry(internal + ".class");
                    check(entry != null, "26.4.1 jar contains " + internal);
                    byte[] raw;
                    try (InputStream in = primary.getInputStream(entry)) {
                        raw = in.readAllBytes();
                    }
                    byte[] patched = Mc264StorageAccelHooks.patchClass(internal, raw, dedicatedServer, resolver);
                    check(patched != null && patched.length > 0, "patched " + internal);
                    check(Mc264StorageAccelHooks.patchClass(internal, patched, dedicatedServer, resolver) == null,
                        "idempotent patchClass for " + internal);

                    Set<String> baseline = new HashSet<>();
                    for (VerifyError e : verifier.verify(raw)) {
                        baseline.add(String.valueOf(e.getMessage())
                            .replaceAll(" @\\d+", " @*")
                            .replaceAll("exception handler \\d+", "exception handler *"));
                    }
                    List<VerifyError> errs = verifier.verify(patched).stream()
                        .filter(e -> !baseline.contains(String.valueOf(e.getMessage())
                            .replaceAll(" @\\d+", " @*")
                            .replaceAll("exception handler \\d+", "exception handler *")))
                        .toList();
                    check(errs.isEmpty(), "bytecode verification passed for " + internal + ": " + errs);

                    ClassModel pm = verifier.parse(patched);
                    switch (internal) {
                        case Mc264StorageAccelHooks.CLS_REGION_FILE_STORAGE ->
                            check(hasInterface(pm, Mc264StorageAccelHooks.STORAGE_BRIDGE_INTERNAL),
                                "RegionFileStorage implements RegionFileStorageBridge");
                        case Mc264StorageAccelHooks.CLS_REGION_FILE -> {
                            check(hasInterface(pm, Mc264StorageAccelHooks.REGION_FILE_BRIDGE_INTERNAL),
                                "RegionFile implements RegionFileBridge");
                            check(hasVolatileField(pm, "marrow$sync"), "marrow$sync is volatile");
                            check(hasVolatileField(pm, "marrow$dirtyForForce"), "marrow$dirtyForForce is volatile");
                            check(hasVolatileField(pm, "marrow$storageState"), "marrow$storageState is volatile");
                        }
                        default -> {}
                    }
                    if (!dedicatedServer) {
                        verified++;
                    }
                }
            }

            HostDiagRing diag = new HostDiagRing();
            HostCoreAgent.Mc264ClassTransformer tx =
                new HostCoreAgent.Mc264ClassTransformer(true, false, true, true, diag);
            check(!tx.hasPatchSetFailure(HostCoreAgent.Mc264ClassTransformer.PATCH_SET_STORAGE_ACCEL),
                "dedicated server transformer has zero initial storage accel failures");
        } finally {
            for (JarFile jf : jars) {
                jf.close();
            }
        }
        return verified;
    }

    public static void main(String[] args) throws Exception {
        testTargetsAndDisjointOwnership();
        testExportedSignaturesAndServerSafety();
        int verified = testRealMc264Jar();
        System.out.println("[Mc264StorageAccelHooksTest] PASS (" + checks
            + " checks, verified264=" + verified + ")");
    }
}
