package com.marrow.mc264;

import com.marrow.hostcore.Mc264FeatureAccelHooks.*;

import it.unimi.dsi.fastutil.ints.IntSet;

import net.minecraft.core.*;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.*;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;
import net.minecraft.world.level.material.*;

import java.lang.ref.WeakReference;
import java.util.*;

/** Region-owned read cache, weak decoration caches and worker-local vein scratch. */
public final class FeatureAccelRuntime {
    private FeatureAccelRuntime() {}

    public static synchronized void clearCaches() {
        structureGroups.clear();
        synchronized (indices) {
            indices.clear();
        }
    }

    private static final class Cache {
        final ChunkAccess[] chunks = new ChunkAccess[9];
        final long[] keys = new long[4];
        final LevelChunkSection[] secs = new LevelChunkSection[4];
        final int min, max, base, count, cx, cz;
        int lastSecX = Integer.MIN_VALUE, lastSecY, lastSecZ, biomeValidated;
        LevelChunkSection lastSec;

        Cache(WorldGenRegion r) {
            min = r.getMinY();
            max = r.getMaxY();
            base = r.getMinSectionY();
            count = r.getSectionsCount();
            cx = r.getCenter().x();
            cz = r.getCenter().z();
        }

        int index(int x, int z) {
            int a = (x >> 4) - cx + 1, b = (z >> 4) - cz + 1;
            return a < 0 || a > 2 || b < 0 || b > 2 ? -1 : 3 * a + b;
        }

        LevelChunkSection section(int i, int y) {
            int j = (y >> 4) - base;
            long key = (long) i * count + j;
            int slot = (int) (key ^ (key >>> 2)) & 3;
            if (secs[slot] == null || keys[slot] != key) {
                secs[slot] = chunks[i].getSection(j);
                keys[slot] = key;
            }
            lastSecX = cx + i / 3 - 1;
            lastSecY = y >> 4;
            lastSecZ = cz + i % 3 - 1;
            return lastSec = secs[slot];
        }

        LevelChunkSection read(WorldGenRegion r, int x, int y, int z) {
            if ((x >> 4) == lastSecX && (y >> 4) == lastSecY && (z >> 4) == lastSecZ)
                return lastSec;
            int i = index(x, z);
            if (i < 0) return null;
            if (chunks[i] == null) chunks[i] = r.getChunk(x >> 4, z >> 4);
            if (chunks[i] == null || y < min || y > max) return null;
            return section(i, y);
        }
    }

    private static Cache cache(Object o) {
        if (!FeatureAccelState.isRegionCacheEnabled() || !(o instanceof RegionCacheBridge b))
            return null;
        Cache c = (Cache) b.marrow$getRegionCache();
        if (c == null && b.marrow$writeRadius() == 1)
            b.marrow$setRegionCache(c = new Cache((WorldGenRegion) o));
        if (c != null && FeatureAccelState.STATS) FeatureAccelState.regionLookups.increment();
        return c;
    }

    private static Cache biomeCache(Object o, int x, int z) {
        Cache c = cache(o);
        if (c == null) return null;
        WorldGenRegion r = (WorldGenRegion) o;
        int i = c.index(x, z);
        if (i < 0) return null;
        // EMPTY access alone does not establish that the step allows BIOMES.
        if ((c.biomeValidated & (1 << i)) == 0) {
            var chunk = r.getChunk(x >> 4, z >> 4, ChunkStatus.BIOMES, false);
            if (chunk == null) return null;
            c.chunks[i] = chunk;
            c.biomeValidated |= 1 << i;
        }
        return c.chunks[i] == null ? null : c;
    }

    public static BlockState getBlockState(Object o, BlockPos p) {
        int x = p.getX(), y = p.getY(), z = p.getZ();
        Cache c = cache(o);
        if (c == null) return null;
        var s = c.read((WorldGenRegion) o, x, y, z);
        if (s == null) return null;
        return s.hasOnlyAir()
                ? Blocks.AIR.defaultBlockState()
                : s.getBlockState(x & 15, y & 15, z & 15);
    }

    public static FluidState getFluidState(Object o, BlockPos p) {
        int x = p.getX(), y = p.getY(), z = p.getZ();
        Cache c = cache(o);
        if (c == null) return null;
        var s = c.read((WorldGenRegion) o, x, y, z);
        if (s == null) return null;
        return s.hasOnlyAir()
                ? Fluids.EMPTY.defaultFluidState()
                : s.getFluidState(x & 15, y & 15, z & 15);
    }

    public static Holder<Biome> getBiome(Object o, int x, int y, int z) {
        Cache c = biomeCache(o, x, z);
        if (c == null) return null;
        int i = c.index(x, z);
        if (!c.chunks[i].getHighestGeneratedStatus().isOrAfter(ChunkStatus.BIOMES)) return null;
        y = Math.clamp(y, c.min, c.max);
        return c.section(i, y).getBiome(x & 15, y & 15, z & 15);
    }

