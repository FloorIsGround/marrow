package com.marrow.mc264;

import com.marrow.bridge.MarrowBufferBuilderAccess;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.core.Direction;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

/**
 * Deterministic byte-for-byte parity tests for fast {@code QuadParticleRenderState} vertex
 * emission and fast {@code CloudRenderer.buildMesh} traversal in {@link RenderpearlFrameAccel}.
 *
 * <p>Safe to execute under the slim 18-JAR CI compile classpath (no {@code slf4j}/{@code jtracy}
 * class initialization required).
 */
public final class ParticleCloudAccelTest {
    private static int checks;

    private enum FakeRelativeCameraPos {
        ABOVE_CLOUDS,
        INSIDE_CLOUDS,
        BELOW_CLOUDS
    }

    private enum UnknownRelativeCameraPos {
        SOMETHING_ELSE
    }

    private ParticleCloudAccelTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    /**
     * Exact reference model of vanilla {@code BufferBuilder} for {@link DefaultVertexFormat#PARTICLE}
     * (28 bytes/vertex: Position 12B, UV0 8B, Color 4B ABGR, UV2 4B packed int), implementing
     * {@link MarrowBufferBuilderAccess} so bulk native emission can be compared byte-for-byte
     * against vanilla {@link VertexConsumer} calls.
     */
    private static final class RecordingParticleBuffer implements VertexConsumer, MarrowBufferBuilderAccess {
        private final ByteBuffer backing;
        private final long baseAddr;
        private final int maxVertices;
        private final Object format;
        private final boolean allowBulk;
        private int vertices;
        private int writeOffset;
        private boolean building = true;

        RecordingParticleBuffer(int maxVertices, Object format, boolean allowBulk) {
            this.maxVertices = maxVertices;
            this.format = format;
            this.allowBulk = allowBulk;
            this.backing = allowBulk
                ? ByteBuffer.allocateDirect(Math.max(28, maxVertices * 28)).order(ByteOrder.nativeOrder())
                : ByteBuffer.allocate(Math.max(28, maxVertices * 28)).order(ByteOrder.nativeOrder());
            this.baseAddr = allowBulk ? MemoryUtil.memAddress(this.backing) : 0L;
        }

        void reset() {
            vertices = 0;
            writeOffset = 0;
            building = true;
            if (allowBulk) {
                MemoryUtil.memSet(baseAddr, 0, backing.capacity());
            } else {
                java.util.Arrays.fill(backing.array(), (byte) 0);
            }
        }

        byte[] snapshotBytes() {
            byte[] out = new byte[writeOffset];
            backing.slice(0, writeOffset).get(out);
            return out;
        }

