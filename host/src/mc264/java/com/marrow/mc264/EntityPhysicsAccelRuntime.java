package com.marrow.mc264;

import static com.marrow.mc264.EntityPhysicsAccelState.STATS;

import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.ArrayVoxelShapeBridge;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.BlockCollisionsBridge;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.EntitySectionStorageBridge;
import com.marrow.hostcore.Mc264EntityPhysicsAccelHooks.VoxelShapeBridge;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import com.google.common.collect.ImmutableList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import net.minecraft.core.AxisCycle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.CubePointRange;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Runtime entry points for the optional 26.4.1 spatial query and collision patches. */
public final class EntityPhysicsAccelRuntime {
    private static final double EPS = 1.0E-7;
    private static final Class<?> EMPTY_LIST_CLASS = Collections.emptyList().getClass();
    private static final Class<?> SINGLETON_LIST_CLASS = Collections.singletonList(Boolean.TRUE).getClass();
    private static final Class<?> IMMUTABLE_LIST_0_CLASS = List.of().getClass();
    private static final Class<?> IMMUTABLE_LIST_1_CLASS = List.of(Boolean.TRUE).getClass();
    private static final Class<?> IMMUTABLE_LIST_N_CLASS = List.of(Boolean.TRUE, Boolean.FALSE, Integer.valueOf(0)).getClass();
    static final BiFunction<BlockPos.MutableBlockPos, VoxelShape, BlockPos> POS_ONLY_PROVIDER =
        (pos, shape) -> pos;

    private EntityPhysicsAccelRuntime() {}

    public static <T extends EntityAccess> boolean forEachAccessibleNonEmptySectionFast(
        EntitySectionStorage<T> self, AABB box, AbortableIterationConsumer<EntitySection<T>> consumer
    ) {
        return EntityPhysicsAccelState.isEntitySectionsEnabled() && box != null && consumer != null
            && self instanceof EntitySectionStorageBridge
            && scan(self, box, consumer, null, null, null);
    }

    public static <T extends EntityAccess> boolean getEntitiesFast(
        EntitySectionStorage<T> self, AABB box, AbortableIterationConsumer<T> output
    ) {
        return EntityPhysicsAccelState.isEntitySectionsEnabled() && box != null && output != null
            && self.getClass() == EntitySectionStorage.class && self instanceof EntitySectionStorageBridge
            && scan(self, box, null, output, null, null);
    }

    public static <T extends EntityAccess, U extends T> boolean getTypedEntitiesFast(
        EntitySectionStorage<T> self, EntityTypeTest<T, U> test, AABB box, AbortableIterationConsumer<U> output
    ) {
        return EntityPhysicsAccelState.isEntitySectionsEnabled() && test != null && box != null && output != null
            && self.getClass() == EntitySectionStorage.class && self instanceof EntitySectionStorageBridge
            && scan(self, box, null, null, test, output);
    }

    static long sectionKey(int x, int y, int z) {
        return ((long) (x & 0x3fffff) << 42) | ((long) (z & 0x3fffff) << 20) | (y & 0xfffff);
    }

    // Y and Z occupy unsigned subfields. At a sign crossing, visit the nonnegative run first.
    static int packedCoordinate(int min, int max, int index) {
        if (min < 0 && max >= 0) return index <= max ? index : min + index - max - 1;
        return min + index;
    }

