package com.marrow.mc264;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import com.marrow.hostcore.Mc264LightAccelHooks.LightStateHolder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.levelgen.blending.BlendingData;

/**
 * Verifies {@link LightAccelState} defaults/kill-switches on a compile-only classpath and,
 * when full Minecraft runtime dependencies ({@code MARROW_MC264_RUNTIME_CP}) are present,
 * validates exact parity between {@link LightAccelRuntime#findLowestSourceBelow} and vanilla
 * {@link ChunkSkyLightSources} across air sections, partial-occlusion shapes, and world bounds.
 */
public final class LightAccelParityTest {
    private static int checks;

    private LightAccelParityTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static boolean hasBootstrapRuntimeDeps() {
        ClassLoader cl = LightAccelParityTest.class.getClassLoader();
        return cl.getResource("org/slf4j/LoggerFactory.class") != null
            && cl.getResource("com/mojang/logging/LogUtils.class") != null;
    }

    private static void testCompileOnlyStateAndClassload() {
        if (!LightAccelState.FORCE) {
            check(!LightAccelState.lightAccel, "lightAccel defaults to false");
        }
        Set<String> disabled = LightAccelState.parseDisableSet("light_sky_height, LIGHT_THREADED , ");
        check(disabled.equals(Set.of("light_sky_height", "light_threaded")),
            "parseDisableSet normalizes tokens");
        check(LightAccelState.parseDisableSet("").isEmpty(), "empty disable set");
        check(LightAccelState.parseDisableSet(null).isEmpty(), "null disable set");

        // Loading LightAccelRuntime must not initialize Blocks or Bootstrap.
        check(LightAccelRuntime.MAX_COALESCED_PER_BATCH == 2048, "bounded drain cap is 2048");
        LightAccelState.resetStats();
        check(LightAccelState.statsSummary().contains("skyHeight("), "statsSummary includes skyHeight");
        check(LightAccelState.statsSummary().contains("threaded("), "statsSummary includes threaded");
    }

    /**
     * Isolated nested class so compile-only {@code MARROW_MC264_CP} runs never load
     * {@link Bootstrap} or {@link Blocks}.
     */
    private static final class BootstrapRunner {
        private static final int MIN_Y = -64;
        private static final int HEIGHT = 384;

        private static final LevelHeightAccessor OVERWORLD_HEIGHT = new LevelHeightAccessor() {
            @Override
            public int getHeight() {
                return HEIGHT;
            }

            @Override
            public int getMinY() {
                return MIN_Y;
            }
        };

