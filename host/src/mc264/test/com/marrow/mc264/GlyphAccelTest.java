package com.marrow.mc264;

import com.marrow.bridge.MarrowBufferBuilderAccess;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

/**
 * Deterministic byte-for-byte parity tests for fast {@code BakedSheetGlyph} bulk vertex emission
 * and 2D {@code GlyphRenderState} fast path in {@link RenderpearlFrameAccel}.
 *
 * <p>Covers all three supported vertex formats ({@code POSITION_TEX_COLOR} 24B,
 * {@code POSITION_TEX_LIGHTMAP_COLOR} 28B, and {@code POSITION_COLOR_TEX_LIGHTMAP} 28B), all
 * combinations of italic/bold/shadow/flat, underline/strikethrough/background effects, arbitrary
 * 3D {@link Matrix4f} and 2D {@link Matrix3x2f} poses (including identity, translation,
 * rotation/scale, negative zero, and non-finite values), unaligned native base pointers, wrapped
 * {@link VertexConsumer} fallback, non-matching {@code VertexFormat} fallback, reentrant and
 * multi-threaded 2D calls, and bare Marrow ({@code stateDedup == false}) default-off gating.
 *
 * <p>Safe to execute under both the slim 18-JAR CI compile classpath (no {@code LogUtils} /
 * {@code DefaultVertexFormat.<clinit>} required) and the full 66-JAR runtime classpath with
 * {@code -Dorg.lwjgl.system.memoryBackend=ffm -Dorg.lwjgl.util.Debug=true}.
 */
public final class GlyphAccelTest {
    private static final int FMT_PTC = 1;
    private static final int FMT_PTLC = 2;
    private static final int FMT_PCTL = 4;
    private static int checks;

