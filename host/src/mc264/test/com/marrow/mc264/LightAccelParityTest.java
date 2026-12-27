package com.marrow.mc264;

import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCallCodec;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.Mc264LightAccelHooks.CowStateHolder;
import com.marrow.hostcore.Mc264LightAccelHooks.LightEngineBridge;
import com.marrow.hostcore.Mc264LightAccelHooks.LightStateHolder;
import com.marrow.hostcore.NativeBackend;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntSupplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.Shapes;

/**
 * Verifies {@link LightAccelState} defaults/kill-switches and {@code CowBuckets} snapshot
 * isolation on a compile-only classpath and, when full Minecraft runtime dependencies are
 * present, checks bit-exact parity of:
 * <ul>
 *   <li>{@link LightAccelRuntime#findLowestSourceBelow} (toggling {@code lightAccel = false}
 *       around vanilla calls so {@code -javaagent} runs never compare the hook against itself);</li>
 *   <li>{@link ThreadedLevelLightEngine} coalescing, barriers, ordering, and {@code close()}
 *       cleanup against a vanilla {@link LevelLightEngine};</li>
 *   <li>Full-suite {@link LevelLightEngine} parity (64-bucket COW storage + split in-place
 *       Block/Sky BFS + {@code onLightUpdate} section notifications + {@code visibleSectionData}
 *       reference swap for {@code RenderpearlFrameAccel});</li>
 *   <li>{@link Mc264BlockExtras#IMITATE_LIGHT} modded block light emission parity between
 *       vanilla {@link BlockLightEngine} and the accelerated Block BFS path.</li>
 * </ul>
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

    /** Pure bit-packing identical to {@code SectionPos.asLong} without loading {@code Vec3i.<clinit>}. */
    private static long packSecPos(int cx, int sy, int cz) {
        return (((long) cx & 0x3FFFFFL) << 42) | ((long) sy & 0xFFFFFL) | (((long) cz & 0x3FFFFFL) << 20);
    }

    private static void testCompileOnlyStateAndCowBuckets() {
        if (!LightAccelState.FORCE) {
            check(!LightAccelState.lightAccel, "lightAccel defaults to false");
        }
        Set<String> disabled = LightAccelState.parseDisableSet(
            "light_sky_height, LIGHT_THREADED , light_cow, light_block_bfs, light_sky_bfs ");
        check(disabled.equals(Set.of(
            "light_sky_height", "light_threaded", "light_cow", "light_block_bfs", "light_sky_bfs")),
            "parseDisableSet normalizes all 5 tokens");
        check(LightAccelState.parseDisableSet("").isEmpty(), "empty disable set");
        check(LightAccelState.parseDisableSet(null).isEmpty(), "null disable set");
        check(LightAccelRuntime.MAX_COALESCED_PER_BATCH == 2048, "slice cap is 2048");
        check(LightAccelRuntime.MAX_PENDING_BLOCKS == 65_536, "pending cap is 65536");
        LightAccelState.resetStats();
        String s = LightAccelState.statsSummary();
        check(s.contains("skyHeight("), "statsSummary includes skyHeight");
        check(s.contains("threaded("), "statsSummary includes threaded");
        check(s.contains("cow("), "statsSummary includes cow");
        check(s.contains("bfs("), "statsSummary includes bfs");

        // Compile-only ChunkBucket dedup, negative/extreme Y round-trip, linear->bitset promotion,
        // multi-section extraSecBits, pool recycling, and post-flush byChunk re-seeding (A -> B -> flush -> A -> B -> A).
        LightAccelRuntime.ThreadedState st = new LightAccelRuntime.ThreadedState();
        LightAccelRuntime.ChunkBucket b = st.borrowBucket(-3, 5, 0L);
        int[] testYs = { -2048, -64, -1, 0, 15, 16, 64, 319, 2047 };
        for (int i = 0; i < testYs.length; i++) {
            int y = testYs[i];
            int lx = i & 15;
            int lz = (i * 3) & 15;
            int lk = ((y & 0xFFF) << 8) | (lz << 4) | lx;
            int secIdx = ((y & 15) << 8) | (lz << 4) | lx;
            check(b.add(lk, y >> 4, secIdx, st), "linear add unique y=" + y);
            check(!b.add(lk, y >> 4, secIdx, st), "linear dedup duplicate y=" + y);
        }
        check(b.firstSecBits == null, "stays in linear mode below 16 entries");
        for (int i = 0; i < 40; i++) {
            int y = (i % 2 == 0) ? (-64 + (i % 16)) : (304 + (i % 16));
            int lx = (i + 1) & 15;
            int lz = (i * 5) & 15;
            int lk = ((y & 0xFFF) << 8) | (lz << 4) | lx;
            int secIdx = ((y & 15) << 8) | (lz << 4) | lx;
            b.add(lk, y >> 4, secIdx, st);
            check(!b.add(lk, y >> 4, secIdx, st), "bitset dedup duplicate i=" + i);
        }
        check(b.firstSecBits != null && b.extraSecBits != null, "promoted to multi-section bitsets");
        LightAccelRuntime.FlushedChunk fc = b.detachAndRecycleBitsets(st);
        check(fc.cx == -3 && fc.cz == 5 && fc.size >= testYs.length, "detached FlushedChunk preserves coords/size");
        for (int i = 0; i < testYs.length; i++) {
            int k = fc.keys[i];
            check(((k << 12) >> 20) == testYs[i], "sign-extended Y round-trip for y=" + testYs[i]);
            check((k & 15) == (i & 15), "lx round-trip");
            check(((k >>> 4) & 15) == ((i * 3) & 15), "lz round-trip");
        }
        check(st.bitsetPoolSize > 0, "recycled bitsets into pool on detach");
        st.returnBucket(b);
        check(st.bucketPoolSize == 1, "recycled bucket into pool");

        // Regression: after clearing a non-null byChunk map, A -> B -> A must reuse A's bucket (no duplicate).
        LightAccelRuntime.ChunkBucket a1 = st.getOrCreateBucket(1, 2, 101L);
        LightAccelRuntime.ChunkBucket b1 = st.getOrCreateBucket(3, 4, 202L);
        check(a1 != b1 && st.activeCount == 2 && st.byChunk != null, "first multi-chunk wave populates byChunk");
        st.active[0] = null;
        st.active[1] = null;
        st.activeCount = 0;
        st.lastBucket = null;
        st.lastChunkKey = Long.MIN_VALUE;
        st.byChunk.clear();
        LightAccelRuntime.ChunkBucket a2 = st.getOrCreateBucket(1, 2, 101L);
        LightAccelRuntime.ChunkBucket b2 = st.getOrCreateBucket(3, 4, 202L);
        LightAccelRuntime.ChunkBucket a2Again = st.getOrCreateBucket(1, 2, 101L);
        check(a2 != b2 && a2Again == a2 && st.activeCount == 2, "post-flush A -> B -> A reuses active[0] bucket");

        // Compile-only CowBuckets 64-bucket persistent COW isolation and clean-snapshot reuse.
        LightAccelRuntime.CowBuckets live = new LightAccelRuntime.CowBuckets();
        long k1 = packSecPos(3, 4, -2);
        long k2 = packSecPos(3, 5, -2);
        long k3 = packSecPos(-7, 2, 11);
        check(LightAccelRuntime.CowBuckets.bucketOf(k1) == LightAccelRuntime.CowBuckets.bucketOf(k2),
            "vertical sections in the same column hash to the same bucket");

        DataLayer d1 = new DataLayer(5);
        DataLayer d2 = new DataLayer(9);
        DataLayer d3 = new DataLayer(12);
        live.put(k1, d1);
        live.put(k2, d2);
        live.put(k3, d3);
        check(live.contains(k1) && live.get(k1) == d1, "CowBuckets put/get k1");
        check(live.get(k3) == d3, "CowBuckets put/get k3");

        LightAccelRuntime.CowBuckets snap1 = live.snapshot();
        check(snap1.get(k1) == d1 && snap1.get(k2) == d2 && snap1.get(k3) == d3, "snap1 sees all entries");

        // Clean snapshot with zero writes reuses the exact backing array reference.
        LightAccelRuntime.CowBuckets snapClean = live.snapshot();
        check(snapClean.buckets == snap1.buckets, "clean snapshot reuses bucket array zero-copy");

        // Mutating k1 via copyDataLayer isolates snap1 while sharing untouched bucket of k3.
        DataLayer d1Copy = live.copyDataLayer(k1);
        check(d1Copy != d1, "copyDataLayer returns a fresh DataLayer");
        d1Copy.set(0, 0, 0, 15);
        check(snap1.get(k1).get(0, 0, 0) == 5, "snap1 retains old DataLayer for k1");
        check(live.get(k1).get(0, 0, 0) == 15, "live sees updated DataLayer for k1");

        LightAccelRuntime.CowBuckets snap2 = live.snapshot();
        check(snap2.get(k1).get(0, 0, 0) == 15, "snap2 sees updated k1");
        check(snap1.get(k1).get(0, 0, 0) == 5, "snap1 unaffected by snap2");
        int b1Idx = LightAccelRuntime.CowBuckets.bucketOf(k1);
        int b3Idx = LightAccelRuntime.CowBuckets.bucketOf(k3);
        if (b1Idx != b3Idx) {
            check(snap2.buckets[b3Idx] == snap1.buckets[b3Idx], "untouched bucket shares map reference across snapshots");
            check(snap2.buckets[b1Idx] != snap1.buckets[b1Idx], "dirty bucket clones map for new snapshot");
        }

        // Removing k3 isolates snap2 from live removal.
        check(live.remove(k3) == d3, "remove returns previous DataLayer");
        check(!live.contains(k3), "live no longer contains removed key");
        check(snap2.contains(k3) && snap2.get(k3) == d3, "snap2 still contains k3 after live removal");
    }

    private static final class BootstrapRunner {
        private static final int MIN_Y = -64;
        private static final int HEIGHT = 384;

        private static final LevelHeightAccessor OVERWORLD_HEIGHT = new LevelHeightAccessor() {
            @Override public int getHeight() { return HEIGHT; }
            @Override public int getMinY() { return MIN_Y; }
        };

        static boolean run() throws Throwable {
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
                new ChunkPos(0, 0), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, (BlendingData) null);

            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState caveAir = Blocks.CAVE_AIR.defaultBlockState();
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

            Random rng = new Random(0x5EED_2641L);
            LevelChunkSection[] sections = chunk.getSections();
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    if (x == 0 && z == 0) {
                        // All-air column with CAVE_AIR inside the [128, 240) air-only band.
                        setBlock(chunk, sections, x, 160, z, caveAir);
                        continue;
                    }
                    if (x == 1 && z == 0) {
                        setBlock(chunk, sections, x, 250, z, stone);
                        setBlock(chunk, sections, x, -60, z, topSlab);
                        continue;
                    }
                    if (x == 2 && z == 0) {
                        setBlock(chunk, sections, x, 16, z, botSlab);
                        setBlock(chunk, sections, x, 15, z, topSlab);
                        continue;
                    }
                    if (x == 3 && z == 0) {
                        // Bottom slab directly above an empty air section (y=240 above [128,240)).
                        setBlock(chunk, sections, x, 240, z, botSlab);
                        continue;
                    }
                    if (x == 4 && z == 0) {
                        // Bottom slab at exact MIN_Y (-64), directly above minYMinus1 (-65).
                        setBlock(chunk, sections, x, MIN_Y, z, botSlab);
                        continue;
                    }
                    int sparseBands = 1 + rng.nextInt(4);
                    for (int b = 0; b < sparseBands; b++) {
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
            int minYMinus1 = MIN_Y - 1;

            boolean prevEnabled = LightAccelState.lightAccel;
            try {
                BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
                int[] probeYs = { 320, 319, 251, 240, 128, 65, 64, 17, 16, 0, -48, -63, -64 };
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        for (int y : probeYs) {
                            mp.set(x, y, z);
                            BlockState startState = chunk.getBlockState(mp);
                            // Disable hook so vanillaFindLowest always executes unmodified vanilla code.
                            LightAccelState.lightAccel = false;
                            int expected = (int) vanillaFindLowest.invokeExact(
                                sources, (BlockGetter) chunk, (BlockPos) mp, startState);
                            LightAccelState.lightAccel = true;
                            int actual = LightAccelRuntime.findLowestSourceBelow(
                                minYMinus1, chunk, mp, startState);
                            check(actual == expected,
                                "findLowestSourceBelow mismatch at (" + x + "," + y + "," + z
                                    + "): expected=" + expected + " actual=" + actual);
                        }
                    }
                }

                // Sentinel checks: disabled, null args, MIN_VALUE minY.
                LightAccelState.lightAccel = false;
                mp.set(0, 319, 0);
                check(LightAccelRuntime.findLowestSourceBelow(minYMinus1, chunk, mp, air) == Integer.MIN_VALUE,
                    "disabled hook returns MIN_VALUE");
                LightAccelState.lightAccel = true;
                check(LightAccelRuntime.findLowestSourceBelow(Integer.MIN_VALUE, chunk, mp, air) == Integer.MIN_VALUE,
                    "MIN_VALUE minY falls through");
                check(LightAccelRuntime.findLowestSourceBelow(minYMinus1, chunk, null, air) == Integer.MIN_VALUE,
                    "null startPos falls through");
                check(LightAccelRuntime.findLowestSourceBelow(minYMinus1, chunk, mp, null) == Integer.MIN_VALUE,
                    "null startState falls through");

                boolean agentAttached = false;
                if (LightStateHolder.class.isAssignableFrom(ThreadedLevelLightEngine.class)) {
                    agentAttached = true;
                    testThreadedCoalescingAndBarriers(factory);
                }
                if (CowStateHolder.class.isAssignableFrom(DataLayerStorageMap.class)
                    && LightEngineBridge.class.isAssignableFrom(LightEngine.class)) {
                    agentAttached = true;
                    testFullEngineSuiteParity(factory);
                    testImitateLightParity();
                }
                return agentAttached;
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
                vanChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, null);
                optChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, null);
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        setBlock(vanChunks[i], vanChunks[i].getSections(), x, 64, z, stone);
                        setBlock(optChunks[i], optChunks[i].getSections(), x, 64, z, stone);
                    }
                }
                vanChunks[i].initializeLightSources();
                optChunks[i].initializeLightSources();
            }

            // Construct and run vanilla reference engine with lightAccel = false.
            LightAccelState.lightAccel = false;
            LevelLightEngine van = new LevelLightEngine(makeChunkGetter(vanChunks, null), true, true);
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
                LightAccelState.lightAccel = true;
                ThreadedLevelLightEngine opt =
                    new ThreadedLevelLightEngine(makeChunkGetter(optChunks, null), stubChunkMap, true, exec, dispatcher);

                for (int i = 0; i < 9; i++) {
                    ChunkPos cp = optChunks[i].getPos();
                    for (int sy = -4; sy < 20; sy++) {
                        opt.updateSectionStatus(SectionPos.of(cp, sy), optChunks[i].getSection(sy + 4).hasOnlyAir());
                    }
                    opt.setLightEnabled(cp, true);
                    opt.propagateLightSources(cp);
                }
                // Immediately enqueue a checkBlock right after setLightEnabled (without draining first)
                // to verify no priority inversion ahead of chunk-priority setLightEnabled.
                setBlock(vanChunks[4], vanChunks[4].getSections(), 8, 65, 8, glowstone);
                setBlock(optChunks[4], optChunks[4].getSections(), 8, 65, 8, glowstone);
                LightAccelState.lightAccel = false;
                van.checkBlock(new BlockPos(8, 65, 8));
                van.runLightUpdates();

                LightAccelState.lightAccel = true;
                opt.checkBlock(new BlockPos(8, 65, 8));
                check(LightAccelRuntime.pendingCountForTest(opt) == 1, "checkBlock buffered before flush");
                drainThreaded(opt);
                check(LightAccelRuntime.pendingCountForTest(opt) == 0, "pending cleared after drain");

                // Burst > 2048 unique checkBlock edits (forcing multi-slice batching + dedup) + mid-burst barrier.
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
                    LightAccelState.lightAccel = false;
                    vanChunks[idx].getSkyLightSources().update(vanChunks[idx], x & 15, y, z & 15);
                    van.checkBlock(mp);
                    LightAccelState.lightAccel = true;
                    optChunks[idx].getSkyLightSources().update(optChunks[idx], x & 15, y, z & 15);
                    opt.checkBlock(mp);
                    if (n % 4 == 0) {
                        opt.checkBlock(mp);
                    }
                }
                opt.tryScheduleUpdate();
                check(LightAccelRuntime.pendingCountForTest(opt) == 0, "tryScheduleUpdate flushes pending");

                for (int n = 0; n < 400; n++) {
                    int x = rng.nextInt(48) - 16;
                    int z = rng.nextInt(48) - 16;
                    int y = (n % 8 == 0) ? (-64 + (n % 16)) : (68 + (n % 16));
                    BlockState st = (n % 5 == 0) ? glowstone : (n % 3 == 0) ? stone : air;
                    int idx = ((z >> 4) + 1) * 3 + ((x >> 4) + 1);
                    setBlock(vanChunks[idx], vanChunks[idx].getSections(), x & 15, y, z & 15, st);
                    setBlock(optChunks[idx], optChunks[idx].getSections(), x & 15, y, z & 15, st);
                    mp.set(x, y, z);
                    LightAccelState.lightAccel = false;
                    vanChunks[idx].getSkyLightSources().update(vanChunks[idx], x & 15, y, z & 15);
                    van.checkBlock(mp);
                    LightAccelState.lightAccel = true;
                    optChunks[idx].getSkyLightSources().update(optChunks[idx], x & 15, y, z & 15);
                    opt.checkBlock(mp);
                    if (n == 200) {
                        SectionPos sp = SectionPos.of(0, 5, 0);
                        LightAccelState.lightAccel = false;
                        van.updateSectionStatus(sp, false);
                        LightAccelState.lightAccel = true;
                        opt.updateSectionStatus(sp, false);
                        check(LightAccelRuntime.pendingCountForTest(opt) == 0, "barrier flushes pending");
                    }
                }
                LightAccelState.lightAccel = false;
                van.runLightUpdates();
                LightAccelState.lightAccel = true;
                drainThreaded(opt);

                for (int y = -64; y <= -48; y++) {
                    for (int z = -16; z < 32; z++) {
                        for (int x = -16; x < 32; x++) {
                            mp.set(x, y, z);
                            int vb = van.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            int ob = opt.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            check(vb == ob, "neg-y block light mismatch at " + mp + ": van=" + vb + " opt=" + ob);
                            int vs = van.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            int os = opt.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            check(vs == os, "neg-y sky light mismatch at " + mp + ": van=" + vs + " opt=" + os);
                        }
                    }
                }
                for (int y = 56; y <= 92; y++) {
                    for (int z = -16; z < 32; z++) {
                        for (int x = -16; x < 32; x++) {
                            mp.set(x, y, z);
                            LightAccelState.lightAccel = false;
                            int vb = van.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            int vs = van.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            LightAccelState.lightAccel = true;
                            int ob = opt.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                            int os = opt.getLayerListener(LightLayer.SKY).getLightValue(mp);
                            check(vb == ob, "block light mismatch at " + mp + ": van=" + vb + " opt=" + ob);
                            check(vs == os, "sky light mismatch at " + mp + ": van=" + vs + " opt=" + os);
                        }
                    }
                }

                // close() clears any remaining buffered positions without throwing.
                opt.checkBlock(new BlockPos(0, 70, 0));
                check(LightAccelRuntime.pendingCountForTest(opt) == 1, "buffered before close");
                opt.close();
                check(LightAccelRuntime.pendingCountForTest(opt) == 0, "close clears pending");
                dispatcher.close();
                exec.close();
            } finally {
                pool.shutdownNow();
                pool.awaitTermination(5, TimeUnit.SECONDS);
            }
        }

        /**
         * Verifies bit-exact parity of the full suite (64-bucket COW storage + split Block/Sky BFS)
         * across 1,500 mixed partial-block, skylight, and emitter edits, asserting identical block/sky
         * light values, identical sorted {@code onLightUpdate} section notifications, and fresh
         * {@code visibleSectionData} references on commit (required by {@code RenderpearlFrameAccel}).
         */
        private static void testFullEngineSuiteParity(PalettedContainerFactory factory) throws Exception {
            ProtoChunk[] vanChunks = new ProtoChunk[9];
            ProtoChunk[] optChunks = new ProtoChunk[9];
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState glass = Blocks.GLASS.defaultBlockState();
            BlockState water = Blocks.WATER.defaultBlockState();
            BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
            BlockState torch = Blocks.TORCH.defaultBlockState();
            BlockState glowstone = Blocks.GLOWSTONE.defaultBlockState();
            BlockState topSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP);
            BlockState botSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
            BlockState topStair = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.TOP);
            BlockState botStair = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.BOTTOM);
            BlockState[] palette = {
                air, air, air, stone, glass, water, leaves, torch, glowstone,
                topSlab, botSlab, topStair, botStair
            };

            for (int i = 0; i < 9; i++) {
                int cx = (i % 3) - 1;
                int cz = (i / 3) - 1;
                vanChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, null);
                optChunks[i] = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, OVERWORLD_HEIGHT, factory, null);
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        setBlock(vanChunks[i], vanChunks[i].getSections(), x, 64, z, stone);
                        setBlock(optChunks[i], optChunks[i].getSections(), x, 64, z, stone);
                    }
                }
                vanChunks[i].initializeLightSources();
                optChunks[i].initializeLightSources();
            }

            Set<String> vanNotifs = new TreeSet<>();
            Set<String> optNotifs = new TreeSet<>();

            LightAccelState.lightAccel = false;
            LevelLightEngine van = new LevelLightEngine(makeChunkGetter(vanChunks, vanNotifs), true, true);
            for (int i = 0; i < 9; i++) {
                ChunkPos cp = vanChunks[i].getPos();
                for (int sy = -4; sy < 20; sy++) {
                    van.updateSectionStatus(SectionPos.of(cp, sy), vanChunks[i].getSection(sy + 4).hasOnlyAir());
                }
                van.setLightEnabled(cp, true);
                van.propagateLightSources(cp);
            }
            van.runLightUpdates();

            LightAccelState.lightAccel = true;
            LevelLightEngine opt = new LevelLightEngine(makeChunkGetter(optChunks, optNotifs), true, true);
            for (int i = 0; i < 9; i++) {
                ChunkPos cp = optChunks[i].getPos();
                for (int sy = -4; sy < 20; sy++) {
                    opt.updateSectionStatus(SectionPos.of(cp, sy), optChunks[i].getSection(sy + 4).hasOnlyAir());
                }
                opt.setLightEnabled(cp, true);
                opt.propagateLightSources(cp);
            }
            opt.runLightUpdates();

            // Verify RenderpearlFrameAccel visibleSectionData reference swap contract on commit.
            Field fBlockEngine = LevelLightEngine.class.getDeclaredField("blockEngine");
            fBlockEngine.setAccessible(true);
            Field fStorage = LightEngine.class.getDeclaredField("storage");
            fStorage.setAccessible(true);
            Field fVis = LayerLightSectionStorage.class.getDeclaredField("visibleSectionData");
            fVis.setAccessible(true);
            Object optBlockStorage = fStorage.get(fBlockEngine.get(opt));
            Object visBefore = fVis.get(optBlockStorage);

            Random rng = new Random(0xC0DE_2641L);
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            for (int wave = 0; wave < 30; wave++) {
                vanNotifs.clear();
                optNotifs.clear();
                for (int e = 0; e < 50; e++) {
                    int x = rng.nextInt(48) - 16;
                    int z = rng.nextInt(48) - 16;
                    int y = 52 + rng.nextInt(48);
                    BlockState st = palette[rng.nextInt(palette.length)];
                    int idx = ((z >> 4) + 1) * 3 + ((x >> 4) + 1);
                    setBlock(vanChunks[idx], vanChunks[idx].getSections(), x & 15, y, z & 15, st);
                    setBlock(optChunks[idx], optChunks[idx].getSections(), x & 15, y, z & 15, st);
                    SectionPos sp = SectionPos.of(x >> 4, y >> 4, z >> 4);
                    boolean emptyNow = vanChunks[idx].getSection((y >> 4) + 4).hasOnlyAir();
                    mp.set(x, y, z);

                    LightAccelState.lightAccel = false;
                    vanChunks[idx].getSkyLightSources().update(vanChunks[idx], x & 15, y, z & 15);
                    van.updateSectionStatus(sp, emptyNow);
                    van.checkBlock(mp);

                    LightAccelState.lightAccel = true;
                    optChunks[idx].getSkyLightSources().update(optChunks[idx], x & 15, y, z & 15);
                    opt.updateSectionStatus(sp, emptyNow);
                    opt.checkBlock(mp);
                }

                LightAccelState.lightAccel = false;
                van.runLightUpdates();
                LightAccelState.lightAccel = true;
                opt.runLightUpdates();

                check(vanNotifs.equals(optNotifs),
                    "onLightUpdate notification set mismatch on wave " + wave
                        + ": van=" + vanNotifs.size() + " opt=" + optNotifs.size());
            }

            Object visAfter = fVis.get(optBlockStorage);
            if (!LightAccelState.DISABLE_COW) {
                check(visBefore != visAfter,
                    "visibleSectionData reference swaps on commit for RenderpearlFrameAccel");
                check(((CowStateHolder) visAfter).marrow$getCowState() != null,
                    "COW state attached to visibleSectionData");
            }

            for (int y = 32; y <= 112; y++) {
                for (int z = -16; z < 32; z++) {
                    for (int x = -16; x < 32; x++) {
                        mp.set(x, y, z);
                        LightAccelState.lightAccel = false;
                        int vb = van.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                        int vs = van.getLayerListener(LightLayer.SKY).getLightValue(mp);
                        LightAccelState.lightAccel = true;
                        int ob = opt.getLayerListener(LightLayer.BLOCK).getLightValue(mp);
                        int os = opt.getLayerListener(LightLayer.SKY).getLightValue(mp);
                        check(vb == ob, "suite block light mismatch at " + mp + ": van=" + vb + " opt=" + ob);
                        check(vs == os, "suite sky light mismatch at " + mp + ": van=" + vs + " opt=" + os);
                    }
                }
            }
        }

        /**
         * Verifies that the accelerated {@link BlockLightEngine} BFS honors
         * {@link Mc264BlockExtras#IMITATE_LIGHT} per-position overrides identically to vanilla
         * (base-0 {@link MarrowBlock} imitating 15, base-15 {@link MarrowBlock} imitating 0,
         * and clearing overrides back to base emission).
         */
        private static void testImitateLightParity() throws Exception {
            Path tmpDir = Files.createTempDirectory("marrow-light-imitate-test");
            Mc264BlockExtras.reset();
            Field fr = MappedRegistry.class.getDeclaredField("frozen");
            fr.setAccessible(true);
            Field ih = MappedRegistry.class.getDeclaredField("unregisteredIntrusiveHolders");
            ih.setAccessible(true);
            boolean prevFrozen = fr.getBoolean(BuiltInRegistries.BLOCK);
            Object prevIntrusive = ih.get(BuiltInRegistries.BLOCK);
            try {
                fr.setBoolean(BuiltInRegistries.BLOCK, false);
                ih.set(BuiltInRegistries.BLOCK, new IdentityHashMap<>());

                HostCoreRuntime rt = new HostCoreRuntime(
                    NativeBackend.create(), tmpDir, HostAbi.MC_26_4_1, true, false, true);
                Mc264Adapter adapter = new Mc264Adapter(rt);

                MarrowBlock dimFacade = new MarrowBlock(
                    9001,
                    BlockBehaviour.Properties.of().setId(ResourceKey.create(
                        Registries.BLOCK, Identifier.parse("light_parity:dim_facade"))),
                    false, Shapes.block(), Shapes.block(), rt);
                MarrowBlock brightFacade = new MarrowBlock(
                    9002,
                    BlockBehaviour.Properties.of()
                        .setId(ResourceKey.create(Registries.BLOCK, Identifier.parse("light_parity:bright_facade")))
                        .lightLevel(_ -> 15),
                    false, Shapes.block(), Shapes.block(), rt);

                BlockState dimState = dimFacade.defaultBlockState();
                BlockState brightState = brightFacade.defaultBlockState();
                BlockState glowstone = Blocks.GLOWSTONE.defaultBlockState();
                BlockState stone = Blocks.STONE.defaultBlockState();

                ImitateLevel lvl = allocateImitateLevel();
                BlockPos posDim = new BlockPos(4, 70, 4);
                BlockPos posBright = new BlockPos(12, 70, 12);
                lvl.blocks.put(posDim.asLong(), dimState);
                lvl.blocks.put(posBright.asLong(), brightState);

                LightChunkGetter getter = makeMapLightChunkGetter(lvl);
                ChunkPos cp0 = new ChunkPos(0, 0);

                LightAccelState.lightAccel = false;
                BlockLightEngine van = new BlockLightEngine(getter);
                van.updateSectionStatus(SectionPos.of(0, 4, 0), false);
                van.setLightEnabled(cp0, true);
                van.runLightUpdates();

                LightAccelState.lightAccel = true;
                BlockLightEngine opt = new BlockLightEngine(getter);
                opt.updateSectionStatus(SectionPos.of(0, 4, 0), false);
                opt.setLightEnabled(cp0, true);
                opt.runLightUpdates();

                // 1. Base-0 MarrowBlock imitates glowstone (15); base-15 MarrowBlock imitates stone (0).
                check(setImitate(adapter, 0, posDim, Block.getId(glowstone), Mc264BlockExtras.IMITATE_LIGHT, 1),
                    "set posDim imitate glowstone (15)");
                check(setImitate(adapter, 0, posBright, Block.getId(stone), Mc264BlockExtras.IMITATE_LIGHT, 1),
                    "set posBright imitate stone (0)");
                check(Mc264BlockExtras.getBlockLightEmission(dimState, getter, posDim.asLong()) == 15,
                    "Mc264BlockExtras resolves posDim -> 15");
                check(Mc264BlockExtras.getBlockLightEmission(brightState, getter, posBright.asLong()) == 0,
                    "Mc264BlockExtras resolves posBright -> 0");

                LightAccelState.lightAccel = false;
                van.checkBlock(posDim);
                van.checkBlock(posBright);
                van.runLightUpdates();
                LightAccelState.lightAccel = true;
                opt.checkBlock(posDim);
                opt.checkBlock(posBright);
                opt.runLightUpdates();

                check(opt.getLightValue(posDim) == 15, "accelerated BLE honors IMITATE_LIGHT 0 -> 15");
                check(opt.getLightValue(posDim.above()) == 14, "accelerated BLE propagates IMITATE_LIGHT 14");
                check(opt.getLightValue(posBright) == 0, "accelerated BLE honors IMITATE_LIGHT 15 -> 0");
                assertBlockSectionEqual(van, opt, 4);

                // 2. Clear both overrides: posDim drops 15 -> 0, posBright rises 0 -> 15.
                check(setImitate(adapter, 0, posDim, 0, 0, 1), "clear posDim imitate");
                check(setImitate(adapter, 0, posBright, 0, 0, 1), "clear posBright imitate");

                LightAccelState.lightAccel = false;
                van.checkBlock(posDim);
                van.checkBlock(posBright);
                van.runLightUpdates();
                LightAccelState.lightAccel = true;
                opt.checkBlock(posDim);
                opt.checkBlock(posBright);
                opt.runLightUpdates();

                check(opt.getLightValue(posDim) == 0, "accelerated BLE clears IMITATE_LIGHT 15 -> 0");
                check(opt.getLightValue(posBright) == 15, "accelerated BLE restores base light 0 -> 15");
                check(opt.getLightValue(posBright.above()) == 14, "accelerated BLE propagates restored light 14");
                assertBlockSectionEqual(van, opt, 4);
            } finally {
                ih.set(BuiltInRegistries.BLOCK, prevIntrusive);
                fr.setBoolean(BuiltInRegistries.BLOCK, prevFrozen);
                Mc264BlockExtras.reset();
                deleteTreeQuiet(tmpDir);
            }
        }

        private static void assertBlockSectionEqual(BlockLightEngine van, BlockLightEngine opt, int sy) {
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            int yBase = sy << 4;
            for (int y = yBase; y < yBase + 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        mp.set(x, y, z);
                        LightAccelState.lightAccel = false;
                        int vb = van.getLightValue(mp);
                        LightAccelState.lightAccel = true;
                        int ob = opt.getLightValue(mp);
                        check(vb == ob, "IMITATE_LIGHT parity mismatch at " + mp + ": van=" + vb + " opt=" + ob);
                    }
                }
            }
        }

        private static boolean setImitate(
            Mc264Adapter ad, int dim, BlockPos pos, int stateId, int flags, int ownerSlot
        ) {
            byte[] in = new byte[32];
            HostCallCodec.putLe32(in, 0, dim);
            HostCallCodec.putLe32(in, 4, pos.getX());
            HostCallCodec.putLe32(in, 8, pos.getY());
            HostCallCodec.putLe32(in, 12, pos.getZ());
            HostCallCodec.putLe32(in, 16, stateId);
            HostCallCodec.putLe32(in, 20, Float.floatToRawIntBits(0.0f));
            HostCallCodec.putLe32(in, 24, flags);
            HostCallCodec.putLe32(in, 28, ownerSlot);
            byte[] out = new byte[1];
            int rc = Mc264BlockExtras.handleHostCall(
                ad, HostCallCodec.HC_SET_BLOCK_IMITATE, in, in.length, out, out.length);
            return rc == 1 && out[0] == 1;
        }

        private static final class ImitateLevel extends ServerLevel {
            Map<Long, BlockState> blocks;

            ImitateLevel() {
                super(null, null, null, null, null, null, null, false);
            }

            @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
            @Override public boolean isClientSide() { return false; }
            @Override public int getHeight() { return HEIGHT; }
            @Override public int getMinY() { return MIN_Y; }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                BlockState s = blocks.get(pos.asLong());
                return s != null ? s : Blocks.AIR.defaultBlockState();
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return getBlockState(pos).getFluidState();
            }
        }

        private static ImitateLevel allocateImitateLevel() throws Exception {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field uf = unsafeCls.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
            ImitateLevel lvl = (ImitateLevel) alloc.invoke(unsafe, ImitateLevel.class);
            lvl.blocks = new HashMap<>();
            return lvl;
        }

        private static LightChunkGetter makeMapLightChunkGetter(ImitateLevel lvl) {
            ChunkSkyLightSources skySources = new ChunkSkyLightSources(OVERWORLD_HEIGHT);
            LightChunk singleChunk = new LightChunk() {
                @Override
                public void findBlockLightSources(BiConsumer<BlockPos, BlockState> consumer) {
                    for (Map.Entry<Long, BlockState> e : lvl.blocks.entrySet()) {
                        if (e.getValue().getLightEmission() > 0) {
                            consumer.accept(BlockPos.of(e.getKey()), e.getValue());
                        }
                    }
                }

                @Override public ChunkSkyLightSources getSkyLightSources() { return skySources; }
                @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
                @Override public BlockState getBlockState(BlockPos pos) { return lvl.getBlockState(pos); }
                @Override public FluidState getFluidState(BlockPos pos) { return lvl.getFluidState(pos); }
                @Override public int getHeight() { return HEIGHT; }
                @Override public int getMinY() { return MIN_Y; }
            };
            return new LightChunkGetter() {
                @Override
                public LightChunk getChunkForLighting(int cx, int cz) {
                    return (cx == 0 && cz == 0) ? singleChunk : null;
                }

                @Override
                public BlockGetter getLevel() {
                    return lvl;
                }
            };
        }

        private static void deleteTreeQuiet(Path root) {
            if (root == null || !Files.exists(root)) return;
            try (var walk = Files.walk(root)) {
                walk.sorted(Collections.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // Best-effort temp directory cleanup in test.
                    }
                });
            } catch (Exception ignored) {
                // Best-effort temp directory cleanup in test.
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

        private static LightChunkGetter makeChunkGetter(ProtoChunk[] chunks, Set<String> notifs) {
            return new LightChunkGetter() {
                @Override
                public LightChunk getChunkForLighting(int cx, int cz) {
                    if (cx < -1 || cx > 1 || cz < -1 || cz > 1) return null;
                    return chunks[(cz + 1) * 3 + (cx + 1)];
                }

                @Override
                public void onLightUpdate(LightLayer layer, SectionPos pos) {
                    if (notifs != null) {
                        notifs.add(layer.name() + ":" + pos.asLong());
                    }
                }

                @Override
                public BlockGetter getLevel() {
                    return new BlockGetter() {
                        @Override public BlockEntity getBlockEntity(BlockPos p) { return null; }
                        @Override public BlockState getBlockState(BlockPos p) {
                            int cx = p.getX() >> 4, cz = p.getZ() >> 4;
                            if (cx < -1 || cx > 1 || cz < -1 || cz > 1) return Blocks.AIR.defaultBlockState();
                            return chunks[(cz + 1) * 3 + (cx + 1)].getBlockState(p);
                        }
                        @Override public FluidState getFluidState(BlockPos p) { return getBlockState(p).getFluidState(); }
                        @Override public int getHeight() { return HEIGHT; }
                        @Override public int getMinY() { return MIN_Y; }
                    };
                }
            };
        }

        private static void drainThreaded(ThreadedLevelLightEngine opt) throws Exception {
            List<CompletableFuture<?>> futures = new ArrayList<>(9);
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

        private static PalettedContainerFactory createMinimalFactory() {
            Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            Holder<Biome> dummyBiome = Holder.direct(null);
            IdMap<Holder<Biome>> biomeIdMap = new IdMap<>() {
                @Override public int getId(Holder<Biome> v) { return 0; }
                @Override public Holder<Biome> byId(int id) { return dummyBiome; }
                @Override public int size() { return 1; }
                @Override public Iterator<Holder<Biome>> iterator() {
                    return Collections.singletonList(dummyBiome).iterator();
                }
            };
            Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
            return new PalettedContainerFactory(
                blockStrategy, Blocks.AIR.defaultBlockState(), null,
                dummyBiome, biomeStrategy, null, biomeStrategy, null);
        }
    }

    public static void main(String[] args) throws Throwable {
        testCompileOnlyStateAndCowBuckets();
        if (hasBootstrapRuntimeDeps()) {
            boolean agentAttached = BootstrapRunner.run();
            System.out.println("[LightAccelParityTest] PASS (" + checks
                + " checks, bootstrap=true, agentAttached=" + agentAttached + ")");
        } else {
            System.out.println("[LightAccelParityTest] PASS (" + checks + " checks, bootstrap=false)");
        }
    }
}
