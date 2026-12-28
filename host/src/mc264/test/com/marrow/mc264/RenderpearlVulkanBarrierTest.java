package com.marrow.mc264;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.lwjgl.vulkan.KHRSynchronization2;

/**
 * Unit tests for pending copy-source range tracking in {@link RenderpearlVulkanAccel}.
 *
 * <p>Runs purely in Java on both the compile-only {@code MARROW_MC264_CP} and full runtime
 * classpaths without requiring native Vulkan libraries.
 */
public final class RenderpearlVulkanBarrierTest {

    private static final long STAGE_COPY = KHRSynchronization2.VK_PIPELINE_STAGE_2_COPY_BIT_KHR;
    private static final long STAGE_ALL = KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR;
    private static final long STAGE_HOST = KHRSynchronization2.VK_PIPELINE_STAGE_2_HOST_BIT_KHR;
    private static final long STAGE_GFX_BUF_READ =
        KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR
            | KHRSynchronization2.VK_PIPELINE_STAGE_2_INDEX_INPUT_BIT_KHR
            | KHRSynchronization2.VK_PIPELINE_STAGE_2_VERTEX_ATTRIBUTE_INPUT_BIT_KHR
            | KHRSynchronization2.VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT_KHR
            | KHRSynchronization2.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR;
    private static final long ACCESS_TRANSFER_READ = KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR;
    private static final long ACCESS_TRANSFER_WRITE = KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR;
    private static final long ACCESS_HOST_READ = KHRSynchronization2.VK_ACCESS_2_HOST_READ_BIT_KHR;

    private record Barrier(long srcStage, long srcAccess, long dstStage, long dstAccess) {}

    private static final class FakeVkBuffer extends VulkanGpuBuffer {
        FakeVkBuffer(long vkHandle, int usage, long size) {
            super(vkHandle, usage, size);
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}

        @Override
        public void destroy() {}
    }

    private static final class NonVkBuffer implements GpuBuffer {
        private final long size;
        private final int usage;

        NonVkBuffer(long size, int usage) {
            this.size = size;
            this.usage = usage;
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public int usage() {
            return usage;
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}
    }

    private static final class NonVkTexture implements GpuTexture {
        @Override
        public int getWidth(int mipLevel) {
            return 16;
        }

        @Override
        public int getHeight(int mipLevel) {
            return 16;
        }

        @Override
        public int getDepthOrLayers() {
            return 1;
        }

        @Override
        public int getMipLevels() {
            return 1;
        }

        @Override
        public GpuFormat getFormat() {
            return null;
        }

        @Override
        public int usage() {
            return USAGE_COPY_DST | USAGE_COPY_SRC;
        }

        @Override
        public String getLabel() {
            return "test-tex";
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void close() {}
    }

    private static int checks;
    private static final List<Barrier> BARRIERS = new ArrayList<>();

    private RenderpearlVulkanBarrierTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void resetForCase() {
        BARRIERS.clear();
        RenderpearlVulkanAccel.resetBarrierStateForTest();
        RenderpearlVulkanAccel.testDisableCopySrcTrack = false;
        RenderAccelState.stateDedup = true;
        RenderAccelState.barriersEmitted = 0L;
        RenderAccelState.barriersSkipped = 0L;
        RenderAccelState.copyReadBarriersSkipped = 0L;
    }

    private static FakeVkBuffer vkBuf(long handle, long size) {
        return new FakeVkBuffer(handle, GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST, size);
    }

    private static ByteBuffer bytes(int len) {
        return ByteBuffer.allocate(len);
    }

    private static void testDisjointPairedCopies() {
        resetForCase();
        FakeVkBuffer staging = vkBuf(0x1001L, 4096L);
        FakeVkBuffer vbuf = vkBuf(0x2001L, 4096L);
        FakeVkBuffer ibuf = vkBuf(0x2002L, 4096L);
        check(staging.vkBuffer() == 0x1001L && staging.size() == 4096L, "FakeVkBuffer handle and size match");

        // StagedVertexBuffer.uploadDrawsToBuffers pattern: adjacent staging slices into separate dst buffers.
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, false, staging.slice(0L, 256L), vbuf.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(256L, 128L), ibuf.slice(0L, 128L));
        check(BARRIERS.isEmpty(), "disjoint paired copies emit zero barriers, got " + BARRIERS);
        check(RenderAccelState.copyReadBarriersSkipped == 1L,
            "disjoint paired copy increments copyReadBarriersSkipped");

