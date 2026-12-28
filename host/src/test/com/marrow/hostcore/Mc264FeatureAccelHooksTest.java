package com.marrow.hostcore;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

public final class Mc264FeatureAccelHooksTest {
    private static int checks;

    private Mc264FeatureAccelHooksTest() {}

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
                if (Files.isRegularFile(p)
                        && p.toString().endsWith(".jar")
                        && !p.equals(primaryJar)) {
                    jars.add(new JarFile(p.toFile()));
                }
            }
        }
        return jars;
    }

    private static ClassHierarchyResolver resolverForJars(List<JarFile> jars) {
        ClassHierarchyResolver fromJars =
                ClassHierarchyResolver.ofResourceParsing(
                        (ClassDesc cd) -> {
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
        return ClassFileHooker.offlineResolver(
                fromJars.orElse(ClassHierarchyResolver.defaultResolver()));
    }

    public static void main(String[] args) throws Exception {
        var targets = Mc264FeatureAccelHooks.targetClasses(false);
        check(
                targets.equals(Mc264FeatureAccelHooks.targetClasses(true)) && targets.size() == 7,
                "common targets");
        check(
                Mc264FeatureAccelHooks.patchClass(null, new byte[0], false, null) == null,
                "null name");
        check(
                Mc264FeatureAccelHooks.patchClass(targets.iterator().next(), null, false, null)
                        == null,
                "null bytes");
        check(
                Mc264FeatureAccelHooks.patchClass("other", new byte[0], false, null) == null,
                "non-target");
        for (String suffix :
                List.of(
                        "",
                        "$1",
                        "$FeatureCode",
                        "$RegionCacheBridge",
                        "$FeaturePaletteBridge",
                        "$FeaturePaletteDataBridge")) {
            try (var in =
                    Mc264FeatureAccelHooks.class.getResourceAsStream(
                            "Mc264FeatureAccelHooks" + suffix + ".class")) {
                for (var entry : ClassFile.of().parse(in.readAllBytes()).constantPool())
                    if (entry instanceof ClassEntry ce) {
                        String name = ce.asInternalName();
                        check(
                                !name.contains("net/minecraft/")
                                        && !name.contains("com/mojang/")
                                        && !name.contains("org/lwjgl/")
                                        && !name.contains("java/lang/reflect/"),
                                name);
                    }
            }
        }
        Path jar = findMc264Jar();
        String cp = System.getenv("MARROW_MC264_CP");
        if (jar == null && cp != null && !cp.isBlank())
            jar = Path.of(cp.split(Pattern.quote(File.pathSeparator))[0]);
        if (jar == null) {
            System.out.println(
                    "[Mc264FeatureAccelHooksTest] No MC jar, skipping bytecode verification");
            return;
        }
        var jars = openClasspathJars(jar);
        try {
            var resolver = resolverForJars(jars);
            var cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
            for (String name : targets) {
                byte[] original;
                try (var in =
                        jars.getFirst()
                                .getInputStream(jars.getFirst().getJarEntry(name + ".class"))) {
                    original = in.readAllBytes();
                }
                for (boolean server : new boolean[] {true, false})
                    for (String order : List.of("fwc", "fcw", "wfc", "wcf", "cfw", "cwf")) {
                        byte[] bytes = original;
                        for (char patch : order.toCharArray()) {
                            byte[] next =
                                    switch (patch) {
                                        case 'f' ->
                                                Mc264FeatureAccelHooks.patchClass(
                                                        name, bytes, server, resolver);
                                        case 'w' ->
                                                Mc264WorldgenAccelHooks.patchClass(
                                                        name, bytes, server, resolver);
                                        default ->
                                                Mc264Hooks.targetClasses(server).contains(name)
                                                        ? Mc264Hooks.patchClass(
                                                                name, bytes, server, resolver)
                                                        : null;
                                    };
                            if (patch == 'f') check(next != null, name);
                            if (next != null) bytes = next;
                        }
                        var errors = cf.verify(bytes);
                        check(errors.isEmpty(), name + order + errors);
                        check(
                                Mc264FeatureAccelHooks.patchClass(name, bytes, server, resolver)
                                        == null,
                                "idempotent " + name);
                    }
            }
        } finally {
            for (var j : jars) j.close();
        }
        System.out.println("[Mc264FeatureAccelHooksTest] PASS (" + checks + " checks)");
    }
}