        static void run() throws Throwable {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();

            MethodHandles.Lookup l =
                MethodHandles.privateLookupIn(ChunkSkyLightSources.class, MethodHandles.lookup());
            MethodHandle vanillaFindLowest = l.findVirtual(
                ChunkSkyLightSources.class,
                "findLowestSourceBelow",
                MethodType.methodType(int.class, BlockGetter.class, BlockPos.class, BlockState.class)
            );

            PalettedContainerFactory factory = createMinimalFactory();
            ProtoChunk chunk = new ProtoChunk(
                new ChunkPos(0, 0),
                UpgradeData.EMPTY,
                OVERWORLD_HEIGHT,
                factory,
                (BlendingData) null
            );

            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState glass = Blocks.GLASS.defaultBlockState();
            BlockState water = Blocks.WATER.defaultBlockState();
            BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
            BlockState topSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP);
            BlockState botSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
            BlockState topStair = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.TOP);
            BlockState botStair = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.BOTTOM);
            BlockState[] palette = {
                air, air, air, air, air, stone, glass, water, leaves, topSlab, botSlab, topStair, botStair
            };

            // Build diverse columns: all-air, perimeter void, multi-section gaps, partial occluders.
            Random rng = new Random(0x5EED_2641L);
            LevelChunkSection[] sections = chunk.getSections();
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    if (x == 0 && z == 0) {
                        // Leave column completely air to test full-height air-section skipping.
                        continue;
                    }
                    if (x == 1 && z == 0) {
                        // Roof at y=250 with pure air down to y=-60.
                        setBlock(chunk, sections, x, 250, z, stone);
                        setBlock(chunk, sections, x, -60, z, topSlab);
                        continue;
                    }
                    if (x == 2 && z == 0) {
                        // Adjacent top slab over bottom slab edge occlusion across section boundary.
                        setBlock(chunk, sections, x, 16, z, botSlab);
                        setBlock(chunk, sections, x, 15, z, topSlab);
                        continue;
                    }
                    if (x == 3 && z == 0) {
                        // Bottom slab directly above an empty air section (tests prev != AIR on air skip).
                        setBlock(chunk, sections, x, 64, z, botSlab);
                        continue;
                    }
                    int sparseBands = 1 + rng.nextInt(4);
                    for (int b = 0; b < sparseBands; b++) {
                        // Keep y in [128, 240) completely air across the whole chunk so hasOnlyAir()
                        // section-skipping is exercised alongside mixed-occlusion sections.
                        int y = rng.nextBoolean() ? (MIN_Y + rng.nextInt(192)) : (240 + rng.nextInt(80));
                        BlockState st = palette[rng.nextInt(palette.length)];
                        if (st != air) {
                            setBlock(chunk, sections, x, y, z, st);
                        }
                    }
                }
            }

            ChunkSkyLightSources sources = new ChunkSkyLightSources(OVERWORLD_HEIGHT);
            sources.fillFrom(chunk);

            boolean prevEnabled = LightAccelState.lightAccel;
            LightAccelState.lightAccel = true;
            try {
                BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        // Probe several starting heights including top-of-world, section boundaries, and near minY.
                        int[] probeYs = { 319, 251, 128, 65, 64, 17, 16, 0, -48, -63 };
                        for (int y : probeYs) {
                            mp.set(x, y, z);
                            BlockState startState = chunk.getBlockState(mp);
                            int expected = (int) vanillaFindLowest.invokeExact(
                                sources, (BlockGetter) chunk, (BlockPos) mp, startState
                            );
                            int actual = LightAccelRuntime.findLowestSourceBelow(
                                sources, chunk, mp, startState
                            );
                            check(actual == expected,
                                "findLowestSourceBelow mismatch at (" + x + "," + y + "," + z
                                    + "): expected=" + expected + " actual=" + actual);
                        }
                    }
                }

                // When disabled, hook must return Integer.MIN_VALUE sentinel so vanilla executes.
                LightAccelState.lightAccel = false;
                mp.set(0, 319, 0);
                int sentinel = LightAccelRuntime.findLowestSourceBelow(sources, chunk, mp, air);
                check(sentinel == Integer.MIN_VALUE, "disabled hook returns MIN_VALUE sentinel");

                // When HostCoreAgent is attached, verify ThreadedLevelLightEngine coalescing,
                // barrier ordering, and bounded (>2048) drain against a fresh vanilla LevelLightEngine.
                if (LightStateHolder.class.isAssignableFrom(ThreadedLevelLightEngine.class)) {
                    testThreadedCoalescingAndBarriers(factory);
                }
            } finally {
                LightAccelState.lightAccel = prevEnabled;
            }
        }

        private static void testThreadedCoalescingAndBarriers(PalettedContainerFactory factory) throws Exception {
            ProtoChunk[] vanChunks = new ProtoChunk[9];
            ProtoChunk[] optChunks = new ProtoChunk[9];
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState torch = Blocks.TORCH.defaultBlockState();
            BlockState glowstone = Blocks.GLOWSTONE.defaultBlockState();
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int i = 0; i < 9; i++) {
                int cx = (i % 3) - 1;
                int cz = (i / 3) - 1;
                vanChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, (BlendingData) null);
                optChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, (BlendingData) null);
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        setBlock(vanChunks[i], vanChunks[i].getSections(), x, 64, z, stone);
                        setBlock(optChunks[i], optChunks[i].getSections(), x, 64, z, stone);
                    }
                }
                vanChunks[i].initializeLightSources();
                optChunks[i].initializeLightSources();
            }

            LightChunkGetter vanGetter = makeChunkGetter(vanChunks);
            LightChunkGetter optGetter = makeChunkGetter(optChunks);
            LevelLightEngine van = new LevelLightEngine(vanGetter, true, true);
            for (int i = 0; i < 9; i++) {
                ChunkPos cp = vanChunks[i].getPos();
                for (int sy = -4; sy < 20; sy++) {
                    van.updateSectionStatus(SectionPos.of(cp, sy), vanChunks[i].getSection(sy + 4).hasOnlyAir());
                }
                van.setLightEnabled(cp, true);
                van.propagateLightSources(cp);
            }
            van.runLightUpdates();

            ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "light-parity-worker");
                t.setDaemon(true);
                return t;
            });
            try {
                ConsecutiveExecutor exec = new ConsecutiveExecutor(pool, "light-parity");
                ChunkTaskDispatcher dispatcher = new ChunkTaskDispatcher(exec, pool);
                ChunkMap stubChunkMap = allocateStubChunkMap();
                ThreadedLevelLightEngine opt =
                    new ThreadedLevelLightEngine(optGetter, stubChunkMap, true, exec, dispatcher);

                LightAccelState.lightAccel = true;
                for (int i = 0; i < 9; i++) {
                    ChunkPos cp = optChunks[i].getPos();
                    for (int sy = -4; sy < 20; sy++) {
                        opt.updateSectionStatus(SectionPos.of(cp, sy), optChunks[i].getSection(sy + 4).hasOnlyAir());
                    }
                    opt.setLightEnabled(cp, true);
                    opt.propagateLightSources(cp);
                }
                drainThreaded(opt, 9);

                // Burst > 2048 unique checkBlock edits without an intervening barrier (forcing bounded
                // batching), followed by a second burst interleaved with a section status barrier.
                Random rng = new Random(0xBEEF_2641L);
                BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
                for (int n = 0; n < 2400; n++) {
                    int x = (n % 48) - 16;
                    int z = ((n / 48) % 48) - 16;
                    int y = 65 + (n / (48 * 48));
                    BlockState st = (n % 7 == 0) ? glowstone : (n % 5 == 0) ? torch : (n % 3 == 0) ? stone : air;
                    int idx = ((z >> 4) + 1) * 3 + ((x >> 4) + 1);
                    setBlock(vanChunks[idx], vanChunks[idx].getSections(), x & 15, y, z & 15, st);
                    setBlock(optChunks[idx], optChunks[idx].getSections(), x & 15, y, z & 15, st);
                    mp.set(x, y, z);
                    vanChunks[idx].getSkyLightSources().update(vanChunks[idx], x & 15, y, z & 15);
                    optChunks[idx].getSkyLightSources().update(optChunks[idx], x & 15, y, z & 15);
                    van.checkBlock(mp);
                    opt.checkBlock(mp);
                    if (n % 4 == 0) {
                        // Duplicate checkBlock to exercise coalescing dedup.
                        opt.checkBlock(mp);
                    }
                }
                // Let the bounded drain run on the background executor before issuing waitForPendingTasks.
                opt.tryScheduleUpdate();
                Thread.sleep(5);

                // Second burst with a mid-burst section status barrier.
                for (int n = 0; n < 400; n++) {
                    int x = rng.nextInt(48) - 16;
                    int z = rng.nextInt(48) - 16;
                    int y = 68 + (n % 16);
                    BlockState st = (n % 5 == 0) ? glowstone : (n % 3 == 0) ? stone : air;
                    int idx = ((z >> 4) + 1) * 3 + ((x >> 4) + 1);
                    setBlock(vanChunks[idx], vanChunks[idx].getSections(), x & 15, y, z & 15, st);
                    setBlock(optChunks[idx], optChunks[idx].getSections(), x & 15, y, z & 15, st);
                    mp.set(x, y, z);
                    vanChunks[idx].getSkyLightSources().update(vanChunks[idx], x & 15, y, z & 15);
                    optChunks[idx].getSkyLightSources().update(optChunks[idx], x & 15, y, z & 15);
                    van.checkBlock(mp);
                    opt.checkBlock(mp);
                    if (n == 200) {
                        SectionPos sp = SectionPos.of(0, 5, 0);
                        van.updateSectionStatus(sp, false);
                        opt.updateSectionStatus(sp, false);
                    }
                }
                van.runLightUpdates();
                drainThreaded(opt, 9);

                // Assert 100% bit-exact block + sky light parity across the 3x3 chunk region.
                for (int y = 56; y <= 92; y++) {
                    for (int z = -16; z < 32; z++) {
                        for (int x = -16; x < 32; x++) {
                            mp.set(x, y, z);
                            int vb = van.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            int ob = opt.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            check(vb == ob, "threaded block light mismatch at " + mp + ": van=" + vb + " opt=" + ob);
                            int vs = van.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            int os = opt.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            check(vs == os, "threaded sky light mismatch at " + mp + ": van=" + vs + " opt=" + os);
                        }
                    }
                }
                opt.close();
                dispatcher.close();
                exec.close();
            } finally {
                pool.shutdownNow();
                pool.awaitTermination(5, TimeUnit.SECONDS);
            }
        }

        private static final class StubChunkMap extends ChunkMap {
            StubChunkMap() {
                super(null, null, null, null, null, null, null, null, null, null, 0, false);
            }

            @Override
            protected IntSupplier getChunkQueueLevel(long chunkPos) {
                return () -> 33;
            }
        }

        private static ChunkMap allocateStubChunkMap() throws Exception {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field uf = unsafeCls.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
            return (ChunkMap) alloc.invoke(unsafe, StubChunkMap.class);
        }

        private static LightChunkGetter makeChunkGetter(ProtoChunk[] chunks) {
            return new LightChunkGetter() {
                @Override
                public LightChunk getChunkForLighting(int cx, int cz) {
                    if (cx < -1 || cx > 1 || cz < -1 || cz > 1) return null;
                    return chunks[(cz + 1) * 3 + (cx + 1)];
                }

                @Override
                public BlockGetter getLevel() {
                    return OVERWORLD_HEIGHT instanceof BlockGetter bg ? bg : new BlockGetter() {
                        @Override
                        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos p) {
                            return null;
                        }

                        @Override
                        public BlockState getBlockState(BlockPos p) {
                            int cx = p.getX() >> 4, cz = p.getZ() >> 4;
                            if (cx < -1 || cx > 1 || cz < -1 || cz > 1) return Blocks.AIR.defaultBlockState();
                            return chunks[(cz + 1) * 3 + (cx + 1)].getBlockState(p);
                        }

                        @Override
                        public net.minecraft.world.level.material.FluidState getFluidState(BlockPos p) {
                            return getBlockState(p).getFluidState();
                        }

                        @Override
                        public int getHeight() {
                            return HEIGHT;
                        }

                        @Override
                        public int getMinY() {
                            return MIN_Y;
                        }
                    };
                }
            };
        }

        private static void drainThreaded(ThreadedLevelLightEngine opt, int chunkCount) throws Exception {
            List<CompletableFuture<?>> futures = new ArrayList<>(chunkCount);
            for (int cz = -1; cz <= 1; cz++) {
                for (int cx = -1; cx <= 1; cx++) {
                    futures.add(opt.waitForPendingTasks(cx, cz));
                }
            }
            CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(CompletableFuture<?>[]::new));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!all.isDone()) {
                opt.tryScheduleUpdate();
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("Timed out draining ThreadedLevelLightEngine");
                }
                Thread.sleep(1);
            }
            all.join();
        }

        private static void setBlock(
            ProtoChunk chunk, LevelChunkSection[] sections, int lx, int y, int lz, BlockState state
        ) {
            int si = (y >> 4) - chunk.getMinSectionY();
            sections[si].setBlockState(lx, y & 15, lz, state, false);
        }

        @SuppressWarnings("unchecked")
        private static PalettedContainerFactory createMinimalFactory() throws Exception {
            var ctor = PalettedContainerFactory.class.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            var params = ctor.getParameterTypes();
            Object[] args = new Object[params.length];
            var blockStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY
            );
            Holder<Biome> dummyBiome = Holder.direct(null);
            net.minecraft.core.IdMap<Holder<Biome>> biomeIdMap = new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(Holder<Biome> v) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(int id) {
                    return dummyBiome;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return java.util.Collections.singletonList(dummyBiome).iterator();
                }
            };
            var biomeStrategy = net.minecraft.world.level.chunk.Strategy.createForBiomes(biomeIdMap);
            for (int i = 0; i < params.length; i++) {
                Class<?> pt = params[i];
                if (pt == net.minecraft.world.level.chunk.Strategy.class) {
                    args[i] = (i == 0) ? blockStrategy : biomeStrategy;
                } else if (pt == BlockState.class) {
                    args[i] = Blocks.AIR.defaultBlockState();
                } else if (pt == Holder.class) {
                    args[i] = dummyBiome;
                } else if (pt == com.mojang.serialization.Codec.class) {
                    args[i] = null;
                }
            }
            return (PalettedContainerFactory) ctor.newInstance(args);
        }
    }

    public static void main(String[] args) throws Throwable {
        testCompileOnlyStateAndClassload();
        if (hasBootstrapRuntimeDeps()) {
            BootstrapRunner.run();
            System.out.println("[LightAccelParityTest] PASS (" + checks + " checks, with Bootstrap)");
        } else {
            System.out.println("[LightAccelParityTest] PASS (" + checks
                + " checks, compile-only CP; set MARROW_MC264_RUNTIME_CP for Bootstrap parity)");
        }
    }
}
