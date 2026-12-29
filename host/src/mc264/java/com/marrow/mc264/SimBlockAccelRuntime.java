package com.marrow.mc264;

import static com.marrow.mc264.SimBlockAccelState.STATS;

import com.marrow.hostcore.Mc264SimBlockAccelHooks.BaseContainerBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.CompoundContainerBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.FlowingFluidBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.HopperBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.LevelBeTickBridge;
import com.marrow.hostcore.Mc264SimBlockAccelHooks.NeighborUpdaterBridge;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.TrappedChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.LavaFluid;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.ExperimentalRedstoneUtils;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Server-safe entry points for the 26.4.1 simulation hooks. */
public final class SimBlockAccelRuntime {
    private SimBlockAccelRuntime() {}

    private static final ThreadLocal<FluidScratch> SCRATCH = ThreadLocal.withInitial(FluidScratch::new);

    // Keep Direction initialization out of the compile-only classpath's cache tests.
    private static final class Directions {
        static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
        static final Direction[] MAP_ORDER = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};
    }

    static class FluidGrid {
        final BlockState[] states = new BlockState[121];
        final int[] stateGen = new int[121];
        final int[] holeGen = new int[121];
        final boolean[] holeVal = new boolean[121];
        int gen;

        static int index(int dx, int dz) {
            // At a slope limit of five, the last probe can be six blocks from the origin.
            if (dx < -5 || dx > 5 || dz < -5 || dz > 5) return -1;
            return (dx + 5) * 11 + dz + 5;
        }

        void advance() {
            if (++gen == 0) {
                Arrays.fill(stateGen, 0);
                Arrays.fill(holeGen, 0);
                gen = 1;
            }
        }
    }

    private static final class FluidScratch extends FluidGrid {
        final MutableBlockPos[] depthPos = new MutableBlockPos[6];
        final MutableBlockPos belowPos = new MutableBlockPos();
        final MutableBlockPos newLiquidPos = new MutableBlockPos();
        final MutableBlockPos srcCountPos = new MutableBlockPos();
        final FluidState[] spreadResults = new FluidState[4];
        int slopeLimit;
        boolean spreadInUse;
        boolean newLiquidInUse;
        boolean countInUse;

        FluidScratch() {
            Arrays.setAll(depthPos, i -> new MutableBlockPos());
        }

        BlockState read(ServerLevel level, BlockPos pos, int index) {
            if (index < 0) return level.getBlockState(pos);
            if (stateGen[index] != gen) {
                states[index] = level.getBlockState(pos);
                stateGen[index] = gen;
            }
            return states[index];
        }

        boolean hole(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level,
                     BlockPos pos, int index, FluidState flowing8) {
            if (index >= 0 && holeGen[index] == gen) return holeVal[index];
            BlockState state = read(level, pos, index);
            belowPos.setWithOffset(pos, Direction.DOWN);
            BlockState belowState = level.getBlockState(belowPos);
            boolean value = isWaterHoleFast(fluid, bridge, level, pos, state, belowPos, belowState, flowing8);
            if (index >= 0) {
                holeVal[index] = value;
                holeGen[index] = gen;
            }
            return value;
        }
    }

    private static volatile FluidState[] waterFlowingCache;
    private static volatile FluidState[] lavaFlowingCache;

    private static FluidState flowingState(FlowingFluid fluid, int amount) {
        if (amount >= 1 && amount <= 8) {
            if (fluid == Fluids.WATER) {
                FluidState[] c = waterFlowingCache;
                if (c == null) waterFlowingCache = c = buildFlowingCache(fluid);
                return c[amount];
            }
            if (fluid == Fluids.LAVA) {
                FluidState[] c = lavaFlowingCache;
                if (c == null) lavaFlowingCache = c = buildFlowingCache(fluid);
                return c[amount];
            }
        }
        return fluid.getFlowing(amount);
    }

    private static FluidState[] buildFlowingCache(FlowingFluid fluid) {
        FluidState[] c = new FluidState[9];
        for (int i = 1; i <= 8; i++) c[i] = fluid.getFlowing(i);
        return c;
    }

    private static boolean canPassThroughWallFast(FlowingFluidBridge bridge, Direction dir, ServerLevel level,
                                                  BlockPos from, BlockState fromState, BlockPos to, BlockState toState) {
        if (SharedConstants.DEBUG_DISABLE_LIQUID_SPREADING
            || (SharedConstants.DEBUG_ONLY_GENERATE_HALF_THE_WORLD && to.getZ() < 0)) {
            return false;
        }
        VoxelShape toShape = toState.getCollisionShape(level, to);
        if (toShape == Shapes.block()) return false;
        VoxelShape fromShape = fromState.getCollisionShape(level, from);
        if (fromShape == Shapes.block()) return false;
        if (fromShape == Shapes.empty() && toShape == Shapes.empty()) return true;
        return bridge.marrow$canPassThroughWall(dir, level, from, fromState, to, toState);
    }

    private static boolean canHoldAnyFluidFast(BlockState state) {
        return state.getBlock() instanceof LiquidBlockContainer || state.is(BlockTags.WASHED_AWAY_BY_FLUIDS);
    }

    private static boolean canHoldSpecificFluidFast(ServerLevel level, BlockPos pos, BlockState state,
                                                    FluidState fluidState) {
        return !(state.getBlock() instanceof LiquidBlockContainer lbc)
            || lbc.canPlaceLiquid(null, level, pos, state, fluidState);
    }

    private static boolean isWaterHoleFast(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level,
                                           BlockPos pos, BlockState state, BlockPos belowPos, BlockState belowState,
                                           FluidState flowing8) {
        if (!canPassThroughWallFast(bridge, Direction.DOWN, level, pos, state, belowPos, belowState)) return false;
        if (belowState.getFluidState().is(fluid)) return true;
        return canHoldAnyFluidFast(belowState) && canHoldSpecificFluidFast(level, belowPos, belowState, flowing8);
    }

    private static boolean vanillaFluid(FlowingFluid fluid) {
        return fluid.getClass() == WaterFluid.class || fluid.getClass() == LavaFluid.class;
    }

    public static boolean trySpreadToSidesFast(FlowingFluid fluid, ServerLevel level, BlockPos pos,
                                                FluidState fluidState, BlockState state) {
        if (!SimBlockAccelState.isFluidSpreadEnabled() || !vanillaFluid(fluid)
            || !(fluid instanceof FlowingFluidBridge bridge)) return false;
        FluidScratch s = SCRATCH.get();
        if (s.spreadInUse || s.newLiquidInUse) return false;
        s.spreadInUse = true;
        try {
            int dropOff = fluid.getClass() == WaterFluid.class ? 1 : bridge.marrow$getDropOff(level);
            int amount = fluidState.getAmount() - dropOff;
            if (fluidState.isFalling()) amount = 7;
            if (amount > 0) {
                if (!search(fluid, bridge, level, pos, state, s, dropOff)) return false;
                // spreadTo can synchronously change the state at the next winning position.
                for (int i = 0; i < 4; i++) {
                    FluidState result = s.spreadResults[i];
                    if (result == null) continue;
                    Direction dir = Directions.MAP_ORDER[i];
                    BlockPos target = pos.relative(dir);
                    bridge.marrow$spreadTo(level, target, level.getBlockState(target), dir, result);
                }
            }
            if (STATS) SimBlockAccelState.fluidSpreadFast.increment();
            return true;
        } finally {
            s.spreadInUse = false;
        }
    }

    public static Map<Direction, FluidState> tryGetSpreadFast(FlowingFluid fluid, ServerLevel level,
                                                              BlockPos pos, BlockState state) {
        if (!SimBlockAccelState.isFluidSpreadEnabled() || !vanillaFluid(fluid)
            || !(fluid instanceof FlowingFluidBridge bridge)) return null;
        FluidScratch s = SCRATCH.get();
        if (s.spreadInUse || s.newLiquidInUse) return null;
        s.spreadInUse = true;
        try {
            int dropOff = fluid.getClass() == WaterFluid.class ? 1 : bridge.marrow$getDropOff(level);
            if (!search(fluid, bridge, level, pos, state, s, dropOff)) return null;
            Map<Direction, FluidState> result = new EnumMap<>(Direction.class);
            for (int i = 0; i < 4; i++) {
                if (s.spreadResults[i] != null) result.put(Directions.MAP_ORDER[i], s.spreadResults[i]);
            }
            if (STATS) SimBlockAccelState.fluidGetSpreadFast.increment();
            return result;
        } finally {
            s.spreadInUse = false;
        }
    }

    private static boolean search(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level,
                                  BlockPos origin, BlockState state, FluidScratch s, int dropOff) {
        int limit = fluid.getClass() == WaterFluid.class ? 4 : bridge.marrow$getSlopeFindDistance(level);
        s.slopeLimit = limit;
        if (limit < 0 || limit > 5) return false;
        FluidState flowing8 = flowingState(fluid, 8);
        s.advance();
        Arrays.fill(s.spreadResults, null);
        int best = 1000;
        for (Direction dir : Directions.HORIZONTAL) {
            BlockPos target = s.depthPos[0].setWithOffset(origin, dir);
            int index = FluidGrid.index(dir.getStepX(), dir.getStepZ());
            BlockState neighbor = level.getBlockState(target);
            FluidState old = neighbor.getFluidState();
            if (!canPass(fluid, bridge, level, origin, state, dir, target, neighbor, old)) continue;
            FluidState next = newLiquid(fluid, bridge, level, target, neighbor, s, dropOff);
            if (!canHoldSpecificFluidFast(level, target, neighbor, next)) continue;
            int dist = 0;
            if (!s.hole(fluid, bridge, level, target, index, flowing8)) {
                if (best == 0) {
                    if (STATS) SimBlockAccelState.fluidPrunedBranches.increment();
                    continue;
                }
                dist = slope(fluid, bridge, level, origin, target, neighbor, dir.getOpposite(), flowing8,
                    s, 1, Math.min(limit, best));
            }
            if (dist > best) continue;
            if (dist < best) Arrays.fill(s.spreadResults, null);
            // A non-replaceable candidate still sets the distance for later candidates.
            best = dist;
            if (old.canBeReplacedWith(level, target, next, dir)) {
                s.spreadResults[dir.ordinal() - Direction.NORTH.ordinal()] = next;
            }
        }
        return true;
    }

    private static boolean canPass(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level, BlockPos from,
                                   BlockState state, Direction dir, BlockPos to, BlockState neighbor, FluidState old) {
        return !(old.is(fluid) && old.isSource()) && canHoldAnyFluidFast(neighbor)
            && canPassThroughWallFast(bridge, dir, level, from, state, to, neighbor);
    }

    private static int slope(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level, BlockPos origin,
                             BlockPos from, BlockState state, Direction back, FluidState flowing8,
                             FluidScratch s, int depth, int maxUseful) {
        int localMin = 1000;
        for (Direction dir : Directions.HORIZONTAL) {
            if (dir == back) continue;
            BlockPos to = s.depthPos[depth].setWithOffset(from, dir);
            int index = FluidGrid.index(to.getX() - origin.getX(), to.getZ() - origin.getZ());
            BlockState neighbor = s.read(level, to, index);
            if (!canPass(fluid, bridge, level, from, state, dir, to, neighbor, neighbor.getFluidState())
                || !canHoldSpecificFluidFast(level, to, neighbor, flowing8)) continue;
            if (s.hole(fluid, bridge, level, to, index, flowing8)) return depth;
            // Global ties matter, local ties cannot change this direction's minimum.
            if (depth < maxUseful && depth + 1 < localMin) {
                int childMax = Math.min(maxUseful, localMin - 1);
                localMin = Math.min(localMin, slope(fluid, bridge, level, origin, to, neighbor,
                    dir.getOpposite(), flowing8, s, depth + 1, childMax));
            } else if (STATS && depth < s.slopeLimit) {
                SimBlockAccelState.fluidPrunedBranches.increment();
            }
        }
        return localMin;
    }

    public static FluidState tryGetNewLiquidFast(FlowingFluid fluid, ServerLevel level, BlockPos pos, BlockState state) {
        if (!SimBlockAccelState.isFluidSpreadEnabled() || !vanillaFluid(fluid)
            || !(fluid instanceof FlowingFluidBridge bridge)) return null;
        FluidScratch s = SCRATCH.get();
        if (s.newLiquidInUse) return null;
        int dropOff = fluid.getClass() == WaterFluid.class ? 1 : bridge.marrow$getDropOff(level);
        return newLiquid(fluid, bridge, level, pos, state, s, dropOff);
    }

    @SuppressWarnings("deprecation") // Vanilla tests isSolid(), not the render shape.
    private static FluidState newLiquid(FlowingFluid fluid, FlowingFluidBridge bridge, ServerLevel level,
                                        BlockPos pos, BlockState state, FluidScratch s, int dropOff) {
        s.newLiquidInUse = true;
        try {
            if (STATS) SimBlockAccelState.fluidNewLiquidFast.increment();
            MutableBlockPos cursor = s.newLiquidPos;
            int highest = 0;
            int sources = 0;
            for (Direction dir : Directions.HORIZONTAL) {
                cursor.setWithOffset(pos, dir);
                BlockState neighbor = level.getBlockState(cursor);
                FluidState other = neighbor.getFluidState();
                if (other.is(fluid) && canPassThroughWallFast(bridge, dir, level, pos, state, cursor, neighbor)) {
                    if (other.isSource()) sources++;
                    highest = Math.max(highest, other.getAmount());
                }
            }
            if (sources >= 2 && bridge.marrow$canConvertToSource(level)) {
                BlockState below = level.getBlockState(cursor.setWithOffset(pos, Direction.DOWN));
                FluidState under = below.getFluidState();
                if (below.isSolid() || (under.is(fluid) && under.isSource())) return fluid.getSource();
            }
            BlockState above = level.getBlockState(cursor.setWithOffset(pos, Direction.UP));
            FluidState over = above.getFluidState();
            if (!over.isEmpty() && over.is(fluid)
                && canPassThroughWallFast(bridge, Direction.UP, level, pos, state, cursor, above)) {
                return flowingState(fluid, 8);
            }
            int amount = highest - dropOff;
            return amount <= 0 ? Fluids.EMPTY.defaultFluidState() : flowingState(fluid, amount);
        } finally {
            s.newLiquidInUse = false;
        }
    }

    public static int trySourceNeighborCountFast(FlowingFluid fluid, LevelReader level, BlockPos pos) {
        if (!SimBlockAccelState.isFluidSpreadEnabled() || !vanillaFluid(fluid)) return -1;
        FluidScratch s = SCRATCH.get();
        if (s.countInUse) return -1;
        s.countInUse = true;
        try {
            int count = 0;
            for (Direction dir : Directions.HORIZONTAL) {
                FluidState other = level.getFluidState(s.srcCountPos.setWithOffset(pos, dir));
                if (other.is(fluid) && other.isSource()) count++;
            }
            return count;
        } finally {
            s.countInUse = false;
        }
    }

    private static final int[][] PREBUILT_SLOTS = new int[55][];
    static {
        for (int n = 0; n < PREBUILT_SLOTS.length; n++) {
            int[] slots = new int[n];
            for (int i = 0; i < n; i++) slots[i] = i;
            PREBUILT_SLOTS[n] = slots;
        }
    }

    public static int[] tryGetSlotsFast(Container container, Direction dir) {
        if (!SimBlockAccelState.isHopperFastEnabled() || container instanceof WorldlyContainer) return null;
        int size = container.getContainerSize();
        int[] cached = slots(size);
        if (cached != null) return cached;
        int[] flat = new int[size];
        for (int i = 0; i < size; i++) flat[i] = i;
        return flat;
    }

    static int[] slots(int size) {
        if (STATS && size == 54) SimBlockAccelState.hopperSlots54Hits.increment();
        return size >= 0 && size < PREBUILT_SLOTS.length ? PREBUILT_SLOTS[size] : null;
    }

    private static boolean chest(Object container) {
        return (container.getClass() == ChestBlockEntity.class || container.getClass() == TrappedChestBlockEntity.class)
            && ((RandomizableContainerBlockEntity) container).getLootTable() == null;
    }

    private static boolean storage(Container container) {
        return chest(container) || (container.getClass() == BarrelBlockEntity.class
            && ((BarrelBlockEntity) container).getLootTable() == null);
    }

    private static boolean plainHopper(Container container) {
        return container.getClass() == HopperBlockEntity.class && ((HopperBlockEntity) container).getLootTable() == null;
    }

    private static CompoundContainerBridge doubleChest(Container container) {
        if (container.getClass() == CompoundContainer.class && container instanceof CompoundContainerBridge pair
            && chest(pair.marrow$container1()) && chest(pair.marrow$container2())) return pair;
        return null;
    }

    @SuppressWarnings("unchecked")
    private static NonNullList<ItemStack> items(Object container) {
        return container instanceof BaseContainerBridge bridge
            ? (NonNullList<ItemStack>) bridge.marrow$getItemsDirect() : null;
    }

    private static boolean empty(NonNullList<ItemStack> items) {
        for (int i = 0; i < items.size(); i++) {
            if (!items.get(i).isEmpty()) return false;
        }
        return true;
    }

    private static boolean inventoryFull(NonNullList<ItemStack> items) {
        for (int i = 0; i < items.size(); i++) {
            ItemStack stack = items.get(i);
            if (stack.isEmpty() || stack.getCount() != stack.getMaxStackSize()) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public static boolean tryPushItemsTickFast(Level level, BlockPos pos, BlockState state, HopperBlockEntity hopper) {
        if (!SimBlockAccelState.isHopperFastEnabled() || hopper.getClass() != HopperBlockEntity.class
            || !(hopper instanceof HopperBridge hb)) return false;
        if (STATS) SimBlockAccelState.hopperPushFast.increment();
        int cooldown = hb.marrow$cooldownTime() - 1;
        hb.marrow$setCooldownTime(cooldown);
        hb.marrow$setTickedGameTime(level.getGameTime());
        if (cooldown > 0) return true;
        hb.marrow$setCooldownTime(0);
        if (level.isClientSide() || !state.getValue(HopperBlock.ENABLED)) return true;
        boolean empty = hopper.getLootTable() == null
            ? empty((NonNullList<ItemStack>) hb.marrow$items()) : hopper.isEmpty();
        boolean moved = !empty && hb.marrow$ejectItems(level, pos);
        if (!inventoryFull((NonNullList<ItemStack>) hb.marrow$items())) {
            moved |= HopperBlockEntity.suckInItems(level, hopper);
        }
        if (moved) {
            hb.marrow$setCooldownTime(8);
            hb.marrow$setChangedStatic(level, pos, state);
        }
        return true;
    }

    private static boolean full(NonNullList<ItemStack> list) {
        for (int i = 0; i < list.size(); i++) {
            ItemStack stack = list.get(i);
            if (stack.getCount() < stack.getMaxStackSize()) return false;
        }
        return true;
    }

    public static int tryIsFullContainerFast(Container container, Direction dir) {
        if (!SimBlockAccelState.isHopperFastEnabled() || container instanceof WorldlyContainer) return -1;
        if (STATS) SimBlockAccelState.hopperFullFast.increment();
        CompoundContainerBridge pair = doubleChest(container);
        if (pair != null || storage(container) || plainHopper(container)) {
            NonNullList<ItemStack> first = items(pair == null ? container : pair.marrow$container1());
            NonNullList<ItemStack> second = pair == null ? null : items(pair.marrow$container2());
            if (first != null && (pair == null || second != null)) {
                return full(first) && (second == null || full(second)) ? 1 : 0;
            }
        }
        for (int i = 0, size = container.getContainerSize(); i < size; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.getCount() < stack.getMaxStackSize()) return 0;
        }
        return 1;
    }

    public static int trySuckFromContainerFast(Hopper hopper, Container source) {
        if (!SimBlockAccelState.isHopperFastEnabled()) return -1;
        CompoundContainerBridge pair = doubleChest(source);
        if (pair == null && !storage(source) && !plainHopper(source)) return -1;
        NonNullList<ItemStack> first = items(pair == null ? source : pair.marrow$container1());
        NonNullList<ItemStack> second = pair == null ? null : items(pair.marrow$container2());
        if (first == null || (pair != null && second == null)) return -1;
        if (STATS) SimBlockAccelState.hopperSuckFast.increment();
        if (takeOne(hopper, source, first, 0)) return 1;
        return second != null && takeOne(hopper, source, second, first.size()) ? 1 : 0;
    }

    private static boolean takeOne(Hopper hopper, Container source, NonNullList<ItemStack> list, int offset) {
        for (int i = 0; i < list.size(); i++) {
            ItemStack stack = list.get(i);
            if (stack.isEmpty()) continue;
            int slot = offset + i;
            int count = stack.getCount();
            ItemStack remainder = HopperBlockEntity.addItem(source, hopper, source.removeItem(slot, 1), null);
            if (remainder.isEmpty()) {
                source.setChanged();
                return true;
            }
            stack.setCount(count);
            if (count == 1) source.setItem(slot, stack);
        }
        return false;
    }

    public static ItemStack tryAddItemFast(Container source, Container dest, ItemStack stack, Direction dir) {
        if (!SimBlockAccelState.isHopperFastEnabled()) return null;
        CompoundContainerBridge pair = doubleChest(dest);
        if (pair == null && !storage(dest)) return null;
        NonNullList<ItemStack> first = items(pair == null ? dest : pair.marrow$container1());
        NonNullList<ItemStack> second = pair == null ? null : items(pair.marrow$container2());
        if (first == null || (pair != null && second == null)) return null;
        if (STATS) SimBlockAccelState.hopperAddFast.increment();
        stack = insert(dest, stack, first, 0);
        return second == null || stack.isEmpty() ? stack : insert(dest, stack, second, first.size());
    }

    private static ItemStack insert(Container dest, ItemStack stack, NonNullList<ItemStack> list, int offset) {
        for (int i = 0; i < list.size() && !stack.isEmpty(); i++) {
            ItemStack existing = list.get(i);
            if (existing.isEmpty()) {
                dest.setItem(offset + i, stack);
                dest.setChanged();
                return ItemStack.EMPTY;
            }
            if (existing.getCount() <= existing.getMaxStackSize()
                && ItemStack.isSameItemSameComponents(existing, stack)) {
                int move = Math.min(stack.getCount(), stack.getMaxStackSize() - existing.getCount());
                stack.shrink(move);
                existing.grow(move);
                if (move > 0) dest.setChanged();
            }
        }
        return stack;
    }

    public static boolean tryMoveInItemIsEmpty(Container dest, ItemStack existing) {
        if (!SimBlockAccelState.isHopperFastEnabled()) return dest.isEmpty();
        if (storage(dest) || doubleChest(dest) != null || (dest.getClass() == ShulkerBoxBlockEntity.class
            && ((ShulkerBoxBlockEntity) dest).getLootTable() == null)) {
            if (STATS) SimBlockAccelState.hopperIsEmptySkipped.increment();
            return false;
        }
        if (plainHopper(dest)) {
            if (!existing.isEmpty()) {
                if (STATS) SimBlockAccelState.hopperIsEmptySkipped.increment();
                return false;
            }
            NonNullList<ItemStack> list = items(dest);
            if (list != null) return empty(list);
        }
        return dest.isEmpty();
    }

    public static Container fastGetChestContainer(ChestBlock block, BlockState state, Level level, BlockPos pos,
                                                   boolean ignoreBlocked, ChestBlockEntity existing) {
        if (!SimBlockAccelState.isHopperFastEnabled() || !ignoreBlocked || existing == null) {
            return ChestBlock.getContainer(block, state, level, pos, ignoreBlocked);
        }
        BlockEntityType<?> expected = block.getClass() == ChestBlock.class ? BlockEntityTypes.CHEST
            : block.getClass() == TrappedChestBlock.class ? BlockEntityTypes.TRAPPED_CHEST : null;
        if (expected == null || existing.getType() != expected) {
            return ChestBlock.getContainer(block, state, level, pos, ignoreBlocked);
        }
        if (STATS) SimBlockAccelState.hopperChestFast.increment();
        ChestType type = state.getValue(ChestBlock.TYPE);
        if (type == ChestType.SINGLE) return existing;
        Direction facing = state.getValue(ChestBlock.FACING);
        BlockPos otherPos = pos.relative(type == ChestType.LEFT ? facing.getClockWise() : facing.getCounterClockWise());
        BlockState other = level.getBlockState(otherPos);
        if (!other.is(block) || other.getValue(ChestBlock.TYPE) == ChestType.SINGLE
            || other.getValue(ChestBlock.TYPE) == type || other.getValue(ChestBlock.FACING) != facing) return existing;
        if (!(level.getBlockEntity(otherPos) instanceof ChestBlockEntity partner)
            || partner.getType() != expected) return existing;
        return type == ChestType.RIGHT ? new CompoundContainer(existing, partner) : new CompoundContainer(partner, existing);
    }

    private static boolean queued(NeighborUpdaterBridge nb) {
        return !((List<?>) nb.marrow$addedThisLayer()).isEmpty() || !((ArrayDeque<?>) nb.marrow$stack()).isEmpty();
    }

    private static boolean root(NeighborUpdaterBridge nb) {
        return nb.marrow$count() == 0 && nb.marrow$maxChained() != 0 && nb.marrow$debugListener() == null
            && !queued(nb);
    }

    private static void abort(NeighborUpdaterBridge nb) {
        ((ArrayDeque<?>) nb.marrow$stack()).clear();
        ((List<?>) nb.marrow$addedThisLayer()).clear();
        nb.marrow$setCount(0);
    }

    private static void finish(NeighborUpdaterBridge nb) {
        if (queued(nb)) nb.marrow$runUpdates();
        else nb.marrow$setCount(0);
    }

    public static boolean tryShapeUpdateFast(CollectingNeighborUpdater updater, Direction dir, BlockState neighbor,
                                             BlockPos pos, BlockPos neighborPos, int flags, int limit) {
        if (!SimBlockAccelState.isNeighborUpdaterEnabled() || !(updater instanceof NeighborUpdaterBridge nb)
            || !root(nb)) return false;
        if (STATS) SimBlockAccelState.neighborShapeFast.increment();
        BlockPos target = pos.immutable();
        BlockPos source = neighborPos.immutable();
        nb.marrow$setCount(1);
        try {
            NeighborUpdater.executeShapeUpdate((Level) nb.marrow$level(), dir, target, source, neighbor, flags, limit);
        } catch (Throwable t) {
            abort(nb);
            throw t;
        }
        finish(nb);
        return true;
    }

    public static boolean trySimpleNeighborChangedFast(CollectingNeighborUpdater updater, BlockPos pos, Block block,
                                                       Orientation orientation) {
        if (!SimBlockAccelState.isNeighborUpdaterEnabled() || !(updater instanceof NeighborUpdaterBridge nb)
            || !root(nb)) return false;
        if (STATS) SimBlockAccelState.neighborSimpleFast.increment();
        nb.marrow$setCount(1);
        try {
            Level level = (Level) nb.marrow$level();
            NeighborUpdater.executeUpdate(level, level.getBlockState(pos), pos, block, orientation, false);
        } catch (Throwable t) {
            abort(nb);
            throw t;
        }
        finish(nb);
        return true;
    }

    public static boolean tryFullNeighborChangedFast(CollectingNeighborUpdater updater, BlockState state, BlockPos pos,
                                                     Block block, Orientation orientation, boolean moved) {
        if (!SimBlockAccelState.isNeighborUpdaterEnabled() || !(updater instanceof NeighborUpdaterBridge nb)
            || !root(nb)) return false;
        if (STATS) SimBlockAccelState.neighborFullFast.increment();
        BlockPos target = pos.immutable();
        nb.marrow$setCount(1);
        try {
            NeighborUpdater.executeUpdate((Level) nb.marrow$level(), state, target, block, orientation, moved);
        } catch (Throwable t) {
            abort(nb);
            throw t;
        }
        finish(nb);
        return true;
    }

    @SuppressWarnings("unchecked")
    public static boolean tryMultiNeighborUpdateFast(CollectingNeighborUpdater updater, BlockPos pos, Block block,
                                                     Direction skipDir, Orientation baseOri) {
        if (!SimBlockAccelState.isNeighborUpdaterEnabled() || !(updater instanceof NeighborUpdaterBridge nb)
            || !root(nb)) return false;
        if (STATS) SimBlockAccelState.neighborMultiFast.increment();
        BlockPos source = pos.immutable();
        nb.marrow$setCount(1);
        try {
            Level level = (Level) nb.marrow$level();
            boolean experimental = level.enabledFeatures().contains(FeatureFlags.REDSTONE_EXPERIMENTS);
            Direction[] order = NeighborUpdater.UPDATE_ORDER;
            int idx = 0;
            if (order[idx] == skipDir) idx++;
            while (idx < order.length) {
                Direction dir = order[idx++];
                BlockPos target = source.relative(dir);
                BlockState state = level.getBlockState(target);
                Orientation orientation = null;
                if (experimental) {
                    if (baseOri == null) {
                        baseOri = ExperimentalRedstoneUtils.initialOrientation(level,
                            skipDir == null ? null : skipDir.getOpposite(), null);
                    }
                    orientation = baseOri.withFront(dir);
                }
                NeighborUpdater.executeUpdate(level, state, target, block, orientation, false);
                if (idx < order.length && order[idx] == skipDir) idx++;
                if (queued(nb)) {
                    // runUpdates puts the new layer above this continuation, in insertion order.
                    if (idx < order.length) {
                        ((ArrayDeque<Object>) nb.marrow$stack()).push(
                            nb.marrow$newMultiUpdate(source, block, baseOri, skipDir, idx));
                    }
                    nb.marrow$runUpdates();
                    return true;
                }
            }
            nb.marrow$setCount(0);
            return true;
        } catch (Throwable t) {
            abort(nb);
            throw t;
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean tryTickBlockEntitiesFast(Level level) {
        if (!SimBlockAccelState.isBeTickEnabled() || !(level instanceof LevelBeTickBridge lb)) return false;
        Object raw = lb.marrow$blockEntityTickers();
        if (raw.getClass() != ArrayList.class) return false;
        ArrayList<TickingBlockEntity> list = (ArrayList<TickingBlockEntity>) raw;
        if (STATS) SimBlockAccelState.beTickLoops.increment();
        lb.marrow$setTickingBlockEntities(true);
        List<TickingBlockEntity> pending = (List<TickingBlockEntity>) lb.marrow$pendingBlockEntityTickers();
        if (!pending.isEmpty()) {
            list.addAll(pending);
            pending.clear();
        }
        int size = list.size();
        if (size == 0) {
            lb.marrow$setTickingBlockEntities(false);
            return true;
        }
        boolean running = level.tickRateManager().runsNormally();
        int read = 0;
        int write = 0;
        try {
            while (read < size) {
                TickingBlockEntity entry = list.get(read);
                if (entry.isRemoved()) {
                    read++;
                    continue;
                }
                // Commit surviving entries before callbacks, including callbacks that throw.
                if (write != read) list.set(write, entry);
                write++;
                read++;
                if (running && level.shouldTickBlocksAt(entry.getPos())) {
                    entry.tick();
                }
            }
        } finally {
            // Iterator.remove would already have removed the holes, even if isRemoved or tick threw.
            if (write < read) {
                if (STATS) SimBlockAccelState.beTickCompacted.add(read - write);
                while (read < size) list.set(write++, list.get(read++));
                list.subList(write, size).clear();
            }
        }
        lb.marrow$setTickingBlockEntities(false);
        return true;
    }
}
