package com.marrow.mc264;

import static com.marrow.mc264.EntityAiAccelParityTest.*;

import com.marrow.hostcore.Mc264EntityAiAccelHooks.PoiSectionBridge;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;

/** Compare returned data and ordered section reads, including short circuits and exceptions. */
final class EntityAiPoiParity {
    private static final Holder<PoiType> CUSTOM = Holder.direct(new PoiType(Set.of(), 2, 1));
    private static final Holder<PoiType> OTHER = Holder.direct(new PoiType(Set.of(), 1, 2));
    private static final Predicate<Holder<PoiType>> ALL = type -> true;
    private static final Predicate<Holder<PoiType>> ONLY = type -> type == CUSTOM;

    private EntityAiPoiParity() {}

    private record Trace<T>(T result, List<Long> loads) {}

    // Use the exact manager class, tracing section storage instead of overriding a guarded method.
    private static final class Sections {
        final Map<Long, PoiSection> sections = new HashMap<>();
        final List<Long> loads = Collections.synchronizedList(new ArrayList<>());
        final PoiManager manager = allocate(PoiManager.class);

        Sections() {
            set(manager, SectionStorage.class, "levelHeightAccessor", LevelHeightAccessor.create(-16, 48));
            set(manager, SectionStorage.class, "storage", new Long2ObjectOpenHashMap<Optional<PoiSection>>() {
                @Override public Optional<PoiSection> get(long key) {
                    if (loads.size() > 10000) throw new AssertionError("section loop failed to terminate");
                    loads.add(key);
                    return Optional.ofNullable(sections.get(key));
                }
            });
        }

        PoiRecord insert(BlockPos pos, Holder<PoiType> type) {
            return sections.computeIfAbsent(SectionPos.asLong(pos), key -> new PoiSection(() -> {})).add(pos, type);
        }

        <T> T compare(String label, Supplier<T> query) {
            return parity(label, () -> {
                loads.clear();
                T result = query.get();
                return new Trace<>(result, List.copyOf(loads));
            }).result();
        }
    }

    @SuppressWarnings("deprecation") // Read the actual remaining ticket count.
    static void run() {
        for (int offset : new int[] { 0, -1, -17 }) {
            BlockPos center = new BlockPos(offset, 0, offset);
            Sections source = new Sections();
            PoiRecord partial = source.insert(center, CUSTOM);
            source.insert(center.below(), OTHER);
            source.insert(center.above(), OTHER);
            for (int x : new int[] { -49, -48, -17, -16, -15, -1, 1, 15, 16, 17, 48, 49 }) {
                source.insert(center.offset(x, 0, 0), CUSTOM);
                source.insert(center.offset(0, 0, x), OTHER);
            }
            source.insert(center.offset(15, 0, 15), CUSTOM);
            source.insert(center.above(16), CUSTOM);
            EntityAiAccelState.aiAccel = false;
            source.manager.take(ONLY, (type, pos) -> pos.equals(center), center, 0).orElseThrow();
            source.manager.take(type -> type == OTHER, (type, pos) -> pos.equals(center.above()), center, 1).orElseThrow();
            check(partial.hasSpace() && partial.isOccupied() && partial.getFreeTickets() == 1, "partial tickets");
            PoiSection section = source.sections.get(SectionPos.asLong(center));
            check(parity("section exists", () -> section.exists(center, ONLY)), "direct section lookup");
            check(!parity("section mismatch", () -> section.exists(center.above(), ONLY)), "wrong POI type");
            check(source.compare("exists", () -> source.manager.exists(center, ONLY)), "manager lookup");
            check(!source.compare("absent", () -> source.manager.exists(center.offset(100, 0, 0), ALL)), "missing section");
            for (Occupancy occupancy : Occupancy.values()) {
                source.compare("chunk " + occupancy, () ->
                    source.manager.getInChunk(ALL, ChunkPos.containing(center), occupancy).toList());
                for (int radius : new int[] { -1, 0, 1, 15, 16, 17, 48 }) {
                    queries(source, center, radius, occupancy);
                }
            }
            for (int radius : new int[] { -1, 0, 1, 15, 16, 17, 48 }) {
                source.compare("take " + radius, () -> {
                    var taken = source.manager.take(ONLY, (type, pos) -> type == CUSTOM && pos.equals(center), center, radius);
                    if (radius < 0) {
                        check(taken.isEmpty(), "negative radius");
                    } else {
                        check(taken.orElseThrow().equals(center) && partial.getFreeTickets() == 0, "ticket consumed");
                        check(source.loads.getLast() == SectionPos.asLong(center), "no loads past first match");
                        check(section.release(center) && partial.getFreeTickets() == 1, "restore partial ticket");
                    }
                    return taken;
                });
            }
        }
        lazyAndExceptional();
        streams();
        predicates();
        subclass();
    }