        @Override
        public long marrow$reserveBulkVertices(Object expectedFormat, int expectedVertexSize, int vertexCount) {
            if (!allowBulk || !building || vertexCount <= 0 || expectedVertexSize != 28
                || format != expectedFormat || vertices + vertexCount > maxVertices) {
                return 0L;
            }
            long ptr = baseAddr + writeOffset;
            vertices += vertexCount;
            writeOffset += vertexCount * 28;
            return ptr;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            backing.putFloat(writeOffset, x);
            backing.putFloat(writeOffset + 4, y);
            backing.putFloat(writeOffset + 8, z);
            vertices++;
            writeOffset += 28;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            int p = writeOffset - 28;
            backing.putFloat(p + 12, u);
            backing.putFloat(p + 16, v);
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            int p = writeOffset - 28;
            int abgr = (argb & 0xFF00FF00) | ((argb & 0x00FF0000) >>> 16) | ((argb & 0xFF) << 16);
            backing.putInt(p + 20, abgr);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return setColor(((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF));
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            int p = writeOffset - 28;
            backing.putInt(p + 24, packedLight);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return setLight((u & 0xFFFF) | ((v & 0xFFFF) << 16));
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    /** Exact vanilla reference of {@code QuadParticleRenderState.renderRotatedQuad} + {@code renderVertex}. */
    private static void vanillaRenderRotatedQuad(
        VertexConsumer vc,
        float px, float py, float pz,
        float qx, float qy, float qz, float qw,
        float scale,
        float u0, float u1, float v0, float v1,
        int color, int light
    ) {
        Quaternionf q = new Quaternionf(qx, qy, qz, qw);
        vanillaRenderVertex(vc, q, px, py, pz, 1.0f, -1.0f, scale, u1, v1, color, light);
        vanillaRenderVertex(vc, q, px, py, pz, 1.0f, 1.0f, scale, u1, v0, color, light);
        vanillaRenderVertex(vc, q, px, py, pz, -1.0f, 1.0f, scale, u0, v0, color, light);
        vanillaRenderVertex(vc, q, px, py, pz, -1.0f, -1.0f, scale, u0, v1, color, light);
    }

    private static void vanillaRenderVertex(
        VertexConsumer vc, Quaternionf q,
        float px, float py, float pz,
        float cx, float cy, float scale,
        float u, float v, int color, int light
    ) {
        Vector3f vec = new Vector3f(cx, cy, 0.0f).rotate(q).mul(scale).add(px, py, pz);
        vc.addVertex(vec.x(), vec.y(), vec.z()).setUv(u, v).setColor(color).setLight(light);
    }

    private static void compareParticleBytes(byte[] expected, byte[] actual, int count, String label) {
        check(expected.length == actual.length, label + ": length " + expected.length + " vs " + actual.length);
        check(expected.length == count * 112, label + ": byte count");
        ByteBuffer eb = ByteBuffer.wrap(expected).order(ByteOrder.nativeOrder());
        ByteBuffer ab = ByteBuffer.wrap(actual).order(ByteOrder.nativeOrder());
        int verts = count * 4;
        for (int v = 0; v < verts; v++) {
            int off = v * 28;
            for (int f = 0; f < 5; f++) {
                float ef = eb.getFloat(off + f * 4);
                float af = ab.getFloat(off + f * 4);
                if (Float.isNaN(ef)) {
                    check(Float.isNaN(af), label + " v=" + v + " f=" + f + " expected NaN, got " + af);
                } else {
                    // Exact 0 ULP numeric parity (treating -0.0f == +0.0f as equal).
                    if (ef == 0.0f) {
                        check(af == 0.0f, label + " v=" + v + " f=" + f + " expected 0, got " + af);
                    } else {
                        int ebBits = Float.floatToRawIntBits(ef);
                        int abBits = Float.floatToRawIntBits(af);
                        check(ebBits == abBits,
                            label + " v=" + v + " f=" + f + " bit mismatch: " + ef + " (" + ebBits
                                + ") vs " + af + " (" + abBits + ")");
                    }
                }
            }
            int ec = eb.getInt(off + 20);
            int ac = ab.getInt(off + 20);
            check(ec == ac, label + " v=" + v + " color mismatch");
            int el = eb.getInt(off + 24);
            int al = ab.getInt(off + 24);
            check(el == al, label + " v=" + v + " light mismatch");
        }
    }

    private static final class SubclassQuadParticleState extends QuadParticleRenderState {}

    private static boolean hasRuntimeCp() {
        try {
            Class.forName("com.mojang.logging.LogUtils", false, ParticleCloudAccelTest.class.getClassLoader());
            Class.forName("org.apache.commons.lang3.StringUtils", false, ParticleCloudAccelTest.class.getClassLoader());
            if (MemoryUtil.memAddress(ByteBuffer.allocateDirect(8)) == 0L) {
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final class PlainParticleConsumer implements VertexConsumer {
        private final RecordingParticleBuffer delegate;

        PlainParticleConsumer(RecordingParticleBuffer delegate) {
            this.delegate = delegate;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) { return delegate.addVertex(x, y, z); }
        @Override public VertexConsumer setUv(float u, float v) { return delegate.setUv(u, v); }
        @Override public VertexConsumer setColor(int argb) { return delegate.setColor(argb); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return delegate.setColor(r, g, b, a); }
        @Override public VertexConsumer setLight(int packedLight) { return delegate.setLight(packedLight); }
        @Override public VertexConsumer setUv1(int u, int v) { return delegate.setUv1(u, v); }
        @Override public VertexConsumer setUv2(int u, int v) { return delegate.setUv2(u, v); }
        @Override public VertexConsumer setUv3(float u, float v) { return delegate.setUv3(u, v); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return delegate.setNormal(x, y, z); }
        @Override public VertexConsumer setLineWidth(float width) { return delegate.setLineWidth(width); }
    }

    private static void testParticlesParity(boolean runtimeCp) {
        boolean prevDedup = RenderAccelState.stateDedup;
        try {
            // 1. Default-off on bare Marrow (stateDedup == false).
            RenderAccelState.stateDedup = false;
            check(!RenderpearlFrameAccel.isFastParticlesEnabled(), "fast_particles disabled when stateDedup=false");

            Object particleFormat = runtimeCp ? DefaultVertexFormat.PARTICLE : null;
            QuadParticleRenderState state = new QuadParticleRenderState();
            RecordingParticleBuffer bulkBuf = new RecordingParticleBuffer(12000 * 4, particleFormat, runtimeCp);
            RecordingParticleBuffer vcBacking = new RecordingParticleBuffer(12000 * 4, null, false);
            VertexConsumer vcBuf = new PlainParticleConsumer(vcBacking);
            RecordingParticleBuffer refBuf = new RecordingParticleBuffer(12000 * 4, null, false);

            float[] singleF = new float[12];
            int[] singleI = new int[2];
            check(!RenderpearlFrameAccel.buildQuadParticleLayer(state, vcBuf, singleF, singleI, 1),
                "buildQuadParticleLayer returns false when stateDedup=false");
            check(!RenderpearlFrameAccel.tryRenderRotatedQuad(
                vcBuf, 1, 2, 3, 0, 0, 0, 1, 0.5f, 0, 1, 0, 1, 0xFFFFFFFF, 0x00F000F0),
                "tryRenderRotatedQuad returns false when stateDedup=false");

            // 2. Enable stateDedup and test 2,048 mixed particles:
            //    - uniform camera billboard runs (tests consecutive quaternion cache hit)
            //    - unique random unit & non-unit quaternions (tests cache miss)
            //    - axis-aligned, negative scale, zero scale, large coords, degenerate (0,0,0,0)
            RenderAccelState.stateDedup = true;
            if (RenderAccelState.DISABLE_FAST_PARTICLES) {
                return;
            }
            check(RenderpearlFrameAccel.isFastParticlesEnabled(), "fast_particles enabled when stateDedup=true");

            // Subclass guard: subclasses overriding renderRotatedQuad must fall back to vanilla dispatch.
            SubclassQuadParticleState sub = new SubclassQuadParticleState();
            check(!RenderpearlFrameAccel.buildQuadParticleLayer(sub, vcBuf, singleF, singleI, 1),
                "buildQuadParticleLayer falls back for QuadParticleRenderState subclasses");

            // Empty count returns true without touching buffer.
            check(RenderpearlFrameAccel.buildQuadParticleLayer(state, vcBuf, singleF, singleI, 0),
                "buildQuadParticleLayer handles count=0");
            check(vcBacking.vertices == 0, "count=0 writes 0 vertices");

            Random rng = new Random(0x5EED_2641L);
            int count = 2048;
            float[] floats = new float[count * 12];
            int[] ints = new int[count * 2];
            Quaternionf camQ = new Quaternionf().rotationYXZ(0.73f, -0.41f, 0.0f);

            for (int i = 0; i < count; i++) {
                int fi = i * 12;
                int ii = i * 2;
                float px = (rng.nextFloat() - 0.5f) * 256.0f;
                float py = (rng.nextFloat() - 0.5f) * 128.0f;
                float pz = (rng.nextFloat() - 0.5f) * 256.0f;
                float qx, qy, qz, qw;
                if (i < 600) {
                    qx = camQ.x; qy = camQ.y; qz = camQ.z; qw = camQ.w;
                } else if (i == 600) {
                    qx = 0.0f; qy = 0.0f; qz = 0.0f; qw = 1.0f;
                } else if (i == 601) {
                    qx = -0.0f; qy = 0.0f; qz = -0.0f; qw = -1.0f;
                } else if (i == 602) {
                    qx = 1.7f; qy = -2.3f; qz = 0.5f; qw = 3.1f;
                } else if (i == 603) {
                    qx = 0.0f; qy = 0.0f; qz = 0.0f; qw = 0.0f;
                } else if (i < 1200) {
                    Quaternionf rq = new Quaternionf().rotationYXZ(
                        rng.nextFloat() * 6.283185f,
                        (rng.nextFloat() - 0.5f) * 3.14159f,
                        rng.nextFloat() * 6.283185f);
                    qx = rq.x; qy = rq.y; qz = rq.z; qw = rq.w;
                } else {
                    qx = (rng.nextFloat() - 0.5f) * 4.0f;
                    qy = (rng.nextFloat() - 0.5f) * 4.0f;
                    qz = (rng.nextFloat() - 0.5f) * 4.0f;
                    qw = (rng.nextFloat() - 0.5f) * 4.0f;
                }
                float scale = (i == 604) ? 0.0f : (i == 605) ? -0.35f : (0.05f + rng.nextFloat() * 1.5f);
                float u0 = rng.nextFloat();
                float u1 = u0 + rng.nextFloat() * 0.25f;
                float v0 = rng.nextFloat();
                float v1 = v0 + rng.nextFloat() * 0.25f;
                int color = rng.nextInt();
                int light = (rng.nextInt(16) << 4) | (rng.nextInt(16) << 20);

                floats[fi] = px; floats[fi + 1] = py; floats[fi + 2] = pz;
                floats[fi + 3] = qx; floats[fi + 4] = qy; floats[fi + 5] = qz; floats[fi + 6] = qw;
                floats[fi + 7] = scale;
                floats[fi + 8] = u0; floats[fi + 9] = u1; floats[fi + 10] = v0; floats[fi + 11] = v1;
                ints[ii] = color; ints[ii + 1] = light;

                vanillaRenderRotatedQuad(refBuf, px, py, pz, qx, qy, qz, qw, scale, u0, u1, v0, v1, color, light);
            }
            byte[] expected = refBuf.snapshotBytes();

            // 2a. Direct native memory emission (when LWJGL natives + runtime CP are available).
            if (runtimeCp) {
                bulkBuf.reset();
                long rawPtr = bulkBuf.baseAddr;
                RenderpearlFrameAccel.emitParticlesDirect(rawPtr, floats, ints, count);
                bulkBuf.vertices = count * 4;
                bulkBuf.writeOffset = count * 112;
                compareParticleBytes(expected, bulkBuf.snapshotBytes(), count, "emitParticlesDirect");

                // 2b. Full buildQuadParticleLayer via MarrowBufferBuilderAccess.
                long prevBulk = RenderAccelState.particleQuadsBulk;
                bulkBuf.reset();
                check(RenderpearlFrameAccel.buildQuadParticleLayer(state, bulkBuf, floats, ints, count),
                    "buildQuadParticleLayer bulk path returned true");
                check(RenderAccelState.particleQuadsBulk == prevBulk + count, "particleQuadsBulk counter incremented");
                compareParticleBytes(expected, bulkBuf.snapshotBytes(), count, "buildLayer bulk");
            }

            // 2c. Non-bulk VertexConsumer path.
            vcBacking.reset();
            check(RenderpearlFrameAccel.buildQuadParticleLayer(state, vcBuf, floats, ints, count),
                "buildQuadParticleLayer consumer path returned true");
            compareParticleBytes(expected, vcBacking.snapshotBytes(), count, "buildLayer consumer");

            // 2d. Per-quad tryRenderRotatedQuad on first 256 quads.
            vcBacking.reset();
            refBuf.reset();
            if (runtimeCp) {
                bulkBuf.reset();
            }
            for (int i = 0; i < 256; i++) {
                int fi = i * 12;
                int ii = i * 2;
                vanillaRenderRotatedQuad(refBuf,
                    floats[fi], floats[fi + 1], floats[fi + 2],
                    floats[fi + 3], floats[fi + 4], floats[fi + 5], floats[fi + 6],
                    floats[fi + 7], floats[fi + 8], floats[fi + 9], floats[fi + 10], floats[fi + 11],
                    ints[ii], ints[ii + 1]);
                check(RenderpearlFrameAccel.tryRenderRotatedQuad(vcBuf,
                    floats[fi], floats[fi + 1], floats[fi + 2],
                    floats[fi + 3], floats[fi + 4], floats[fi + 5], floats[fi + 6],
                    floats[fi + 7], floats[fi + 8], floats[fi + 9], floats[fi + 10], floats[fi + 11],
                    ints[ii], ints[ii + 1]), "tryRenderRotatedQuad consumer");
                if (runtimeCp) {
                    check(RenderpearlFrameAccel.tryRenderRotatedQuad(bulkBuf,
                        floats[fi], floats[fi + 1], floats[fi + 2],
                        floats[fi + 3], floats[fi + 4], floats[fi + 5], floats[fi + 6],
                        floats[fi + 7], floats[fi + 8], floats[fi + 9], floats[fi + 10], floats[fi + 11],
                        ints[ii], ints[ii + 1]), "tryRenderRotatedQuad bulk");
                }
            }
            byte[] exp256 = refBuf.snapshotBytes();
            compareParticleBytes(exp256, vcBacking.snapshotBytes(), 256, "tryRenderRotatedQuad consumer");
            if (runtimeCp) {
                compareParticleBytes(exp256, bulkBuf.snapshotBytes(), 256, "tryRenderRotatedQuad bulk");
            }

            // 2e. Appending into a buffer that already holds prior vertices.
            if (runtimeCp) {
                bulkBuf.reset();
                refBuf.reset();
                vanillaRenderRotatedQuad(bulkBuf, 1, 2, 3, 0, 0, 0, 1, 0.25f, 0, 1, 0, 1, 0xFF112233, 0x00F00080);
                vanillaRenderRotatedQuad(refBuf, 1, 2, 3, 0, 0, 0, 1, 0.25f, 0, 1, 0, 1, 0xFF112233, 0x00F00080);
                for (int i = 0; i < 16; i++) {
                    int fi = i * 12;
                    int ii = i * 2;
                    vanillaRenderRotatedQuad(refBuf,
                        floats[fi], floats[fi + 1], floats[fi + 2],
                        floats[fi + 3], floats[fi + 4], floats[fi + 5], floats[fi + 6],
                        floats[fi + 7], floats[fi + 8], floats[fi + 9], floats[fi + 10], floats[fi + 11],
                        ints[ii], ints[ii + 1]);
                }
                check(RenderpearlFrameAccel.buildQuadParticleLayer(state, bulkBuf, floats, ints, 16),
                    "append into non-empty buffer");
                compareParticleBytes(refBuf.snapshotBytes(), bulkBuf.snapshotBytes(), 17, "append non-empty");
            }
        } finally {
            RenderAccelState.stateDedup = prevDedup;
        }
    }

    /** Exact vanilla reference of {@code CloudRenderer.buildMesh} and all its helpers. */
    private static void vanillaBuildCloudMesh(
        CloudRenderer.TextureData texture,
        FakeRelativeCameraPos relPos,
        ByteBuffer buf,
        int originX,
        int originZ,
        boolean fancy,
        int radius
    ) {
        if (texture == null) {
            return;
        }
        long[] cells = texture.cells();
        int width = texture.width();
        int height = texture.height();
        for (int d = 0; d <= 2 * radius; d++) {
            for (int dx = -d; dx <= d; dx++) {
                int dz = d - Math.abs(dx);
                if (dz >= 0 && dz <= radius && dx * dx + dz * dz <= radius * radius) {
                    if (dz != 0) {
                        vanillaTryBuildCell(relPos, buf, originX, originZ, fancy, dx, width, -dz, height, cells);
                    }
                    vanillaTryBuildCell(relPos, buf, originX, originZ, fancy, dx, width, dz, height, cells);
                }
            }
        }
    }

    private static void vanillaTryBuildCell(
        FakeRelativeCameraPos relPos, ByteBuffer buf,
        int originX, int originZ, boolean fancy,
        int dx, int width, int dz, int height, long[] cells
    ) {
        int u = Math.floorMod(originX + dx, width);
        int v = Math.floorMod(originZ + dz, height);
        long cell = cells[u + v * width];
        if (cell == 0L) {
            return;
        }
        if (fancy) {
            if (relPos != FakeRelativeCameraPos.BELOW_CLOUDS) {
                vanillaEncodeFace(buf, dx, dz, 1, 0); // UP
            }
            if (relPos != FakeRelativeCameraPos.ABOVE_CLOUDS) {
                vanillaEncodeFace(buf, dx, dz, 0, 0); // DOWN
            }
            if (((cell >> 3) & 1L) != 0L && dz > 0) {
                vanillaEncodeFace(buf, dx, dz, 2, 0); // NORTH
            }
            if (((cell >> 1) & 1L) != 0L && dz < 0) {
                vanillaEncodeFace(buf, dx, dz, 3, 0); // SOUTH
            }
            if ((cell & 1L) != 0L && dx > 0) {
                vanillaEncodeFace(buf, dx, dz, 4, 0); // WEST
            }
            if (((cell >> 2) & 1L) != 0L && dx < 0) {
                vanillaEncodeFace(buf, dx, dz, 5, 0); // EAST
            }
            if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) {
                for (int dir3d = 0; dir3d < 6; dir3d++) {
                    vanillaEncodeFace(buf, dx, dz, dir3d, 16);
                }
            }
        } else {
            vanillaEncodeFace(buf, dx, dz, 0, 32); // DOWN | FLAG_USE_TOP_COLOR
        }
    }

    private static void vanillaEncodeFace(ByteBuffer buf, int dx, int dz, int dir3d, int flags) {
        int packed = dir3d | flags | ((dx & 1) << 7) | ((dz & 1) << 6);
        buf.put((byte) (dx >> 1)).put((byte) (dz >> 1)).put((byte) packed);
    }

    private static CloudRenderer.TextureData makeCloudTexture(int width, int height, long seed, double fillProb) {
        Random rng = new Random(seed);
        boolean[] solid = new boolean[width * height];
        for (int i = 0; i < solid.length; i++) {
            solid[i] = rng.nextDouble() < fillProb;
        }
        long[] cells = new long[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int idx = x + y * width;
                if (!solid[idx]) {
                    cells[idx] = 0L;
                    continue;
                }
                boolean n = !solid[x + Math.floorMod(y - 1, height) * width];
                boolean e = !solid[Math.floorMod(x + 1, width) + y * width];
                boolean s = !solid[x + Math.floorMod(y + 1, height) * width];
                boolean w = !solid[Math.floorMod(x - 1, width) + y * width];
                int color = 0xFFFFFFFF;
                cells[idx] = (((long) color) << 4)
                    | (n ? 8L : 0L) | (e ? 4L : 0L) | (s ? 2L : 0L) | (w ? 1L : 0L);
            }
        }
        return new CloudRenderer.TextureData(cells, width, height);
    }

    private static int cloudBufSize(int radius) {
        int cells = ((radius + 1) * 2) * ((radius + 1) * 2) / 2;
        return (cells * 4 + 54) * 3;
    }

    private static void verifyCloudCase(
        CloudRenderer.TextureData tex,
        FakeRelativeCameraPos relPos,
        int originX,
        int originZ,
        boolean fancy,
        int radius,
        boolean direct,
        int initialPos
    ) {
        int cap = Math.max(64, cloudBufSize(Math.max(0, radius)) + initialPos + 32);
        ByteBuffer ref = direct ? ByteBuffer.allocateDirect(cap) : ByteBuffer.allocate(cap);
        ByteBuffer got = direct ? ByteBuffer.allocateDirect(cap) : ByteBuffer.allocate(cap);
        for (int i = 0; i < initialPos; i++) {
            byte b = (byte) (0xA5 ^ i);
            ref.put(b);
            got.put(b);
        }
        vanillaBuildCloudMesh(tex, relPos, ref, originX, originZ, fancy, radius);
        boolean ok = RenderpearlFrameAccel.tryBuildCloudMesh(tex, relPos, got, originX, originZ, fancy, radius);
        check(ok, "tryBuildCloudMesh returned true r=" + radius + " rel=" + relPos + " fancy=" + fancy);
        check(ref.position() == got.position(),
            "cloud bytes mismatch r=" + radius + " rel=" + relPos + " fancy=" + fancy
                + " exp=" + ref.position() + " got=" + got.position());
        int total = ref.position();
        for (int i = 0; i < total; i++) {
            byte eb = ref.get(i);
            byte gb = got.get(i);
            if (eb != gb) {
                throw new AssertionError("Cloud byte mismatch at idx=" + i + " (r=" + radius
                    + ", rel=" + relPos + ", fancy=" + fancy + ", direct=" + direct
                    + "): exp=" + (eb & 0xFF) + " got=" + (gb & 0xFF));
            }
        }
    }

    private static void testCloudsParity(boolean runtimeCp) {
        // Verify Direction.values() matches our hardcoded 0..5 order when full runtime CP is present.
        if (runtimeCp) {
            Direction[] dirs = Direction.values();
            check(dirs.length == 6, "Direction.values().length == 6");
            for (int i = 0; i < 6; i++) {
                check(dirs[i].get3DDataValue() == i, "Direction.values()[" + i + "].get3DDataValue() == " + i);
            }
        }

        boolean prevDedup = RenderAccelState.stateDedup;
        try {
            CloudRenderer.TextureData tex256 = makeCloudTexture(256, 256, 0xC10D_256L, 0.35);
            CloudRenderer.TextureData texOdd = makeCloudTexture(19, 23, 0xC10D_0DD1L, 0.55);
            CloudRenderer.TextureData texEmpty = makeCloudTexture(32, 32, 1L, 0.0);
            CloudRenderer.TextureData texFull = makeCloudTexture(16, 16, 2L, 1.0);

            // 1. Default-off when stateDedup=false.
            RenderAccelState.stateDedup = false;
            ByteBuffer probe = ByteBuffer.allocateDirect(1024);
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                tex256, FakeRelativeCameraPos.BELOW_CLOUDS, probe, 0, 0, true, 4),
                "tryBuildCloudMesh returns false when stateDedup=false");

            // 2. Active parity across radii, camera positions, modes, origins, textures, direct & heap.
            RenderAccelState.stateDedup = true;
            if (RenderAccelState.DISABLE_FAST_CLOUDS) {
                return;
            }

            // Null texture returns true (no-op).
            check(RenderpearlFrameAccel.tryBuildCloudMesh(
                null, FakeRelativeCameraPos.BELOW_CLOUDS, probe, 0, 0, true, 16),
                "null texture returns true");
            check(probe.position() == 0, "null texture writes 0 bytes");

            // Unknown enum falls back cleanly.
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                tex256, UnknownRelativeCameraPos.SOMETHING_ELSE, probe, 0, 0, true, 4),
                "unknown RelativeCameraPos returns false");

            // Read-only and undersized buffers fall back cleanly.
            ByteBuffer ro = ByteBuffer.allocateDirect(1024).asReadOnlyBuffer();
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                tex256, FakeRelativeCameraPos.BELOW_CLOUDS, ro, 0, 0, true, 4),
                "read-only buffer returns false");
            ByteBuffer tiny = ByteBuffer.allocateDirect(3);
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                texFull, FakeRelativeCameraPos.INSIDE_CLOUDS, tiny, 0, 0, true, 4),
                "undersized buffer returns false");

            // Negative radius and integer coordinate boundary overflow fall back cleanly to vanilla.
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                tex256, FakeRelativeCameraPos.BELOW_CLOUDS, probe, 0, 0, true, -1),
                "negative radius returns false");
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                tex256, FakeRelativeCameraPos.BELOW_CLOUDS, probe, 0, 0, true, Integer.MIN_VALUE),
                "Integer.MIN_VALUE radius returns false");
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                texOdd, FakeRelativeCameraPos.BELOW_CLOUDS, probe, Integer.MAX_VALUE - 2, 0, true, 16),
                "originX + radius overflow returns false");
            check(!RenderpearlFrameAccel.tryBuildCloudMesh(
                texOdd, FakeRelativeCameraPos.BELOW_CLOUDS, probe, 0, Integer.MIN_VALUE + 2, true, 16),
                "originZ - radius underflow returns false");

            int[] radii = { 0, 1, 2, 3, 16, 43, 86 };
            for (int r : radii) {
                for (FakeRelativeCameraPos rel : FakeRelativeCameraPos.values()) {
                    verifyCloudCase(tex256, rel, 17, -41, true, r, true, 0);
                    verifyCloudCase(tex256, rel, -300, 519, false, r, true, 9);
                }
            }
            // High cloud distance RD=128 (radius=171) + non-power-of-2 + empty + full + heap buffers.
            verifyCloudCase(tex256, FakeRelativeCameraPos.BELOW_CLOUDS, -1023, 777, true, 171, true, 0);
            verifyCloudCase(tex256, FakeRelativeCameraPos.ABOVE_CLOUDS, 128, 255, false, 171, true, 0);
            verifyCloudCase(texOdd, FakeRelativeCameraPos.INSIDE_CLOUDS, -53, 97, true, 24, false, 6);
            verifyCloudCase(texOdd, FakeRelativeCameraPos.BELOW_CLOUDS, 5, -9, true, 24, true, 3);
            verifyCloudCase(texEmpty, FakeRelativeCameraPos.INSIDE_CLOUDS, 0, 0, true, 16, true, 0);
            verifyCloudCase(texFull, FakeRelativeCameraPos.INSIDE_CLOUDS, 3, -7, true, 8, false, 0);

            // Cleanup hook resets caches cleanly and subsequent rebuild still matches.
            RenderpearlFrameAccel.onCloudRendererClose();
            verifyCloudCase(tex256, FakeRelativeCameraPos.BELOW_CLOUDS, 42, -13, true, 16, true, 0);
        } finally {
            RenderpearlFrameAccel.onCloudRendererClose();
            RenderAccelState.stateDedup = prevDedup;
        }
    }

    public static void main(String[] args) {
        boolean runtimeCp = hasRuntimeCp();
        testParticlesParity(runtimeCp);
        testCloudsParity(runtimeCp);
        System.out.println("[ParticleCloudAccelTest] PASS (" + checks + " checks, runtimeCp=" + runtimeCp + ")");
    }
}