    static boolean representable(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        // At the last positive X the exclusive upper bound of vanilla's subset wraps.
        return minX >= -2097152 && maxX < 2097151 && minY >= -524288 && maxY <= 524287
            && minZ >= -2097152 && maxZ <= 2097151;
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess, U extends T> boolean scan(
        EntitySectionStorage<T> self, AABB box, AbortableIterationConsumer<EntitySection<T>> consumer,
        AbortableIterationConsumer<T> output, EntityTypeTest<T, U> test, AbortableIterationConsumer<U> typed
    ) {
        int minX = SectionPos.posToSectionCoord(box.minX - 2.0);
        int minY = SectionPos.posToSectionCoord(box.minY - 4.0);
        int minZ = SectionPos.posToSectionCoord(box.minZ - 2.0);
        int maxX = SectionPos.posToSectionCoord(box.maxX + 2.0);
        int maxY = SectionPos.posToSectionCoord(box.maxY + 0.0);
        int maxZ = SectionPos.posToSectionCoord(box.maxZ + 2.0);
        EntitySectionStorageBridge bridge = (EntitySectionStorageBridge) self;
        Long2ObjectMap<EntitySection<T>> sections = (Long2ObjectMap<EntitySection<T>>) bridge.marrow$sections();
        if (minX > maxX) return true;
        if (!representable(minX, minY, minZ, maxX, maxY, maxZ)) return false;
        if (minY > maxY || minZ > maxZ || sections.isEmpty()) return true;
        int dx = maxX - minX + 1;
        int dy = maxY - minY + 1;
        int dz = maxZ - minZ + 1;
        Long2ObjectOpenHashMap<EntitySection<T>> fast =
            sections instanceof Long2ObjectOpenHashMap<EntitySection<T>> map ? map : null;
        if (dx <= 16 && dy <= 16 && dz <= 16 && dx * dy * dz <= 64) {
            if (STATS) EntityPhysicsAccelState.directQueries.increment();
            boolean zCross = minZ < 0 && maxZ >= 0;
            boolean yCross = minY < 0 && maxY >= 0;
            // Use in-box 1-step lookahead per X column to match LongAVLTreeSet$SetIterator.nextEntry()
            // across same-X in-box mutations (selecting the next in-box entry before invoking consumer).
            for (int x = minX; x <= maxX; x++) {
                long xBits = ((long) (x & 0x3fffff)) << 42;
                EntitySection<T> pending = null;
                for (int zi = 0; zi < dz; zi++) {
                    int z = zCross ? (zi <= maxZ ? zi : minZ + zi - maxZ - 1) : (minZ + zi);
                    long xzBits = xBits | (((long) (z & 0x3fffff)) << 20);
                    if (!yCross) {
                        for (int y = minY; y <= maxY; y++) {
                            long key = xzBits | (y & 0xfffffL);
                            EntitySection<T> found = fast == null ? sections.get(key) : fast.get(key);
                            if (found != null) {
                                if (pending != null) {
                                    if (abort(pending, box, consumer, output, test, typed)) return true;
                                    found = fast == null ? sections.get(key) : fast.get(key);
                                }
                                pending = found;
                            }
                        }
                    } else {
                        for (int yi = 0; yi < dy; yi++) {
                            int y = yi <= maxY ? yi : minY + yi - maxY - 1;
                            long key = xzBits | (y & 0xfffffL);
                            EntitySection<T> found = fast == null ? sections.get(key) : fast.get(key);
                            if (found != null) {
                                if (pending != null) {
                                    if (abort(pending, box, consumer, output, test, typed)) return true;
                                    found = fast == null ? sections.get(key) : fast.get(key);
                                }
                                pending = found;
                            }
                        }
                    }
                }
                if (pending != null && abort(pending, box, consumer, output, test, typed)) return true;
            }
            return true;
        }
        if (minZ < 0 && maxZ >= 0) return false;
        if (STATS) EntityPhysicsAccelState.boundedQueries.increment();
        LongSortedSet ids = (LongSortedSet) bridge.marrow$sectionIds();
        boolean narrow = minZ == maxZ && (minY >= 0 || maxY < 0);
        for (int x = minX; x <= maxX; x++) {
            long low = sectionKey(x, narrow ? minY : 0, minZ);
            long high = sectionKey(x, narrow ? maxY : -1, maxZ);
            LongIterator it = ids.subSet(low, high + 1L).iterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                int y = SectionPos.y(key);
                if (y >= minY && y <= maxY
                        && abort(fast == null ? sections.get(key) : fast.get(key), box, consumer, output, test, typed)) {
                    return true;
                }
            }
        }
        return true;
    }