        // Same destination buffer with disjoint ranges also emits zero barriers.
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(384L, 128L), vbuf.slice(256L, 128L));
        check(BARRIERS.isEmpty(), "disjoint same-buffer slices emit zero barriers");
        check(RenderAccelState.copyReadBarriersSkipped == 2L,
            "second disjoint copy increments copyReadBarriersSkipped");

        // Graphics barrier for P_BUF_COPY_W is still emitted before the next render pass.
        RenderpearlVulkanAccel.onBeforeCreateRenderPassInternal(null, true, null);
        check(BARRIERS.size() == 1, "render pass emits coalesced P_BUF_COPY_W barrier");
        Barrier gfx = BARRIERS.get(0);
        check(gfx.srcStage == STAGE_COPY && gfx.srcAccess == ACCESS_TRANSFER_WRITE
            && gfx.dstStage == STAGE_GFX_BUF_READ,
            "render pass barrier preserves COPY(WRITE) -> GFX_BUF_READ: " + gfx);

        // End-of-command-buffer barrier is still emitted and resets state.
        BARRIERS.clear();
        RenderpearlVulkanAccel.onBeforeEndCommandBufferInternal(null, true, null);
        check(BARRIERS.size() == 1, "endCommandBuffer emits end barrier");
        check((BARRIERS.get(0).srcStage & STAGE_COPY) != 0L && (BARRIERS.get(0).dstStage & STAGE_ALL) != 0L,
            "end barrier preserves COPY -> ALL_COMMANDS: " + BARRIERS.get(0));
    }