    private static void queries(Sections source, BlockPos center, int radius, Occupancy occupancy) {
        String label = center + "/" + radius + "/" + occupancy;
        Predicate<BlockPos> filter = pos -> !pos.equals(center) && pos.getX() >= center.getX();
        long direct = EntityAiAccelState.poiDirectTerminalCalls.sum();
        source.compare("square " + label, () -> source.manager.getInSquare(ALL, center, radius, occupancy).toList());
        var range = source.compare("range " + label, () -> source.manager.getInRange(ALL, center, radius, occupancy).toList());
        long count = source.compare("count " + label, () -> source.manager.getCountInRange(ALL, center, radius, occupancy));
        check(range.size() == count, "stream and count " + label);
        source.compare("all " + label, () -> source.manager.findAll(ONLY, filter, center, radius, occupancy).toList());
        source.compare("find " + label, () -> source.manager.find(ONLY, filter, center, radius, occupancy));
        source.compare("closest " + label, () -> source.manager.findClosest(ALL, center, radius, occupancy));
        source.compare("filtered " + label, () -> source.manager.findClosest(ALL, filter, center, radius, occupancy));
        var pair = source.compare("typed " + label, () -> source.manager.findClosestWithType(ONLY, center, radius, occupancy));
        if (radius >= 0) check(pair.orElseThrow().getFirst() == CUSTOM, "direct holder retained");
        check(EntityAiAccelState.poiDirectTerminalCalls.sum() == direct + (radius < 0 ? 0 : 5),
            "terminal gates " + label);
    }