    private static <T extends EntityAccess, U extends T> boolean abort(
        EntitySection<T> section, AABB box, AbortableIterationConsumer<EntitySection<T>> consumer,
        AbortableIterationConsumer<T> output, EntityTypeTest<T, U> test, AbortableIterationConsumer<U> typed
    ) {
        if (section == null || section.isEmpty() || !section.getStatus().isAccessible()) return false;
        if (consumer != null) return consumer.accept(section).shouldAbort();
        if (output != null) return section.getEntities(box, output).shouldAbort();
        return section.getEntities(test, box, typed).shouldAbort();
    }

    private static final class Air {
        static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    }

    public static BiFunction<BlockPos.MutableBlockPos, VoxelShape, BlockPos> supportingBlockProvider() {
        return POS_ONLY_PROVIDER;
    }

    public static VoxelShape initialEntityShape(AABB box) {
        if (box == null || !EntityPhysicsAccelState.isBlockCollisionsEnabled()) {
            return Shapes.create(box);
        }
        return null;
    }

    public static VoxelShape resolveEntityShape(BlockCollisions<?> self) {
        BlockCollisionsBridge b = (BlockCollisionsBridge) self;
        VoxelShape shape = (VoxelShape) b.marrow$entityShape();
        if (shape == null) {
            shape = Shapes.create((AABB) b.marrow$box());
            b.marrow$entityShape(shape);
            if (STATS) EntityPhysicsAccelState.lazyShapes.increment();
        }
        return shape;
    }

    public static void onBlockCollisionsInit(BlockCollisions<?> self, AABB box) {
        if (box == null || !EntityPhysicsAccelState.isBlockCollisionsEnabled()
                || !(self instanceof BlockCollisionsBridge b) || b.marrow$context() == null) {
            return;
        }
        int minX = Mth.floor(box.minX - EPS) - 1;
        int minY = Mth.floor(box.minY - EPS) - 1;
        int minZ = Mth.floor(box.minZ - EPS) - 1;
        int maxX = Mth.floor(box.maxX + EPS) + 1;
        int maxY = Mth.floor(box.maxY + EPS) + 1;
        int maxZ = Mth.floor(box.maxZ + EPS) + 1;
        // Leave overflow semantics to Cursor3D, whose linear index and end are both ints.
        long width = (long) maxX - minX + 1;
        long height = (long) maxY - minY + 1;
        long depth = (long) maxZ - minZ + 1;
        if (width <= 0 || height <= 0 || depth <= 0 || maxX == Integer.MAX_VALUE
            || maxY == Integer.MAX_VALUE || maxZ == Integer.MAX_VALUE
            || width > Integer.MAX_VALUE / height / depth) return;
        b.marrow$minX(minX);
        b.marrow$minY(minY);
        b.marrow$minZ(minZ);
        b.marrow$maxX(maxX);
        b.marrow$maxY(maxY);
        b.marrow$maxZ(maxZ);
        b.marrow$curX(minX);
        b.marrow$curY(minY);
        b.marrow$curZ(minZ);
        b.marrow$bcMode(1);
        if (STATS) EntityPhysicsAccelState.fastCursors.increment();
    }