    private GlyphAccelTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static boolean hasRuntimeCp() {
        try {
            return DefaultVertexFormat.POSITION_TEX_COLOR != null
                && DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR != null
                && DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP != null
                && MemoryUtil.memAddress(ByteBuffer.allocateDirect(8)) != 0L;
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
    }

    private static boolean hasLwjglMemoryUtil() {
        try {
            return MemoryUtil.memAddress(ByteBuffer.allocateDirect(8)) != 0L;
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
    }

    private static Object resolveFormatObj(int fmtId, boolean runtimeCp) {
        if (!runtimeCp) {
            return null;
        }
        return switch (fmtId) {
            case FMT_PTC -> DefaultVertexFormat.POSITION_TEX_COLOR;
            case FMT_PTLC -> DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR;
            case FMT_PCTL -> DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP;
            default -> null;
        };
    }

    /**
     * Exact reference model of vanilla {@code BufferBuilder} for {@code POSITION_TEX_COLOR} (24B),
     * {@code POSITION_TEX_LIGHTMAP_COLOR} (28B), and {@code POSITION_COLOR_TEX_LIGHTMAP} (28B),
     * implementing {@link MarrowBufferBuilderAccess} with configurable byte-alignment skew so
     * unaligned {@code MemoryUtil.memPut*Unaligned} writes are exercised under FFM debug checks.
     */
    private static final class RecordingGlyphBuffer implements VertexConsumer, MarrowBufferBuilderAccess {
        private final ByteBuffer backing;
        private final long baseAddr;
        private final int alignSkew;
        private final int maxVertices;
        private final Object formatObj;
        private final int vertexSize;
        private final int uvOffset;
        private final int colorOffset;
        private final int lightOffset;
        private final boolean allowDirect;
        private int vertices;
        private int writeOffset;
        private boolean building = true;
        int bulkReserveCalls;
        Matrix4fc lastPoseMatrix;
        Runnable onFirstAddVertex;

        RecordingGlyphBuffer(int fmtId, Object formatObj, int maxVertices, boolean allowDirect, int alignSkew) {
            this.formatObj = formatObj;
            this.maxVertices = maxVertices;
            this.allowDirect = allowDirect;
            this.alignSkew = alignSkew;
            if (fmtId == FMT_PTC) {
                this.vertexSize = 24;
                this.uvOffset = 12;
                this.colorOffset = 20;
                this.lightOffset = -1;
            } else if (fmtId == FMT_PTLC) {
                this.vertexSize = 28;
                this.uvOffset = 12;
                this.lightOffset = 20;
                this.colorOffset = 24;
            } else if (fmtId == FMT_PCTL) {
                this.vertexSize = 28;
                this.colorOffset = 12;
                this.uvOffset = 16;
                this.lightOffset = 24;
            } else {
                this.vertexSize = 28;
                this.uvOffset = -1;
                this.colorOffset = -1;
                this.lightOffset = -1;
            }
            int cap = Math.max(64, maxVertices * Math.max(28, this.vertexSize) + alignSkew + 16);
            this.backing = allowDirect
                ? ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder())
                : ByteBuffer.allocate(cap).order(ByteOrder.nativeOrder());
            this.baseAddr = allowDirect ? (MemoryUtil.memAddress(this.backing) + alignSkew) : 0L;
        }

        void reset() {
            vertices = 0;
            writeOffset = 0;
            building = true;
            bulkReserveCalls = 0;
            lastPoseMatrix = null;
            if (allowDirect) {
                MemoryUtil.memSet(MemoryUtil.memAddress(backing), 0, backing.capacity());
            } else {
                Arrays.fill(backing.array(), (byte) 0);
            }
        }

        long rawWriteAddr() {
            return baseAddr + writeOffset;
        }

        void advanceDirect(int vertexCount) {
            vertices += vertexCount;
            writeOffset += vertexCount * vertexSize;
        }

        byte[] snapshotBytes() {
            byte[] out = new byte[writeOffset];
            backing.slice(alignSkew, writeOffset).get(out);
            return out;
        }

        @Override
        public long marrow$reserveBulkVertices(Object expectedFormat, int expectedVertexSize, int vertexCount) {
            if (!allowDirect || !building || formatObj == null || vertexCount <= 0
                || expectedVertexSize != vertexSize || formatObj != expectedFormat
                || vertices + vertexCount > maxVertices) {
                return 0L;
            }
            bulkReserveCalls++;
            long ptr = baseAddr + writeOffset;
            vertices += vertexCount;
            writeOffset += vertexCount * vertexSize;
            return ptr;
        }

        @Override
        public VertexConsumer addVertex(Matrix4fc pose, float x, float y, float z) {
            lastPoseMatrix = pose;
            Runnable hook = onFirstAddVertex;
            if (hook != null) {
                onFirstAddVertex = null;
                hook.run();
            }
            return VertexConsumer.super.addVertex(pose, x, y, z);
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            int p = alignSkew + writeOffset;
            backing.putFloat(p, x);
            backing.putFloat(p + 4, y);
            backing.putFloat(p + 8, z);
            vertices++;
            writeOffset += vertexSize;
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            if (colorOffset >= 0) {
                int abgr = (argb & 0xFF00FF00) | ((argb & 0x00FF0000) >>> 16) | ((argb & 0xFF) << 16);
                int p = alignSkew + writeOffset - vertexSize + colorOffset;
                backing.putInt(p, abgr);
            }
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return setColor(((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF));
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            if (uvOffset >= 0) {
                int p = alignSkew + writeOffset - vertexSize + uvOffset;
                backing.putFloat(p, u);
                backing.putFloat(p + 4, v);
            }
            return this;
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            if (lightOffset >= 0) {
                int p = alignSkew + writeOffset - vertexSize + lightOffset;
                backing.putInt(p, packedLight);
            }
            return this;
        }

        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return setLight((u & 0xFFFF) | ((v & 0xFFFF) << 16)); }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

    /** Subclass of BufferBuilder implementing MarrowBufferBuilderAccess; must NOT hit fast path. */
    private static final class SubBufferBuilder extends BufferBuilder implements MarrowBufferBuilderAccess {
        int bulkReserveCalls;

        SubBufferBuilder(ByteBufferBuilder buf, PrimitiveTopology topo, VertexFormat fmt) {
            super(buf, topo, fmt);
        }

        @Override
        public long marrow$reserveBulkVertices(Object expectedFormat, int expectedVertexSize, int vertexCount) {
            bulkReserveCalls++;
            return 0L;
        }
    }

    /** Wrapped VertexConsumer that does NOT implement MarrowBufferBuilderAccess. */
    private static final class WrappedConsumer implements VertexConsumer {
        private final RecordingGlyphBuffer delegate;
        int addVertexCalls;

        WrappedConsumer(RecordingGlyphBuffer delegate) {
            this.delegate = delegate;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            addVertexCalls++;
            return delegate.addVertex(x, y, z);
        }

        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return delegate.setColor(r, g, b, a); }
        @Override public VertexConsumer setColor(int argb) { return delegate.setColor(argb); }
        @Override public VertexConsumer setUv(float u, float v) { return delegate.setUv(u, v); }
        @Override public VertexConsumer setUv1(int u, int v) { return delegate.setUv1(u, v); }
        @Override public VertexConsumer setUv2(int u, int v) { return delegate.setUv2(u, v); }
        @Override public VertexConsumer setUv3(float u, float v) { return delegate.setUv3(u, v); }
        @Override public VertexConsumer setLight(int packedLight) { return delegate.setLight(packedLight); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return delegate.setNormal(x, y, z); }
        @Override public VertexConsumer setLineWidth(float width) { return delegate.setLineWidth(width); }
    }

    private static void vanillaRenderQuad(
        VertexConsumer consumer, Matrix4fc pose,
        boolean italic, float x, float y, float z, int color, boolean bold, int light,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1
    ) {
        float x0 = x + left;
        float x1 = x + right;
        float y0 = y + up;
        float y1 = y + down;
        float shearTop = italic ? (1.0f - 0.25f * up) : 0.0f;
        float shearBottom = italic ? (1.0f - 0.25f * down) : 0.0f;
        float extra = bold ? 0.1f : 0.0f;
        consumer.addVertex(pose, x0 + shearTop - extra, y0 - extra, z).setColor(color).setUv(u0, v0).setLight(light);
        consumer.addVertex(pose, x0 + shearBottom - extra, y1 + extra, z).setColor(color).setUv(u0, v1).setLight(light);
        consumer.addVertex(pose, x1 + shearBottom + extra, y1 + extra, z).setColor(color).setUv(u1, v1).setLight(light);
        consumer.addVertex(pose, x1 + shearTop + extra, y0 - extra, z).setColor(color).setUv(u1, v0).setLight(light);
    }

    private static void vanillaRenderChar(
        VertexConsumer consumer, Matrix4fc pose, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1
    ) {
        float depthOffset = flat ? 0.0f : 0.001f;
        float fgDepth;
        if (shadowColor != 0) {
            vanillaRenderQuad(consumer, pose, italic, x + shadowOffset, y + shadowOffset, 0.0f,
                shadowColor, bold, light, left, right, up, down, u0, u1, v0, v1);
            if (bold) {
                vanillaRenderQuad(consumer, pose, italic, x + boldOffset + shadowOffset, y + shadowOffset, depthOffset,
                    shadowColor, true, light, left, right, up, down, u0, u1, v0, v1);
            }
            fgDepth = flat ? 0.0f : 0.03f;
        } else {
            fgDepth = 0.0f;
        }
        vanillaRenderQuad(consumer, pose, italic, x, y, fgDepth,
            color, bold, light, left, right, up, down, u0, u1, v0, v1);
        if (bold) {
            vanillaRenderQuad(consumer, pose, italic, x + boldOffset, y, fgDepth + depthOffset,
                color, true, light, left, right, up, down, u0, u1, v0, v1);
        }
    }

    private static void vanillaBuildEffect(
        VertexConsumer consumer, Matrix4fc pose,
        float x0, float y0, float x1, float y1, float offset, float depth,
        int color, int light, float u0, float u1, float v0, float v1
    ) {
        consumer.addVertex(pose, x0 + offset, y1 + offset, depth).setColor(color).setUv(u0, v0).setLight(light);
        consumer.addVertex(pose, x1 + offset, y1 + offset, depth).setColor(color).setUv(u0, v1).setLight(light);
        consumer.addVertex(pose, x1 + offset, y0 + offset, depth).setColor(color).setUv(u1, v1).setLight(light);
        consumer.addVertex(pose, x0 + offset, y0 + offset, depth).setColor(color).setUv(u1, v0).setLight(light);
    }

    private static void vanillaRenderEffect(
        VertexConsumer consumer, Matrix4fc pose, int light, boolean flat,
        float x0, float y0, float x1, float y1, float depth,
        int color, int shadowColor, float shadowOffset,
        float u0, float u1, float v0, float v1
    ) {
        float d = flat ? 0.0f : depth;
        if (shadowColor != 0) {
            vanillaBuildEffect(consumer, pose, x0, y0, x1, y1, shadowOffset, d, shadowColor, light, u0, u1, v0, v1);
            d += flat ? 0.0f : 0.03f;
        }
        vanillaBuildEffect(consumer, pose, x0, y0, x1, y1, 0.0f, d, color, light, u0, u1, v0, v1);
    }

    private static Matrix4f[] sample3dPoses(Random rng) {
        Matrix4f id = new Matrix4f();
        Matrix4f tr = new Matrix4f().translation(12.5f, -34.25f, 0.75f);
        Matrix4f affine = new Matrix4f()
            .translate(3.25f, -7.5f, 18.0f)
            .rotateXYZ(0.35f, -1.1f, 0.72f)
            .scale(0.025f, -0.025f, 0.025f);
        Matrix4f guiFrom2d = new Matrix4f().mul(new Matrix3x2f().translate(40.0f, 12.0f).scale(2.0f, 2.0f));
        Matrix4f randMat = new Matrix4f(
            rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, 0.0f,
            rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, 0.0f,
            rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, rng.nextFloat() * 4.0f - 2.0f, 0.0f,
            rng.nextFloat() * 100.0f - 50.0f, rng.nextFloat() * 100.0f - 50.0f, rng.nextFloat() * 100.0f - 50.0f, 1.0f);
        return new Matrix4f[] { id, tr, affine, guiFrom2d, randMat };
    }

    private static Matrix3x2f[] sample2dPoses(Random rng) {
        return new Matrix3x2f[] {
            new Matrix3x2f(),
            new Matrix3x2f().translate(15.5f, 22.25f),
            new Matrix3x2f().translate(-4.0f, 108.0f).scale(2.0f, 1.5f),
            new Matrix3x2f().translate(64.0f, 32.0f).rotate(0.45f).scale(1.25f, 0.75f),
            new Matrix3x2f(-0.0f, -0.0f, -0.0f, -0.0f, -0.0f, -0.0f),
            new Matrix3x2f(1.0f, -0.0f, -0.0f, 1.0f, -0.0f, -0.0f),
            new Matrix3x2f(Float.NaN, 0.0f, 0.0f, 1.0f, 5.0f, 6.0f),
            new Matrix3x2f(
                rng.nextFloat() * 3.0f - 1.5f, rng.nextFloat() * 3.0f - 1.5f,
                rng.nextFloat() * 3.0f - 1.5f, rng.nextFloat() * 3.0f - 1.5f,
                rng.nextFloat() * 200.0f - 100.0f, rng.nextFloat() * 200.0f - 100.0f)
        };
    }

    private static void testCharAndQuadParityAllFormats(Random rng, boolean runtimeCp, boolean directKernelOk) {
        int[] fmtIds = new int[] { FMT_PTC, FMT_PTLC, FMT_PCTL };
        Matrix4f[] poses = sample3dPoses(rng);
        for (int fmtId : fmtIds) {
            Object fmtObj = resolveFormatObj(fmtId, runtimeCp);
            for (int skew = 0; skew < 8; skew++) {
                RecordingGlyphBuffer ref = new RecordingGlyphBuffer(fmtId, fmtObj, 64, false, 0);
                RecordingGlyphBuffer fast = directKernelOk
                    ? new RecordingGlyphBuffer(fmtId, fmtObj, 64, true, skew)
                    : null;
                for (int pi = 0; pi < poses.length; pi++) {
                    Matrix4f pose = poses[pi];
                    for (int bits = 0; bits < 16; bits++) {
                        boolean italic = (bits & 1) != 0;
                        boolean bold = (bits & 2) != 0;
                        boolean hasShadow = (bits & 4) != 0;
                        boolean flat = (bits & 8) != 0;
                        float x = -12.5f + rng.nextFloat() * 120.0f;
                        float y = -8.25f + rng.nextFloat() * 80.0f;
                        int color = 0xFF000000 | rng.nextInt(0x01000000);
                        int shadowColor = hasShadow ? (0xFF000000 | rng.nextInt(0x01000000)) : 0;
                        // Exercise asymmetric boldOffset != shadowOffset and non-zero left bearing.
                        float boldOffset = ((bits & 1) != 0) ? 1.5f : 1.0f;
                        float shadowOffset = ((bits & 2) != 0) ? 0.75f : 1.0f;
                        float left = ((pi & 1) != 0) ? -0.5f : (((bits & 4) != 0) ? 1.25f : 0.0f);
                        float right = left + 5.0f + rng.nextFloat() * 3.0f;
                        float up = -1.0f + rng.nextFloat() * 2.0f;
                        float down = 7.0f + rng.nextFloat() * 2.0f;
                        float u0 = rng.nextFloat() * 0.5f;
                        float u1 = u0 + 0.03125f;
                        float v0 = rng.nextFloat() * 0.5f;
                        float v1 = v0 + 0.03125f;
                        int light = ((rng.nextInt(16) << 4) | (rng.nextInt(16) << 20));

                        ref.reset();
                        vanillaRenderChar(ref, pose, light, flat, x, y, color, shadowColor,
                            italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1);

                        if (directKernelOk) {
                            // Direct native emission kernel (runs when LWJGL MemoryUtil is available on little-endian).
                            fast.reset();
                            int passes = RenderpearlFrameAccel.emitGlyphCharDirectForTest(
                                fast.rawWriteAddr(), fmtId, pose, light, flat, x, y, color, shadowColor,
                                italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1);
                            fast.advanceDirect(passes * 4);
                            check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                "emitGlyphCharDirect byte-exact fmt=" + fmtId + " skew=" + skew
                                    + " pose=" + pi + " bits=" + bits);
                        }

                        if (runtimeCp) {
                            // Full tryRenderGlyphChar through DefaultVertexFormat + MarrowBufferBuilderAccess.
                            fast.reset();
                            boolean handled = RenderpearlFrameAccel.tryRenderGlyphChar(
                                pose, fast, light, flat, x, y, color, shadowColor,
                                italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1);
                            check(handled, "tryRenderGlyphChar handled fmt=" + fmtId + " skew=" + skew);
                            check(fast.bulkReserveCalls == 1,
                                "tryRenderGlyphChar reserves all passes in 1 bulk call, got " + fast.bulkReserveCalls);
                            check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                "tryRenderGlyphChar byte-exact fmt=" + fmtId + " skew=" + skew
                                    + " pose=" + pi + " bits=" + bits);

                            // Single-quad direct entry tryRenderGlyphQuad.
                            float z = flat ? 0.0f : 0.03f;
                            ref.reset();
                            fast.reset();
                            vanillaRenderQuad(ref, pose, italic, x, y, z, color, bold, light,
                                left, right, up, down, u0, u1, v0, v1);
                            boolean qHandled = RenderpearlFrameAccel.tryRenderGlyphQuad(
                                pose, fast, italic, x, y, z, color, bold, light,
                                left, right, up, down, u0, u1, v0, v1);
                            check(qHandled, "tryRenderGlyphQuad handled fmt=" + fmtId + " skew=" + skew);
                            check(fast.bulkReserveCalls == 1, "tryRenderGlyphQuad single bulk call");
                            check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                "tryRenderGlyphQuad byte-exact fmt=" + fmtId + " skew=" + skew
                                    + " pose=" + pi + " bits=" + bits);
                        }
                    }
                }
            }
        }
    }

    private static void testEffectParityAllFormats(Random rng, boolean runtimeCp, boolean directKernelOk) {
        int[] fmtIds = new int[] { FMT_PTC, FMT_PTLC, FMT_PCTL };
        Matrix4f[] poses = sample3dPoses(rng);
        float[] depths = new float[] { -0.01f, 0.0f, 0.01f, 0.03f };
        for (int fmtId : fmtIds) {
            Object fmtObj = resolveFormatObj(fmtId, runtimeCp);
            for (int skew = 0; skew < 8; skew++) {
                RecordingGlyphBuffer ref = new RecordingGlyphBuffer(fmtId, fmtObj, 32, false, 0);
                RecordingGlyphBuffer fast = directKernelOk
                    ? new RecordingGlyphBuffer(fmtId, fmtObj, 32, true, skew)
                    : null;
                for (int pi = 0; pi < poses.length; pi++) {
                    Matrix4f pose = poses[pi];
                    for (float depth : depths) {
                        for (int bits = 0; bits < 4; bits++) {
                            boolean hasShadow = (bits & 1) != 0;
                            boolean flat = (bits & 2) != 0;
                            float x0 = rng.nextFloat() * 40.0f - 10.0f;
                            float y0 = rng.nextFloat() * 40.0f - 10.0f;
                            float x1 = x0 + 6.0f + rng.nextFloat() * 30.0f;
                            float y1 = y0 + 1.0f + rng.nextFloat() * 9.0f;
                            int color = 0x80000000 | rng.nextInt(0x01000000);
                            int shadowColor = hasShadow ? (0xFF000000 | rng.nextInt(0x01000000)) : 0;
                            float shadowOffset = 1.0f;
                            float u0 = 0.00390625f;
                            float u1 = 0.0078125f;
                            float v0 = 0.00390625f;
                            float v1 = 0.0078125f;
                            int light = 0xF000F0;

                            ref.reset();
                            vanillaRenderEffect(ref, pose, light, flat, x0, y0, x1, y1, depth,
                                color, shadowColor, shadowOffset, u0, u1, v0, v1);

                            if (directKernelOk) {
                                fast.reset();
                                int passes = RenderpearlFrameAccel.emitGlyphEffectDirectForTest(
                                    fast.rawWriteAddr(), fmtId, pose, light, flat, x0, y0, x1, y1, depth,
                                    color, shadowColor, shadowOffset, u0, u1, v0, v1);
                                fast.advanceDirect(passes * 4);
                                check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                    "emitGlyphEffectDirect byte-exact fmt=" + fmtId + " skew=" + skew
                                        + " pose=" + pi + " bits=" + bits);
                            }

                            if (runtimeCp) {
                                fast.reset();
                                boolean handled = RenderpearlFrameAccel.tryRenderGlyphEffect(
                                    pose, fast, light, flat, x0, y0, x1, y1, depth,
                                    color, shadowColor, shadowOffset, u0, u1, v0, v1);
                                check(handled, "tryRenderGlyphEffect handled fmt=" + fmtId + " skew=" + skew);
                                check(fast.bulkReserveCalls == 1, "tryRenderGlyphEffect single bulk call");
                                check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                    "tryRenderGlyphEffect byte-exact fmt=" + fmtId + " skew=" + skew
                                        + " pose=" + pi + " bits=" + bits);

                                float off = hasShadow ? shadowOffset : 0.0f;
                                ref.reset();
                                fast.reset();
                                vanillaBuildEffect(ref, pose, x0, y0, x1, y1, off, depth, color, light, u0, u1, v0, v1);
                                boolean bHandled = RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
                                    pose, fast, x0, y0, x1, y1, off, depth, color, light, u0, u1, v0, v1);
                                check(bHandled, "tryBuildGlyphEffectQuad handled fmt=" + fmtId + " skew=" + skew);
                                check(fast.bulkReserveCalls == 1, "tryBuildGlyphEffectQuad single bulk call");
                                check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                                    "tryBuildGlyphEffectQuad byte-exact fmt=" + fmtId + " skew=" + skew
                                        + " pose=" + pi + " bits=" + bits);
                            }
                        }
                    }
                }
            }
        }
    }

    private static final class SyntheticGlyphRenderable implements TextRenderable {
        final float x, y, boldOffset, shadowOffset;
        final float left, right, up, down, u0, u1, v0, v1;
        final int color, shadowColor;
        final boolean italic, bold;
        final boolean invokeFast;
        Matrix4fc lastPoseSeen;

        SyntheticGlyphRenderable(
            float x, float y, int color, int shadowColor, boolean italic, boolean bold,
            float boldOffset, float shadowOffset,
            float left, float right, float up, float down,
            float u0, float u1, float v0, float v1, boolean invokeFast
        ) {
            this.x = x; this.y = y; this.color = color; this.shadowColor = shadowColor;
            this.italic = italic; this.bold = bold;
            this.boldOffset = boldOffset; this.shadowOffset = shadowOffset;
            this.left = left; this.right = right; this.up = up; this.down = down;
            this.u0 = u0; this.u1 = u1; this.v0 = v0; this.v1 = v1;
            this.invokeFast = invokeFast;
        }

        @Override
        public void render(Matrix4fc pose, VertexConsumer consumer, int light, boolean flat) {
            this.lastPoseSeen = pose;
            if (invokeFast && RenderpearlFrameAccel.tryRenderGlyphChar(
                pose, consumer, light, flat, x, y, color, shadowColor, italic, bold,
                boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1)) {
                return;
            }
            vanillaRenderChar(consumer, pose, light, flat, x, y, color, shadowColor,
                italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1);
        }

        @Override public RenderType renderType(Font.DisplayMode mode) { return null; }
        @Override public GpuTextureView textureView() { return null; }
        @Override public GuiPipeline guiPipeline() { return null; }
        @Override public float left() { return x + left; }
        @Override public float top() { return y + up; }
        @Override public float right() { return x + right; }
        @Override public float bottom() { return y + down; }
    }

    private static void test2dGlyphRenderStateFastPath(Random rng, boolean runtimeCp, boolean directKernelOk) {
        Matrix3x2f[] poses2d = sample2dPoses(rng);
        Object ptcObj = resolveFormatObj(FMT_PTC, runtimeCp);
        RecordingGlyphBuffer ref = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 64, false, 0);
        RecordingGlyphBuffer fast = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 64, runtimeCp, runtimeCp ? 4 : 0);
        BakedSheetGlyph realGlyph = new BakedSheetGlyph(
            null, null, null, 0.0625f, 0.09375f, 0.125f, 0.15625f, -0.25f, 5.0f, -1.0f, 7.0f);

        for (int pi = 0; pi < poses2d.length; pi++) {
            Matrix3x2f pose2d = poses2d[pi];
            Matrix4f expectedMat4 = new Matrix4f().mul(pose2d);
            for (int bits = 0; bits < 8; bits++) {
                boolean italic = (bits & 1) != 0;
                boolean bold = (bits & 2) != 0;
                boolean hasShadow = (bits & 4) != 0;
                float x = (pi == 4 || pi == 5) ? -0.0f : (rng.nextFloat() * 80.0f - 10.0f);
                float y = (pi == 4 || pi == 5) ? -0.0f : (rng.nextFloat() * 60.0f - 10.0f);
                int color = 0xFFFFFFFF;
                int shadow = hasShadow ? 0xFF3F3F3F : 0;

                // Custom TextRenderable must fall back to vanilla so pooled Glyph2dMatrix4f never escapes.
                SyntheticGlyphRenderable customRenderable = new SyntheticGlyphRenderable(
                    x, y, color, shadow, italic, bold, 1.5f, 0.75f,
                    -0.25f, 5.0f, -1.0f, 7.0f, 0.0625f, 0.09375f, 0.125f, 0.15625f, runtimeCp);
                fast.reset();
                check(!RenderpearlFrameAccel.tryBuildGlyphVertices(pose2d, customRenderable, fast),
                    "custom TextRenderable falls back in tryBuildGlyphVertices pose=" + pi + " bits=" + bits);
                check(customRenderable.lastPoseSeen == null && fast.snapshotBytes().length == 0,
                    "pooled Glyph2dMatrix4f never escaped to custom TextRenderable");

                // Direct Glyph2dMatrix4f 2D fast path across all 3 formats (when LWJGL MemoryUtil is available on LE).
                if (directKernelOk) {
                    for (int fmtId : new int[] { FMT_PTC, FMT_PTLC, FMT_PCTL }) {
                        Object fObj = resolveFormatObj(fmtId, runtimeCp);
                        RecordingGlyphBuffer ref2 = new RecordingGlyphBuffer(fmtId, fObj, 64, false, 0);
                        RecordingGlyphBuffer fast2 = new RecordingGlyphBuffer(fmtId, fObj, 64, true, (pi + bits) & 7);

                        vanillaRenderChar(ref2, expectedMat4, 15728880, true, x, y, color, shadow,
                            italic, bold, 1.5f, 0.75f, -0.25f, 5.0f, -1.0f, 7.0f, 0.0625f, 0.09375f, 0.125f, 0.15625f);
                        Matrix4fc g2d = RenderpearlFrameAccel.createGlyph2dPoseForTest(pose2d);
                        int passes = RenderpearlFrameAccel.emitGlyphCharDirectForTest(
                            fast2.rawWriteAddr(), fmtId, g2d, 15728880, true, x, y, color, shadow,
                            italic, bold, 1.5f, 0.75f, -0.25f, 5.0f, -1.0f, 7.0f, 0.0625f, 0.09375f, 0.125f, 0.15625f);
                        fast2.advanceDirect(passes * 4);
                        check(Arrays.equals(ref2.snapshotBytes(), fast2.snapshotBytes()),
                            "2D direct char byte-exact fmt=" + fmtId + " pose=" + pi + " bits=" + bits);

                        ref2.reset();
                        fast2.reset();
                        float effDepth = (bits & 1) != 0 ? -0.01f : 0.01f;
                        vanillaRenderEffect(ref2, expectedMat4, 15728880, false,
                            x, y, x + 20.0f, y + 9.0f, effDepth, color, shadow, 0.75f,
                            0.00390625f, 0.0078125f, 0.00390625f, 0.0078125f);
                        Matrix4fc g2dE = RenderpearlFrameAccel.createGlyph2dPoseForTest(pose2d);
                        int ePasses = RenderpearlFrameAccel.emitGlyphEffectDirectForTest(
                            fast2.rawWriteAddr(), fmtId, g2dE, 15728880, false,
                            x, y, x + 20.0f, y + 9.0f, effDepth, color, shadow, 0.75f,
                            0.00390625f, 0.0078125f, 0.00390625f, 0.0078125f);
                        fast2.advanceDirect(ePasses * 4);
                        check(Arrays.equals(ref2.snapshotBytes(), fast2.snapshotBytes()),
                            "2D direct effect byte-exact fmt=" + fmtId + " pose=" + pi + " bits=" + bits);

                        if (runtimeCp) {
                            fast2.reset();
                            Matrix4fc g2dFull = RenderpearlFrameAccel.createGlyph2dPoseForTest(pose2d);
                            check(RenderpearlFrameAccel.tryRenderGlyphEffect(
                                g2dFull, fast2, 15728880, false,
                                x, y, x + 20.0f, y + 9.0f, effDepth, color, shadow, 0.75f,
                                0.00390625f, 0.0078125f, 0.00390625f, 0.0078125f),
                                "2D tryRenderGlyphEffect handled");
                            check(Arrays.equals(ref2.snapshotBytes(), fast2.snapshotBytes()),
                                "2D tryRenderGlyphEffect byte-exact fmt=" + fmtId + " pose=" + pi);

                            ref2.reset();
                            fast2.reset();
                            vanillaRenderQuad(ref2, expectedMat4, italic, x, y, 0.0f, color, bold, 15728880,
                                -0.25f, 5.0f, -1.0f, 7.0f, 0.0625f, 0.09375f, 0.125f, 0.15625f);
                            Matrix4fc g2dQ = RenderpearlFrameAccel.createGlyph2dPoseForTest(pose2d);
                            check(RenderpearlFrameAccel.tryRenderGlyphQuad(
                                g2dQ, fast2, italic, x, y, 0.0f, color, bold, 15728880,
                                -0.25f, 5.0f, -1.0f, 7.0f, 0.0625f, 0.09375f, 0.125f, 0.15625f),
                                "2D tryRenderGlyphQuad handled");
                            check(Arrays.equals(ref2.snapshotBytes(), fast2.snapshotBytes()),
                                "2D tryRenderGlyphQuad byte-exact fmt=" + fmtId + " pose=" + pi);

                            ref2.reset();
                            fast2.reset();
                            vanillaBuildEffect(ref2, expectedMat4,
                                x, y, x + 20.0f, y + 9.0f, 0.75f, effDepth, color, 15728880,
                                0.00390625f, 0.0078125f, 0.00390625f, 0.0078125f);
                            Matrix4fc g2dB = RenderpearlFrameAccel.createGlyph2dPoseForTest(pose2d);
                            check(RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
                                g2dB, fast2, x, y, x + 20.0f, y + 9.0f, 0.75f, effDepth, color, 15728880,
                                0.00390625f, 0.0078125f, 0.00390625f, 0.0078125f),
                                "2D tryBuildGlyphEffectQuad handled");
                            check(Arrays.equals(ref2.snapshotBytes(), fast2.snapshotBytes()),
                                "2D tryBuildGlyphEffectQuad byte-exact fmt=" + fmtId + " pose=" + pi);
                        }
                    }
                }

                // Real BakedSheetGlyph$EffectInstance via tryBuildGlyphVertices
                // (hits lazy effectInstanceClass cache + exact bulk consumer).
                TextRenderable realEffect = realGlyph.createEffect(
                    x, y, x + 12.0f, y + 9.0f, -0.01f, color, shadow, 1.0f);
                ref.reset();
                fast.reset();
                realEffect.render(expectedMat4, ref, 15728880, true);
                check(RenderpearlFrameAccel.tryBuildGlyphVertices(pose2d, realEffect, fast),
                    "real EffectInstance via tryBuildGlyphVertices handled pose=" + pi);
                check(Arrays.equals(ref.snapshotBytes(), fast.snapshotBytes()),
                    "real EffectInstance via tryBuildGlyphVertices byte-exact pose=" + pi + " bits=" + bits);

                // Wrapped VertexConsumer must fall back to vanilla even for a real EffectInstance.
                RecordingGlyphBuffer wrapBacking = new RecordingGlyphBuffer(FMT_PTC, null, 64, false, 0);
                WrappedConsumer wrapped = new WrappedConsumer(wrapBacking);
                check(!RenderpearlFrameAccel.tryBuildGlyphVertices(pose2d, realEffect, wrapped),
                    "wrapped consumer falls back in tryBuildGlyphVertices pose=" + pi);
                check(wrapped.addVertexCalls == 0 && wrapBacking.snapshotBytes().length == 0,
                    "wrapped consumer received zero vertices from tryBuildGlyphVertices");
            }
        }

        // Verify non-finite x/y with a finite 2D pose propagates NaN into z identically to vanilla
        // (covers both translation and general affine 2D paths in emitGlyphQuad2d / emitEffectQuad2d).
        if (directKernelOk) {
            Matrix3x2f[] finite2dPoses = new Matrix3x2f[] {
                new Matrix3x2f(),
                new Matrix3x2f().translate(12.0f, -8.0f),
                new Matrix3x2f().translate(12.0f, -8.0f).scale(2.0f, 1.5f),
                new Matrix3x2f().translate(6.0f, 4.0f).rotate(0.5f).scale(1.25f, 0.75f)
            };
            float[] nonFiniteCoords = new float[] {
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
            };
            for (Matrix3x2f fp : finite2dPoses) {
                Matrix4f expMat = new Matrix4f().mul(fp);
                for (float bad : nonFiniteCoords) {
                    for (int axis = 0; axis < 2; axis++) {
                        float gx = (axis == 0) ? bad : 4.0f;
                        float gy = (axis == 1) ? bad : 6.0f;
                        for (int fmtId : new int[] { FMT_PTC, FMT_PTLC, FMT_PCTL }) {
                            Object fObj = resolveFormatObj(fmtId, runtimeCp);
                            RecordingGlyphBuffer rBuf = new RecordingGlyphBuffer(fmtId, fObj, 64, false, 0);
                            RecordingGlyphBuffer fBuf = new RecordingGlyphBuffer(fmtId, fObj, 64, true, 0);

                            vanillaRenderChar(rBuf, expMat, 15728880, true, gx, gy, 0xFFFFFFFF, 0xFF222222,
                                true, true, 1.5f, 0.75f, -0.5f, 5.0f, -1.0f, 7.0f, 0.0f, 0.1f, 0.0f, 0.1f);
                            Matrix4fc g2d = RenderpearlFrameAccel.createGlyph2dPoseForTest(fp);
                            int passes = RenderpearlFrameAccel.emitGlyphCharDirectForTest(
                                fBuf.rawWriteAddr(), fmtId, g2d, 15728880, true, gx, gy, 0xFFFFFFFF, 0xFF222222,
                                true, true, 1.5f, 0.75f, -0.5f, 5.0f, -1.0f, 7.0f, 0.0f, 0.1f, 0.0f, 0.1f);
                            fBuf.advanceDirect(passes * 4);
                            check(Arrays.equals(rBuf.snapshotBytes(), fBuf.snapshotBytes()),
                                "finite 2D pose + non-finite char x/y NaN-in-z parity fmt=" + fmtId
                                    + " bad=" + bad + " axis=" + axis);

                            rBuf.reset();
                            fBuf.reset();
                            vanillaRenderEffect(rBuf, expMat, 15728880, false,
                                gx, gy, gx + 10.0f, gy + 4.0f, 0.01f, 0xFFFFFFFF, 0xFF222222, 0.75f,
                                0.0f, 0.1f, 0.0f, 0.1f);
                            Matrix4fc g2dE = RenderpearlFrameAccel.createGlyph2dPoseForTest(fp);
                            int ePasses = RenderpearlFrameAccel.emitGlyphEffectDirectForTest(
                                fBuf.rawWriteAddr(), fmtId, g2dE, 15728880, false,
                                gx, gy, gx + 10.0f, gy + 4.0f, 0.01f, 0xFFFFFFFF, 0xFF222222, 0.75f,
                                0.0f, 0.1f, 0.0f, 0.1f);
                            fBuf.advanceDirect(ePasses * 4);
                            check(Arrays.equals(rBuf.snapshotBytes(), fBuf.snapshotBytes()),
                                "finite 2D pose + non-finite effect x/y NaN-in-z parity fmt=" + fmtId
                                    + " bad=" + bad + " axis=" + axis);
                        }
                    }
                }
            }
        }

        // Verify scratch Glyph2dMatrix4f reuse across consecutive real EffectInstance calls on same thread.
        TextRenderable eff1 = realGlyph.createEffect(1.0f, 2.0f, 10.0f, 6.0f, 0.0f, 0xFFFFFFFF, 0, 1.0f);
        TextRenderable eff2 = realGlyph.createEffect(3.0f, 4.0f, 12.0f, 8.0f, 0.0f, 0xFFFFFFFF, 0, 1.0f);
        fast.reset();
        check(RenderpearlFrameAccel.tryBuildGlyphVertices(new Matrix3x2f().translate(1.0f, 2.0f), eff1, fast),
            "first real EffectInstance handled");
        Matrix4fc firstPose = fast.lastPoseMatrix;
        fast.reset();
        check(RenderpearlFrameAccel.tryBuildGlyphVertices(new Matrix3x2f().translate(3.0f, 4.0f), eff2, fast),
            "second real EffectInstance handled");
        Matrix4fc secondPose = fast.lastPoseMatrix;
        check(firstPose != null && firstPose == secondPose,
            "tryBuildGlyphVertices reuses scratch Glyph2dMatrix4f across consecutive real renderables");
    }

    private static void testReentrantAndMultithreaded2d(boolean runtimeCp) throws Exception {
        Object ptcObj = resolveFormatObj(FMT_PTC, runtimeCp);
        BakedSheetGlyph realGlyph = new BakedSheetGlyph(
            null, null, null, 0.0625f, 0.09375f, 0.125f, 0.15625f, 0.0f, 5.0f, 0.0f, 7.0f);
        Matrix3x2f outerPose = new Matrix3x2f().translate(10.0f, 20.0f);
        Matrix3x2f innerPose = new Matrix3x2f().translate(99.0f, -44.0f).scale(2.0f, 2.0f);
        RecordingGlyphBuffer innerBuf = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 16, runtimeCp, 0);
        RecordingGlyphBuffer outerBuf = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 16, runtimeCp, 0);
        RecordingGlyphBuffer expectedOuter = new RecordingGlyphBuffer(FMT_PTC, null, 16, false, 0);
        RecordingGlyphBuffer expectedInner = new RecordingGlyphBuffer(FMT_PTC, null, 16, false, 0);

        TextRenderable innerEffect = realGlyph.createEffect(
            2.0f, 3.0f, 6.0f, 9.0f, 0.0f, 0xFF112233, 0, 1.0f);
        TextRenderable outerEffect = realGlyph.createEffect(
            5.0f, 6.0f, 15.0f, 12.0f, 0.0f, 0xFFAABBCC, 0, 1.0f);
        // Trigger a nested tryBuildGlyphVertices when outerEffect calls outerBuf.addVertex(pose, ...).
        outerBuf.onFirstAddVertex = () -> {
            if (!RenderpearlFrameAccel.tryBuildGlyphVertices(innerPose, innerEffect, innerBuf)) {
                throw new AssertionError("reentrant inner tryBuildGlyphVertices returned false");
            }
        };

        outerEffect.render(new Matrix4f().mul(outerPose), expectedOuter, 15728880, true);
        innerEffect.render(new Matrix4f().mul(innerPose), expectedInner, 15728880, true);

        check(RenderpearlFrameAccel.tryBuildGlyphVertices(outerPose, outerEffect, outerBuf),
            "reentrant tryBuildGlyphVertices succeeds on real EffectInstance");
        check(Arrays.equals(expectedInner.snapshotBytes(), innerBuf.snapshotBytes()),
            "reentrant inner effect byte-exact");
        check(Arrays.equals(expectedOuter.snapshotBytes(), outerBuf.snapshotBytes()),
            "reentrant outer effect not clobbered by inner call");

        Throwable[] workerErr = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                RecordingGlyphBuffer wBuf = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 16, runtimeCp, 0);
                RecordingGlyphBuffer wRef = new RecordingGlyphBuffer(FMT_PTC, null, 16, false, 0);
                Matrix3x2f wp = new Matrix3x2f().translate(7.0f, 11.0f).scale(3.0f, 3.0f);
                TextRenderable we = realGlyph.createEffect(
                    1.0f, 2.0f, 14.0f, 9.0f, 0.0f, 0xFF445566, 0xFF111111, 1.0f);
                we.render(new Matrix4f().mul(wp), wRef, 15728880, true);
                if (!RenderpearlFrameAccel.tryBuildGlyphVertices(wp, we, wBuf)
                    || !Arrays.equals(wRef.snapshotBytes(), wBuf.snapshotBytes())) {
                    throw new AssertionError("worker thread 2D glyph mismatch");
                }
            } catch (Throwable t) {
                workerErr[0] = t;
            }
        }, "glyph-accel-test-worker");
        worker.start();
        worker.join(10_000L);
        check(!worker.isAlive() && workerErr[0] == null,
            "off-thread tryBuildGlyphVertices passed cleanly: " + workerErr[0]);
    }

    private static void testFallbacksAndDefaultOff(boolean runtimeCp) {
        Matrix4f id = new Matrix4f();
        // 1. Wrapped VertexConsumer (non-MarrowBufferBuilderAccess) falls back cleanly.
        RecordingGlyphBuffer backing = new RecordingGlyphBuffer(FMT_PTC, null, 32, false, 0);
        WrappedConsumer wrapped = new WrappedConsumer(backing);
        check(!RenderpearlFrameAccel.tryRenderGlyphChar(
            id, wrapped, 0xF000F0, true, 0f, 0f, -1, 0, false, false, 1f, 1f,
            0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "wrapped consumer falls back in tryRenderGlyphChar");
        check(!RenderpearlFrameAccel.tryRenderGlyphQuad(
            id, wrapped, false, 0f, 0f, 0f, -1, false, 0xF000F0,
            0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "wrapped consumer falls back in tryRenderGlyphQuad");
        check(!RenderpearlFrameAccel.tryRenderGlyphEffect(
            id, wrapped, 0xF000F0, true, 0f, 0f, 10f, 1f, 0.01f, -1, 0, 1f,
            0f, 0.1f, 0f, 0.1f), "wrapped consumer falls back in tryRenderGlyphEffect");
        check(!RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
            id, wrapped, 0f, 0f, 10f, 1f, 0f, 0.01f, -1, 0xF000F0,
            0f, 0.1f, 0f, 0.1f), "wrapped consumer falls back in tryBuildGlyphEffectQuad");
        check(wrapped.addVertexCalls == 0, "fallback wrote zero vertices via fast path");

        // 2. Non-matching VertexFormat and capacity overflow fall back cleanly (full runtime CP).
        if (runtimeCp) {
            for (Object wrongFmt : new Object[] {
                DefaultVertexFormat.PARTICLE, DefaultVertexFormat.POSITION_COLOR, DefaultVertexFormat.BLOCK
            }) {
                RecordingGlyphBuffer wrongBuf = new RecordingGlyphBuffer(0, wrongFmt, 32, true, 0);
                check(!RenderpearlFrameAccel.tryRenderGlyphChar(
                    id, wrongBuf, 0xF000F0, true, 0f, 0f, -1, 0, false, false, 1f, 1f,
                    0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "wrong format falls back in tryRenderGlyphChar");
                check(!RenderpearlFrameAccel.tryRenderGlyphEffect(
                    id, wrongBuf, 0xF000F0, true, 0f, 0f, 10f, 1f, 0.01f, -1, 0, 1f,
                    0f, 0.1f, 0f, 0.1f), "wrong format falls back in tryRenderGlyphEffect");
                check(wrongBuf.bulkReserveCalls == 0 && wrongBuf.snapshotBytes().length == 0,
                    "wrong format reserved 0 vertices");
            }

            RecordingGlyphBuffer tinyBuf =
                new RecordingGlyphBuffer(FMT_PTC, DefaultVertexFormat.POSITION_TEX_COLOR, 4, true, 0);
            check(!RenderpearlFrameAccel.tryRenderGlyphChar(
                id, tinyBuf, 0xF000F0, true, 0f, 0f, -1, 0xFF222222, false, false, 1f, 1f,
                0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "capacity overflow (8 > 4) falls back cleanly");
            check(tinyBuf.snapshotBytes().length == 0, "capacity overflow wrote 0 bytes");

            // 2b. Unpatched BufferBuilder (without MarrowBufferBuilderAccess) and BufferBuilder subclass
            // must return false without throwing ClassCastException.
            BakedSheetGlyph fallbackGlyph = new BakedSheetGlyph(
                null, null, null, 0.0f, 0.1f, 0.0f, 0.1f, 0.0f, 5.0f, 0.0f, 7.0f);
            TextRenderable fallbackEffect = fallbackGlyph.createEffect(
                0f, 0f, 10f, 1f, 0.0f, -1, 0, 1.0f);
            try (ByteBufferBuilder bbb = new ByteBufferBuilder(4096)) {
                BufferBuilder unpatched = new BufferBuilder(
                    bbb, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                if (!(unpatched instanceof MarrowBufferBuilderAccess)) {
                    check(!RenderpearlFrameAccel.tryRenderGlyphChar(
                        id, unpatched, 0xF000F0, true, 0f, 0f, -1, 0, false, false, 1f, 1f,
                        0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f),
                        "unpatched BufferBuilder falls back in tryRenderGlyphChar without CCE");
                    check(!RenderpearlFrameAccel.tryRenderGlyphQuad(
                        id, unpatched, false, 0f, 0f, 0f, -1, false, 0xF000F0,
                        0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f),
                        "unpatched BufferBuilder falls back in tryRenderGlyphQuad without CCE");
                    check(!RenderpearlFrameAccel.tryRenderGlyphEffect(
                        id, unpatched, 0xF000F0, true, 0f, 0f, 10f, 1f, 0.01f, -1, 0, 1f,
                        0f, 0.1f, 0f, 0.1f),
                        "unpatched BufferBuilder falls back in tryRenderGlyphEffect without CCE");
                    check(!RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
                        id, unpatched, 0f, 0f, 10f, 1f, 0f, 0.01f, -1, 0xF000F0,
                        0f, 0.1f, 0f, 0.1f),
                        "unpatched BufferBuilder falls back in tryBuildGlyphEffectQuad without CCE");
                    check(!RenderpearlFrameAccel.tryBuildGlyphVertices(
                        new Matrix3x2f(), fallbackEffect, unpatched),
                        "unpatched BufferBuilder falls back in tryBuildGlyphVertices without CCE");
                }
                SubBufferBuilder sub = new SubBufferBuilder(
                    bbb, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                check(!RenderpearlFrameAccel.tryRenderGlyphChar(
                    id, sub, 0xF000F0, true, 0f, 0f, -1, 0, false, false, 1f, 1f,
                    0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f),
                    "BufferBuilder subclass falls back in tryRenderGlyphChar");
                check(!RenderpearlFrameAccel.tryRenderGlyphQuad(
                    id, sub, false, 0f, 0f, 0f, -1, false, 0xF000F0,
                    0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f),
                    "BufferBuilder subclass falls back in tryRenderGlyphQuad");
                check(!RenderpearlFrameAccel.tryRenderGlyphEffect(
                    id, sub, 0xF000F0, true, 0f, 0f, 10f, 1f, 0.01f, -1, 0, 1f,
                    0f, 0.1f, 0f, 0.1f),
                    "BufferBuilder subclass falls back in tryRenderGlyphEffect");
                check(!RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
                    id, sub, 0f, 0f, 10f, 1f, 0f, 0.01f, -1, 0xF000F0,
                    0f, 0.1f, 0f, 0.1f),
                    "BufferBuilder subclass falls back in tryBuildGlyphEffectQuad");
                check(!RenderpearlFrameAccel.tryBuildGlyphVertices(
                    new Matrix3x2f(), fallbackEffect, sub),
                    "BufferBuilder subclass falls back in tryBuildGlyphVertices");
                check(sub.bulkReserveCalls == 0, "BufferBuilder subclass never called marrow$reserveBulkVertices");
            }
        }

        // 3. Bare Marrow (stateDedup == false) leaves all entrypoints inactive.
        boolean prev = RenderAccelState.stateDedup;
        try {
            RenderAccelState.stateDedup = false;
            Object ptcObj = resolveFormatObj(FMT_PTC, runtimeCp);
            RecordingGlyphBuffer okBuf = new RecordingGlyphBuffer(FMT_PTC, ptcObj, 32, runtimeCp, 0);
            check(!RenderpearlFrameAccel.isFastGlyphsEnabled(), "isFastGlyphsEnabled false when stateDedup=false");
            check(!RenderpearlFrameAccel.tryRenderGlyphChar(
                id, okBuf, 0xF000F0, true, 0f, 0f, -1, 0, false, false, 1f, 1f,
                0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "bare Marrow disables tryRenderGlyphChar");
            check(!RenderpearlFrameAccel.tryRenderGlyphQuad(
                id, okBuf, false, 0f, 0f, 0f, -1, false, 0xF000F0,
                0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f), "bare Marrow disables tryRenderGlyphQuad");
            check(!RenderpearlFrameAccel.tryRenderGlyphEffect(
                id, okBuf, 0xF000F0, true, 0f, 0f, 10f, 1f, 0.01f, -1, 0, 1f,
                0f, 0.1f, 0f, 0.1f), "bare Marrow disables tryRenderGlyphEffect");
            check(!RenderpearlFrameAccel.tryBuildGlyphEffectQuad(
                id, okBuf, 0f, 0f, 10f, 1f, 0f, 0.01f, -1, 0xF000F0,
                0f, 0.1f, 0f, 0.1f), "bare Marrow disables tryBuildGlyphEffectQuad");
            check(!RenderpearlFrameAccel.tryBuildGlyphVertices(
                new Matrix3x2f(),
                new SyntheticGlyphRenderable(0f, 0f, -1, 0, false, false, 1f, 1f,
                    0f, 5f, 0f, 7f, 0f, 0.1f, 0f, 0.1f, false),
                okBuf), "bare Marrow disables tryBuildGlyphVertices");
            check(okBuf.snapshotBytes().length == 0, "bare Marrow wrote 0 bytes");
        } finally {
            RenderAccelState.stateDedup = prev;
        }
    }

    public static void main(String[] args) throws Exception {
        boolean runtimeCp = hasRuntimeCp();
        boolean lwjglMem = hasLwjglMemoryUtil();
        boolean directKernelOk = lwjglMem && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        boolean prevDedup = RenderAccelState.stateDedup;
        long prevFast = RenderAccelState.glyphQuadsFast;
        long prevBulk = RenderAccelState.glyphQuadsBulk;
        long prev2d = RenderAccelState.glyph2dFast;
        try {
            RenderAccelState.stateDedup = true;
            if (RenderAccelState.DISABLE_FAST_GLYPHS) {
                check(!RenderpearlFrameAccel.isFastGlyphsEnabled(),
                    "DISABLE_FAST_GLYPHS disables fast glyphs even when stateDedup=true");
                System.out.println("[GlyphAccelTest] PASS (ablation disabled, " + checks + " checks)");
                return;
            }
            Random rng = new Random(0x2641_6719L);
            testCharAndQuadParityAllFormats(rng, runtimeCp, directKernelOk);
            testEffectParityAllFormats(rng, runtimeCp, directKernelOk);
            test2dGlyphRenderStateFastPath(rng, runtimeCp, directKernelOk);
            testReentrantAndMultithreaded2d(runtimeCp);
            testFallbacksAndDefaultOff(runtimeCp);
            check(RenderAccelState.glyph2dFast > prev2d, "glyph2dFast counter incremented");
            if (runtimeCp) {
                check(RenderAccelState.glyphQuadsFast > prevFast, "glyphQuadsFast counter incremented");
                check(RenderAccelState.glyphQuadsBulk > prevBulk, "glyphQuadsBulk counter incremented");
            }
            String summary = RenderAccelState.statsSummary();
            check(summary.contains("glyphs(fast="), "statsSummary includes glyphs counters");
        } finally {
            RenderAccelState.stateDedup = prevDedup;
        }
        System.out.println("[GlyphAccelTest] PASS (" + checks + " checks, runtimeCp=" + runtimeCp
            + ", lwjglMem=" + lwjglMem + ", directKernelOk=" + directKernelOk + ")");
    }
}