    private static final Map<Registry<Structure>, Map<Integer, List<Structure>>> structureGroups =
            new WeakHashMap<>();

    public static synchronized Map<Integer, List<Structure>> structures(Registry<Structure> reg) {
        var result = structureGroups.get(reg);
        if (result != null) return result;
        result = new HashMap<>();
        for (var structure : reg)
            result.computeIfAbsent(structure.step().ordinal(), key -> new ArrayList<>())
                    .add(structure);
        structureGroups.put(reg, result);
        return result;
    }

    // StepFeatureData is a record. Hashing it on every merge would walk the entire feature list.
    private static final Map<ChunkGenerator, List<StepCache>> indices = new WeakHashMap<>();

    private static final class StepCache extends WeakReference<FeatureSorter.StepFeatureData> {
        final Map<HolderSet<PlacedFeature>, int[]> sets = new WeakHashMap<>();

        StepCache(FeatureSorter.StepFeatureData step) {
            super(step);
        }
    }

    private static StepCache findStep(
            ChunkGenerator generator, FeatureSorter.StepFeatureData step) {
        var steps = indices.computeIfAbsent(generator, k -> new ArrayList<>());
        for (int i = steps.size() - 1; i >= 0; i--) {
            var entry = steps.get(i);
            if (entry.refersTo(step)) return entry;
            if (entry.refersTo(null)) steps.remove(i);
        }
        var entry = new StepCache(step);
        steps.add(entry);
        return entry;
    }

    public static void merge(
            HolderSet<PlacedFeature> set,
            IntSet out,
            FeatureSorter.StepFeatureData step,
            ChunkGenerator g) {
        if (FeatureAccelState.STATS) FeatureAccelState.merges.increment();
        int[] ids;
        synchronized (indices) {
            var cache = findStep(g, step).sets;
            ids = cache.get(set);
            if (ids == null) {
                ids = new int[set.size()];
                int i = 0;
                for (var h : set) ids[i++] = step.indexMapping().applyAsInt(h.value());
                Arrays.sort(ids);
                cache.put(set, ids);
            }
        }
        for (int id : ids) out.add(id);
    }

    /** Worker scratch retains only primitive arrays and mutable positions between veins. */
    public static final class Ore {
        private Ore() {}

        static final ThreadLocal<Ore> local = ThreadLocal.withInitial(Ore::new);
        final BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        double[] sphere = new double[0];
        int[] lo = new int[0], hi = new int[0];
        WorldGenLevel level;
        int used;
        Slot[] slots = {new Slot(), new Slot(), new Slot(), new Slot()};

        public static boolean eligible(Object l) {
            return FeatureAccelState.isOreFastEnabled()
                    && l instanceof WorldGenRegion
                    && local.get().level == null;
        }

        static final int[] DX = {0, 0, 0, 0, -1, 1},
                DY = {-1, 1, 0, 0, 0, 0},
                DZ = {0, 0, -1, 1, 0, 0};
        final BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();

        boolean exposedOK(float chance, RandomSource rng, int x, int y, int z) {
            if (chance <= 0 || (chance < 1 && rng.nextFloat() >= chance)) return true;
            for (int i = 0; i < 6; i++) {
                int a = x + DX[i], b = y + DY[i], c = z + DZ[i];
                Slot s = section(neighbor.set(a, b, c));
                if (s == null || s.section.getBlockState(a & 15, b & 15, c & 15).isAir())
                    return false;
            }
            return true;
        }

        public static boolean vein(
                OreFeature ore,
                WorldGenLevel world,
                RandomSource rng,
                double ax,
                double bx,
                double az,
                double bz,
                double ay,
                double by,
                int x0,
                int z0,
                int width) {
            if (FeatureAccelState.STATS) FeatureAccelState.veins.increment();
            Ore o = local.get();
            o.level = world;
            try {
                return o.raster(ore, rng, ax, bx, az, bz, ay, by, x0, z0, width);
            } finally {
                o.releaseAll();
            }
        }

        private void releaseAll() {
            try {
                while (used > 0) {
                    Slot slot = slots[--used];
                    var section = slot.section;
                    slot.section = null;
                    slot.data = null;
                    slot.bits = null;
                    slot.size = 0;
                    slot.ready = false;
                    section.release();
                }
            } finally {
                level = null;
                if (used > 0) releaseAll();
            }
        }

