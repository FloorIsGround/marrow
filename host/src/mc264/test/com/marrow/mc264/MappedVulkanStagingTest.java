package com.marrow.mc264;

import com.marrow.hostcore.HostAbi;
import com.marrow.mc264.RenderpearlTerrainAccel.MappedVulkanStagingBuffer;
import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.lwjgl.system.MemoryUtil;

/** Exercises the staging ring without Vulkan or a bootstrapped client. */
public final class MappedVulkanStagingTest {
    private static int checks;

    private MappedVulkanStagingTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static final class Buffer implements GpuBuffer {
        final int usage;
        final ByteBuffer bytes;
        boolean mapped;
        boolean closed;

        Buffer(int usage, long size) {
            this.usage = usage;
            bytes = ByteBuffer.allocateDirect(Math.toIntExact(size));
        }

        @Override public long size() { return bytes.capacity(); }
        @Override public int usage() { return usage; }
        @Override public boolean isClosed() { return closed; }

        @Override
        public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            check(!mapped && !closed && !read && write && offset == 0 && length == size(), "map entire slot once");
            mapped = true;
            return new GpuBufferSlice.MappedView(slice(), bytes, () -> {
                check(mapped && !closed, "unmap exactly once before buffer close");
                mapped = false;
            });
        }

        @Override
        public void close() {
            check(!mapped && !closed, "close only after unmap");
            closed = true;
        }
    }

    private static final class Ring implements AutoCloseable {
        final List<Buffer> buffers = new ArrayList<>();
        final List<Fence> fences = new ArrayList<>();
        final List<Fence> waits = new ArrayList<>();
        long epoch = 1;
        int submits;
        boolean inPass;
        GpuBufferSlice src;
        GpuBufferSlice dst;

        final class Fence implements GpuFence {
            final long created = epoch;
            boolean ready;
            boolean closed;
            int polls;

            @Override
            public boolean awaitCompletion(long timeout) {
                check(!closed, "live fence");
                if (timeout == 0) {
                    polls++;
                    return ready;
                }
                check(timeout == -1 && created < epoch, "block only on a submitted fence");
                waits.add(this);
                return true;
            }

            @Override
            public void close() {
                check(!closed, "close fence once");
                closed = true;
            }
        }

        final CommandEncoder encoder = proxy(CommandEncoder.class, (obj, method, args) -> switch (method.getName()) {
            case "createFence" -> {
                Fence fence = new Fence();
                fences.add(fence);
                yield fence;
            }
            case "copyToBuffer" -> {
                src = (GpuBufferSlice) args[0];
                dst = (GpuBufferSlice) args[1];
                yield null;
            }
            default -> throw new AssertionError(method);
        });

        GpuDevice device(String backend, boolean persistent) {
            DeviceFeatures features = new DeviceFeatures(false, false, false, false, false, false, false, false, persistent);
            DeviceInfo info = new DeviceInfo("test", "", "", false, backend, 1, null, features, Set.of(), null, null);
            return proxy(GpuDevice.class, (obj, method, args) -> switch (method.getName()) {
                case "getDeviceInfo" -> info;
                case "createCommandEncoder" -> encoder;
                case "createBuffer" -> {
                    Buffer buffer = new Buffer((int) args[1], (long) args[2]);
                    check(buffer.usage() == 22 && buffer.usage() == (GpuBuffer.USAGE_MAP_WRITE
                        | GpuBuffer.USAGE_HINT_CLIENT_STORAGE | GpuBuffer.USAGE_COPY_SRC), "host staging usage");
                    buffers.add(buffer);
                    yield buffer;
                }
                default -> throw new AssertionError(method);
            });
        }

        final MappedVulkanStagingBuffer staging = new MappedVulkanStagingBuffer(
            "test", device("Vulkan", true), 128, e -> epoch, e -> {
                check(e == encoder && waits.isEmpty(), "submit before waiting");
                submits++;
                if (inPass) {
                    return false;
                }
                epoch++;
                return true;
            });

        void grow(int count) {
            check(staging.slotCount() == 1 && buffers.size() == 1, "one initial slot");
            for (int i = 1; i < count; i++) {
                staging.rotateBuffer();
                check(staging.currentSlot() == i && staging.slotCount() == i + 1 && buffers.size() == i + 1
                    && fences.size() == i && waits.isEmpty() && submits == 0, "lazy growth to " + (i + 1));
            }
        }

        @Override
        public void close() {
            staging.close();
            staging.close();
            check(buffers.stream().allMatch(b -> b.closed) && fences.stream().allMatch(f -> f.closed),
                "all mapped buffers and fences released");
        }
    }

    private static void testSizingAndSupport() {
        int mib = 1 << 20;
        int[][] cases = {{-1, 0}, {0, 0}, {1, 1}, {8 * mib, 4 * mib}, {16 * mib, 8 * mib}, {64 * mib, 16 * mib}};
        for (int[] c : cases) {
            check(RenderpearlTerrainAccel.computeMappedStagingSlotBytes(c[0]) == c[1], "slot size for " + c[0]);
        }
        try (Ring r = new Ring()) {
            check(!RenderpearlTerrainAccel.isVulkanPersistentMappingSupported(null), "null device");
            check(RenderpearlTerrainAccel.isVulkanPersistentMappingSupported(r.device("Vulkan", true)), "Vulkan");
            check(!RenderpearlTerrainAccel.isVulkanPersistentMappingSupported(r.device("Vulkan", false)), "no mapping");
            for (String backend : List.of("OpenGL", "Metal")) {
                check(!RenderpearlTerrainAccel.isVulkanPersistentMappingSupported(r.device(backend, true)), backend);
            }
        }
    }

    private static void testRotation() {
        try (Ring r = new Ring()) {
            r.grow(3);
            r.epoch++;
            r.fences.get(1).ready = true;
            r.staging.rotateBuffer();
            check(r.staging.currentSlot() == 1 && r.fences.get(1).polls == 1 && r.fences.get(1).closed
                && r.waits.isEmpty(), "poll past pending slot to completed slot");
        }
        try (Ring r = new Ring()) {
            r.staging.rotateBuffer();
            r.epoch++;
            r.staging.rotateBuffer();
            // Reuse slot 1 so the scan encounters newer slot 2 before oldest slot 0.
            r.fences.get(1).ready = true;
            r.epoch++;
            r.staging.rotateBuffer();
            r.epoch++;
            r.staging.rotateBuffer();
            check(r.staging.currentSlot() == 0 && r.waits.equals(List.of(r.fences.getFirst())), "oldest submit");
        }
        for (boolean inPass : new boolean[] {false, true}) {
            try (Ring r = new Ring()) {
                r.inPass = inPass;
                r.grow(6);
                try {
                    r.staging.rotateBuffer();
                    check(!inPass && r.staging.currentSlot() == 0 && r.waits.equals(List.of(r.fences.getFirst())),
                        "overflow submits then reuses first slot");
                } catch (IllegalStateException ex) {
                    check(inPass && r.waits.isEmpty(), "in-pass overflow fails without waiting");
                }
                check(r.submits == 1 && r.buffers.size() == 6, "one overflow attempt at six slots");
            }
        }
    }

    private static final boolean NATIVE_COPY = probeNativeCopy();

    private static boolean probeNativeCopy() {
        try {
            ByteBuffer a = ByteBuffer.allocateDirect(4);
            ByteBuffer b = ByteBuffer.allocateDirect(4);
            MemoryUtil.memCopy(a, b);
            return true;
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError err) {
            return false;
        }
    }

    private static void upload(Ring r, int size) {
        var s = r.staging;
        Buffer target = new Buffer(GpuBuffer.USAGE_COPY_DST, 256);
        int cursor = s.slotCursor();
        Buffer source = r.buffers.get(s.currentSlot());
        if (NATIVE_COPY) {
            var first = s.tryAppend(ByteBuffer.allocateDirect(4));
            var second = s.tryAppend(ByteBuffer.allocateDirect(size - 4).put(0, (byte) 42));
            check(first != null && second != null && source.bytes.get(cursor + 4) == 42, "append bytes");
            try (var uploader = s.startUploading(r.encoder); first; second) {
                uploader.copyTo(second, target, 8);
            }
        } else {
            // Simulate the high-water mark after the two writes, then exercise the real copy and rotation.
            s.recordWrittenBytesForTest(size);
            s.copyTo(r.encoder, target, 8, 4, size - 4);
            s.rotateBuffer();
        }
        check(r.src.buffer() == source && r.src.offset() == cursor + 4 && r.src.length() == size - 4
            && r.dst.buffer() == target && r.dst.offset() == 8 && r.dst.length() == size - 4, "copy slices");
    }

    private static void testSuballocation() {
        try (Ring r = new Ring()) {
            for (int cursor = 16; cursor <= 64; cursor += 16) {
                upload(r, 9);
                check(r.staging.slotCursor() == cursor && r.staging.currentSlot() == 0
                    && r.fences.isEmpty() && r.buffers.size() == 1, "aligned reuse through half capacity");
            }
            upload(r, 9);
            check(r.staging.slotCursor() == 0 && r.staging.currentSlot() == 1 && r.fences.size() == 1,
                "rotate past half capacity");
        }
        try (Ring r = new Ring()) {
            upload(r, 9);
            var s = r.staging;
            // A nonempty batch would otherwise bump the cursor again, masking a missing forceFullRotate.
            var pending = NATIVE_COPY ? s.tryAppend(ByteBuffer.allocateDirect(8)) : null;
            if (!NATIVE_COPY) {
                s.recordWrittenBytesForTest(8);
            }
            ByteBuffer large = ByteBuffer.allocateDirect(128);
            check(s.getWriteBuffer().capacity() == 112 && s.tryAppend(large) == null, "retry oversized append");
            if (NATIVE_COPY) {
                try (var uploader = s.startUploading(r.encoder); pending) {
                    uploader.copyTo(pending, new Buffer(GpuBuffer.USAGE_COPY_DST, 8), 0);
                }
            } else {
                s.rotateBuffer();
            }
            check(s.currentSlot() == 1 && s.slotCursor() == 0 && s.getWriteBuffer().capacity() == 128,
                "retry has entire slot");
            if (NATIVE_COPY) {
                try (var handle = s.tryAppend(large)) {
                    check(handle != null && handle.size() == 128, "retry succeeds");
                }
            }
        }
        // Empty-batch oversized append when slotCursor > 0 must wake upload and rotate via Uploader.close().
        try (Ring r = new Ring()) {
            upload(r, 9);
            var s = r.staging;
            check(s.slotCursor() == 16 && !RenderpearlTerrainAccel.hasPendingMappedStagingRotate(),
                "clean suballocated slot before empty-batch oversized append");
            ByteBuffer large = ByteBuffer.allocateDirect(128);
            check(s.getWriteBuffer().capacity() == 112 && s.tryAppend(large) == null,
                "empty-batch oversized append returns null");
            check(RenderpearlTerrainAccel.hasPendingMappedStagingRotate(),
                "empty-batch oversized append sets pending rotate signal");
            try (var uploader = s.startUploading(r.encoder)) {
                // No allocations staged; close() alone must rotate the sub-allocated slot.
                check(uploader != null, "uploader created");
            }
            check(s.currentSlot() == 1 && s.slotCursor() == 0 && s.getWriteBuffer().capacity() == 128
                && r.fences.size() == 1 && !RenderpearlTerrainAccel.hasPendingMappedStagingRotate(),
                "empty-batch uploader close rotates to full slot and clears signal");
            if (NATIVE_COPY) {
                try (var handle = s.tryAppend(large)) {
                    check(handle != null && handle.size() == 128, "empty-batch retry succeeds");
                }
            }
        }
        // Closing a ring with a pending rotate signal clears the signal and makes tryAppend fail safely.
        try (Ring r = new Ring()) {
            upload(r, 9);
            var s = r.staging;
            check(s.tryAppend(ByteBuffer.allocateDirect(128)) == null
                && RenderpearlTerrainAccel.hasPendingMappedStagingRotate(), "pending rotate armed");
            s.close();
            check(!RenderpearlTerrainAccel.hasPendingMappedStagingRotate(), "close clears pending rotate signal");
            check(s.tryAppend(ByteBuffer.allocateDirect(8)) == null, "tryAppend after close returns null");
        }
    }

    private static void testGating(boolean disabled) {
        boolean previous = RenderpearlTerrainAccel.terrainRebuildEnabled;
        try (Ring r = new Ring()) {
            check(!RenderAccelState.isEarlyHookRequested(HostAbi.HOOK_TERRAIN_REBUILD), "early hook off");
            for (boolean enabled : new boolean[] {false, true}) {
                RenderpearlTerrainAccel.terrainRebuildEnabled = enabled;
                if (enabled && !disabled) {
                    try (var staging = RenderpearlTerrainAccel.createStagingBuffer("test", r.device("Vulkan", true), 256)) {
                        check(staging instanceof MappedVulkanStagingBuffer mapped && mapped.slotBytes() == 128,
                            "enabled factory selects mapped ring");
                    }
                    // Verify non-Vulkan backend falls back to vanilla StagingBuffer.create even when enabled.
                    DeviceFeatures metalFeatures =
                        new DeviceFeatures(false, false, false, false, false, false, false, false, true);
                    DeviceInfo metalInfo =
                        new DeviceInfo("test", "", "", false, "Metal", 1, null, metalFeatures, Set.of(), null, null);
                    RuntimeException reachedVanillaMetal = new RuntimeException();
                    GpuDevice metalSentinel = proxy(GpuDevice.class, (obj, method, args) -> {
                        if ("getDeviceInfo".equals(method.getName()) && StackWalker.getInstance().walk(frames ->
                            frames.anyMatch(f -> f.getClassName().equals(StagingBuffer.class.getName())
                                && f.getMethodName().equals("create")))) {
                            throw reachedVanillaMetal;
                        }
                        if ("getDeviceInfo".equals(method.getName())) {
                            return metalInfo;
                        }
                        throw new AssertionError(method);
                    });
                    try {
                        RenderpearlTerrainAccel.createStagingBuffer("test", metalSentinel, 256);
                        throw new AssertionError("expected vanilla factory for Metal");
                    } catch (RuntimeException ex) {
                        check(ex == reachedVanillaMetal, "Metal fallback reached vanilla StagingBuffer.create");
                    }
                } else {
                    // Stop at vanilla's first device query before it allocates native memory.
                    RuntimeException reachedVanilla = new RuntimeException();
                    GpuDevice sentinel = proxy(GpuDevice.class, (obj, method, args) -> {
                        check(method.getName().equals("getDeviceInfo") && StackWalker.getInstance().walk(frames ->
                            frames.anyMatch(f -> f.getClassName().equals(StagingBuffer.class.getName())
                                && f.getMethodName().equals("create"))), "vanilla staging fallback");
                        throw reachedVanilla;
                    });
                    try {
                        RenderpearlTerrainAccel.createStagingBuffer("test", sentinel, 256);
                        throw new AssertionError("expected vanilla factory");
                    } catch (RuntimeException ex) {
                        check(ex == reachedVanilla, "fallback reached");
                    }
                }
            }
        } finally {
            RenderpearlTerrainAccel.terrainRebuildEnabled = previous;
        }
    }

    public static void main(String[] args) {
        // Disable unrelated heap sizing before class initialization to avoid Minecraft.getInstance().
        String key = "marrow.accel.disable";
        String original = System.getProperty(key);
        try {
            System.setProperty(key, original == null ? "heap_size" : original + ",heap_size");
            check(RenderpearlTerrainAccel.DISABLE_HEAP_SIZE, "heap sizing isolated");
        } finally {
            if (original == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, original);
            }
        }
        testSizingAndSupport();
        testRotation();
        testSuballocation();
        testGating(RenderpearlTerrainAccel.DISABLE_MAPPED_STAGING);
        System.out.println("[MappedVulkanStagingTest] PASS (" + checks + " checks)");
    }
}
