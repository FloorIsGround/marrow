package com.marrow.mc264;

import com.marrow.hostcore.*;
import com.mojang.serialization.Lifecycle;

import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;

import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;

import java.lang.classfile.*;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.util.stream.Collectors;

/** Runs the actual transformed classes in a fresh VM so the signed MC jar stays intact. */
public final class FeatureAccelParityTest {
    private static final String[] REQUIRED_RUNTIME_RESOURCES = {
        "org/slf4j/LoggerFactory.class",
        "com/mojang/logging/LogUtils.class",
        "org/apache/logging/log4j/LogManager.class",
        "org/apache/commons/lang3/StringUtils.class",
        "org/apache/commons/lang3/StringEscapeUtils.class",
        "com/mojang/authlib/GameProfile.class"
    };

    private static boolean hasRuntimeDeps() {
        ClassLoader cl = FeatureAccelParityTest.class.getClassLoader();
        for (String res : REQUIRED_RUNTIME_RESOURCES) {
            if (cl.getResource(res) == null) return false;
        }
        return true;
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            if (args[0].equals("flags")) {
                String flags =
                        (FeatureAccelState.isRegionCacheEnabled() ? "r" : "")
                                + (FeatureAccelState.isOreFastEnabled() ? "o" : "")
                                + (FeatureAccelState.isDecoCacheEnabled() ? "d" : "");
                assert flags.equals(args[1]) : flags;
            } else run();
            return;
        }
        var jar = Files.createTempFile("feature-test", ".jar");
        try {
            var manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Premain-Class", Fixture.class.getName());
            try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                out.finish();
            }
            launch(null, "flags", "");
            launch("-Dmarrow.accel.force=true", "flags", "rod");
            for (String token :
                    List.of(
                            "all",
                            "features",
                            "feature_region_cache",
                            "feature_ore_fast",
                            "feature_deco_cache")) {
                launch(
                        "-Dmarrow.accel.disable=" + token,
                        "flags",
                        switch (token) {
                            case "feature_region_cache" -> "od";
                            case "feature_ore_fast" -> "rd";
                            case "feature_deco_cache" -> "ro";
                            default -> "";
                        });
            }
            if (!hasRuntimeDeps()) {
                System.out.println(
                        "[FeatureAccelParityTest] PASS (flags/ablations; Bootstrap parity SKIPPED on compile-only MARROW_MC264_CP)");
                return;
            }
            launch("-javaagent:" + jar, "run", "");
        } finally {
            Files.deleteIfExists(jar);
        }
    }

    static void launch(String option, String mode, String expected) throws Exception {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-ea");
        if (option != null) {
            if (!option.startsWith("-Dmarrow.accel.force"))
                command.add("-Dmarrow.accel.features=true");
            command.add(option);
        }
        if (mode.equals("run")) command.add("-Dmarrow.accel.stats=true");
        command.addAll(
                List.of(
                        "-cp",
                        System.getProperty("java.class.path"),
                        FeatureAccelParityTest.class.getName(),
                        mode,
                        expected));
        int code = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (code != 0) throw new AssertionError(option);
    }

    public interface Counts {
        int nonEmptyBlockCount();

        int tickingBlockCount();

        int fluidCount();

        int tickingFluidCount();
    }

    public static final class Fixture implements ClassFileTransformer {
        public static void premain(String args, Instrumentation inst) {
            inst.addTransformer(new Fixture());
        }

        @Override
        public byte[] transform(
                ClassLoader loader,
                String name,
                Class<?> type,
                java.security.ProtectionDomain domain,
                byte[] input) {
            if (name == null) return null;
            if (!name.equals("net/minecraft/world/level/chunk/LevelChunkSection")
                    && !Mc264FeatureAccelHooks.targetClasses(true).contains(name)) return null;
            var cf =
                    ClassFile.of(
                            ClassFile.ClassHierarchyResolverOption.of(
                                    ClassHierarchyResolver.ofResourceParsing(
                                            loader == null
                                                    ? ClassLoader.getSystemClassLoader()
                                                    : loader)));
            if (name.equals("net/minecraft/world/level/chunk/LevelChunkSection")) {
                var model = cf.parse(input);
                return cf.transformClass(
                        model,
                        new ClassTransform() {
                            public void accept(ClassBuilder b, ClassElement e) {
                                if (e instanceof Interfaces) {
                                    var list = new ArrayList<ClassDesc>();
                                    model.interfaces().forEach(i -> list.add(i.asSymbol()));
                                    list.add(ClassDesc.of(Counts.class.getName()));
                                    b.withInterfaceSymbols(list);
                                } else b.with(e);
                            }

                            public void atEnd(ClassBuilder b) {
                                for (String field :
                                        List.of(
                                                "nonEmptyBlockCount",
                                                "tickingBlockCount",
                                                "fluidCount",
                                                "tickingFluidCount"))
                                    b.withMethodBody(
                                            field,
                                            MethodTypeDesc.of(ConstantDescs.CD_int),
                                            ClassFile.ACC_PUBLIC,
                                            x ->
                                                    x.aload(0)
                                                            .getfield(
                                                                    model.thisClass().asSymbol(),
                                                                    field,
                                                                    ConstantDescs.CD_short)
                                                            .ireturn());
                            }
                        });
            }
            byte[] bytes =
                    Mc264FeatureAccelHooks.patchClass(
                            name, input, true, ClassHierarchyResolver.ofResourceParsing(loader));
            if (!name.endsWith("/WorldGenRegion")) return bytes;
            // The fixture supplies chunks and height directly, without booting a server.
            var model = cf.parse(bytes);
            return cf.transformClass(
                    model,
                    ClassTransform.transformingMethods(
                            m -> m.methodName().equalsString("<init>"),
                            (b, e) -> {
                                if (e instanceof CodeModel)
                                    b.withCode(
                                            x ->
                                                    x.aload(0)
                                                            .invokespecial(
                                                                    ConstantDescs.CD_Object,
                                                                    "<init>",
                                                                    ConstantDescs.MTD_void)
                                                            .aload(0)
                                                            .iconst_1()
                                                            .putfield(
                                                                    model.thisClass().asSymbol(),
                                                                    "writeRadius",
                                                                    ConstantDescs.CD_int)
                                                            .return_());
                                else b.with(e);
                            }));
        }
    }

    static PalettedContainerFactory factory;

    static final class Region extends WorldGenRegion {
        final Map<ChunkPos, ProtoChunk> chunks = new HashMap<>();
        int validations;

        Region() {
            super(null, null, null, null);
        }

        @Override
        public ChunkPos getCenter() {
            return ChunkPos.ZERO;
        }

        @Override
        public int getMinY() {
            return 0;
        }

        @Override
        public int getHeight() {
            return 32;
        }

        @Override
        public boolean ensureCanWrite(BlockPos p) {
            return !isOutsideBuildHeight(p);
        }

        @Override
        public ProtoChunk getChunk(int x, int z) {
            return chunks.computeIfAbsent(
                    new ChunkPos(x, z),
                    pos -> {
                        var chunk =
                                new ProtoChunk(
                                        pos,
                                        UpgradeData.EMPTY,
                                        LevelHeightAccessor.create(0, 32),
                                        factory,
                                        null);
                        chunk.setPersistedStatus(ChunkStatus.BIOMES);
                        return chunk;
                    });
        }

        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
            assert status == ChunkStatus.BIOMES && !load;
            validations++;
            return getChunk(x, z);
        }
    }

    static final class Vein extends OreFeature {
        Vein(RuleTest rule, float chance) {
            super(
                    List.of(new BlockReplacement(rule, Blocks.DIAMOND_ORE.defaultBlockState())),
                    32,
                    chance);
        }

        boolean place(Region region, RandomSource rng) {
            return doPlace(region, rng, 12, 20, 14, 18, 15, 17, 6, 6, 20);
        }
    }

    static Region terrain(boolean mixed) {
        Region r = new Region();
        for (int x = 0; x < 2; x++)
            for (int z = 0; z < 2; z++) {
                var sections = r.getChunk(x, z).getSections();
                for (int y = 0; y < 2; y++) {
                    var states =
                            new PalettedContainer<>(
                                    Blocks.STONE.defaultBlockState(),
                                    factory.blockStatesStrategy());
                    if (mixed) {
                        states.set(0, 0, 0, Blocks.AIR.defaultBlockState());
                        states.set(1, 0, 0, Blocks.WATER.defaultBlockState());
                        states.set(2, 0, 0, Blocks.OAK_LEAVES.defaultBlockState());
                    }
                    sections[y] = new LevelChunkSection(states, factory.createForBiomes());
                    var data =
                            (Mc264FeatureAccelHooks.FeaturePaletteDataBridge)
                                    ((Mc264FeatureAccelHooks.FeaturePaletteBridge) states)
                                            .marrow$featureData();
                    assert mixed
                            ? data.marrow$featureStorage() instanceof SimpleBitStorage
                            : data.marrow$featureStorage() instanceof ZeroBitStorage;
                }
            }
        return r;
    }

    static void compare(boolean mixed, RuleTest rule, float chance, long seed) {
        var vanilla = terrain(mixed);
        var fast = terrain(mixed);
        var a = RandomSource.create(seed);
        var b = RandomSource.create(seed);
        var vein = new Vein(rule, chance);
        FeatureAccelState.featureAccel = false;
        boolean placed = vein.place(vanilla, a);
        FeatureAccelState.featureAccel = true;
        assert FeatureAccelRuntime.Ore.eligible(fast);
        assert vein.place(fast, b) == placed && placed;
        assert a.nextLong() == b.nextLong();
        assert vanilla.chunks.keySet().equals(fast.chunks.keySet());
        for (var key : vanilla.chunks.keySet())
            for (int i = 0; i < 2; i++) {
                var left = vanilla.chunks.get(key).getSection(i);
                var right = fast.chunks.get(key).getSection(i);
                Counts l = (Counts) left, r = (Counts) right;
                assert l.nonEmptyBlockCount() == r.nonEmptyBlockCount()
                        && l.tickingBlockCount() == r.tickingBlockCount()
                        && l.fluidCount() == r.fluidCount()
                        && l.tickingFluidCount() == r.tickingFluidCount();
                for (int j = 0; j < 4096; j++)
                    assert left.getBlockState(j & 15, j >> 8, (j >> 4) & 15)
                            == right.getBlockState(j & 15, j >> 8, (j >> 4) & 15);
            }
    }

    static void run() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createWorldLookup();
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        var plains =
                biomes.register(
                        Biomes.PLAINS,
                        lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value(),
                        RegistrationInfo.BUILT_IN);
        biomes.freeze();
        factory = PalettedContainerFactory.create(biomes);
        assert FeatureAccelState.isActive();
        PerfAccelConfig.applyConfig("vessel.profile", "vanilla_parity");
        assert !FeatureAccelState.isActive();
        PerfAccelConfig.resetFromSystemProperties();
        assert FeatureAccelState.isActive();
        var region = new Region();
        var p = new BlockPos(2, 5, 3);
        assert region.getBlockState(p).isAir() && region.getFluidState(p).isEmpty();
        region.getChunk(0, 0).setBlockState(p, Blocks.WATER.defaultBlockState(), 0);
        assert region.getBlockState(p) == Blocks.WATER.defaultBlockState()
                && !region.getFluidState(p).isEmpty();
        assert FeatureAccelRuntime.getBlockState(region, p.above(32)) == null;
        assert FeatureAccelRuntime.getFluidState(region, p.east(32)) == null;
        assert region.getBiome(2, -5, 3) == plains
                && region.getBiome(2, 100, 3) == plains
                && region.validations == 1;
        for (boolean mixed : new boolean[] {false, true})
            for (float chance : new float[] {0, .5f, 1})
                for (long seed = 0; seed < 4; seed++) {
                    compare(mixed, new BlockMatchTest(Blocks.STONE), chance, seed);
                    compare(mixed, new RandomBlockMatchTest(Blocks.STONE, .7f), chance, seed);
                }
        var structures = new MappedRegistry<>(Registries.STRUCTURE, Lifecycle.stable());
        lookup.lookupOrThrow(Registries.STRUCTURE)
                .listElements()
                .forEach(h -> structures.register(h.key(), h.value(), RegistrationInfo.BUILT_IN));
        structures.freeze();
        var expected = structures.stream().collect(Collectors.groupingBy(s -> s.step().ordinal()));
        assert !expected.isEmpty() && FeatureAccelRuntime.structures(structures).equals(expected);
        var features =
                lookup.lookupOrThrow(Registries.PLACED_FEATURE)
                        .listElements()
                        .limit(3)
                        .map(h -> h.value())
                        .toList();
        var step = new FeatureSorter.StepFeatureData(features, features::indexOf);
        var set = HolderSet.direct(Holder.direct(features.get(2)), Holder.direct(features.get(0)));
        var gen =
                new FlatLevelSource(
                        new FlatLevelGeneratorSettings(Optional.empty(), plains, List.of()));
        for (int i = 0; i < 2; i++) {
            var out = new IntLinkedOpenHashSet();
            FeatureAccelRuntime.merge(set, out, step, gen);
            assert Arrays.equals(out.toIntArray(), new int[] {0, 2});
        }
        assert FeatureAccelState.veins.sum() == 48;
        assert FeatureAccelState.merges.sum() == 2;
        assert FeatureAccelState.regionLookups.sum() > 0;
        FeatureAccelRuntime.clearCaches();
        System.out.println(
                "[FeatureAccelParityTest] PASS (48 vein comparisons, region, flags, decoration)");
    }
}