        boolean raster(
                OreFeature ore,
                RandomSource rng,
                double ax,
                double bx,
                double az,
                double bz,
                double ay,
                double by,
                int x0,
                int z0,
                int w) {
            int n = ore.size(), area = w * w;
            if (sphere.length < 4 * n) sphere = new double[4 * n];
            if (lo.length < area) {
                lo = new int[area];
                hi = new int[area];
            }
            Arrays.fill(lo, 0, area, Integer.MAX_VALUE);
            Arrays.fill(hi, 0, area, Integer.MIN_VALUE);
            double[] v = sphere;

            double maxR = 0.0;
            for (int i = 0; i < n; i++) {
                float t = (float) i / n;
                int k = 4 * i;
                v[k] = Mth.lerp((double) t, ax, bx);
                v[k + 1] = Mth.lerp((double) t, ay, by);
                v[k + 2] = Mth.lerp((double) t, az, bz);
                double scale = rng.nextDouble() * n / 16.0;
                double radius = ((Mth.sin((float) Math.PI * t) + 1.0f) * scale + 1.0) * 0.5;
                v[k + 3] = radius;
                maxR = Math.max(maxR, radius);
            }

            // Match MC 26.4.1 OreFeature.doPlace collinear step-distance culling exactly.
            double step = Mth.length(bx - ax, by - ay, bz - az) / (double) n;
            for (int i = 0; i < n - 1; i++) {
                double r = v[4 * i + 3];
                if (r <= 0.0) continue;
                for (int j = i + 1; j < n; j++) {
                    double other = v[4 * j + 3];
                    if (other <= 0.0) continue;
                    double dist = (double) (j - i) * step;
                    double diff = r - other;
                    if (diff * diff > dist * dist) {
                        if (diff > 0.0) {
                            v[4 * j + 3] = -1.0;
                        } else {
                            v[4 * i + 3] = -1.0;
                            break;
                        }
                    }
                    if (dist > maxR) {
                        break;
                    }
                }
            }

            int minY = level.getMinY(),
                    maxY = level.getMaxY(),
                    xmin = w,
                    xmax = -1,
                    zmin = w,
                    zmax = -1;
            for (int k = 0; k < 4 * n; k += 4) {
                double r = v[k + 3];
                if (r < 0.0) continue;
                double x = v[k], y = v[k + 1] - .5, z = v[k + 2], rr = r * r;
                int a = Math.max(Mth.floor(x - r), x0),
                        b = Math.clamp(Mth.floor(x + r), a, x0 + w - 1);
                int c = Math.max(Mth.floor(z - r), z0),
                        d = Math.clamp(Mth.floor(z + r), c, z0 + w - 1);
                for (int xx = a; xx <= b; xx++) {
                    double dx = xx + .5 - x, left = rr - dx * dx;
                    if (left <= 0) continue;
                    int row = (xx - x0) * w - z0;
                    for (int zz = c; zz <= d; zz++) {
                        double dz = zz + .5 - z, h2 = left - dz * dz;
                        if (h2 <= 0) continue;
                        double h = Math.sqrt(h2);
                        int l = Math.max(minY, Mth.floor(y - h) + 1),
                                u = Math.min(maxY, Mth.ceil(y + h) - 1);
                        if (l > u) continue;
                        int idx = row + zz;
                        lo[idx] = Math.min(lo[idx], l);
                        hi[idx] = Math.max(hi[idx], u);
                    }
                }
                xmin = Math.min(xmin, a - x0);
                xmax = Math.max(xmax, b - x0);
                zmin = Math.min(zmin, c - z0);
                zmax = Math.max(zmax, d - z0);
            }
            return place(ore, rng, x0, z0, w, xmin, xmax, zmin, zmax);
        }

        static int match(
                List<BlockReplacement> rules, BlockState state, BlockPos pos, RandomSource rng) {
            for (int i = 0; i < rules.size(); i++)
                if (rules.get(i).target().test(state, pos, rng)) return i;
            return -1;
        }

        private static final class Slot {
            long key;
            LevelChunkSection section;
            FeaturePaletteDataBridge data;
            BitStorage bits;
            int size;
            boolean any;
            boolean ready;
            final byte[] table = new byte[256];
            final int[] direct = new int[256], ids = new int[128];

            static boolean sameFlags(BlockState a, BlockState b) {
                var f = a.getFluidState();
                var g = b.getFluidState();
                return a.isAir() == b.isAir()
                        && a.isRandomlyTicking() == b.isRandomlyTicking()
                        && f.isEmpty() == g.isEmpty()
                        && f.isRandomlyTicking() == g.isRandomlyTicking();
            }

