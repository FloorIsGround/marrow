package com.marrow.mc264;

import com.marrow.hostcore.Mc264TerrainHooks.ModelRendererAccess;
import com.marrow.hostcore.Mc264TerrainHooks.RegionAccess;
import com.mojang.blaze3d.vertex.QuadInstance;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Exact {@link SingleVariant} block-model traversal and fast face-culling accelerator for
 * Minecraft {@code 26.4.1}.
 *
 * <p>Decoupled from {@code RenderpearlTerrainAccel.tesselateFluidFast} and
 * {@code tryPrepareQuadAoFast}. Gated on {@link RenderpearlTerrainAccel#terrainRebuildEnabled}
 * and ablatable via {@code -Dmarrow.accel.disable=fast_model_cull} (or {@code fast_compile} /
 * {@code all}). Bare Marrow ({@code terrainRebuildEnabled == false}) runs unmodified vanilla
 * {@link ModelBlockRenderer}.
 */
public final class BlockModelAccel {
    private static final class DirTables {
        static final Direction[] DIRECTIONS = Direction.values();
        static final Direction[] OPPOSITES = {
            Direction.UP, Direction.DOWN, Direction.SOUTH, Direction.NORTH, Direction.EAST, Direction.WEST
        };
    }

    // 20x20x20 RegionBlockCache grid offsets indexed by Direction.ordinal():
    // DOWN=0 (-Y), UP=1 (+Y), NORTH=2 (-Z), SOUTH=3 (+Z), WEST=4 (-X), EAST=5 (+X).
    private static final int[] DIR_GRID_OFF = { -400, 400, -20, 20, -1, 1 };
    // 16x16x16 centerIds offsets indexed by Direction.ordinal() ((y << 8) | (z << 4) | x).
    private static final int[] CENTER_OFF = { -256, 256, -16, 16, -1, 1 };
    private static final int[] DIR_DX = { 0, 0, 0, 0, -1, 1 };
    private static final int[] DIR_DY = { -1, 1, 0, 0, 0, 0 };
    private static final int[] DIR_DZ = { 0, 0, -1, 1, 0, 0 };

    private static final int SV_CACHE_LIMIT = 2048;
    private static final int SHAPE_PAIR_CACHE_SIZE = 128;
    private static final int SHAPE_PAIR_CACHE_MASK = SHAPE_PAIR_CACHE_SIZE - 1;

    private static final AtomicInteger CACHE_EPOCH = new AtomicInteger(1);

    // Optional shutdown stats counters, flushed once per section from ThreadScratch (zero hot-loop atomics).
    private static final AtomicLong STAT_SV_BLOCKS = new AtomicLong();
    private static final AtomicLong STAT_SV_EMPTY = new AtomicLong();
    private static final AtomicLong STAT_SV_FALLBACK = new AtomicLong();
    private static final AtomicLong STAT_FACES_TESTED = new AtomicLong();
    private static final AtomicLong STAT_FACES_CULLED = new AtomicLong();
    private static final AtomicLong STAT_SHAPE_HITS = new AtomicLong();
    private static final AtomicLong STAT_SHAPE_MISSES = new AtomicLong();

    private BlockModelAccel() {}

    /**
     * Bumps the invalidation epoch so every worker thread drops cached {@link SingleVariantMeta}
     * and {@link VoxelShape} pair entries on its next lookup.
     */
    public static void invalidateCaches() {
        CACHE_EPOCH.incrementAndGet();
    }

    static int currentCacheEpoch() {
        return CACHE_EPOCH.get();
    }

    static void flushThreadStats(ThreadScratch s) {
        if (!RenderpearlTerrainAccel.STATS_ENABLED || s == null) {
            return;
        }
        if (s.statSvBlocks != 0L) { STAT_SV_BLOCKS.addAndGet(s.statSvBlocks); s.statSvBlocks = 0L; }
        if (s.statSvEmpty != 0L) { STAT_SV_EMPTY.addAndGet(s.statSvEmpty); s.statSvEmpty = 0L; }
        if (s.statSvFallback != 0L) { STAT_SV_FALLBACK.addAndGet(s.statSvFallback); s.statSvFallback = 0L; }
        if (s.statFacesTested != 0L) { STAT_FACES_TESTED.addAndGet(s.statFacesTested); s.statFacesTested = 0L; }
        if (s.statFacesCulled != 0L) { STAT_FACES_CULLED.addAndGet(s.statFacesCulled); s.statFacesCulled = 0L; }
        if (s.statShapeHits != 0L) { STAT_SHAPE_HITS.addAndGet(s.statShapeHits); s.statShapeHits = 0L; }
        if (s.statShapeMisses != 0L) { STAT_SHAPE_MISSES.addAndGet(s.statShapeMisses); s.statShapeMisses = 0L; }
    }

    static String statsSummary() {
        long blocks = STAT_SV_BLOCKS.get();
        long empty = STAT_SV_EMPTY.get();
        long fb = STAT_SV_FALLBACK.get();
        long tested = STAT_FACES_TESTED.get();
        long culled = STAT_FACES_CULLED.get();
        if (blocks == 0L && empty == 0L && fb == 0L && tested == 0L) {
            return "";
        }
        double cullPct = tested > 0L ? (100.0 * culled) / tested : 0.0;
        return String.format(
            Locale.ROOT,
            " modelAccel(sv=%d,empty=%d,fb=%d,faces=%d,culled=%d/%.1f%%,shapeCache=%d/%d)",
            blocks, empty, fb, tested, culled, cullPct,
            STAT_SHAPE_HITS.get(), STAT_SHAPE_MISSES.get()
        );
    }

    /**
     * Immutable cached metadata for an exact {@link SingleVariant} wrapping an exact
     * {@link SimpleModelWrapper}.
     */
    static final class SingleVariantMeta {
        final boolean useAmbientOcclusion;
        final int nonEmptyDirMask;
        final BakedQuad[][] dirQuads;
        final BakedQuad[] unculledQuads;
        final int[] unculledShapeFlags;
        final boolean hasAnyTintedQuad;
        final boolean empty;

        SingleVariantMeta(
            boolean useAmbientOcclusion,
            int nonEmptyDirMask,
            BakedQuad[][] dirQuads,
            BakedQuad[] unculledQuads,
            int[] unculledShapeFlags,
            boolean hasAnyTintedQuad
        ) {
            this.useAmbientOcclusion = useAmbientOcclusion;
            this.nonEmptyDirMask = nonEmptyDirMask;
            this.dirQuads = dirQuads;
            this.unculledQuads = unculledQuads;
            this.unculledShapeFlags = unculledShapeFlags;
            this.hasAnyTintedQuad = hasAnyTintedQuad;
            this.empty = nonEmptyDirMask == 0 && unculledQuads == null;
        }
    }

    /**
     * Per-thread scratch owned by {@link RenderpearlTerrainAccel.CompileContext}:
     * bounded {@link SingleVariant} metadata cache, a zero-allocation 128-slot direct-mapped
     * identity cache for partial-vs-partial {@link VoxelShape} face-occlusion queries, and
     * thread-local stats counters flushed once per section.
     */
    static final class ThreadScratch {
        int localEpoch = -1;
        SingleVariant lastModel;
        SingleVariantMeta lastMeta;
        final Reference2ObjectOpenHashMap<SingleVariant, SingleVariantMeta> svCache =
            new Reference2ObjectOpenHashMap<>(128);
        final VoxelShape[] shapeFirst = new VoxelShape[SHAPE_PAIR_CACHE_SIZE];
        final VoxelShape[] shapeSecond = new VoxelShape[SHAPE_PAIR_CACHE_SIZE];
        final byte[] shapeResult = new byte[SHAPE_PAIR_CACHE_SIZE];

        // Thread-local stats accumulators (zero cross-core atomic contention in hot loops).
        long statSvBlocks;
        long statSvEmpty;
        long statSvFallback;
        long statFacesTested;
        long statFacesCulled;
        long statShapeHits;
        long statShapeMisses;

        void ensureEpoch() {
            int ep = CACHE_EPOCH.get();
            if (localEpoch != ep) {
                clear();
                localEpoch = ep;
            }
        }

        void clear() {
            lastModel = null;
            lastMeta = null;
            svCache.clear();
            Arrays.fill(shapeFirst, null);
            Arrays.fill(shapeSecond, null);
            Arrays.fill(shapeResult, (byte) 0);
        }

        SingleVariantMeta getOrExtract(
            SingleVariant model,
            RandomSource scratchRandom,
            ArrayList<BlockStateModelPart> scratchParts
        ) {
            ensureEpoch();
            if (model == lastModel && lastMeta != null) {
                return lastMeta;
            }
            SingleVariantMeta meta = svCache.get(model);
            if (meta != null) {
                lastModel = model;
                lastMeta = meta;
                return meta;
            }
            meta = extractSingleVariantMeta(model, scratchRandom, scratchParts);
            if (meta == null) {
                return null;
            }
            if (svCache.size() >= SV_CACHE_LIMIT) {
                svCache.clear();
            }
            svCache.put(model, meta);
            lastModel = model;
            lastMeta = meta;
            return meta;
        }

        boolean queryShapePair(VoxelShape stateFace, VoxelShape neighborFace) {
            ensureEpoch();
            int h = System.identityHashCode(stateFace) * 31 + System.identityHashCode(neighborFace);
            int slot = (h ^ (h >>> 7) ^ (h >>> 14)) & SHAPE_PAIR_CACHE_MASK;
            if (shapeFirst[slot] == stateFace && shapeSecond[slot] == neighborFace) {
                if (RenderpearlTerrainAccel.STATS_ENABLED) statShapeHits++;
                return shapeResult[slot] != 0;
            }
            boolean visible = Shapes.joinIsNotEmpty(stateFace, neighborFace, BooleanOp.ONLY_FIRST);
            shapeFirst[slot] = stateFace;
            shapeSecond[slot] = neighborFace;
            shapeResult[slot] = (byte) (visible ? 1 : 0);
            if (RenderpearlTerrainAccel.STATS_ENABLED) statShapeMisses++;
            return visible;
        }
    }

    /**
     * Extracts immutable {@link SingleVariantMeta} for an exact {@link SingleVariant} wrapping
     * an exact {@link SimpleModelWrapper}. Returns {@code null} for any other model or custom part.
     */
    static SingleVariantMeta extractSingleVariantMeta(
        BlockStateModel model,
        RandomSource scratchRandom,
        ArrayList<BlockStateModelPart> scratchParts
    ) {
        if (model == null || model.getClass() != SingleVariant.class) {
            return null;
        }
        scratchParts.clear();
        BlockStateModelPart part;
        try {
            model.collectParts(scratchRandom, scratchParts);
            if (scratchParts.size() != 1) {
                return null;
            }
            part = scratchParts.get(0);
        } finally {
            scratchParts.clear();
        }
        if (part == null || part.getClass() != SimpleModelWrapper.class) {
            return null;
        }
        boolean useAo = part.useAmbientOcclusion();
        int mask = 0;
        BakedQuad[][] dirQuads = new BakedQuad[6][];
        boolean hasAnyTinted = false;
        Direction[] directions = DirTables.DIRECTIONS;
        for (int d = 0; d < 6; d++) {
            List<BakedQuad> list = part.getQuads(directions[d]);
            int n = list != null ? list.size() : 0;
            if (n > 0) {
                BakedQuad[] arr = new BakedQuad[n];
                for (int i = 0; i < n; i++) {
                    BakedQuad q = list.get(i);
                    if (q == null || q.materialInfo() == null || q.direction() == null) {
                        return null;
                    }
                    int ti = q.materialInfo().tintIndex();
                    if (ti < -1) {
                        return null;
                    }
                    arr[i] = q;
                    if (!hasAnyTinted && ti != -1) {
                        hasAnyTinted = true;
                    }
                }
                dirQuads[d] = arr;
                mask |= (1 << d);
            }
        }
        List<BakedQuad> uncList = part.getQuads(null);
        int uncN = uncList != null ? uncList.size() : 0;
        BakedQuad[] unculled = null;
        int[] uncFlags = null;
        if (uncN > 0) {
            unculled = new BakedQuad[uncN];
            uncFlags = new int[uncN];
            for (int i = 0; i < uncN; i++) {
                BakedQuad q = uncList.get(i);
                if (q == null || q.materialInfo() == null) {
                    return null;
                }
                int ti = q.materialInfo().tintIndex();
                if (ti < -1) {
                    return null;
                }
                unculled[i] = q;
                if (!hasAnyTinted && ti != -1) {
                    hasAnyTinted = true;
                }
                uncFlags[i] = q.direction() != null ? RenderpearlTerrainAccel.classifyQuadShape(q) : -1;
            }
        }
        return new SingleVariantMeta(useAo, mask, dirQuads, unculled, uncFlags, hasAnyTinted);
    }

    // -------------------------------------------------------------------------
    // 1. Section-compile direct fast path (zero map lookup, zero ThreadLocal)
    // -------------------------------------------------------------------------

    /**
     * Direct section-compile entrypoint called from {@code RenderpearlTerrainAccel}'s
     * palette and cached-fallback loops for exact {@link SingleVariant} models.
     */
    static void tesselateSectionSingleVariant(
        ModelBlockRenderer renderer,
        BlockQuadOutput out,
        float x, float y, float z,
        BlockAndTintGetter getter,
        RenderpearlTerrainAccel.RegionBlockCache rbc,
        RenderpearlTerrainAccel.FastLightCache flc,
        int idx,
        int cIdx,
        boolean interiorPalette,
        int wx, int wy, int wz,
        BlockPos pos,
        BlockState state,
        BlockStateModel model,
        SingleVariantMeta meta,
        RenderpearlTerrainAccel.CompileContext ctx
    ) {
        if (renderer == null
            || renderer.getClass() != ModelBlockRenderer.class
            || !(renderer instanceof ModelRendererAccess mra)) {
            if (renderer != null) {
                renderer.tesselateBlock(out, x, y, z, getter, pos, state, model, 0L);
            }
            return;
        }
        if (meta.empty) {
            if (RenderpearlTerrainAccel.STATS_ENABLED) ctx.modelScratch.statSvEmpty++;
            return;
        }
        tesselateSingleVariantCore(
            mra, out, x, y, z, getter, rbc, flc,
            idx, cIdx, interiorPalette, wx, wy, wz,
            pos, state, meta, ctx.modelScratch
        );
    }

    // -------------------------------------------------------------------------
    // 2. Bytecode hooks on ModelBlockRenderer (tesselateBlock & shouldRenderFace)
    // -------------------------------------------------------------------------

    /**
     * Hook at the head of {@code ModelBlockRenderer.tesselateBlock}. Returns {@code true} when
     * the exact {@link SingleVariant} fast path handled the call, or {@code false} to run vanilla
     * (weighted, multipart, custom, Marrow blocks, or disabled).
     */
    public static boolean tryTesselateBlockFast(
        ModelBlockRenderer renderer,
        BlockQuadOutput out,
        float x, float y, float z,
        BlockAndTintGetter getter,
        BlockPos pos,
        BlockState state,
        BlockStateModel model,
        long seed
    ) {
        if (!RenderpearlTerrainAccel.terrainRebuildEnabled
            || RenderpearlTerrainAccel.DISABLE_FAST_MODEL_CULL
            || model == null || model.getClass() != SingleVariant.class
            || state == null || pos == null || getter == null || out == null
            || !(renderer instanceof ModelRendererAccess mra)
            || state.getBlock() instanceof MarrowBlockBases.MarrowBlockRef) {
            return false;
        }
        RenderpearlTerrainAccel.CompileContext ctx = RenderpearlTerrainAccel.currentCompileContext();
        ThreadScratch scratch = ctx.modelScratch;
        SingleVariantMeta meta = scratch.getOrExtract((SingleVariant) model, ctx.scratchRandom, ctx.scratchParts);
        if (meta == null) {
            if (RenderpearlTerrainAccel.STATS_ENABLED) scratch.statSvFallback++;
            return false;
        }
        if (meta.empty) {
            if (RenderpearlTerrainAccel.STATS_ENABLED) scratch.statSvEmpty++;
            return true;
        }

        RenderpearlTerrainAccel.RegionBlockCache rbc = null;
        RenderpearlTerrainAccel.FastLightCache flc = null;
        int idx = -1;
        int wx = pos.getX();
        int wy = pos.getY();
        int wz = pos.getZ();
        if (!RenderpearlTerrainAccel.DISABLE_REGION_CACHE
            && getter instanceof RegionAccess ra
            && ra.marrow$getRegionCache() instanceof RenderpearlTerrainAccel.RegionBlockCache activeRbc) {
            int dx = wx - activeRbc.baseX;
            int dy = wy - activeRbc.baseY;
            int dz = wz - activeRbc.baseZ;
            // Require [1..18] so every 6-neighbor offset idx + DIR_GRID_OFF[d] stays in [0..19]^3.
            if (dx >= 1 && dx <= 18 && dy >= 1 && dy <= 18 && dz >= 1 && dz <= 18) {
                rbc = activeRbc;
                idx = (dy * 20 + dz) * 20 + dx;
                RenderpearlTerrainAccel.FastLightCache activeFlc = ctx.activeLightCache;
                if (activeFlc != null && activeFlc.enabled && activeFlc.anchored
                    && activeFlc.lastGetter == getter
                    && activeFlc.baseX == activeRbc.baseX
                    && activeFlc.baseY == activeRbc.baseY
                    && activeFlc.baseZ == activeRbc.baseZ) {
                    flc = activeFlc;
                }
            }
        }

        tesselateSingleVariantCore(
            mra, out, x, y, z, getter, rbc, flc,
            idx, -1, false, wx, wy, wz,
            pos, state, meta, scratch
        );
        return true;
    }

    /**
     * Hook at the head of {@code ModelBlockRenderer.shouldRenderFace}. Returns {@code -1} to
     * fall back to vanilla, {@code 0} for {@code false}, or {@code 1} for {@code true}.
     * Accelerates all models (including {@code WeightedVariants} and {@code MultiPartModel})
     * without touching {@code ThreadLocal} unless a partial-vs-partial shape query is needed.
     */
    public static int tryShouldRenderFaceFast(
        boolean cull,
        BlockAndTintGetter getter,
        BlockState state,
        Direction dir,
        BlockPos neighborPos
    ) {
        if (!RenderpearlTerrainAccel.terrainRebuildEnabled
            || RenderpearlTerrainAccel.DISABLE_FAST_MODEL_CULL) {
            return -1;
        }
        if (!cull) {
            return 1;
        }
        if (getter == null || state == null || dir == null || neighborPos == null) {
            return -1;
        }
        BlockState neighbor = null;
        if (!RenderpearlTerrainAccel.DISABLE_REGION_CACHE
            && getter instanceof RegionAccess ra
            && ra.marrow$getRegionCache() instanceof RenderpearlTerrainAccel.RegionBlockCache rbc) {
            neighbor = rbc.getOrFetch(neighborPos.getX(), neighborPos.getY(), neighborPos.getZ());
        }
        if (neighbor == null) {
            neighbor = getter.getBlockState(neighborPos);
            if (neighbor == null) {
                return -1;
            }
        }
        return shouldRenderFaceFast(state, neighbor, dir, dir.ordinal(), null) ? 1 : 0;
    }

    // -------------------------------------------------------------------------
    // 3. Core SingleVariant traversal & exact Block.shouldRenderFace fast path
    // -------------------------------------------------------------------------

    static void tesselateSingleVariantCore(
        ModelRendererAccess mra,
        BlockQuadOutput out,
        float x, float y, float z,
        BlockAndTintGetter getter,
        RenderpearlTerrainAccel.RegionBlockCache rbc,
        RenderpearlTerrainAccel.FastLightCache flc,
        int idx,
        int cIdx,
        boolean interiorPalette,
        int wx, int wy, int wz,
        BlockPos pos,
        BlockState state,
        SingleVariantMeta meta,
        ThreadScratch scratch
    ) {
        if (RenderpearlTerrainAccel.STATS_ENABLED) scratch.statSvBlocks++;

        BlockPos.MutableBlockPos scratchPos = (BlockPos.MutableBlockPos) mra.marrow$scratchPos();
        boolean cull = mra.marrow$cull();
        int visibleDirMask = meta.nonEmptyDirMask;
        if (visibleDirMask != 0 && cull) {
            visibleDirMask = computeVisibleDirMask(
                visibleDirMask, getter, rbc, idx, cIdx, interiorPalette,
                wx, wy, wz, pos, scratchPos, state, scratch
            );
        }
        BakedQuad[] unculled = meta.unculledQuads;
        if (visibleDirMask == 0 && unculled == null) {
            // Every directional face was culled and there are no unculled quads; skip offset/material scope.
            return;
        }

        float ox = x;
        float oy = y;
        float oz = z;
        if (state.hasOffsetFunction()) {
            Vec3 offset = state.getOffset(pos);
            ox = x + (float) offset.x;
            oy = y + (float) offset.y;
            oz = z + (float) offset.z;
        }

        BlockModelLighter lighter = (BlockModelLighter) mra.marrow$lighter();
        QuadInstance qi = (QuadInstance) mra.marrow$quadInstance();
        BlockColors blockColors = (BlockColors) mra.marrow$blockColors();
        boolean useAo = mra.marrow$ambientOcclusion()
            && state.getLightEmission() == 0
            && meta.useAmbientOcclusion;

        int prevMatTag = TerrainMaterialClassifier.beginBlock(getter, pos, state);
        try {
            if (useAo) {
                if (!meta.hasAnyTintedQuad) {
                    emitSingleVariantAoUntinted(
                        lighter, qi, out, ox, oy, oz, getter, pos, state, meta, visibleDirMask, unculled
                    );
                } else {
                    emitSingleVariantAoTinted(
                        lighter, qi, blockColors, out, ox, oy, oz, getter, pos, state, meta, visibleDirMask, unculled
                    );
                }
            } else {
                boolean fastFlatLight = flc != null && rbc != null && idx >= 0
                    && flc.enabled && flc.anchored && flc.lastGetter == getter
                    && flc.baseX == rbc.baseX && flc.baseY == rbc.baseY && flc.baseZ == rbc.baseZ;
                emitSingleVariantFlat(
                    lighter, qi, scratchPos, blockColors, out, ox, oy, oz, getter,
                    fastFlatLight ? flc : null, idx, wx, wy, wz, pos, state, meta, visibleDirMask, unculled
                );
            }
        } finally {
            TerrainMaterialClassifier.endBlock(prevMatTag);
        }
    }

    private static int computeVisibleDirMask(
        int mask,
        BlockAndTintGetter getter,
        RenderpearlTerrainAccel.RegionBlockCache rbc,
        int idx,
        int cIdx,
        boolean interiorPalette,
        int wx, int wy, int wz,
        BlockPos pos,
        BlockPos.MutableBlockPos scratchPos,
        BlockState state,
        ThreadScratch scratch
    ) {
        int visible = 0;
        Direction[] directions = DirTables.DIRECTIONS;
        if (interiorPalette && rbc != null) {
            byte[] cIds = rbc.centerIds;
            byte[] pFlags = rbc.palFlags;
            BlockState[] pt = rbc.palTable;
            for (int m = mask; m != 0; m &= m - 1) {
                int dOrd = Integer.numberOfTrailingZeros(m);
                int nPid = cIds[cIdx + CENTER_OFF[dOrd]] & 0xFF;
                int nf = pFlags[nPid];
                if ((nf & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_SOLID) != 0) {
                    if (RenderpearlTerrainAccel.STATS_ENABLED) {
                        scratch.statFacesTested++;
                        scratch.statFacesCulled++;
                    }
                    continue;
                }
                if ((nf & RenderpearlTerrainAccel.RegionBlockCache.PAL_FLAG_AIR) != 0) {
                    if (RenderpearlTerrainAccel.STATS_ENABLED) scratch.statFacesTested++;
                    visible |= (1 << dOrd);
                    continue;
                }
                if (shouldRenderFaceFast(state, pt[nPid], directions[dOrd], dOrd, scratch)) {
                    visible |= (1 << dOrd);
                }
            }
        } else if (rbc != null && idx >= 0) {
            for (int m = mask; m != 0; m &= m - 1) {
                int dOrd = Integer.numberOfTrailingZeros(m);
                BlockState neighbor = rbc.getAt(
                    idx + DIR_GRID_OFF[dOrd],
                    wx + DIR_DX[dOrd], wy + DIR_DY[dOrd], wz + DIR_DZ[dOrd]
                );
                if (shouldRenderFaceFast(state, neighbor, directions[dOrd], dOrd, scratch)) {
                    visible |= (1 << dOrd);
                }
            }
        } else {
            for (int m = mask; m != 0; m &= m - 1) {
                int dOrd = Integer.numberOfTrailingZeros(m);
                Direction dir = directions[dOrd];
                BlockState neighbor = getter.getBlockState(scratchPos.setWithOffset(pos, dir));
                if (shouldRenderFaceFast(state, neighbor, dir, dOrd, scratch)) {
                    visible |= (1 << dOrd);
                }
            }
        }
        return visible;
    }

    private static void emitSingleVariantAoUntinted(
        BlockModelLighter lighter,
        QuadInstance qi,
        BlockQuadOutput out,
        float ox, float oy, float oz,
        BlockAndTintGetter getter,
        BlockPos pos,
        BlockState state,
        SingleVariantMeta meta,
        int visibleDirMask,
        BakedQuad[] unculled
    ) {
        if (visibleDirMask != 0) {
            BakedQuad[][] dirQuads = meta.dirQuads;
            for (int m = visibleDirMask; m != 0; m &= m - 1) {
                BakedQuad[] quads = dirQuads[Integer.numberOfTrailingZeros(m)];
                for (int i = 0, n = quads.length; i < n; i++) {
                    BakedQuad q = quads[i];
                    lighter.prepareQuadAmbientOcclusion(getter, state, pos, q, qi);
                    qi.setColor(-1);
                    out.put(ox, oy, oz, q, qi);
                }
            }
        }
        if (unculled != null) {
            for (int i = 0, n = unculled.length; i < n; i++) {
                BakedQuad q = unculled[i];
                lighter.prepareQuadAmbientOcclusion(getter, state, pos, q, qi);
                qi.setColor(-1);
                out.put(ox, oy, oz, q, qi);
            }
        }
    }

    private static void emitSingleVariantAoTinted(
        BlockModelLighter lighter,
        QuadInstance qi,
        BlockColors blockColors,
        BlockQuadOutput out,
        float ox, float oy, float oz,
        BlockAndTintGetter getter,
        BlockPos pos,
        BlockState state,
        SingleVariantMeta meta,
        int visibleDirMask,
        BakedQuad[] unculled
    ) {
        List<BlockTintSource> sources = null;
        boolean hasTint0 = false;
        int tint0 = -1;
        boolean hasTint1 = false;
        int tint1 = -1;
        int[] extraTintVals = null;
        boolean[] extraTintSet = null;

        if (visibleDirMask != 0) {
            BakedQuad[][] dirQuads = meta.dirQuads;
            for (int m = visibleDirMask; m != 0; m &= m - 1) {
                BakedQuad[] quads = dirQuads[Integer.numberOfTrailingZeros(m)];
                for (int i = 0, n = quads.length; i < n; i++) {
                    BakedQuad q = quads[i];
                    lighter.prepareQuadAmbientOcclusion(getter, state, pos, q, qi);
                    int ti = q.materialInfo().tintIndex();
                    int color;
                    if (ti == -1) {
                        color = -1;
                    } else if (ti == 0 && hasTint0) {
                        color = tint0;
                    } else if (ti == 1 && hasTint1) {
                        color = tint1;
                    } else {
                        if (sources == null) {
                            sources = blockColors.getTintSources(state);
                        }
                        if (ti == 0) {
                            tint0 = evalTint(sources, 0, state, getter, pos);
                            hasTint0 = true;
                            color = tint0;
                        } else if (ti == 1) {
                            tint1 = evalTint(sources, 1, state, getter, pos);
                            hasTint1 = true;
                            color = tint1;
                        } else if (ti >= sources.size()) {
                            color = -1;
                        } else {
                            if (extraTintVals == null) {
                                int sz = sources.size();
                                extraTintVals = new int[sz];
                                extraTintSet = new boolean[sz];
                            }
                            if (!extraTintSet[ti]) {
                                extraTintVals[ti] = evalTint(sources, ti, state, getter, pos);
                                extraTintSet[ti] = true;
                            }
                            color = extraTintVals[ti];
                        }
                    }
                    qi.setColor(color);
                    out.put(ox, oy, oz, q, qi);
                }
            }
        }
        if (unculled != null) {
            for (int i = 0, n = unculled.length; i < n; i++) {
                BakedQuad q = unculled[i];
                lighter.prepareQuadAmbientOcclusion(getter, state, pos, q, qi);
                int ti = q.materialInfo().tintIndex();
                int color;
                if (ti == -1) {
                    color = -1;
                } else if (ti == 0 && hasTint0) {
                    color = tint0;
                } else if (ti == 1 && hasTint1) {
                    color = tint1;
                } else {
                    if (sources == null) {
                        sources = blockColors.getTintSources(state);
                    }
                    if (ti == 0) {
                        tint0 = evalTint(sources, 0, state, getter, pos);
                        hasTint0 = true;
                        color = tint0;
                    } else if (ti == 1) {
                        tint1 = evalTint(sources, 1, state, getter, pos);
                        hasTint1 = true;
                        color = tint1;
                    } else if (ti >= sources.size()) {
                        color = -1;
                    } else {
                        if (extraTintVals == null) {
                            int sz = sources.size();
                            extraTintVals = new int[sz];
                            extraTintSet = new boolean[sz];
                        }
                        if (!extraTintSet[ti]) {
                            extraTintVals[ti] = evalTint(sources, ti, state, getter, pos);
                            extraTintSet[ti] = true;
                        }
                        color = extraTintVals[ti];
                    }
                }
                qi.setColor(color);
                out.put(ox, oy, oz, q, qi);
            }
        }
    }

    private static void emitSingleVariantFlat(
        BlockModelLighter lighter,
        QuadInstance qi,
        BlockPos.MutableBlockPos scratchPos,
        BlockColors blockColors,
        BlockQuadOutput out,
        float ox, float oy, float oz,
        BlockAndTintGetter getter,
        RenderpearlTerrainAccel.FastLightCache flc,
        int idx,
        int wx, int wy, int wz,
        BlockPos pos,
        BlockState state,
        SingleVariantMeta meta,
        int visibleDirMask,
        BakedQuad[] unculled
    ) {
        boolean hasTints = meta.hasAnyTintedQuad;
        List<BlockTintSource> sources = null;
        boolean hasTint0 = false;
        int tint0 = -1;
        boolean hasTint1 = false;
        int tint1 = -1;
        int[] extraTintVals = null;
        boolean[] extraTintSet = null;
        CardinalLighting cardinalLighting = flc != null ? getter.cardinalLighting() : null;

        if (visibleDirMask != 0) {
            BakedQuad[][] dirQuads = meta.dirQuads;
            Direction[] directions = DirTables.DIRECTIONS;
            for (int m = visibleDirMask; m != 0; m &= m - 1) {
                int dOrd = Integer.numberOfTrailingZeros(m);
                int light;
                if (flc != null) {
                    light = flc.getLightCoordsAt(
                        getter, state,
                        idx + DIR_GRID_OFF[dOrd],
                        wx + DIR_DX[dOrd], wy + DIR_DY[dOrd], wz + DIR_DZ[dOrd],
                        scratchPos
                    );
                } else {
                    scratchPos.setWithOffset(pos, directions[dOrd]);
                    light = lighter.getLightCoords(state, getter, scratchPos);
                }
                BakedQuad[] quads = dirQuads[dOrd];
                for (int i = 0, n = quads.length; i < n; i++) {
                    BakedQuad q = quads[i];
                    if (cardinalLighting != null && light != -1) {
                        qi.setLightCoords(light);
                        Direction shadeOverride = q.materialInfo().shadeDirectionOverride();
                        float bright = cardinalLighting.byFace(shadeOverride != null ? shadeOverride : q.direction());
                        qi.setBrightness((short) ARGB.as8BitChannel(bright));
                    } else {
                        lighter.prepareQuadFlat(getter, state, pos, light, q, qi);
                    }
                    int color = -1;
                    if (hasTints) {
                        int ti = q.materialInfo().tintIndex();
                        if (ti != -1) {
                            if (ti == 0 && hasTint0) {
                                color = tint0;
                            } else if (ti == 1 && hasTint1) {
                                color = tint1;
                            } else {
                                if (sources == null) {
                                    sources = blockColors.getTintSources(state);
                                }
                                if (ti == 0) {
                                    tint0 = evalTint(sources, 0, state, getter, pos);
                                    hasTint0 = true;
                                    color = tint0;
                                } else if (ti == 1) {
                                    tint1 = evalTint(sources, 1, state, getter, pos);
                                    hasTint1 = true;
                                    color = tint1;
                                } else if (ti >= sources.size()) {
                                    color = -1;
                                } else {
                                    if (extraTintVals == null) {
                                        int sz = sources.size();
                                        extraTintVals = new int[sz];
                                        extraTintSet = new boolean[sz];
                                    }
                                    if (!extraTintSet[ti]) {
                                        extraTintVals[ti] = evalTint(sources, ti, state, getter, pos);
                                        extraTintSet[ti] = true;
                                    }
                                    color = extraTintVals[ti];
                                }
                            }
                        }
                    }
                    qi.setColor(color);
                    out.put(ox, oy, oz, q, qi);
                }
            }
        }

        if (unculled != null) {
            int[] uncFlags = meta.unculledShapeFlags;
            boolean hasSelfLight = false;
            int selfLight = 0;
            boolean checkedFullCollision = false;
            boolean fullCollision = false;
            for (int i = 0, n = unculled.length; i < n; i++) {
                BakedQuad q = unculled[i];
                int shapeFlags = uncFlags[i];
                if (flc != null && cardinalLighting != null && shapeFlags >= 0) {
                    boolean faceCubic;
                    if ((shapeFlags & RenderpearlTerrainAccel.QUAD_FLAG_CUBIC_ALWAYS) != 0) {
                        faceCubic = true;
                    } else if ((shapeFlags & RenderpearlTerrainAccel.QUAD_FLAG_CUBIC_NEEDS_COLLISION) != 0) {
                        if (!checkedFullCollision) {
                            fullCollision = state.isCollisionShapeFullBlock(getter, pos);
                            checkedFullCollision = true;
                        }
                        faceCubic = fullCollision;
                    } else {
                        faceCubic = false;
                    }
                    int light;
                    if (faceCubic) {
                        int qd = q.direction().ordinal();
                        light = flc.getLightCoordsAt(
                            getter, state,
                            idx + DIR_GRID_OFF[qd],
                            wx + DIR_DX[qd], wy + DIR_DY[qd], wz + DIR_DZ[qd],
                            scratchPos
                        );
                    } else {
                        if (!hasSelfLight) {
                            selfLight = flc.getLightCoordsAt(getter, state, idx, wx, wy, wz, scratchPos);
                            hasSelfLight = true;
                        }
                        light = selfLight;
                    }
                    qi.setLightCoords(light);
                    Direction shadeOverride = q.materialInfo().shadeDirectionOverride();
                    float bright = cardinalLighting.byFace(shadeOverride != null ? shadeOverride : q.direction());
                    qi.setBrightness((short) ARGB.as8BitChannel(bright));
                } else {
                    lighter.prepareQuadFlat(getter, state, pos, -1, q, qi);
                }
                int color = -1;
                if (hasTints) {
                    int ti = q.materialInfo().tintIndex();
                    if (ti != -1) {
                        if (ti == 0 && hasTint0) {
                            color = tint0;
                        } else if (ti == 1 && hasTint1) {
                            color = tint1;
                        } else {
                            if (sources == null) {
                                sources = blockColors.getTintSources(state);
                            }
                            if (ti == 0) {
                                tint0 = evalTint(sources, 0, state, getter, pos);
                                hasTint0 = true;
                                color = tint0;
                            } else if (ti == 1) {
                                tint1 = evalTint(sources, 1, state, getter, pos);
                                hasTint1 = true;
                                color = tint1;
                            } else if (ti >= sources.size()) {
                                color = -1;
                            } else {
                                if (extraTintVals == null) {
                                    int sz = sources.size();
                                    extraTintVals = new int[sz];
                                    extraTintSet = new boolean[sz];
                                }
                                if (!extraTintSet[ti]) {
                                    extraTintVals[ti] = evalTint(sources, ti, state, getter, pos);
                                    extraTintSet[ti] = true;
                                }
                                color = extraTintVals[ti];
                            }
                        }
                    }
                }
                qi.setColor(color);
                out.put(ox, oy, oz, q, qi);
            }
        }
    }

    private static int evalTint(
        List<BlockTintSource> sources,
        int index,
        BlockState state,
        BlockAndTintGetter getter,
        BlockPos pos
    ) {
        if (index >= sources.size()) {
            return -1;
        }
        BlockTintSource src = sources.get(index);
        return src != null ? src.colorInWorld(state, getter, pos) : -1;
    }

    /**
     * Exact parity implementation of vanilla {@code Block.shouldRenderFace(state, neighbor, dir)}
     * verified against MC {@code 26.4.1} bytecode:
     * <ol>
     *   <li>If {@code neighbor.isSolidRender()} then {@code neighbor.getFaceOcclusionShape(opp)}
     *       is guaranteed {@code == Shapes.block()} -> return {@code false}.</li>
     *   <li>If {@code !neighbor.canOcclude()} then {@code neighbor.getFaceOcclusionShape(opp)}
     *       is guaranteed {@code == Shapes.empty()} -> return {@code true} for air on vanilla
     *       blocks or {@code !state.skipRendering(neighbor, dir)} otherwise.</li>
     *   <li>Otherwise inspect {@code neighbor.getFaceOcclusionShape(opp)}, check
     *       {@code == Shapes.block()}, {@code state.skipRendering}, {@code == Shapes.empty()},
     *       {@code state.getFaceOcclusionShape(dir) == Shapes.empty()}, and finally query the
     *       zero-allocation thread-local identity {@link VoxelShape} pair cache (fetching
     *       {@code ThreadScratch} lazily only when needed).</li>
     * </ol>
     */
    static boolean shouldRenderFaceFast(
        BlockState state,
        BlockState neighbor,
        Direction dir,
        int dOrd,
        ThreadScratch scratch
    ) {
        if (RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) scratch.statFacesTested++;
        if (neighbor.isSolidRender()) {
            if (RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) scratch.statFacesCulled++;
            return false;
        }
        if (!neighbor.canOcclude()) {
            if (neighbor.isAir() && !(state.getBlock() instanceof MarrowBlockBases.MarrowBlockRef)) {
                return true;
            }
            if (state.skipRendering(neighbor, dir)) {
                if (RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) scratch.statFacesCulled++;
                return false;
            }
            return true;
        }
        VoxelShape neighborFace = neighbor.getFaceOcclusionShape(DirTables.OPPOSITES[dOrd]);
        if (neighborFace == Shapes.block()) {
            if (RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) scratch.statFacesCulled++;
            return false;
        }
        if (state.skipRendering(neighbor, dir)) {
            if (RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) scratch.statFacesCulled++;
            return false;
        }
        VoxelShape empty = Shapes.empty();
        if (neighborFace == empty) {
            return true;
        }
        VoxelShape stateFace = state.getFaceOcclusionShape(dir);
        if (stateFace == empty) {
            return true;
        }
        ThreadScratch s = scratch != null ? scratch : RenderpearlTerrainAccel.currentCompileContext().modelScratch;
        boolean visible = s.queryShapePair(stateFace, neighborFace);
        if (!visible && RenderpearlTerrainAccel.STATS_ENABLED && scratch != null) {
            scratch.statFacesCulled++;
        }
        return visible;
    }
}