    @SuppressWarnings("unchecked")
    public static Object computeNextFast(BlockCollisions<?> self) {
        BlockCollisionsBridge b = (BlockCollisionsBridge) self;
        if (b.marrow$bcMode() == 2) return b.marrow$endOfData();
        AABB box = (AABB) b.marrow$box();
        CollisionContext ctx = (CollisionContext) b.marrow$context();
        CollisionGetter level = (CollisionGetter) b.marrow$collisionGetter();
        BlockPos.MutableBlockPos pos = (BlockPos.MutableBlockPos) b.marrow$pos();
        boolean suffocating = b.marrow$onlySuffocatingBlocks();
        BiFunction<BlockPos.MutableBlockPos, VoxelShape, ?> provider =
            (BiFunction<BlockPos.MutableBlockPos, VoxelShape, ?>) b.marrow$resultProvider();
        boolean canSkipAir = !Mc264CollisionPolicy.hasVanillaTypePolicies()
            && (ctx.getClass() == EntityCollisionContext.class || ctx == CollisionContext.empty()
                || ctx == CollisionContext.emptyWithFluidCollisions());
        int minX = b.marrow$minX(), minY = b.marrow$minY(), minZ = b.marrow$minZ();
        int maxX = b.marrow$maxX(), maxY = b.marrow$maxY(), maxZ = b.marrow$maxZ();
        int x = b.marrow$curX(), y = b.marrow$curY();
        BlockGetter chunk = (BlockGetter) b.marrow$cachedBlockGetter();
        long last = b.marrow$cachedBlockGetterPos();
        // Reload LevelChunkSection per computeNextFast call so section swaps between provider calls are visible.
        LevelChunk cachedLc = (chunk != null && chunk.getClass() == LevelChunk.class) ? (LevelChunk) chunk : null;
        int cachedSecY = Integer.MIN_VALUE;
        boolean cachedInBounds = false;
        LevelChunkSection cachedSec = null;
        for (int z = b.marrow$curZ(); z <= maxZ; z++, y = minY) {
            int cz = z >> 4;
            int zEdge = (z == minZ || z == maxZ) ? 1 : 0;
            for (; y <= maxY; y++, x = minX) {
                int sy = y >> 4;
                int edges = zEdge + ((y == minY || y == maxY) ? 1 : 0);
                for (; x <= maxX; x++) {
                    int type = edges + ((x == minX || x == maxX) ? 1 : 0);
                    if (type == 3) continue;
                    int cx = x >> 4;
                    long key = ChunkPos.pack(cx, cz);
                    if (chunk == null || last != key) {
                        chunk = level.getChunkForCollisions(cx, cz);
                        b.marrow$cachedBlockGetter(chunk);
                        b.marrow$cachedBlockGetterPos(key);
                        last = key;
                        cachedLc = (chunk != null && chunk.getClass() == LevelChunk.class) ? (LevelChunk) chunk : null;
                        cachedSecY = Integer.MIN_VALUE;
                        cachedInBounds = false;
                        cachedSec = null;
                        if (chunk == null) continue;
                    }
                    pos.set(x, y, z);
                    BlockState state;
                    if (cachedLc != null) {
                        if (cachedSecY != sy) {
                            int index = cachedLc.getSectionIndex(y);
                            LevelChunkSection[] sections = cachedLc.getSections();
                            cachedInBounds = index >= 0 && index < sections.length;
                            cachedSec = cachedInBounds ? sections[index] : null;
                            cachedSecY = sy;
                        }
                        if (!cachedInBounds) {
                            if (canSkipAir) {
                                x = Math.min(maxX, (cx << 4) + 15);
                                // A provider may retain the mutable position. Corners never set it.
                                pos.set(edges == 2 && x == maxX ? x - 1 : x, y, z);
                                if (STATS) EntityPhysicsAccelState.skippedAirRuns.increment();
                                continue;
                            }
                            state = Air.AIR_STATE;
                        } else if (cachedSec == null) {
                            // Preserve LevelChunk.getBlockState ReportedException wrapping for null in-bounds sections.
                            state = chunk.getBlockState(pos);
                        } else if (cachedSec.hasOnlyAir()) {
                            if (canSkipAir) {
                                x = Math.min(maxX, (cx << 4) + 15);
                                pos.set(edges == 2 && x == maxX ? x - 1 : x, y, z);
                                if (STATS) EntityPhysicsAccelState.skippedAirRuns.increment();
                                continue;
                            }
                            state = Air.AIR_STATE;
                        } else {
                            try {
                                state = cachedSec.getBlockState(x & 15, y & 15, z & 15);
                            } catch (Throwable ex) {
                                // Delegate to LevelChunk.getBlockState to preserve vanilla ReportedException wrapping.
                                state = chunk.getBlockState(pos);
                            }
                        }
                    } else state = chunk.getBlockState(pos);
                    if (canSkipAir && (state == Air.AIR_STATE
                        || (state.isAir() && state.getBlock().getClass() == AirBlock.class))) continue;
                    if (suffocating && !state.isSuffocating(chunk, pos)) continue;
                    if (type == 1 && !Mc264BlockExtras.hasLargeCollisionShape(state, level, pos)) continue;
                    if (type == 2 && !state.is(Blocks.MOVING_PISTON)) continue;
                    VoxelShape shape = Mc264EntityTraits.filterPhaseCollisionShape(
                        ctx, state, level, pos, box, suffocating);
                    boolean cube = shape == Shapes.block();
                    if (cube) {
                        if (!box.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0)) continue;
                    } else {
                        Class<?> sc = shape.getClass();
                        if ((shape == Shapes.empty() || sc == ArrayVoxelShape.class || sc == CubeVoxelShape.class)
                                && shape.isEmpty()) {
                            continue;
                        }
                        shape = shape.move(pos);
                        if (shape.isEmpty() || !Shapes.joinIsNotEmpty(shape, resolveEntityShape(self), BooleanOp.AND)) {
                            continue;
                        }
                    }
                    b.marrow$curX(x + 1);
                    b.marrow$curY(y);
                    b.marrow$curZ(z);
                    if (cube && provider == POS_ONLY_PROVIDER) {
                        if (STATS) EntityPhysicsAccelState.supportCubeShortcuts.increment();
                        return pos;
                    }
                    return provider.apply(pos, cube ? shape.move(pos) : shape);
                }
            }
        }
        b.marrow$bcMode(2);
        return b.marrow$endOfData();
    }

    private static final class Ranges {
        static final CubePointRange[] CUBE_POINT_RANGES = new CubePointRange[17];
        static {
            for (int i = 1; i <= 16; i++) CUBE_POINT_RANGES[i] = new CubePointRange(i);
        }
    }

    private static final class FullBlock {
        static final boolean READY = Shapes.block() instanceof VoxelShapeBridge;
        static final DiscreteVoxelShape BLOCK_DISCRETE_SHAPE = READY ? discrete(Shapes.block()) : null;
    }

    private static DiscreteVoxelShape discrete(VoxelShape shape) {
        return (DiscreteVoxelShape) ((VoxelShapeBridge) shape).marrow$shape();
    }

    public static DoubleList cubeGetCoordsFast(CubeVoxelShape self, Axis axis) {
        if (!EntityPhysicsAccelState.isVoxelShapesEnabled() || !((Object) self instanceof VoxelShapeBridge)) {
            return null;
        }
        int parts = discrete(self).getSize(axis);
        if (parts < 1 || parts > 16) return null;
        if (STATS) EntityPhysicsAccelState.cachedRanges.increment();
        return Ranges.CUBE_POINT_RANGES[parts];
    }

    private static DoubleList coords(ArrayVoxelShapeBridge array, Axis axis) {
        return (DoubleList) switch (axis) {
            case X -> array.marrow$xs();
            case Y -> array.marrow$ys();
            case Z -> array.marrow$zs();
        };
    }

    public static int findIndexFast(VoxelShape self, Axis axis, double value) {
        if (!EntityPhysicsAccelState.isVoxelShapesEnabled() || !(self instanceof VoxelShapeBridge bridge)) {
            return Integer.MIN_VALUE;
        }
        if (STATS) EntityPhysicsAccelState.indexSearches.increment();
        int size = discrete(self).getSize(axis);
        DoubleList list = self.getClass() == ArrayVoxelShape.class && self instanceof ArrayVoxelShapeBridge array
            ? coords(array, axis) : null;
        return searchIndex(size, value, list, bridge, axis);
    }

    static int searchIndex(int size, double value, DoubleList list, VoxelShapeBridge bridge, Axis axis) {
        if (size == 1) {
            if (list != null) return value < list.getDouble(1) ? (value < list.getDouble(0) ? -1 : 0) : 1;
            return value < bridge.marrow$get(axis, 1) ? (value < bridge.marrow$get(axis, 0) ? -1 : 0) : 1;
        }
        int low = 0;
        int length = size + 1;
        while (length > 0) {
            int half = length / 2;
            int mid = low + half;
            if (value < (list != null ? list.getDouble(mid) : bridge.marrow$get(axis, mid))) {
                length = half;
            } else {
                low = mid + 1;
                length -= half + 1;
            }
        }
        return low - 1;
    }

    public static boolean canFastCollideX(VoxelShape self, AABB box) {
        if (!EntityPhysicsAccelState.isVoxelShapesEnabled() || !FullBlock.READY
                || box == null || box.getClass() != AABB.class
                || !(self instanceof VoxelShapeBridge)) {
            return false;
        }
        if (self.getClass() != CubeVoxelShape.class
            && !(self.getClass() == ArrayVoxelShape.class && self instanceof ArrayVoxelShapeBridge)) return false;
        DiscreteVoxelShape shape = discrete(self);
        return shape == FullBlock.BLOCK_DISCRETE_SHAPE
            || (shape.getClass() == BitSetDiscreteVoxelShape.class && shape.getXSize() == 1
                && shape.getYSize() == 1 && shape.getZSize() == 1 && !shape.isEmpty() && shape.isFull(0, 0, 0));
    }

    // CubeVoxelShape overrides findIndex with floor(clamp(value * parts, -1, parts)).
    // In particular the double-to-int conversion maps NaN to zero for cubes.
    static int unitIndex(boolean cube, double value, double low, double high) {
        if (cube) return value < 0.0 ? -1 : value >= 1.0 ? 1 : 0;
        return value < high ? (value < low ? -1 : 0) : 1;
    }

    static boolean overlapsUnit(boolean cube, double min, double max, double low, double high) {
        return unitIndex(cube, min + EPS, low, high) < 1 && unitIndex(cube, max - EPS, low, high) >= 0;
    }

    static double clipUnit(boolean cube, double min, double max, double low, double high, double movement) {
        if (Math.abs(movement) < EPS) return 0.0;
        if (movement > 0.0 && unitIndex(cube, max - EPS, low, high) == -1) {
            double gap = low - max;
            if (gap >= -EPS) return Math.min(movement, gap);
        } else if (movement < 0.0 && unitIndex(cube, min + EPS, low, high) == 1) {
            double gap = high - min;
            if (gap <= EPS) return Math.max(movement, gap);
        }
        return movement;
    }

    public static double collideXFast(VoxelShape self, AxisCycle cycle, AABB box, double movement) {
        if (STATS) EntityPhysicsAccelState.boxCollisions.increment();
        if (Math.abs(movement) < EPS) return 0.0;
        // collideX uses the inverse cycle: FORWARD maps X to Z, BACKWARD maps X to Y.
        AxisCycle inverse = cycle.inverse();
        Axis x = inverse.cycle(Axis.X), y = inverse.cycle(Axis.Y), z = inverse.cycle(Axis.Z);
        if (self.getClass() == CubeVoxelShape.class) {
            if (!overlapsUnit(true, box.min(y), box.max(y), 0, 1)
                || !overlapsUnit(true, box.min(z), box.max(z), 0, 1)) return movement;
            return clipUnit(true, box.min(x), box.max(x), 0, 1, movement);
        }
        ArrayVoxelShapeBridge array = (ArrayVoxelShapeBridge) self;
        DoubleList ys = coords(array, y), zs = coords(array, z);
        if (!overlapsUnit(false, box.min(y), box.max(y), ys.getDouble(0), ys.getDouble(1))
            || !overlapsUnit(false, box.min(z), box.max(z), zs.getDouble(0), zs.getDouble(1))) return movement;
        DoubleList xs = coords(array, x);
        return clipUnit(false, box.min(x), box.max(x), xs.getDouble(0), xs.getDouble(1), movement);
    }

    private static boolean isImmutableRandomAccessList(Iterable<?> shapes) {
        if (shapes instanceof ImmutableList<?>) return true;
        if (shapes == null) return false;
        Class<?> cls = shapes.getClass();
        return cls == IMMUTABLE_LIST_N_CLASS || cls == IMMUTABLE_LIST_1_CLASS
            || cls == IMMUTABLE_LIST_0_CLASS || cls == SINGLETON_LIST_CLASS || cls == EMPTY_LIST_CLASS;
    }

    public static boolean canFastCollideIterable(Iterable<?> shapes) {
        return EntityPhysicsAccelState.isVoxelShapesEnabled() && isImmutableRandomAccessList(shapes);
    }

    public static double collideListFast(Axis axis, AABB box, Iterable<VoxelShape> shapes, double movement) {
        if (STATS) EntityPhysicsAccelState.listCollisions.increment();
        List<VoxelShape> list = (List<VoxelShape>) shapes;
        int size = list.size();
        if (size == 0) return movement;
        if (Math.abs(movement) < EPS) return 0.0;
        if (axis == null || box == null || box.getClass() != AABB.class || !FullBlock.READY) {
            for (int i = 0; i < size; i++) {
                VoxelShape shape = list.get(i);
                if (Math.abs(movement) < EPS) return 0.0;
                movement = shape.collide(axis, box, movement);
            }
            return movement;
        }
        DiscreteVoxelShape fullBlock = FullBlock.BLOCK_DISCRETE_SHAPE;
        double aMin, aMax, bMin, bMax, cMin, cMax;
        int axisOrd = axis.ordinal();
        if (axisOrd == 0) {
            aMin = box.minX;
            aMax = box.maxX;
            bMin = box.minY;
            bMax = box.maxY;
            cMin = box.minZ;
            cMax = box.maxZ;
        } else if (axisOrd == 1) {
            aMin = box.minY;
            aMax = box.maxY;
            bMin = box.minZ;
            bMax = box.maxZ;
            cMin = box.minX;
            cMax = box.maxX;
        } else {
            aMin = box.minZ;
            aMax = box.maxZ;
            bMin = box.minX;
            bMax = box.maxX;
            cMin = box.minY;
            cMax = box.maxY;
        }
        for (int i = 0; i < size; i++) {
            VoxelShape shape = list.get(i);
            if (Math.abs(movement) < EPS) return 0.0;
            if (shape.getClass() == ArrayVoxelShape.class
                    && shape instanceof ArrayVoxelShapeBridge array
                    && shape instanceof VoxelShapeBridge
                    && discrete(shape) == fullBlock) {
                DoubleList as, bs, cs;
                if (axisOrd == 0) {
                    as = (DoubleList) array.marrow$xs();
                    bs = (DoubleList) array.marrow$ys();
                    cs = (DoubleList) array.marrow$zs();
                } else if (axisOrd == 1) {
                    as = (DoubleList) array.marrow$ys();
                    bs = (DoubleList) array.marrow$zs();
                    cs = (DoubleList) array.marrow$xs();
                } else {
                    as = (DoubleList) array.marrow$zs();
                    bs = (DoubleList) array.marrow$xs();
                    cs = (DoubleList) array.marrow$ys();
                }
                if (overlapsUnit(false, bMin, bMax, bs.getDouble(0), bs.getDouble(1))
                        && overlapsUnit(false, cMin, cMax, cs.getDouble(0), cs.getDouble(1))) {
                    movement = clipUnit(false, aMin, aMax, as.getDouble(0), as.getDouble(1), movement);
                }
                if (STATS) EntityPhysicsAccelState.boxCollisions.increment();
            } else {
                movement = shape.collide(axis, box, movement);
            }
        }
        return movement;
    }
}