            void sync(List<BlockReplacement> rules, BlockPos pos, RandomSource rng) {
                ready = true;
                var raw =
                        section.getStates() instanceof FeaturePaletteBridge bridge
                                ? bridge.marrow$featureData()
                                : null;
                if (!(raw instanceof FeaturePaletteDataBridge d)
                        || !(d.marrow$featureStorage() instanceof BitStorage storage)
                        || !(d.marrow$featurePalette() instanceof Palette<?> palette)
                        || !(palette instanceof LinearPalette
                                || palette instanceof HashMapPalette
                                || palette instanceof SingleValuePalette)) {
                    data = null;
                    size = 0;
                    return;
                }
                int n = palette.getSize();
                if (n <= 0 || n > 256 || storage.getSize() != 4096) {
                    data = null;
                    size = 0;
                    return;
                }
                if (data == d && size == n) return;
                data = d;
                bits = storage;
                size = n;
                any = false;
                Arrays.fill(ids, 0, rules.size(), -2);
                // A zero-bit section must promote through setBlockState before any direct write.
                boolean simple =
                        storage instanceof SimpleBitStorage
                                && (palette instanceof LinearPalette
                                        || palette instanceof HashMapPalette);
                for (int i = 0; i < n; i++) {
                    int r = match(rules, (BlockState) palette.valueFor(i), pos, rng);
                    table[i] = (byte) r;
                    any |= r >= 0;
                    direct[i] = -1;
                    if (r >= 0) {
                        BlockState to = rules.get(r).state();
                        if (ids[r] == -2) {
                            ids[r] = -1;
                            for (int j = 0; j < n; j++)
                                if (palette.valueFor(j) == to) {
                                    ids[r] = j;
                                    break;
                                }
                        }
                        if (simple
                                && ids[r] >= 0
                                && sameFlags((BlockState) palette.valueFor(i), to))
                            direct[i] = ids[r];
                    }
                }
            }
        }

        Slot section(BlockPos pos) {
            int j = level.getSectionIndex(pos.getY());
            if (j < 0 || j >= level.getSectionsCount()) return null;
            long k = SectionPos.asLong(pos);
            for (int i = 0; i < used; i++) if (slots[i].key == k) return slots[i];
            if (used == slots.length) {
                slots = Arrays.copyOf(slots, used * 2);
                for (int i = used; i < slots.length; i++) slots[i] = new Slot();
            }
            var s = level.getChunk(pos.getX() >> 4, pos.getZ() >> 4).getSection(j);
            s.acquire();
            Slot slot = slots[used++];
            slot.section = s;
            slot.key = k;
            return slot;
        }

        boolean place(
                OreFeature ore,
                RandomSource rng,
                int x0,
                int z0,
                int width,
                int xmin,
                int xmax,
                int zmin,
                int zmax) {
            var rules = ore.targetStates();
            boolean pure = rules.size() <= 128, changed = false;
            for (int i = 0; i < rules.size(); i++) {
                var t = rules.get(i).target().getClass();
                pure &=
                        t == TagMatchTest.class
                                || t == BlockMatchTest.class
                                || t == BlockStateMatchTest.class;
            }
            for (int a = xmin; a <= xmax; a++)
                for (int b = zmin; b <= zmax; b++) {
                    int idx = a * width + b, l = lo[idx], h = hi[idx];
                    if (l == Integer.MAX_VALUE) continue;
                    int x = x0 + a, z = z0 + b;
                    boolean whole =
                            level.ensureCanWrite(p.set(x, l, z))
                                    && (l == h || level.ensureCanWrite(p.set(x, h, z)));
                    Slot slot = null;
                    int sy = Integer.MIN_VALUE;
                    for (int y = l; y <= h; y++) {
                        p.setY(y);
                        if (!whole && !level.ensureCanWrite(p)) continue;
                        if (sy != (y >> 4)) {
                            sy = y >> 4;
                            slot = section(p);
                            if (slot != null && pure && !slot.ready) slot.sync(rules, p, rng);
                        }
                        if (slot == null) continue;
                        int r, id = -1, block = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
                        if (pure && slot.data != null) {
                            if (!slot.any) {
                                if (whole) y = Math.min(h, y | 15);
                                continue;
                            }
                            id = slot.size == 1 ? 0 : slot.bits.get(block);
                            r = slot.table[id];
                        } else
                            r =
                                    match(
                                            rules,
                                            slot.section.getBlockState(x & 15, y & 15, z & 15),
                                            p,
                                            rng);
                        if (r >= 0 && exposedOK(ore.discardChanceOnAirExposure(), rng, x, y, z)) {
                            if (id >= 0 && slot.direct[id] >= 0) {
                                slot.bits.set(block, slot.direct[id]);
                                changed = true;
                                continue;
                            }
                            slot.section.setBlockState(
                                    x & 15, y & 15, z & 15, rules.get(r).state(), false);
                            changed = true;
                            if (id >= 0 && slot.ids[r] < 0) slot.sync(rules, p, rng);
                        }
                    }
                }
            return changed;
        }
    }
}