    private static void lazyAndExceptional() {
        Sections source = new Sections();
        BlockPos a = new BlockPos(-1, 0, 0);
        BlockPos b = new BlockPos(0, 0, -1);
        var first = source.compare("late insertion", () -> {
            source.sections.clear();
            var stream = source.manager.findAll(ONLY, pos -> true, BlockPos.ZERO, 2, Occupancy.ANY);
            check(source.loads.isEmpty(), "no eager loads");
            source.insert(a, CUSTOM);
            source.insert(b, CUSTOM);
            return stream.limit(1).toList();
        });
        check(first.equals(List.of(b)) && source.loads.equals(List.of(SectionPos.asLong(-1, -1, -1),
            SectionPos.asLong(-1, 0, -1), SectionPos.asLong(-1, 1, -1), SectionPos.asLong(0, -1, -1),
            SectionPos.asLong(0, 0, -1))), "X-first short circuit");
        check(source.compare("equal distance", () -> source.manager.findClosest(ALL, BlockPos.ZERO, 2, Occupancy.ANY))
            .orElseThrow().equals(b), "first equal-distance record");
        source.compare("throwing type", () -> {
            var records = source.manager.getInSquare(type -> { throw new IllegalArgumentException("type"); },
                BlockPos.ZERO, 2, Occupancy.ANY);
            check(source.loads.isEmpty(), "deferred predicate");
            try {
                records.count();
                throw new AssertionError("missing type exception");
            } catch (IllegalArgumentException expected) {
                check(source.loads.size() == 5 && expected.getMessage().equals("type"), "stop on exception");
                return expected.getMessage();
            }
        });
        source.compare("throwing position", () -> {
            try {
                source.manager.findClosest(ALL, pos -> { throw new IllegalArgumentException(pos.toString()); },
                    BlockPos.ZERO, 2, Occupancy.ANY);
                throw new AssertionError("missing position exception");
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().equals(b.toString()), "first position");
                return expected.getMessage();
            }
        });
    }

    static void unbridged() {
        Sections source = new Sections();
        source.insert(BlockPos.ZERO, CUSTOM);
        check(!(source.sections.values().iterator().next() instanceof PoiSectionBridge), "unpatched section");
        check(source.compare("unbridged exists", () -> source.manager.exists(BlockPos.ZERO, ONLY)), "exists");
        queries(source, BlockPos.ZERO, 2, Occupancy.ANY);
    }

    private static void streams() {
        Sections source = new Sections();
        PoiManager manager = source.manager;
        ChunkPos edge = new ChunkPos(Integer.MAX_VALUE, 0);
        source.compare("maximum chunk X", () -> manager.getInChunk(ALL, edge, Occupancy.ANY).count());
        check(source.loads.size() == 3, "one read per section at maximum X");
        source.compare("null chunk", () -> {
            var stream = manager.getInChunk(ALL, null, Occupancy.ANY);
            return expectNull(stream::count);
        });
        source.insert(BlockPos.ZERO, CUSTOM);
        source.insert(BlockPos.ZERO.above(), OTHER);
        source.insert(BlockPos.ZERO.above(16), CUSTOM);
        var chunk = ChunkPos.containing(BlockPos.ZERO);
        List<Supplier<Stream<PoiRecord>>> streams = List.of(
            () -> manager.getInSquare(ALL, BlockPos.ZERO, 32, Occupancy.ANY),
            () -> manager.getInRange(ALL, BlockPos.ZERO, 32, Occupancy.ANY),
            () -> manager.getInChunk(ALL, chunk, Occupancy.ANY));
        for (var stream : streams) {
            parity("stream characteristics", () -> stream.get().spliterator().characteristics());
            check(parity("parallel split", () -> stream.get().parallel().spliterator().trySplit() != null),
                "parallel source splits");
            check(parity("parallel records", () -> stream.get().parallel().count()) == 3, "parallel result");
        }
        source.compare("lazy section batching", () -> {
            List<Holder<PoiType>> tested = new ArrayList<>();
            var iterator = manager.getInChunk(tested::add, chunk, Occupancy.ANY).iterator();
            check(source.loads.isEmpty() && tested.isEmpty(), "lazy chunk");
            iterator.next();
            check(source.loads.size() == 2 && tested.size() == 2, "first section batched");
            return tested;
        });
    }

    private static boolean expectNull(Runnable query) {
        try {
            query.run();
            throw new AssertionError("missing null argument failure");
        } catch (NullPointerException expected) {
            return true;
        }
    }

    private static void predicates() {
        Sections source = new Sections();
        PoiManager manager = source.manager;
        BlockPos origin = BlockPos.ZERO;
        source.compare("absent null occupancy", () -> manager.getCountInRange(ALL, origin, 1, null));
        PoiSection section = new PoiSection(() -> {});
        source.sections.put(SectionPos.asLong(origin), section);
        source.compare("empty null occupancy", () -> expectNull(() -> manager.getCountInRange(ALL, origin, 1, null)));
        source.compare("empty closest null occupancy", () -> expectNull(() -> manager.findClosest(ALL, origin, 1, null)));
        source.compare("empty stream null occupancy", () -> expectNull(() ->
            manager.getInChunk(ALL, ChunkPos.containing(origin), null).count()));
        source.compare("empty null type", () -> manager.getCountInRange(null, origin, 1, Occupancy.ANY));
        source.compare("removed during take", () -> {
            PoiRecord removed = source.insert(origin, CUSTOM);
            try {
                manager.take(ALL, (type, pos) -> {
                    section.remove(pos);
                    return true;
                }, origin, 1);
                throw new AssertionError("removed POI acquired");
            } catch (ConcurrentModificationException expected) {
                check(!removed.isOccupied(), "removed record kept its tickets");
                return true;
            }
        });
        BlockPos first = origin.west();
        BlockPos second = origin.east(4);
        source.insert(first, CUSTOM);
        source.insert(second, CUSTOM);
        source.compare("present null type", () -> expectNull(() -> manager.getCountInRange(null, origin, 8, Occupancy.ANY)));
        var closest = source.compare("moving origin", () -> {
            var moving = new BlockPos.MutableBlockPos();
            return manager.findClosest(ALL, pos -> {
                if (pos.equals(second)) moving.set(3, 0, 0);
                return true;
            }, moving, 8, Occupancy.ANY);
        });
        check(closest.orElseThrow().equals(second), "distances after filter");
        var closestUnfiltered = source.compare("moving origin unfiltered", () -> {
            var moving = new BlockPos.MutableBlockPos();
            int[] calls = { 0 };
            return manager.findClosest(type -> {
                if (++calls[0] == 2) moving.set(3, 0, 0);
                return true;
            }, moving, 8, Occupancy.ANY);
        });
        check(closestUnfiltered.orElseThrow().equals(second), "unfiltered distances after type predicate");
        var closestTyped = source.compare("moving origin typed", () -> {
            var moving = new BlockPos.MutableBlockPos();
            int[] calls = { 0 };
            return manager.findClosestWithType(type -> {
                if (++calls[0] == 2) moving.set(3, 0, 0);
                return true;
            }, moving, 8, Occupancy.ANY);
        });
        check(closestTyped.orElseThrow().getSecond().equals(second), "typed distances after type predicate");
    }

    private static final class CustomManager extends PoiManager {
        private CustomManager() { super(null, null, null, false, null, null); }

        @Override public Stream<PoiRecord> getInRange(Predicate<Holder<PoiType>> type, BlockPos origin,
                                                       int radius, Occupancy occupancy) {
            return Stream.of(new PoiSection(() -> {}).add(origin, CUSTOM));
        }
    }

    private static final class CustomSection extends PoiSection {
        int getTypeCalls;
        int getRecordsCalls;

        CustomSection() { super(() -> {}); }

        @Override public Optional<Holder<PoiType>> getType(BlockPos pos) {
            getTypeCalls++;
            return Optional.of(CUSTOM);
        }

        @Override public Stream<PoiRecord> getRecords(Predicate<Holder<PoiType>> type, Occupancy occupancy) {
            getRecordsCalls++;
            return Stream.of(new PoiSection(() -> {}).add(BlockPos.ZERO, CUSTOM));
        }
    }

    private static void subclass() {
        var manager = allocate(CustomManager.class);
        long before = EntityAiAccelState.poiDirectTerminalCalls.sum();
        check(parity("range override", () -> manager.getCountInRange(ALL, BlockPos.ZERO, 4, Occupancy.ANY)) == 1,
            "subclass count");
        check(parity("closest override", () -> manager.findClosest(ALL, BlockPos.ZERO, 4, Occupancy.ANY))
            .orElseThrow().equals(BlockPos.ZERO), "subclass closest");
        check(EntityAiAccelState.poiDirectTerminalCalls.sum() == before, "subclass uses vanilla terminals");

        var section = new CustomSection();
        long existsBefore = EntityAiAccelState.poiExistsCalls.sum();
        check(parity("custom section exists", () -> section.exists(BlockPos.ZERO, ONLY)), "custom section exists");
        check(EntityAiAccelState.poiExistsCalls.sum() == existsBefore && section.getTypeCalls == 2,
            "custom section falls back to vanilla exists");
        Sections source = new Sections();
        source.sections.put(SectionPos.asLong(BlockPos.ZERO), section);
        check(source.compare("manager custom section exists", () -> source.manager.exists(BlockPos.ZERO, ONLY)),
            "manager uses custom section exists");
        check(source.compare("manager custom section count",
            () -> source.manager.getCountInRange(ONLY, BlockPos.ZERO, 2, Occupancy.ANY)) == 1,
            "manager uses custom section getRecords");
        check(section.getRecordsCalls == 2, "custom section getRecords invoked in both arms");
    }
}