    private static void testWarOverlapAndBoundaries() {
        resetForCase();
        FakeVkBuffer bufA = vkBuf(0x10L, 4096L);
        FakeVkBuffer bufB = vkBuf(0x20L, 4096L);
        FakeVkBuffer bufC = vkBuf(0x30L, 4096L);

        // A -> B followed by C -> A (WAR overlap on A) MUST emit COPY -> COPY barrier.
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufA.slice(0L, 256L), bufB.slice(0L, 256L));
        check(BARRIERS.isEmpty(), "first copy emits no barrier");
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufC.slice(0L, 128L), bufA.slice(128L, 128L));
        check(BARRIERS.size() == 1, "WAR overlap A->B then C->A must emit barrier");
        Barrier war = BARRIERS.get(0);
        check(war.srcStage == STAGE_COPY && war.srcAccess == 0L
            && war.dstStage == STAGE_COPY && war.dstAccess == (ACCESS_TRANSFER_READ | ACCESS_TRANSFER_WRITE),
            "WAR barrier has COPY(0) -> COPY(R|W): " + war);
        check(RenderAccelState.copyReadBarriersSkipped == 0L, "WAR overlap does not count as skipped");

        // Boundary check: adjacent [256, 512) does not overlap [0, 256), while [255, 256) does.
        resetForCase();
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufA.slice(0L, 256L), bufB.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, bufA.slice(256L, 256L), bytes(256));
        check(BARRIERS.isEmpty(), "adjacent non-overlapping write [256, 512) emits no barrier");
        check(RenderAccelState.copyReadBarriersSkipped == 1L, "adjacent write increments copyReadBarriersSkipped");

        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, bufA.slice(255L, 1L), bytes(1));
        check(BARRIERS.size() == 1, "1-byte overlapping write [255, 256) must emit WAR barrier");
        Barrier b = BARRIERS.get(0);
        check(b.srcStage == STAGE_COPY && b.srcAccess == 0L
            && b.dstStage == STAGE_COPY && b.dstAccess == ACCESS_TRANSFER_WRITE,
            "writeToBuffer WAR barrier has COPY(0) -> COPY(W): " + b);
    }

    private static void testRawAndWawPreserved() {
        resetForCase();
        FakeVkBuffer bufA = vkBuf(0x10L, 4096L);
        FakeVkBuffer bufB = vkBuf(0x20L, 4096L);
        FakeVkBuffer bufC = vkBuf(0x30L, 4096L);

        // RAW: A -> B then B -> C must emit COPY(WRITE) -> COPY(R|W).
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufA.slice(0L, 256L), bufB.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufB.slice(64L, 64L), bufC.slice(0L, 64L));
        check(BARRIERS.size() == 1, "RAW overlap emits barrier");
        check(BARRIERS.get(0).srcStage == STAGE_COPY && BARRIERS.get(0).srcAccess == ACCESS_TRANSFER_WRITE,
            "RAW barrier includes TRANSFER_WRITE srcAccess: " + BARRIERS.get(0));

        // Because COPY -> COPY already synchronized A's read, writing A now needs no barrier.
        BARRIERS.clear();
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, bufA.slice(0L, 256L), bytes(256));
        check(BARRIERS.isEmpty(), "prior COPY->COPY flush cleared A from dirtyCopySrc");

        // WAW: C -> B then A -> B must emit COPY(WRITE) -> COPY(R|W).
        resetForCase();
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufC.slice(0L, 256L), bufB.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, bufA.slice(0L, 256L), bufB.slice(128L, 256L));
        check(BARRIERS.size() == 1, "WAW overlap emits barrier");
        check(BARRIERS.get(0).srcAccess == ACCESS_TRANSFER_WRITE, "WAW barrier includes TRANSFER_WRITE");
    }

    private static void testCopyBufferToTextureWar() {
        resetForCase();
        FakeVkBuffer srcA = vkBuf(0x100L, 4096L);
        FakeVkBuffer otherB = vkBuf(0x200L, 4096L);
        GpuTexture tex = new NonVkTexture();

        RenderpearlVulkanAccel.onBeforeCopyBufferToTextureInternal(null, true, srcA.slice(64L, 128L), tex);
        check(BARRIERS.isEmpty(), "initial copyBufferToTexture emits no barrier");

        // Disjoint write to otherB emits no barrier.
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, otherB.slice(0L, 64L), bytes(64));
        check(BARRIERS.isEmpty(), "disjoint write after copyBufferToTexture emits no barrier");
        check(RenderAccelState.copyReadBarriersSkipped == 1L, "disjoint write increments copyReadBarriersSkipped");

        // Overlapping write to srcA[128..256) MUST emit WAR barrier and clear pending copy sources.
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, srcA.slice(128L, 128L), bytes(128));
        check(BARRIERS.size() == 1, "overlapping writeToBuffer after copyBufferToTexture must emit WAR barrier");
        Barrier war = BARRIERS.get(0);
        check(war.srcStage == STAGE_COPY && war.srcAccess == 0L
            && war.dstStage == STAGE_COPY && war.dstAccess == ACCESS_TRANSFER_WRITE,
            "copyBufferToTexture -> writeToBuffer WAR barrier: " + war);

        // Subsequent write to non-overlapping range on srcA emits no barrier (P_BUF_COPY_R already flushed).
        BARRIERS.clear();
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, srcA.slice(0L, 64L), bytes(64));
        check(BARRIERS.isEmpty(), "post-flush write to srcA emits no extra barrier");
    }

    private static void testOverflowFallback() {
        resetForCase();
        GpuTexture tex = new NonVkTexture();

        // Fill > 64 copy-source entries via copyBufferToTexture (keeps dirtyBuf empty so overflow is isolated).
        for (int i = 0; i < 65; i++) {
            FakeVkBuffer src = vkBuf(0x1000L + i, 1024L);
            RenderpearlVulkanAccel.onBeforeCopyBufferToTextureInternal(null, true, src.slice(0L, 64L), tex);
        }
        BARRIERS.clear();
        RenderAccelState.copyReadBarriersSkipped = 0L;

        // Completely unrelated destination buffer MUST flush P_BUF_COPY_R due to overflow fallback.
        FakeVkBuffer unrelated = vkBuf(0x9999L, 1024L);
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, unrelated.slice(0L, 64L), bytes(64));
        check(BARRIERS.size() == 1, "overflow fallback must emit WAR barrier on unrelated buffer");
        check(BARRIERS.get(0).srcStage == STAGE_COPY && BARRIERS.get(0).dstStage == STAGE_COPY,
            "overflow barrier is COPY -> COPY: " + BARRIERS.get(0));
        check(RenderAccelState.copyReadBarriersSkipped == 0L, "overflow flush does not count as skipped");

        // Overflow flag was cleared by the flush; subsequent disjoint copy + write skips again.
        BARRIERS.clear();
        FakeVkBuffer s1 = vkBuf(0x8001L, 1024L);
        FakeVkBuffer d1 = vkBuf(0x8002L, 1024L);
        FakeVkBuffer d2 = vkBuf(0x8003L, 1024L);
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, s1.slice(0L, 64L), d1.slice(0L, 64L));
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(null, true, d2.slice(0L, 64L), bytes(64));
        check(BARRIERS.isEmpty(), "after overflow flush, disjoint write skips barrier again");
        check(RenderAccelState.copyReadBarriersSkipped == 1L, "post-overflow disjoint write counts as skipped");
    }

    private static void testUnknownHandleFallbacks() {
        // dstBuf == 0L in writeToBuffer must conservatively emit WAR barrier.
        resetForCase();
        FakeVkBuffer srcA = vkBuf(0x10L, 1024L);
        FakeVkBuffer dstB = vkBuf(0x20L, 1024L);
        NonVkBuffer unknown = new NonVkBuffer(1024L, GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST);

        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, srcA.slice(0L, 64L), dstB.slice(0L, 64L));
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(null, true, unknown.slice(0L, 64L), bytes(64));
        check(BARRIERS.size() == 1, "dstBuf == 0L in writeToBuffer must conservatively emit barrier");

        // dstBuf == 0L in copyToBuffer must conservatively emit WAR barrier.
        resetForCase();
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, srcA.slice(0L, 64L), dstB.slice(0L, 64L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, vkBuf(0x30L, 1024L).slice(0L, 64L), unknown.slice(0L, 64L));
        check(BARRIERS.size() == 1, "dstBuf == 0L in copyToBuffer must conservatively emit barrier");

        // srcBuf == 0L in copyBufferToTexture sets overflow so next writeToBuffer conservatively emits barrier.
        resetForCase();
        RenderpearlVulkanAccel.onBeforeCopyBufferToTextureInternal(
            null, true, unknown.slice(0L, 64L), new NonVkTexture());
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(null, true, dstB.slice(0L, 64L), bytes(64));
        check(BARRIERS.size() == 1, "srcBuf == 0L in copyBufferToTexture forces conservative WAR barrier");
    }

    private static void testCopyTextureToBufferClearsCopySrcAndHostRead() {
        resetForCase();
        FakeVkBuffer srcA = vkBuf(0x10L, 1024L);
        FakeVkBuffer dstB = vkBuf(0x20L, 1024L);
        GpuTexture tex = new NonVkTexture();

        RenderpearlVulkanAccel.onBeforeCopyBufferToTextureInternal(null, true, srcA.slice(0L, 64L), tex);
        RenderpearlVulkanAccel.onBeforeCopyTextureToBufferInternal(null, true, tex, dstB);
        check(BARRIERS.size() == 1, "copyTextureToBuffer flushes pending copy/image ops");

        // Pending copy-source ranges were cleared by copyTextureToBuffer; writing srcA emits no barrier.
        BARRIERS.clear();
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(null, true, srcA.slice(0L, 64L), bytes(64));
        check(BARRIERS.isEmpty(), "copyTextureToBuffer cleared pending copy-source ranges");

        // End barrier preserves HOST_BIT / HOST_READ_BIT set by copyTextureToBuffer.
        RenderpearlVulkanAccel.onBeforeEndCommandBufferInternal(null, true, null);
        check(BARRIERS.size() == 1
            && (BARRIERS.get(0).dstStage & STAGE_HOST) != 0L
            && (BARRIERS.get(0).dstAccess & ACCESS_HOST_READ) != 0L,
            "end barrier preserves HOST_READ from copyTextureToBuffer: " + BARRIERS);

        // USAGE_MAP_READ on copyToBuffer also preserves HOST_READ at endCommandBuffer.
        resetForCase();
        FakeVkBuffer mapReadDst = new FakeVkBuffer(
            0x40L, GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 1024L);
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, srcA.slice(0L, 64L), mapReadDst.slice(0L, 64L));
        RenderpearlVulkanAccel.onBeforeEndCommandBufferInternal(null, true, null);
        check(BARRIERS.size() == 1
            && (BARRIERS.get(0).dstStage & STAGE_HOST) != 0L
            && (BARRIERS.get(0).dstAccess & ACCESS_HOST_READ) != 0L,
            "end barrier preserves HOST_READ for USAGE_MAP_READ copyToBuffer");
    }

    private static void testRenderPassReadBarrierPreserved() {
        resetForCase();
        FakeVkBuffer srcA = vkBuf(0x10L, 1024L);
        FakeVkBuffer dstB = vkBuf(0x20L, 1024L);

        RenderpearlVulkanAccel.onAfterSubmitRenderPass();
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(null, true, srcA.slice(0L, 64L), dstB.slice(0L, 64L));
        check(BARRIERS.size() == 1, "P_RP_BUF_R forces barrier before copyToBuffer");
        check((BARRIERS.get(0).srcStage & STAGE_GFX_BUF_READ) == STAGE_GFX_BUF_READ,
            "P_RP_BUF_R barrier includes STAGE_GFX_BUF_READ: " + BARRIERS.get(0));
    }

    private static void testAblationAndBareMarrowUnchanged() {
        // Ablation kill-switch parsing.
        check(RenderAccelState.parseDisableSet("copy_src_track").equals(Set.of("copy_src_track")),
            "parseDisableSet recognizes copy_src_track");
        check(RenderAccelState.statsSummary().contains("copyReadSkip="),
            "statsSummary reports copyReadSkip");

        // When copy_src_track is disabled, disjoint paired copies still emit legacy P_BUF_COPY_R barrier.
        resetForCase();
        RenderpearlVulkanAccel.testDisableCopySrcTrack = true;
        FakeVkBuffer staging = vkBuf(0x1001L, 4096L);
        FakeVkBuffer vbuf = vkBuf(0x2001L, 4096L);
        FakeVkBuffer ibuf = vkBuf(0x2002L, 4096L);
        check(staging.vkBuffer() == 0x1001L && staging.size() == 4096L, "FakeVkBuffer handle and size match");
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(0L, 256L), vbuf.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(256L, 128L), ibuf.slice(0L, 128L));
        check(BARRIERS.size() == 1, "copy_src_track disabled restores legacy COPY->COPY barrier");
        check(RenderAccelState.copyReadBarriersSkipped == 0L,
            "copy_src_track disabled never increments copyReadBarriersSkipped");

        // Bare Marrow (stateDedup == false): zero interception, zero state mutation.
        resetForCase();
        RenderAccelState.stateDedup = false;
        check(!RenderpearlVulkanAccel.shouldSkipInstanceMemoryBarrier(),
            "bare Marrow does not skip vanilla memoryBarrier");
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(0L, 256L), vbuf.slice(0L, 256L));
        RenderpearlVulkanAccel.onBeforeCopyToBufferInternal(
            null, true, staging.slice(256L, 128L), ibuf.slice(0L, 128L));
        RenderpearlVulkanAccel.onBeforeWriteToBufferInternal(
            null, true, staging.slice(0L, 256L), bytes(256));
        check(BARRIERS.isEmpty(), "bare Marrow emits zero accel barriers");
        check(RenderAccelState.barriersEmitted == 0L && RenderAccelState.barriersSkipped == 0L
            && RenderAccelState.copyReadBarriersSkipped == 0L,
            "bare Marrow leaves all barrier counters at zero");
    }

    public static void main(String[] args) {
        boolean prevStateDedup = RenderAccelState.stateDedup;
        RenderpearlVulkanAccel.BarrierSink prevSink = RenderpearlVulkanAccel.testBarrierSink;
        boolean prevDisable = RenderpearlVulkanAccel.testDisableCopySrcTrack;
        try {
            RenderpearlVulkanAccel.testBarrierSink =
                (srcStage, srcAccess, dstStage, dstAccess) ->
                    BARRIERS.add(new Barrier(srcStage, srcAccess, dstStage, dstAccess));
            testDisjointPairedCopies();
            testWarOverlapAndBoundaries();
            testRawAndWawPreserved();
            testCopyBufferToTextureWar();
            testOverflowFallback();
            testUnknownHandleFallbacks();
            testCopyTextureToBufferClearsCopySrcAndHostRead();
            testRenderPassReadBarrierPreserved();
            testAblationAndBareMarrowUnchanged();
        } finally {
            RenderpearlVulkanAccel.testBarrierSink = prevSink;
            RenderpearlVulkanAccel.testDisableCopySrcTrack = prevDisable;
            RenderpearlVulkanAccel.resetBarrierStateForTest();
            RenderAccelState.stateDedup = prevStateDedup;
        }
        System.out.println("[RenderpearlVulkanBarrierTest] PASS (" + checks + " checks)");
    }
}
