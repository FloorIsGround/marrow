package com.marrow.mc264;

import com.marrow.hostcore.Mc264TerrainHooks.MetaHolder;
import com.marrow.hostcore.Mc264TerrainHooks.RegionAccess;
import com.marrow.hostcore.Mc264TerrainHooks.SectionCopyAccess;
import com.mojang.blaze3d.vertex.QuadInstance;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * Focused unit and vanilla-parity tests for fast {@code SectionCompiler.compile} helpers in
 * {@link RenderpearlTerrainAccel}:
 * <ol>
 *   <li>Pure slim-18-JAR-safe checks: {@code unpackBits4} / {@code unpackBitsGeneral} (1..8 bits),
 *       {@code classifyQuadShape} across all 6 faces, {@code FastLightCache.anchorForSection}
 *       origin/getter invalidation, {@code tryPrepareQuadAoFast} anchor/getter mismatch fallback,
 *       {@code tryCompileSectionFast} gating and {@code RenderSectionRegion} subclass fallback,
 *       and {@code quadShapeCache} reset on {@code BlockStateModelSet} / level reload.</li>
 *   <li>Full-runtime checks (when full MC 26.4.1 runtime CP is present): {@code RegionBlockCache}
 *       lifecycle ({@code MODE_UNIFORM}, {@code MODE_PALETTE}, {@code MODE_FALLBACK}, negative
 *       coordinates, {@code [-2..17]} border fetch, malformed {@code pid >= pSize} fallback,
 *       {@code detach()}), bit-exact {@code tryPrepareQuadAoFast} parity against vanilla
 *       {@link BlockModelLighter#prepareQuadAmbientOcclusion}, and bit-exact
 *       {@code tesselateFluidFast} parity against vanilla {@link FluidRenderer#tesselate}.</li>
 * </ol>
 */
public final class SectionCompilerFastTest {
    private static int checks;

    private SectionCompilerFastTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static boolean hasRuntimeClasspath() {
        ClassLoader cl = SectionCompilerFastTest.class.getClassLoader();
        return cl != null
            && cl.getResource("org/apache/commons/lang3/StringEscapeUtils.class") != null
            && cl.getResource("org/slf4j/LoggerFactory.class") != null
            && cl.getResource("io/netty/handler/codec/ByteToMessageDecoder.class") != null;
    }

    // -------------------------------------------------------------------------
    // Part A: Pure slim-18-JAR-safe checks (no Bootstrap / SLF4J / LWJGL)
    // -------------------------------------------------------------------------

    private static void testBitUnpacking() {
        Random rng = new Random(0x5EED2641L);
        byte[] dst = new byte[4096];
        for (int bits = 1; bits <= 8; bits++) {
            int maxVal = (1 << bits) - 1;
            int valuesPerLong = 64 / bits;
            int words = (4096 + valuesPerLong - 1) / valuesPerLong;
            long[] raw = new long[words];
            int[] expected = new int[4096];
            for (int i = 0; i < 4096; i++) {
                int v = (i == 0) ? 0 : (i == 4095) ? maxVal : rng.nextInt(maxVal + 1);
                expected[i] = v;
                int wordIdx = i / valuesPerLong;
                int bitOff = (i - wordIdx * valuesPerLong) * bits;
                raw[wordIdx] |= ((long) v) << bitOff;
            }
            Arrays.fill(dst, (byte) -1);
            if (bits == 4) {
                RenderpearlTerrainAccel.RegionBlockCache.unpackBits4(raw, dst);
            } else {
                RenderpearlTerrainAccel.RegionBlockCache.unpackBitsGeneral(raw, bits, valuesPerLong, dst);
            }
            for (int i = 0; i < 4096; i++) {
                int got = dst[i] & 0xFF;
                check(got == expected[i],
                    "bits=" + bits + " idx=" + i + " expected=" + expected[i] + " got=" + got);
            }
        }
    }

    private static BakedQuad makeDummyQuad() {
        Vector3f z = new Vector3f(0.0f, 0.0f, 0.0f);
        return new BakedQuad(z, z, z, z, 0L, 0L, 0L, 0L, null, null);
    }

    private static BakedQuad makeAxisQuad(Direction dir, float plane, float uMin, float uMax, float vMin, float vMax) {
        return makeAxisQuad(dir, plane, plane, uMin, uMax, vMin, vMax);
    }

    private static BakedQuad makeAxisQuad(
        Direction dir, float plane0, float plane1, float uMin, float uMax, float vMin, float vMax
    ) {
        Vector3f p0, p1, p2, p3;
        switch (dir) {
            case DOWN -> {
                p0 = new Vector3f(uMin, plane0, vMin);
                p1 = new Vector3f(uMax, plane0, vMin);
                p2 = new Vector3f(uMax, plane1, vMax);
                p3 = new Vector3f(uMin, plane1, vMax);
            }
            case UP -> {
                p0 = new Vector3f(uMin, plane0, vMin);
                p1 = new Vector3f(uMin, plane1, vMax);
                p2 = new Vector3f(uMax, plane1, vMax);
                p3 = new Vector3f(uMax, plane0, vMin);
            }
            case NORTH -> {
                p0 = new Vector3f(uMax, vMax, plane0);
                p1 = new Vector3f(uMax, vMin, plane1);
                p2 = new Vector3f(uMin, vMin, plane1);
                p3 = new Vector3f(uMin, vMax, plane0);
            }
            case SOUTH -> {
                p0 = new Vector3f(uMin, vMax, plane0);
                p1 = new Vector3f(uMin, vMin, plane1);
                p2 = new Vector3f(uMax, vMin, plane1);
                p3 = new Vector3f(uMax, vMax, plane0);
            }
            case WEST -> {
                p0 = new Vector3f(plane0, vMax, uMin);
                p1 = new Vector3f(plane1, vMin, uMin);
                p2 = new Vector3f(plane1, vMin, uMax);
                p3 = new Vector3f(plane0, vMax, uMax);
            }
            case EAST -> {
                p0 = new Vector3f(plane0, vMax, uMax);
                p1 = new Vector3f(plane1, vMin, uMax);
                p2 = new Vector3f(plane1, vMin, uMin);
                p3 = new Vector3f(plane0, vMax, uMin);
            }
            default -> throw new AssertionError(dir);
        }
        return new BakedQuad(p0, p1, p2, p3, 0L, 0L, 0L, 0L, dir,
            new BakedQuad.MaterialInfo(null, ChunkSectionLayer.SOLID, null, null, null, -1, null, 0));
    }

    private static void testClassifyQuadShape() {
        for (Direction dir : Direction.values()) {
            boolean positive = dir == Direction.UP || dir == Direction.SOUTH || dir == Direction.EAST;
            float outer = positive ? 1.0f : 0.0f;
            float inset = 0.5f;

            // Full boundary face: non-partial and always cubic.
            BakedQuad fullOuter = makeAxisQuad(dir, outer, 0.0f, 1.0f, 0.0f, 1.0f);
            int fOuter = RenderpearlTerrainAccel.classifyQuadShape(fullOuter);
            check((fOuter & 1) == 0, dir + " full outer must not be partial");
            check((fOuter & 2) != 0, dir + " full outer must be QUAD_FLAG_CUBIC_ALWAYS");

            // Full planar inset face (plane=0.5): non-partial, needs full collision shape for faceCubic.
            BakedQuad fullInset = makeAxisQuad(dir, inset, 0.0f, 1.0f, 0.0f, 1.0f);
            int fInset = RenderpearlTerrainAccel.classifyQuadShape(fullInset);
            check((fInset & 1) == 0, dir + " full inset must not be partial");
            check((fInset & 2) == 0 && (fInset & 4) != 0, dir + " full inset must require collision check");

            // Non-planar (tilted) full-span face: non-partial and never cubic.
            BakedQuad tilted = makeAxisQuad(dir, 0.25f, 0.75f, 0.0f, 1.0f, 0.0f, 1.0f);
            int fTilted = RenderpearlTerrainAccel.classifyQuadShape(tilted);
            check((fTilted & 1) == 0, dir + " tilted full-span must not be partial");
            check((fTilted & 2) == 0 && (fTilted & 4) == 0, dir + " tilted face must not be cubic");

            // Partial face (slab half-face): must set QUAD_FLAG_PARTIAL.
            BakedQuad partial = makeAxisQuad(dir, outer, 0.0f, 0.5f, 0.0f, 1.0f);
            int fPartial = RenderpearlTerrainAccel.classifyQuadShape(partial);
            check((fPartial & 1) != 0, dir + " half-face must be partial");
        }
    }

    private static void testFastLightCacheAnchoringAndAoMismatch() {
        RenderpearlTerrainAccel.FastLightCache flc = new RenderpearlTerrainAccel.FastLightCache();
        Object getterA = new Object();
        Object getterB = new Object();
        flc.enabled = true;
        flc.anchorForSection(getterA, 14, 62, -18);
        short s0 = flc.stamp;
        flc.colorStamp[0] = s0;
        flc.colorVal[0] = 0x00F000F0;

        // Re-anchoring same getter at same origin keeps stamps intact.
        flc.anchorForSection(getterA, 14, 62, -18);
        check(flc.stamp == s0 && flc.colorStamp[0] == s0, "same getter + origin keeps stamp");

        // Re-anchoring same getter at DIFFERENT origin must reset stamps.
        flc.anchorForSection(getterA, 30, 62, -18);
        check(flc.stamp != s0 && flc.colorStamp[0] != flc.stamp, "different origin must reset stamp");
        short s1 = flc.stamp;
        flc.colorStamp[0] = s1;

        // Re-anchoring different getter at same origin must also reset stamps.
        flc.anchorForSection(getterB, 30, 62, -18);
        check(flc.stamp != s1 && flc.colorStamp[0] != flc.stamp, "different getter must reset stamp");

        // tryPrepareQuadAoFast must reject anchor origin mismatch, getter mismatch, and disabled cache.
        boolean prevRebuild = RenderpearlTerrainAccel.terrainRebuildEnabled;
        try {
            RenderpearlTerrainAccel.terrainRebuildEnabled = true;
            RenderpearlTerrainAccel.RegionBlockCache rbc = new RenderpearlTerrainAccel.RegionBlockCache();
            rbc.baseX = 14;
            rbc.baseY = 62;
            rbc.baseZ = -18;
            StubRegionGetter rg = new StubRegionGetter(rbc);
            StubMetaHolder mh = new StubMetaHolder(flc);
            BakedQuad q = makeDummyQuad();
            QuadInstance qi = new QuadInstance();

            // Wrong getter -> false (checked before pos is dereferenced)
            flc.anchorForSection(getterB, 14, 62, -18);
            check(!RenderpearlTerrainAccel.tryPrepareQuadAoFast(mh, rg, null, null, q, qi),
                "tryPrepareQuadAoFast rejects getter mismatch");

            // Same getter, wrong origin -> false
            flc.anchorForSection(rg, 30, 62, -18);
            check(!RenderpearlTerrainAccel.tryPrepareQuadAoFast(mh, rg, null, null, q, qi),
                "tryPrepareQuadAoFast rejects baseX mismatch");

            // Disabled cache -> false
            flc.anchorForSection(rg, 14, 62, -18);
            flc.enabled = false;
            check(!RenderpearlTerrainAccel.tryPrepareQuadAoFast(mh, rg, null, null, q, qi),
                "tryPrepareQuadAoFast rejects disabled cache");

            // Unanchored cache -> false
            flc.enabled = true;
            flc.anchored = false;
            check(!RenderpearlTerrainAccel.tryPrepareQuadAoFast(mh, rg, null, null, q, qi),
                "tryPrepareQuadAoFast rejects unanchored cache");
        } finally {
            RenderpearlTerrainAccel.terrainRebuildEnabled = prevRebuild;
        }
    }

    private static <T> T allocateWithoutCtor(Class<T> type) throws Exception {
        Class<?> uc = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field f = uc.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return type.cast(uc.getMethod("allocateInstance", Class.class).invoke(unsafe, type));
    }

    private static final class SubclassRenderSectionRegion extends RenderSectionRegion implements RegionAccess {
        SubclassRenderSectionRegion() {
            super(null, 0, 0, 0, new SectionCopy[27]);
        }

        @Override public int marrow$minSectionX() { return -1; }
        @Override public int marrow$minSectionY() { return -1; }
        @Override public int marrow$minSectionZ() { return -1; }
        @Override public Object[] marrow$sections() { return new Object[27]; }
        @Override public Object marrow$getRegionCache() { return null; }
        @Override public void marrow$setRegionCache(Object cache) {}
    }

    private static void testTryCompileSectionFastGatingPure() throws Exception {
        boolean prevRebuild = RenderpearlTerrainAccel.terrainRebuildEnabled;
        try {
            net.minecraft.client.renderer.SectionBufferBuilderPack dummyPack =
                allocateWithoutCtor(net.minecraft.client.renderer.SectionBufferBuilderPack.class);

            // Bare Marrow: terrainRebuildEnabled == false -> null.
            RenderpearlTerrainAccel.terrainRebuildEnabled = false;
            check(RenderpearlTerrainAccel.tryCompileSectionFast(
                true, false, null, null, null, null, null, null, dummyPack
            ) == null, "bare Marrow returns null");

            // Enabled, null guards -> null.
            RenderpearlTerrainAccel.terrainRebuildEnabled = true;
            check(RenderpearlTerrainAccel.tryCompileSectionFast(
                true, false, null, null, null, null, null, null, dummyPack
            ) == null, "null sectionPos returns null");
            check(RenderpearlTerrainAccel.tryCompileSectionFast(
                true, false, null, null, null, null, null, null, null
            ) == null, "null pack returns null");
        } finally {
            RenderpearlTerrainAccel.terrainRebuildEnabled = prevRebuild;
        }
    }

    private static void testRenderSectionRegionSubclassFallback() throws Exception {
        boolean prevRebuild = RenderpearlTerrainAccel.terrainRebuildEnabled;
        try {
            net.minecraft.client.renderer.SectionBufferBuilderPack dummyPack =
                allocateWithoutCtor(net.minecraft.client.renderer.SectionBufferBuilderPack.class);
            RenderpearlTerrainAccel.terrainRebuildEnabled = true;
            // Subclass of RenderSectionRegion implementing RegionAccess must STILL fail exact-class guard.
            RenderSectionRegion sub = allocateWithoutCtor(SubclassRenderSectionRegion.class);
            check(sub.getClass() != RenderSectionRegion.class && sub instanceof RegionAccess,
                "subclass has distinct runtime class and implements RegionAccess");
            check(RenderpearlTerrainAccel.tryCompileSectionFast(
                true, false, null, null, null, SectionPos.of(0, 0, 0), sub, null, dummyPack
            ) == null, "RenderSectionRegion subclass falls back to vanilla");
        } finally {
            RenderpearlTerrainAccel.terrainRebuildEnabled = prevRebuild;
        }
    }

    private static void testQuadShapeCacheResetOnModelSetChange() {
        RenderpearlTerrainAccel.CompileContext ctx = new RenderpearlTerrainAccel.CompileContext();
        BlockStateModelSet setA = new BlockStateModelSet(Map.of(), null);
        BlockStateModelSet setB = new BlockStateModelSet(Map.of(), null);

        BakedQuad q1 = makeDummyQuad();
        BakedQuad q2 = makeDummyQuad();
        ctx.quadShapeCache.put(q1, 2);
        ctx.quadShapeCache.put(q2, 2);
        check(ctx.quadShapeCache.size() == 2, "quadShapeCache populated");

        // Bind setA, verify entries remain while modelSet is unchanged.
        ctx.cachedModelSetRef = new java.lang.ref.WeakReference<>(setA);
        ctx.cachedCutoutLeaves = false;
        check(ctx.quadShapeCache.size() == 2, "quadShapeCache retains entries while modelSet unchanged");

        // Switch to setB: getModelEntry checks prevSet != modelSet and clears quadShapeCache first.
        boolean threwNullState = false;
        try {
            ctx.getModelEntry(setB, false, null);
        } catch (NullPointerException expected) {
            threwNullState = true;
        }
        check(threwNullState, "null state hits model lookup after modelSet check");
        check(ctx.quadShapeCache.isEmpty(), "quadShapeCache cleared when BlockStateModelSet changes");

        // Also verify clearModelCaches() clears all caches cleanly.
        ctx.quadShapeCache.put(q1, 2);
        check(ctx.quadShapeCache.size() == 1, "quadShapeCache repopulated");
        ctx.clearModelCaches();
        check(ctx.quadShapeCache.isEmpty() && ctx.modelCache.isEmpty()
            && ctx.cachedModelSetRef == null && ctx.cachedFluidModelSetRef == null
            && ctx.cachedModelRendererRef == null && ctx.cachedFluidRendererRef == null,
            "clearModelCaches clears all model/renderer references");
    }

    private static final class StubMetaHolder implements MetaHolder {
        private Object meta;

        StubMetaHolder(Object meta) {
            this.meta = meta;
        }

        @Override public Object marrow$getMeta() { return meta; }
        @Override public void marrow$setMeta(Object meta) { this.meta = meta; }
    }

    private static final class StubRegionGetter implements BlockAndTintGetter, RegionAccess {
        private Object cache;

        StubRegionGetter(Object cache) {
            this.cache = cache;
        }

        @Override public int marrow$minSectionX() { return 0; }
        @Override public int marrow$minSectionY() { return 0; }
        @Override public int marrow$minSectionZ() { return 0; }
        @Override public Object[] marrow$sections() { return new Object[27]; }
        @Override public Object marrow$getRegionCache() { return cache; }
        @Override public void marrow$setRegionCache(Object cache) { this.cache = cache; }
        @Override public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return -1; }
        @Override public LevelLightEngine getLightEngine() { return null; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) { return null; }
        @Override public FluidState getFluidState(BlockPos pos) { return null; }
        @Override public int getHeight() { return 384; }
        @Override public int getMinY() { return -64; }
    }

    // -------------------------------------------------------------------------
    // Part B: Full-runtime vanilla-parity checks (requires Bootstrap / SLF4J)
    // -------------------------------------------------------------------------

    private static final class BootstrapRunner {
        private BootstrapRunner() {}

        static void runAll() throws Exception {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            testClassifyQuadShape();
            testRenderSectionRegionSubclassFallback();
            testQuadShapeCacheResetOnModelSetChange();
            testRegionBlockCacheLifecycle();
            testTryPrepareQuadAoFastParity();
            testTesselateFluidFastParity();
        }

        private static final class StubSectionCopy implements SectionCopyAccess {
            private final PalettedContainer<BlockState> section;

            StubSectionCopy(PalettedContainer<BlockState> section) {
                this.section = section;
            }

            @Override public Object marrow$section() { return section; }
            @Override public Object marrow$blockEntities() { return Map.of(); }
        }

        private static void testRegionBlockCacheLifecycle() {
            Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState water = Blocks.WATER.defaultBlockState();
            BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
            BlockState chest = Blocks.CHEST.defaultBlockState();

            RenderpearlTerrainAccel.RegionBlockCache rbc = new RenderpearlTerrainAccel.RegionBlockCache();
            Object[] snap = new Object[2];
            Object[] sections = new Object[27];

            // 1. MODE_UNIFORM: all-air returns false.
            PalettedContainer<BlockState> emptySec = new PalettedContainer<>(air, strategy);
            sections[13] = new StubSectionCopy(emptySec);
            check(!rbc.beginAndUnpackCenter(-32, -64, -16, -3, -5, -2, sections, emptySec, air, snap),
                "uniform air section returns false");

            // 2. MODE_UNIFORM: uniform stone returns true and serves center + negative border coords.
            PalettedContainer<BlockState> borderWest = new PalettedContainer<>(air, strategy);
            borderWest.set(15, 3, 5, water);
            borderWest.set(14, 3, 5, leaves);
            sections[12] = new StubSectionCopy(borderWest); // rx=0, ry=1, rz=1 -> x in [-48..-33]
            PalettedContainer<BlockState> stoneSec = new PalettedContainer<>(stone, strategy);
            sections[13] = new StubSectionCopy(stoneSec);
            check(rbc.beginAndUnpackCenter(-32, -64, -16, -3, -5, -2, sections, stoneSec, stone, snap),
                "uniform stone returns true");
            check(rbc.centerMode == RenderpearlTerrainAccel.RegionBlockCache.MODE_UNIFORM, "MODE_UNIFORM set");
            check(rbc.getOrFetch(-32, -64, -16) == stone, "uniform center read at negative origin");
            check(rbc.getOrFetch(-17, -49, -1) == stone, "uniform center read at max corner");
            check(rbc.getOrFetch(-33, -61, -11) == water, "border -1 X read from neighbor section");
            check(rbc.getOrFetch(-34, -61, -11) == leaves, "border -2 X read from neighbor section");
            check(rbc.getOrFetch(-35, -61, -11) == null, "out of [-2..17] returns null");
            check(rbc.getOrFetch(-16, -61, -11) == air, "null neighbor section returns AIR");

            // 3. MODE_FALLBACK: non-MarrowPalettedContainerAccess PalettedContainer caches in states[].
            PalettedContainer<BlockState> mixedSec = new PalettedContainer<>(air, strategy);
            mixedSec.set(0, 0, 0, stone);
            mixedSec.set(7, 8, 9, water);
            sections[13] = new StubSectionCopy(mixedSec);
            check(rbc.beginAndUnpackCenter(-32, -64, -16, -3, -5, -2, sections, mixedSec, null, snap),
                "fallback mode returns true");
            check(rbc.centerMode == RenderpearlTerrainAccel.RegionBlockCache.MODE_FALLBACK, "MODE_FALLBACK set");
            int idx789 = ((8 + 2) * 20 + (9 + 2)) * 20 + (7 + 2);
            check(rbc.getCenterFallback(7, 8, 9, idx789) == water, "fallback read returns water");
            check(rbc.getCenterFallback(7, 8, 9, idx789) == water, "fallback cached read returns water");

            // 4. MODE_PALETTE via unpackSimplePalette: 4-bit and 5-bit LinearPalette + flags + fluids.
            List<BlockState> palEntries = List.of(air, stone, water, leaves, chest);
            Palette<BlockState> pal4 = LinearPalette.create(4, palEntries);
            SimpleBitStorage sbs4 = new SimpleBitStorage(4, 4096);
            sbs4.set(0, 1); // (0,0,0) = stone
            sbs4.set((2 << 8) | (3 << 4) | 4, 2); // (4,2,3) = water
            sbs4.set((5 << 8) | (6 << 4) | 7, 4); // (7,5,6) = chest
            check(rbc.unpackSimplePalette(pal4, sbs4) == 1, "unpackSimplePalette 4-bit returns 1");
            check(rbc.centerMode == RenderpearlTerrainAccel.RegionBlockCache.MODE_PALETTE, "MODE_PALETTE set");
            check((rbc.palFlags[0] & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_AIR) != 0, "pal 0 air flag");
            check((rbc.palFlags[1] & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_SOLID) != 0, "pal 1 solid flag");
            check((rbc.palFlags[2] & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_FLUID) != 0
                && rbc.palFluid[2] == Fluids.WATER, "pal 2 water flag + fluid");
            check((rbc.palFlags[4] & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_BE) != 0, "pal 4 BE flag");
            check(rbc.getOrFetch(-32, -64, -16) == stone, "palette center read (0,0,0)");
            check(rbc.getOrFetch(-28, -62, -13) == water, "palette center read (4,2,3)");
            check(rbc.getOrFetch(-25, -59, -10) == chest, "palette center read (7,5,6)");

            // 5. Defensive out-of-range pid >= pSize returns -1 to fall back safely.
            SimpleBitStorage badSbs = new SimpleBitStorage(4, 4096);
            badSbs.set(17, 12); // >= palEntries.size() == 5
            check(rbc.unpackSimplePalette(pal4, badSbs) == -1, "malformed pid >= pSize returns -1");

            // 6. detach() clears all references.
            rbc.detach();
            check(rbc.palSize == 0 && rbc.uniform == null && rbc.fallbackCenter == null, "detach resets fields");
            for (int i = 0; i < 27; i++) {
                check(rbc.containers[i] == null, "detach clears containers[" + i + "]");
            }
            for (int i = 0; i < 8; i++) {
                check(rbc.palTable[i] == null && rbc.palFluid[i] == null && rbc.palModels[i] == null,
                    "detach clears palette tables[" + i + "]");
            }
        }

        private static final class MockWorld implements BlockAndTintGetter, RegionAccess {
            private final Map<BlockPos, BlockState> blocks = new HashMap<>();
            private final Map<BlockPos, Integer> blockLights = new HashMap<>();
            private final Map<BlockPos, Integer> skyLights = new HashMap<>();
            private Object regionCache;

            void set(int x, int y, int z, BlockState state) {
                blocks.put(new BlockPos(x, y, z), state);
            }

            void setLight(int x, int y, int z, int blockLight, int skyLight) {
                BlockPos p = new BlockPos(x, y, z);
                blockLights.put(p, blockLight);
                skyLights.put(p, skyLight);
            }

            void populateCache(RenderpearlTerrainAccel.RegionBlockCache rbc, int ox, int oy, int oz) {
                rbc.originX = ox;
                rbc.originY = oy;
                rbc.originZ = oz;
                rbc.baseX = ox - 2;
                rbc.baseY = oy - 2;
                rbc.baseZ = oz - 2;
                rbc.centerMode = RenderpearlTerrainAccel.RegionBlockCache.MODE_FALLBACK;
                rbc.stamp = 7;
                for (int dy = 0; dy < 20; dy++) {
                    for (int dz = 0; dz < 20; dz++) {
                        for (int dx = 0; dx < 20; dx++) {
                            int idx = (dy * 20 + dz) * 20 + dx;
                            rbc.states[idx] = getBlockState(new BlockPos(rbc.baseX + dx, rbc.baseY + dy, rbc.baseZ + dz));
                            rbc.stamps[idx] = rbc.stamp;
                        }
                    }
                }
                this.regionCache = rbc;
            }

            @Override public BlockState getBlockState(BlockPos pos) {
                return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            }

            @Override public FluidState getFluidState(BlockPos pos) {
                return getBlockState(pos).getFluidState();
            }

            @Override public int getBrightness(LightLayer layer, BlockPos pos) {
                return layer == LightLayer.SKY
                    ? skyLights.getOrDefault(pos, 12)
                    : blockLights.getOrDefault(pos, 4);
            }

            @Override public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
            @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return 0x3F76E4; }
            @Override public LevelLightEngine getLightEngine() { return null; }
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
            @Override public int getHeight() { return 384; }
            @Override public int getMinY() { return -64; }
            @Override public int marrow$minSectionX() { return 0; }
            @Override public int marrow$minSectionY() { return 0; }
            @Override public int marrow$minSectionZ() { return 0; }
            @Override public Object[] marrow$sections() { return new Object[27]; }
            @Override public Object marrow$getRegionCache() { return regionCache; }
            @Override public void marrow$setRegionCache(Object cache) { this.regionCache = cache; }
        }

        private static void testTryPrepareQuadAoFastParity() {
            boolean prevRebuild = RenderpearlTerrainAccel.terrainRebuildEnabled;
            try {
                RenderpearlTerrainAccel.terrainRebuildEnabled = true;
                MockWorld world = new MockWorld();
                int ox = 16, oy = 64, oz = -32;
                int px = ox + 5, py = oy + 5, pz = oz + 5;
                BlockState stone = Blocks.STONE.defaultBlockState();
                BlockState glass = Blocks.GLASS.defaultBlockState();
                BlockState glowstone = Blocks.GLOWSTONE.defaultBlockState();
                world.set(px, py, pz, stone);

                // Populate varied neighbors around (px, py, pz) including solid occluders on multiple corners
                // to exercise both normal corner averaging and Mojang's corner-0 occluded fallback.
                world.set(px + 1, py + 1, pz, stone);
                world.set(px, py + 1, pz - 1, stone);
                world.set(px - 1, py + 1, pz + 1, stone);
                world.set(px + 1, py - 1, pz + 1, stone);
                world.set(px - 1, py, pz - 1, glowstone);
                world.set(px + 1, py, pz + 1, glass);

                Random rng = new Random(0xA02641L);
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dx = -2; dx <= 2; dx++) {
                            world.setLight(px + dx, py + dy, pz + dz, rng.nextInt(16), rng.nextInt(16));
                        }
                    }
                }

                RenderpearlTerrainAccel.RegionBlockCache rbc = new RenderpearlTerrainAccel.RegionBlockCache();
                world.populateCache(rbc, ox, oy, oz);

                RenderpearlTerrainAccel.FastLightCache flc = new RenderpearlTerrainAccel.FastLightCache();
                flc.enabled = true;
                flc.anchorForSection(world, rbc.baseX, rbc.baseY, rbc.baseZ);
                StubMetaHolder lightHolder = new StubMetaHolder(flc);

                BlockModelLighter vanillaLighter = new BlockModelLighter();
                BlockPos pos = new BlockPos(px, py, pz);

                BlockState slab = Blocks.STONE_SLAB.defaultBlockState();
                for (Direction dir : Direction.values()) {
                    boolean positive = dir == Direction.UP || dir == Direction.SOUTH || dir == Direction.EAST;
                    float outer = positive ? 1.0f : 0.0f;
                    // Test faceCubic == true (full boundary face on stone) AND faceCubic == false (inset face on slab).
                    for (boolean cubic : new boolean[] { true, false }) {
                        BlockState testState = cubic ? stone : slab;
                        BakedQuad quad = makeAxisQuad(dir, cubic ? outer : 0.5f, 0.0f, 1.0f, 0.0f, 1.0f);
                        QuadInstance expected = new QuadInstance();
                        QuadInstance actual = new QuadInstance();

                        vanillaLighter.prepareQuadAmbientOcclusion(world, testState, pos, quad, expected);
                        boolean handled = RenderpearlTerrainAccel.tryPrepareQuadAoFast(
                            lightHolder, world, testState, pos, quad, actual
                        );
                        check(handled, "tryPrepareQuadAoFast handled " + dir + " cubic=" + cubic);
                        for (int v = 0; v < 4; v++) {
                            check(actual.getLightCoords(v) == expected.getLightCoords(v),
                                "AO light mismatch " + dir + " cubic=" + cubic + " v=" + v
                                    + " got=" + actual.getLightCoords(v) + " exp=" + expected.getLightCoords(v));
                            check(actual.getBrightness(v) == expected.getBrightness(v),
                                "AO brightness mismatch " + dir + " cubic=" + cubic + " v=" + v
                                    + " got=" + actual.getBrightness(v) + " exp=" + expected.getBrightness(v));
                        }
                    }
                }
            } finally {
                RenderpearlTerrainAccel.terrainRebuildEnabled = prevRebuild;
            }
        }

        private static final class FakeSprite extends TextureAtlasSprite {
            private float u0, u1, v0, v1;

            private FakeSprite() {
                super(null, null, 16, 16, 0, 0, 0);
            }

            static FakeSprite of(float u0, float u1, float v0, float v1) throws Exception {
                FakeSprite s = allocateWithoutCtor(FakeSprite.class);
                s.u0 = u0;
                s.u1 = u1;
                s.v0 = v0;
                s.v1 = v1;
                return s;
            }

            @Override public float getU0() { return u0; }
            @Override public float getU1() { return u1; }
            @Override public float getV0() { return v0; }
            @Override public float getV1() { return v1; }
            @Override public float getU(float frac) { return u0 + (u1 - u0) * frac; }
            @Override public float getV(float frac) { return v0 + (v1 - v0) * frac; }
        }

        private record EmittedFluidQuad(
            ChunkSectionLayer layer, float ox, float oy, float oz,
            BakedQuad quad, int tint, int shade, int light
        ) {}

        private static void assertFluidParity(
            String label,
            FluidStateModelSet modelSet,
            MockWorld world,
            int ox, int oy, int oz,
            int lx, int ly, int lz
        ) {
            RenderpearlTerrainAccel.RegionBlockCache rbc = new RenderpearlTerrainAccel.RegionBlockCache();
            world.populateCache(rbc, ox, oy, oz);
            RenderpearlTerrainAccel.FastLightCache flc = new RenderpearlTerrainAccel.FastLightCache();
            flc.enabled = true;
            flc.anchorForSection(world, rbc.baseX, rbc.baseY, rbc.baseZ);

            int wx = ox + lx, wy = oy + ly, wz = oz + lz;
            BlockPos pos = new BlockPos(wx, wy, wz);
            BlockState bs = world.getBlockState(pos);
            FluidState fs = bs.getFluidState();

            List<EmittedFluidQuad> expected = new ArrayList<>();
            FluidRenderer vanilla = new FluidRenderer(modelSet);
            vanilla.tesselate(world, pos, (layer, x, y, z, q, tint, shade, light) ->
                expected.add(new EmittedFluidQuad(layer, x, y, z, q, tint, shade, light)), bs, fs);

            List<EmittedFluidQuad> actual = new ArrayList<>();
            int idx = ((ly + 2) * 20 + (lz + 2)) * 20 + (lx + 2);
            BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
            RenderpearlTerrainAccel.tesselateFluidFast(
                modelSet, world, rbc, flc, pos, scratch,
                wx, wy, wz, lx, ly, lz, idx,
                (layer, x, y, z, q, tint, shade, light) ->
                    actual.add(new EmittedFluidQuad(layer, x, y, z, q, tint, shade, light)),
                bs, fs
            );

            check(actual.size() == expected.size(),
                label + ": quad count mismatch got=" + actual.size() + " exp=" + expected.size());
            for (int i = 0; i < expected.size(); i++) {
                EmittedFluidQuad a = actual.get(i);
                EmittedFluidQuad e = expected.get(i);
                check(a.layer == e.layer && a.ox == e.ox && a.oy == e.oy && a.oz == e.oz
                    && a.tint == e.tint && a.shade == e.shade && a.light == e.light,
                    label + " quad[" + i + "] meta mismatch: got=" + a + " exp=" + e);
                check(a.quad.direction() == e.quad.direction() && a.quad.materialInfo() == e.quad.materialInfo(),
                    label + " quad[" + i + "] dir/material mismatch");
                for (int v = 0; v < 4; v++) {
                    Vector3fc ap = a.quad.position(v);
                    Vector3fc ep = e.quad.position(v);
                    check(Math.abs(ap.x() - ep.x()) <= 1e-6f
                        && Math.abs(ap.y() - ep.y()) <= 1e-6f
                        && Math.abs(ap.z() - ep.z()) <= 1e-6f,
                        label + " quad[" + i + "] pos[" + v + "] mismatch: got=" + ap + " exp=" + ep);
                    check(a.quad.packedUV(v) == e.quad.packedUV(v),
                        label + " quad[" + i + "] uv[" + v + "] mismatch");
                }
            }
        }

        private static void testTesselateFluidFastParity() throws Exception {
            Material.Baked still = new Material.Baked(FakeSprite.of(0.0f, 0.25f, 0.0f, 0.25f), false);
            Material.Baked flowing = new Material.Baked(FakeSprite.of(0.25f, 0.5f, 0.0f, 0.25f), false);
            Material.Baked overlay = new Material.Baked(FakeSprite.of(0.5f, 0.75f, 0.0f, 0.25f), false);
            FluidModel waterModel = new FluidModel(ChunkSectionLayer.TRANSLUCENT, still, flowing, overlay, null);
            FluidModel lavaModel = new FluidModel(ChunkSectionLayer.SOLID, still, flowing, null, null);
            Map<Fluid, FluidModel> map = Map.of(
                Fluids.WATER, waterModel,
                Fluids.LAVA, lavaModel
            );
            FluidStateModelSet modelSet = new FluidStateModelSet(map, waterModel);

            int ox = 0, oy = 64, oz = 0;
            int lx = 4, ly = 4, lz = 4;
            int wx = ox + lx, wy = oy + ly, wz = oz + lz;

            // Case 1: Isolated still water surrounded by air (all 6 faces, double-sided).
            MockWorld w1 = new MockWorld();
            w1.set(wx, wy, wz, Blocks.WATER.defaultBlockState());
            w1.setLight(wx, wy, wz, 5, 13);
            w1.setLight(wx, wy + 1, wz, 3, 15);
            w1.setLight(wx, wy - 1, wz, 9, 10);
            assertFluidParity("still_isolated", modelSet, w1, ox, oy, oz, lx, ly, lz);

            // Case 2: Flowing water with sloped corner heights + glass & leaves overlay neighbors.
            MockWorld w2 = new MockWorld();
            BlockState flow5 = Fluids.WATER.getFlowing(5).createLegacyBlock();
            BlockState flow3 = Fluids.WATER.getFlowing(3).createLegacyBlock();
            w2.set(wx, wy, wz, flow5);
            w2.set(wx + 1, wy, wz, flow3);
            w2.set(wx - 1, wy, wz, Blocks.WATER.defaultBlockState());
            w2.set(wx, wy, wz - 1, Blocks.GLASS.defaultBlockState());
            w2.set(wx, wy, wz + 1, Blocks.OAK_LEAVES.defaultBlockState());
            w2.set(wx, wy - 1, wz, Blocks.STONE.defaultBlockState());
            assertFluidParity("flowing_overlay", modelSet, w2, ox, oy, oz, lx, ly, lz);

            // Case 3: UP occlusion check when water height < 1.0f (top solid block does NOT occlude UP face).
            MockWorld w3 = new MockWorld();
            w3.set(wx, wy, wz, Blocks.WATER.defaultBlockState());
            w3.set(wx, wy + 1, wz, Blocks.STONE.defaultBlockState());
            assertFluidParity("up_solid_height_lt_1", modelSet, w3, ox, oy, oz, lx, ly, lz);

            // Case 4: Full-height fluid (same fluid above -> hCenter == 1.0f, renderUp == false, full side height).
            MockWorld w4 = new MockWorld();
            w4.set(wx, wy, wz, Blocks.WATER.defaultBlockState());
            w4.set(wx, wy + 1, wz, Blocks.WATER.defaultBlockState());
            assertFluidParity("full_height_water_above", modelSet, w4, ox, oy, oz, lx, ly, lz);

            // Case 5: Lava with null overlayMaterial and glowing emission.
            MockWorld w5 = new MockWorld();
            w5.set(wx, wy, wz, Blocks.LAVA.defaultBlockState());
            w5.set(wx, wy, wz - 1, Blocks.GLASS.defaultBlockState());
            w5.set(wx, wy - 1, wz, Blocks.STONE.defaultBlockState());
            assertFluidParity("lava_no_overlay", modelSet, w5, ox, oy, oz, lx, ly, lz);
        }
    }

    /** Suite entrypoint invoked by {@code build-core.sh} and {@code build-core.ps1}. */
    public static void main(String[] args) throws Exception {
        testBitUnpacking();
        testFastLightCacheAnchoringAndAoMismatch();
        testTryCompileSectionFastGatingPure();
        if (hasRuntimeClasspath()) {
            BootstrapRunner.runAll();
            System.out.println("[SectionCompilerFastTest] PASS (" + checks + " checks, full runtime)");
        } else {
            System.out.println("[SectionCompilerFastTest] PASS (" + checks + " pure checks; skipped Bootstrap runtime on slim CP)");
        }
    }
}
