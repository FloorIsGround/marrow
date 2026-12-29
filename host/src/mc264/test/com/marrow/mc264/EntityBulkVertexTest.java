package com.marrow.mc264;

import com.marrow.bridge.MarrowBufferBuilderAccess;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

/**
 * Deterministic byte-for-byte parity tests for bulk {@code DefaultVertexFormat.ENTITY} vertex
 * emission in {@link EntityCullBridge} ({@code compilePart}, {@code compileCube}, and
 * {@code putBakedQuad}).
 *
 * <p>Runs cleanly on both the slim 18-JAR CI compile classpath and the full 66-JAR Minecraft
 * {@code 26.4.1} runtime classpath (including {@code -Dorg.lwjgl.system.memoryBackend=ffm}
 * {@code -Dorg.lwjgl.util.Debug=true} and {@code -javaagent:marrow-agent-core.jar}).
 */
public final class EntityBulkVertexTest {
    private static final int STRIDE = EntityCullBridge.ENTITY_VERTEX_SIZE;
    private static int checks;

    private EntityBulkVertexTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static byte vanillaNormalIntValue(float f) {
        return (byte) ((int) (Math.clamp(f, -1.0f, 1.0f) * 127.0f) & 0xFF);
    }

    /**
     * Exact reference model of vanilla {@code BufferBuilder} for {@link DefaultVertexFormat#ENTITY}
     * (36 bytes/vertex: Position 12B, Color 4B ABGR, UV0 8B, UV1 4B, UV2 4B, Normal 3B + 1B pad),
     * supporting deliberate byte-misaligned base pointers for FFM unaligned-store verification.
     */
    private static final class RecordingEntityBuffer implements VertexConsumer, MarrowBufferBuilderAccess {
        private final ByteBuffer backing;
        private final long baseAddr;
        private final int baseOffset;
        private final int maxVertices;
        private final Object format;
        private final boolean allowBulk;
        private int vertices;
        private int writeOffset;
        private int reserveCalls;
        private int lastReservedCount;
        private boolean building = true;

        RecordingEntityBuffer(int maxVertices, Object format, boolean allowBulk, int alignOffset) {
            this.maxVertices = maxVertices;
            this.format = format;
            this.allowBulk = allowBulk;
            this.baseOffset = alignOffset;
            int cap = alignOffset + Math.max(STRIDE, maxVertices * STRIDE) + 16;
            this.backing = allowBulk
                ? ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder())
                : ByteBuffer.allocate(cap).order(ByteOrder.nativeOrder());
            this.baseAddr = allowBulk ? MemoryUtil.memAddress(this.backing) + alignOffset : 0L;
        }

        void reset() {
            vertices = 0;
            writeOffset = 0;
            reserveCalls = 0;
            lastReservedCount = 0;
            building = true;
            if (allowBulk) {
                MemoryUtil.memSet(MemoryUtil.memAddress(backing), 0, backing.capacity());
            } else {
                Arrays.fill(backing.array(), (byte) 0);
            }
        }

        byte[] snapshotBytes() {
            byte[] out = new byte[writeOffset];
            backing.slice(baseOffset, writeOffset).get(out);
            return out;
        }

        @Override
        public long marrow$reserveBulkVertices(Object expectedFormat, int expectedVertexSize, int vertexCount) {
            reserveCalls++;
            lastReservedCount = vertexCount;
            if (!allowBulk || !building || vertexCount <= 0 || expectedVertexSize != STRIDE
                || format != expectedFormat || vertices + vertexCount > maxVertices) {
                return 0L;
            }
            long ptr = baseAddr + writeOffset;
            vertices += vertexCount;
            writeOffset += vertexCount * STRIDE;
            return ptr;
        }

        @Override
        public void addVertex(
            float x, float y, float z,
            int color,
            float u, float v,
            int overlayCoords, int lightCoords,
            float nx, float ny, float nz
        ) {
            int p = baseOffset + writeOffset;
            backing.putFloat(p, x);
            backing.putFloat(p + 4, y);
            backing.putFloat(p + 8, z);
            int abgr = (color & 0xFF00FF00) | ((color & 0x00FF0000) >>> 16) | ((color & 0xFF) << 16);
            backing.putInt(p + 12, abgr);
            backing.putFloat(p + 16, u);
            backing.putFloat(p + 20, v);
            backing.putInt(p + 24, overlayCoords);
            backing.putInt(p + 28, lightCoords);
            backing.put(p + 32, vanillaNormalIntValue(nx));
            backing.put(p + 33, vanillaNormalIntValue(ny));
            backing.put(p + 34, vanillaNormalIntValue(nz));
            backing.put(p + 35, (byte) 0);
            vertices++;
            writeOffset += STRIDE;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setColor(int argb) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv(float u, float v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv1(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv2(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv3(float u, float v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setLineWidth(float width) { throw new UnsupportedOperationException(); }
    }

    /** Wraps two {@link VertexConsumer}s (modeling {@code VertexMultiConsumer} glint dispatch). */
    private static final class DualVertexConsumer implements VertexConsumer {
        private final VertexConsumer first;
        private final VertexConsumer second;

        DualVertexConsumer(VertexConsumer first, VertexConsumer second) {
            this.first = first;
            this.second = second;
        }

        @Override
        public void addVertex(
            float x, float y, float z, int color, float u, float v,
            int overlayCoords, int lightCoords, float nx, float ny, float nz
        ) {
            first.addVertex(x, y, z, color, u, v, overlayCoords, lightCoords, nx, ny, nz);
            second.addVertex(x, y, z, color, u, v, overlayCoords, lightCoords, nx, ny, nz);
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setColor(int argb) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv(float u, float v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv1(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv2(int u, int v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setUv3(float u, float v) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { throw new UnsupportedOperationException(); }
        @Override public VertexConsumer setLineWidth(float width) { throw new UnsupportedOperationException(); }
    }

    /** Subclass of {@link ModelPart.Cube} to verify {@code compilePart} never bypasses overrides. */
    private static final class CustomCube extends ModelPart.Cube {
        int overrideCalls;

        CustomCube() {
            super(0, 0, 0, 0, 0, 4, 4, 4, 0, 0, 0, false, 64, 64, EnumSet.allOf(Direction.class));
        }

        @Override
        public void compile(PoseStack.Pose pose, VertexConsumer consumer, int light, int overlay, int color) {
            overrideCalls++;
        }
    }

    /** Exact vanilla reference of {@code ModelPart$Cube.compile}. */
    private static void vanillaCompileCube(
        ModelPart.Cube cube,
        PoseStack.Pose pose,
        VertexConsumer consumer,
        int lightCoords,
        int overlayCoords,
        int color
    ) {
        Matrix4f m = pose.pose();
        Vector3f tmp = new Vector3f();
        for (ModelPart.Polygon poly : cube.polygons) {
            Vector3f n = pose.transformNormal(poly.normal(), tmp);
            float nx = n.x();
            float ny = n.y();
            float nz = n.z();
            for (ModelPart.Vertex v : poly.vertices()) {
                Vector3f p = m.transformPosition(v.worldX(), v.worldY(), v.worldZ(), tmp);
                consumer.addVertex(p.x(), p.y(), p.z(), color, v.u(), v.v(), overlayCoords, lightCoords, nx, ny, nz);
            }
        }
    }

    /** Exact vanilla reference of {@code VertexConsumer.putBakedQuad}. */
    private static void vanillaPutBakedQuad(
        VertexConsumer consumer,
        PoseStack.Pose pose,
        BakedQuad quad,
        QuadInstance instance
    ) {
        Vector3fc dir = quad.direction().getUnitVec3f();
        Matrix4f m = pose.pose();
        Vector3f n = pose.transformNormal(dir, new Vector3f());
        int emission = quad.materialInfo().lightEmission();
        for (int i = 0; i < 4; i++) {
            Vector3fc pos = quad.position(i);
            long packedUv = quad.packedUV(i);
            int c = ARGB.scaleRGB(instance.getColor(), instance.getBrightness(i));
            int light = instance.getLightCoordsWithEmission(i, emission);
            Vector3f p = m.transformPosition(pos, new Vector3f());
            consumer.addVertex(
                p.x(), p.y(), p.z(), c,
                UVPair.unpackU(packedUv), UVPair.unpackV(packedUv),
                instance.overlayCoords(), light,
                n.x(), n.y(), n.z()
            );
        }
    }

    private static void compareEntityBytes(byte[] expected, byte[] actual, int expectedVerts, String label) {
        check(expected.length == actual.length,
            label + ": byte length mismatch " + expected.length + " vs " + actual.length);
        check(expected.length == expectedVerts * STRIDE,
            label + ": expected " + (expectedVerts * STRIDE) + "B, got " + expected.length + "B");
        ByteBuffer eb = ByteBuffer.wrap(expected).order(ByteOrder.nativeOrder());
        ByteBuffer ab = ByteBuffer.wrap(actual).order(ByteOrder.nativeOrder());
        for (int v = 0; v < expectedVerts; v++) {
            int off = v * STRIDE;
            // Position (0, 4, 8) and UV0 (16, 20)
            int[] floatOffs = {0, 4, 8, 16, 20};
            for (int fo : floatOffs) {
                float ef = eb.getFloat(off + fo);
                float af = ab.getFloat(off + fo);
                if (Float.isNaN(ef)) {
                    check(Float.isNaN(af), label + " v=" + v + " off=" + fo + " expected NaN, got " + af);
                } else if (ef == 0.0f) {
                    check(af == 0.0f, label + " v=" + v + " off=" + fo + " expected 0, got " + af);
                } else {
                    int eBits = Float.floatToRawIntBits(ef);
                    int aBits = Float.floatToRawIntBits(af);
                    check(eBits == aBits,
                        label + " v=" + v + " off=" + fo + " float bits " + ef + " (" + eBits
                            + ") vs " + af + " (" + aBits + ")");
                }
            }
            // Color (12), UV1 overlay (24), UV2 light (28), Normal+pad (32..35)
            int ec = eb.getInt(off + 12);
            int ac = ab.getInt(off + 12);
            check(ec == ac, label + " v=" + v + " color mismatch: " + Integer.toHexString(ec)
                + " vs " + Integer.toHexString(ac));
            int eo = eb.getInt(off + 24);
            int ao = ab.getInt(off + 24);
            check(eo == ao, label + " v=" + v + " overlay mismatch: " + Integer.toHexString(eo)
                + " vs " + Integer.toHexString(ao));
            int el = eb.getInt(off + 28);
            int al = ab.getInt(off + 28);
            check(el == al, label + " v=" + v + " light mismatch: " + Integer.toHexString(el)
                + " vs " + Integer.toHexString(al));
            for (int nb = 0; nb < 4; nb++) {
                byte en = eb.get(off + 32 + nb);
                byte an = ab.get(off + 32 + nb);
                check(en == an, label + " v=" + v + " normal[" + nb + "] mismatch: " + en + " vs " + an);
            }
        }
    }

    private static boolean hasRuntimeCp() {
        try {
            Class.forName("com.mojang.logging.LogUtils", false, EntityBulkVertexTest.class.getClassLoader());
            Class.forName("org.apache.commons.lang3.StringEscapeUtils", false, EntityBulkVertexTest.class.getClassLoader());
            ByteBuffer bb = ByteBuffer.allocateDirect(8);
            return MemoryUtil.memAddress(bb) != 0L;
        } catch (Throwable t) {
            return false;
        }
    }

    private static List<PoseStack.Pose> buildTestPoses(Random rng) {
        List<PoseStack.Pose> poses = new ArrayList<>();

        // 0: identity (trustedNormals = true)
        PoseStack ps = new PoseStack();
        poses.add(ps.last().copy());

        // 1: pure translation (trustedNormals = true)
        ps = new PoseStack();
        ps.translate(12.5f, -3.25f, 44.75f);
        poses.add(ps.last().copy());

        // 2: arbitrary 3D rotation + translation (trustedNormals = true)
        ps = new PoseStack();
        ps.translate(-4.0f, 1.5f, 9.25f);
        ps.rotate(new Quaternionf().rotationZYX(0.45f, -1.17f, 2.31f));
        poses.add(ps.last().copy());

        // 3: uniform positive scale (trustedNormals = true)
        ps = new PoseStack();
        ps.scale(2.5f, 2.5f, 2.5f);
        ps.rotate(new Quaternionf().rotationXYZ(0.3f, 0.8f, -0.6f));
        poses.add(ps.last().copy());

        // 4: non-uniform positive scale (trustedNormals = false)
        ps = new PoseStack();
        ps.translate(1.0f, 2.0f, 3.0f);
        ps.scale(0.5f, 1.75f, 0.35f);
        ps.rotate(new Quaternionf().rotationZYX(-0.9f, 0.4f, 1.2f));
        poses.add(ps.last().copy());

        // 5: negative single-axis mirror scale (trustedNormals = false)
        ps = new PoseStack();
        ps.scale(-1.0f, 1.0f, 1.0f);
        ps.rotate(new Quaternionf().rotationYXZ(0.6f, -0.25f, 0.15f));
        poses.add(ps.last().copy());

        // 6: negative non-uniform triple-axis scale (trustedNormals = false)
        ps = new PoseStack();
        ps.translate(-10.0f, 64.0f, 128.0f);
        ps.scale(-2.0f, -0.5f, -3.0f);
        ps.rotate(new Quaternionf().rotationZYX(1.7f, -2.1f, 0.85f));
        poses.add(ps.last().copy());

        // 7: zero scale (degenerate normal -> NaN -> 0 bytes)
        ps = new PoseStack();
        ps.scale(0.0f, 0.0f, 0.0f);
        poses.add(ps.last().copy());

        // 8..15: random mixed poses
        for (int i = 0; i < 8; i++) {
            ps = new PoseStack();
            ps.translate((rng.nextFloat() - 0.5f) * 64.0f, (rng.nextFloat() - 0.5f) * 32.0f,
                (rng.nextFloat() - 0.5f) * 64.0f);
            ps.rotate(new Quaternionf().rotationZYX(
                (rng.nextFloat() - 0.5f) * 6.283185f,
                (rng.nextFloat() - 0.5f) * 6.283185f,
                (rng.nextFloat() - 0.5f) * 6.283185f));
            float sx = (rng.nextBoolean() ? 1.0f : -1.0f) * (0.25f + rng.nextFloat() * 2.5f);
            float sy = (rng.nextBoolean() ? 1.0f : -1.0f) * (0.25f + rng.nextFloat() * 2.5f);
            float sz = (rng.nextBoolean() ? 1.0f : -1.0f) * (0.25f + rng.nextFloat() * 2.5f);
            ps.scale(sx, sy, sz);
            poses.add(ps.last().copy());
        }
        return poses;
    }

    private static ModelPart.Polygon[] buildTestPolygons() {
        return new ModelPart.Polygon[] {
            new ModelPart.Polygon(new ModelPart.Vertex[0], new Vector3f(0.0f, 1.0f, 0.0f)),
            new ModelPart.Polygon(
                new ModelPart.Vertex[] {
                    new ModelPart.Vertex(0.0f, 1.0f, 2.0f, 0.1f, 0.2f),
                    new ModelPart.Vertex(3.0f, 4.0f, 5.0f, 0.3f, 0.4f),
                    new ModelPart.Vertex(-2.0f, 6.0f, -1.0f, 0.5f, 0.6f)
                },
                new Vector3f(2.5f, -3.1f, 0.4f) // non-unit normal
            ),
            new ModelPart.Polygon(
                new ModelPart.Vertex[] {
                    new ModelPart.Vertex(-4.0f, 0.0f, -4.0f, 0.0f, 0.0f),
                    new ModelPart.Vertex(4.0f, 0.0f, -4.0f, 1.0f, 0.0f),
                    new ModelPart.Vertex(4.0f, 8.0f, 4.0f, 1.0f, 1.0f),
                    new ModelPart.Vertex(-4.0f, 8.0f, 4.0f, 0.0f, 1.0f)
                },
                new Vector3f(0.0f, 0.0f, 0.0f) // zero normal
            ),
            new ModelPart.Polygon(
                new ModelPart.Vertex[] {
                    new ModelPart.Vertex(1.0f, 2.0f, 3.0f, 0.125f, 0.25f),
                    new ModelPart.Vertex(2.0f, 3.0f, 4.0f, 0.375f, 0.5f),
                    new ModelPart.Vertex(3.0f, 4.0f, 5.0f, 0.625f, 0.75f),
                    new ModelPart.Vertex(4.0f, 5.0f, 6.0f, 0.875f, 0.125f),
                    new ModelPart.Vertex(5.0f, 6.0f, 7.0f, 0.5f, 0.5f)
                },
                new Vector3f(Float.NaN, 1.5f, -1.5f) // NaN + out-of-range normal
            ),
            new ModelPart.Polygon(
                new ModelPart.Vertex[] {
                    new ModelPart.Vertex(-8.0f, -4.0f, 2.0f, 0.0f, 0.5f),
                    new ModelPart.Vertex(8.0f, -4.0f, 2.0f, 0.5f, 0.5f),
                    new ModelPart.Vertex(8.0f, 12.0f, 2.0f, 0.5f, 1.0f),
                    new ModelPart.Vertex(-8.0f, 12.0f, 2.0f, 0.0f, 1.0f)
                },
                new Vector3f(0.0f, 0.0f, 1.0f) // unit normal
            )
        };
    }

    private static ModelPart.Cube buildCustomPolygonCube() {
        ModelPart.Cube cube = new ModelPart.Cube(
            0, 0, 0, 0, 0, 4, 4, 4, 0, 0, 0, false, 64, 64,
            Set.of(Direction.UP, Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST));
        ModelPart.Polygon[] custom = buildTestPolygons();
        System.arraycopy(custom, 0, cube.polygons, 0, custom.length);
        return cube;
    }

    private static void vanillaCompilePolygons(
        ModelPart.Polygon[] polygons,
        PoseStack.Pose pose,
        VertexConsumer consumer,
        int lightCoords,
        int overlayCoords,
        int color
    ) {
        Matrix4f m = pose.pose();
        Vector3f tmp = new Vector3f();
        for (ModelPart.Polygon poly : polygons) {
            Vector3f n = pose.transformNormal(poly.normal(), tmp);
            float nx = n.x();
            float ny = n.y();
            float nz = n.z();
            for (ModelPart.Vertex v : poly.vertices()) {
                Vector3f p = m.transformPosition(v.worldX(), v.worldY(), v.worldZ(), tmp);
                consumer.addVertex(p.x(), p.y(), p.z(), color, v.u(), v.v(), overlayCoords, lightCoords, nx, ny, nz);
            }
        }
    }

    /** Slim-CP-safe parity checks for polygon math, normal/color/overlay/light packing, and wrapped fallback. */
    private static void testSlimPolygonParity() {
        Random rng = new Random(0x2641_511AL);
        List<PoseStack.Pose> poses = buildTestPoses(rng);
        ModelPart.Polygon[] polys = buildTestPolygons();
        int expectedVerts = 0;
        for (ModelPart.Polygon p : polys) {
            expectedVerts += p.vertices().length;
        }
        int[] colors = {0x00000000, 0xFFFFFFFF, 0x80123456, 0xFF00FF00, 0x12345678, 0xAABBCCDD};
        int[] overlays = {0x00000000, 0x000A0000, 0x000A000B, 0x800A000B, 0xFFFFFFFF};
        int[] lights = {0x00000000, 0x00F000F0, 0x00F00080, 0x80000010, 0xFFFFFFFF};

        RecordingEntityBuffer refBuf = new RecordingEntityBuffer(256, null, false, 0);
        RecordingEntityBuffer actBuf = new RecordingEntityBuffer(256, null, false, 0);
        RecordingEntityBuffer dualA = new RecordingEntityBuffer(256, null, false, 0);
        RecordingEntityBuffer dualB = new RecordingEntityBuffer(256, null, false, 0);
        DualVertexConsumer dual = new DualVertexConsumer(dualA, dualB);

        for (int pi = 0; pi < poses.size(); pi++) {
            PoseStack.Pose pose = poses.get(pi);
            int color = colors[pi % colors.length];
            int overlay = overlays[pi % overlays.length];
            int light = lights[pi % lights.length];

            refBuf.reset();
            actBuf.reset();
            dualA.reset();
            dualB.reset();
            vanillaCompilePolygons(polys, pose, refBuf, light, overlay, color);
            EntityCullBridge.emitPolygonsConsumer(polys, polys.length, pose, actBuf, light, overlay, color);
            EntityCullBridge.emitPolygonsConsumer(polys, polys.length, pose, dual, light, overlay, color);
            byte[] expected = refBuf.snapshotBytes();
            compareEntityBytes(expected, actBuf.snapshotBytes(), expectedVerts, "slim poly p=" + pi);
            compareEntityBytes(expected, dualA.snapshotBytes(), expectedVerts, "slim dualA p=" + pi);
            compareEntityBytes(expected, dualB.snapshotBytes(), expectedVerts, "slim dualB p=" + pi);
        }
    }

    private static void testFlagsAndBareMarrow(boolean runtimeCp) {
        boolean prevEnabled = EntityCullBridge.enabled;
        String prevDisable = System.getProperty("marrow.accel.disable");
        try {
            System.clearProperty("marrow.accel.disable");
            EntityCullBridge.reloadFlags();
            EntityCullBridge.enabled = false;
            check(!EntityCullBridge.isFastModelActive(), "bare Marrow disables fast_model");
            check(!EntityCullBridge.isFastEntityBulkActive(), "bare Marrow disables fast_entity_bulk");

            PoseStack.Pose pose = new PoseStack().last();
            RecordingEntityBuffer vc = new RecordingEntityBuffer(64, null, false, 0);
            check(!EntityCullBridge.compilePart(List.of(), pose, vc, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                "compilePart returns false on bare Marrow");
            if (runtimeCp) {
                ModelPart.Cube cube = new ModelPart.Cube(
                    0, 0, 0, 0, 0, 8, 8, 8, 0, 0, 0, false, 64, 64, EnumSet.allOf(Direction.class));
                check(!EntityCullBridge.compileCube(cube, pose, vc, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                    "compileCube returns false on bare Marrow");
                check(!EntityCullBridge.compilePart(List.of(cube), pose, vc, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                    "compilePart non-empty returns false on bare Marrow");
            }
            check(vc.vertices == 0, "bare Marrow writes 0 vertices");

            EntityCullBridge.enabled = true;
            check(EntityCullBridge.isFastModelActive(), "fast_model enabled when EntityCullBridge.enabled=true");
            check(EntityCullBridge.isFastEntityBulkActive(), "fast_entity_bulk enabled by default when active");
            check(EntityCullBridge.compilePart(List.of(), pose, vc, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                "compilePart empty list returns true when active");
            check(EntityCullBridge.statsSummary().contains("fast_entity_bulk=true"),
                "statsSummary prints fast_entity_bulk=true");

            System.setProperty("marrow.accel.disable", "fast_entity_bulk");
            EntityCullBridge.reloadFlags();
            check(EntityCullBridge.isFastModelActive(), "fast_model stays active when only fast_entity_bulk disabled");
            check(!EntityCullBridge.isFastEntityBulkActive(), "fast_entity_bulk ablated by flag");
            check(EntityCullBridge.statsSummary().contains("fast_entity_bulk=false"),
                "statsSummary prints fast_entity_bulk=false");

            System.setProperty("marrow.accel.disable", "fast_model");
            EntityCullBridge.reloadFlags();
            check(!EntityCullBridge.isFastModelActive(), "fast_model ablated");
            check(!EntityCullBridge.isFastEntityBulkActive(), "fast_entity_bulk disabled when fast_model disabled");

            System.setProperty("marrow.accel.disable", "all");
            EntityCullBridge.reloadFlags();
            check(!EntityCullBridge.isFastEntityBulkActive(), "fast_entity_bulk disabled by all");
        } finally {
            EntityCullBridge.enabled = prevEnabled;
            if (prevDisable == null) {
                System.clearProperty("marrow.accel.disable");
            } else {
                System.setProperty("marrow.accel.disable", prevDisable);
            }
            EntityCullBridge.reloadFlags();
        }
    }

    private static void testPackNormalAndLayout(boolean runtimeCp) {
        if (runtimeCp) {
            check(EntityCullBridge.isEntityFastLayoutOk(), "DefaultVertexFormat.ENTITY matches 36-byte layout");
            for (int c : new int[] {0, -1, 0x12345678, 0x80AABBCC, 0xFF00FF00, 0x00FF00FF}) {
                check(EntityCullBridge.toAbgr(c) == ARGB.toABGR(c), "toAbgr parity for " + Integer.toHexString(c));
            }
        }
        float[] vals = {
            -2.0f, -1.0f, -0.9999f, -0.5f, -0.0001f, -0.0f, 0.0f, 0.0001f, 0.5f, 0.9999f, 1.0f, 2.0f,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
        };
        for (float x : vals) {
            for (float y : vals) {
                for (float z : vals) {
                    int packed = EntityCullBridge.packNormal(x, y, z);
                    check((packed & 0xFF) == (vanillaNormalIntValue(x) & 0xFF), "packNormal x=" + x);
                    check(((packed >>> 8) & 0xFF) == (vanillaNormalIntValue(y) & 0xFF), "packNormal y=" + y);
                    check(((packed >>> 16) & 0xFF) == (vanillaNormalIntValue(z) & 0xFF), "packNormal z=" + z);
                    check(((packed >>> 24) & 0xFF) == 0, "packNormal padding byte is 0");
                }
            }
        }
    }

    private static void testCubesAndPartsParity(boolean directMem) {
        boolean prevEnabled = EntityCullBridge.enabled;
        String prevDisable = System.getProperty("marrow.accel.disable");
        try {
            System.clearProperty("marrow.accel.disable");
            EntityCullBridge.reloadFlags();
            EntityCullBridge.enabled = true;
            EntityCullBridge.resetStats();

            Random rng = new Random(0x2641_BEEFL);
            List<PoseStack.Pose> poses = buildTestPoses(rng);

            List<ModelPart.Cube> cubes = List.of(
                new ModelPart.Cube(0, 0, -4, -8, -4, 8, 8, 8, 0, 0, 0, false, 64, 64, EnumSet.allOf(Direction.class)),
                new ModelPart.Cube(16, 20, -4, 0, -2, 8, 12, 4, 0.5f, 0.5f, 0.5f, true, 64, 32, EnumSet.allOf(Direction.class)),
                new ModelPart.Cube(0, 16, -2, 0, -2, 4, 12, 4, 0.25f, 0.0f, 0.75f, false, 64, 64,
                    EnumSet.of(Direction.UP, Direction.NORTH, Direction.EAST)),
                new ModelPart.Cube(0, 0, 0, 0, 0, 2, 2, 2, 0, 0, 0, false, 32, 32, EnumSet.noneOf(Direction.class)),
                buildCustomPolygonCube()
            );

            int[] colors = {0x00000000, 0xFFFFFFFF, 0x80123456, 0xFF00FF00, 0x12345678, 0xAABBCCDD};
            int[] overlays = {0x00000000, 0x000A0000, 0x000A000B, 0x800A000B, 0xFFFFFFFF};
            int[] lights = {0x00000000, 0x00F000F0, 0x00F00080, 0x80000010, 0xFFFFFFFF};

            RecordingEntityBuffer refBuf = new RecordingEntityBuffer(4096, DefaultVertexFormat.ENTITY, false, 0);
            RecordingEntityBuffer consBuf = new RecordingEntityBuffer(4096, DefaultVertexFormat.ENTITY, false, 0);

            // Test every alignment offset (0, 1, 2, 3, 4) when direct memory is available.
            int maxAlign = directMem ? 4 : 0;
            for (int align = 0; align <= maxAlign; align++) {
                RecordingEntityBuffer bulkBuf = new RecordingEntityBuffer(
                    4096, DefaultVertexFormat.ENTITY, directMem, align);

                for (int pi = 0; pi < poses.size(); pi++) {
                    PoseStack.Pose pose = poses.get(pi);
                    int color = colors[pi % colors.length];
                    int overlay = overlays[pi % overlays.length];
                    int light = lights[pi % lights.length];

                    // Single-cube parity (both bulk seam and consumer fallback).
                    for (int ci = 0; ci < cubes.size(); ci++) {
                        ModelPart.Cube cube = cubes.get(ci);
                        int expectedVerts = 0;
                        for (ModelPart.Polygon poly : cube.polygons) {
                            expectedVerts += poly.vertices().length;
                        }
                        refBuf.reset();
                        consBuf.reset();
                        vanillaCompileCube(cube, pose, refBuf, light, overlay, color);
                        check(EntityCullBridge.compileCube(cube, pose, consBuf, light, overlay, color),
                            "compileCube consumer path returns true");
                        byte[] expected = refBuf.snapshotBytes();
                        compareEntityBytes(expected, consBuf.snapshotBytes(), expectedVerts,
                            "cube consumer p=" + pi + " c=" + ci);

                        if (directMem) {
                            bulkBuf.reset();
                            long prevBulkCubes = EntityCullBridge.fastCubesBulk();
                            long prevBulkVerts = EntityCullBridge.fastEntityVertsBulk();
                            check(EntityCullBridge.tryCompileCubeBulk(cube, pose, bulkBuf, light, overlay, color),
                                "tryCompileCubeBulk returns true");
                            if (expectedVerts > 0) {
                                check(bulkBuf.reserveCalls == 1,
                                    "single cube performs 1 reservation");
                                check(bulkBuf.lastReservedCount == expectedVerts,
                                    "single cube reserves exact vertex count " + expectedVerts);
                                check(EntityCullBridge.fastCubesBulk() == prevBulkCubes + 1,
                                    "fastCubesBulk incremented");
                                check(EntityCullBridge.fastEntityVertsBulk() == prevBulkVerts + expectedVerts,
                                    "fastEntityVertsBulk incremented");
                            } else {
                                check(bulkBuf.reserveCalls == 0, "empty cube performs 0 reservations");
                            }
                            compareEntityBytes(expected, bulkBuf.snapshotBytes(), expectedVerts,
                                "cube bulk align=" + align + " p=" + pi + " c=" + ci);
                        }
                    }

                    // Multi-cube ModelPart parity (all 5 cubes in one reservation).
                    int totalPartVerts = 0;
                    for (ModelPart.Cube cube : cubes) {
                        for (ModelPart.Polygon poly : cube.polygons) {
                            totalPartVerts += poly.vertices().length;
                        }
                    }
                    refBuf.reset();
                    consBuf.reset();
                    for (ModelPart.Cube cube : cubes) {
                        vanillaCompileCube(cube, pose, refBuf, light, overlay, color);
                    }
                    check(EntityCullBridge.compilePart(cubes, pose, consBuf, light, overlay, color),
                        "compilePart consumer path returns true");
                    byte[] expectedPart = refBuf.snapshotBytes();
                    compareEntityBytes(expectedPart, consBuf.snapshotBytes(), totalPartVerts,
                        "part consumer p=" + pi);

                    if (directMem) {
                        bulkBuf.reset();
                        long prevParts = EntityCullBridge.fastPartsBulk();
                        check(EntityCullBridge.tryCompilePartBulk(cubes, pose, bulkBuf, light, overlay, color),
                            "tryCompilePartBulk returns true");
                        check(bulkBuf.reserveCalls == 1,
                            "multi-cube part performs 1 contiguous reservation");
                        check(bulkBuf.lastReservedCount == totalPartVerts,
                            "multi-cube part reserves exact vertex count " + totalPartVerts);
                        check(EntityCullBridge.fastPartsBulk() == prevParts + 1,
                            "fastPartsBulk incremented");
                        compareEntityBytes(expectedPart, bulkBuf.snapshotBytes(), totalPartVerts,
                            "part bulk align=" + align + " p=" + pi);
                    }
                }
            }

            // Guard tests: custom Cube subclass, non-RandomAccess list, wrapped glint consumer, ptr == 0L.
            PoseStack.Pose pose = poses.get(2);
            CustomCube custom = new CustomCube();
            check(!EntityCullBridge.compilePart(List.of(custom), pose, consBuf, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                "compilePart rejects single Cube subclass");
            check(!EntityCullBridge.compilePart(
                List.of(cubes.get(0), custom), pose, consBuf, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                "compilePart rejects mixed list containing Cube subclass");
            check(!EntityCullBridge.compilePart(
                new LinkedList<>(cubes), pose, consBuf, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                "compilePart rejects non-RandomAccess list");

            // Wrapped consumer (DualVertexConsumer -> glint + base).
            RecordingEntityBuffer baseOut = new RecordingEntityBuffer(1024, DefaultVertexFormat.ENTITY, false, 0);
            RecordingEntityBuffer glintOut = new RecordingEntityBuffer(1024, DefaultVertexFormat.ENTITY, false, 0);
            DualVertexConsumer dual = new DualVertexConsumer(baseOut, glintOut);
            refBuf.reset();
            for (ModelPart.Cube c : cubes) {
                vanillaCompileCube(c, pose, refBuf, 0x00F00080, 0x000A0000, 0xFFCCDDEE);
            }
            long prevFallbacks = EntityCullBridge.fastEntityBulkFallbacks();
            check(EntityCullBridge.compilePart(cubes, pose, dual, 0x00F00080, 0x000A0000, 0xFFCCDDEE),
                "compilePart handles wrapped dual consumer");
            check(EntityCullBridge.fastEntityBulkFallbacks() == prevFallbacks + 1,
                "wrapped dual consumer increments fallback counter");
            byte[] dualExpected = refBuf.snapshotBytes();
            compareEntityBytes(dualExpected, baseOut.snapshotBytes(), refBuf.vertices, "dual base");
            compareEntityBytes(dualExpected, glintOut.snapshotBytes(), refBuf.vertices, "dual glint");

            // Non-ENTITY format and buffer-full (ptr == 0L) rejections.
            if (directMem) {
                RecordingEntityBuffer wrongFmt = new RecordingEntityBuffer(
                    1024, DefaultVertexFormat.BLOCK, true, 0);
                check(!EntityCullBridge.tryCompileCubeBulk(cubes.get(0), pose, wrongFmt, 0x00F000F0, 0, -1),
                    "tryCompileCubeBulk returns false for non-ENTITY format");
                check(!EntityCullBridge.tryCompilePartBulk(cubes, pose, wrongFmt, 0x00F000F0, 0, -1),
                    "tryCompilePartBulk returns false for non-ENTITY format");
                check(wrongFmt.vertices == 0, "non-ENTITY rejection writes 0 vertices");

                RecordingEntityBuffer tiny = new RecordingEntityBuffer(4, DefaultVertexFormat.ENTITY, true, 0);
                check(!EntityCullBridge.tryCompileCubeBulk(cubes.get(0), pose, tiny, 0x00F000F0, 0, -1),
                    "tryCompileCubeBulk returns false when reserve returns 0L");
                check(tiny.vertices == 0, "ptr==0L rejection writes 0 vertices");
            }
        } finally {
            EntityCullBridge.enabled = prevEnabled;
            if (prevDisable == null) {
                System.clearProperty("marrow.accel.disable");
            } else {
                System.setProperty("marrow.accel.disable", prevDisable);
            }
            EntityCullBridge.reloadFlags();
        }
    }

    private static void testBakedQuadParity(boolean directMem) {
        boolean prevEnabled = EntityCullBridge.enabled;
        String prevDisable = System.getProperty("marrow.accel.disable");
        try {
            System.clearProperty("marrow.accel.disable");
            EntityCullBridge.reloadFlags();
            EntityCullBridge.enabled = true;

            Random rng = new Random(0xB4CED_2641L);
            List<PoseStack.Pose> poses = buildTestPoses(rng);
            RecordingEntityBuffer refBuf = new RecordingEntityBuffer(512, DefaultVertexFormat.ENTITY, false, 0);
            RecordingEntityBuffer consBuf = new RecordingEntityBuffer(512, DefaultVertexFormat.ENTITY, false, 0);

            int maxAlign = directMem ? 4 : 0;
            for (int align = 0; align <= maxAlign; align++) {
                RecordingEntityBuffer bulkBuf = new RecordingEntityBuffer(
                    512, DefaultVertexFormat.ENTITY, directMem, align);

                for (int pi = 0; pi < poses.size(); pi++) {
                    PoseStack.Pose pose = poses.get(pi);
                    for (Direction dir : Direction.values()) {
                        int emission = (pi + dir.ordinal()) % 16;
                        BakedQuad quad = new BakedQuad(
                            new Vector3f(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()),
                            new Vector3f(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()),
                            new Vector3f(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()),
                            new Vector3f(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()),
                            UVPair.pack(rng.nextFloat(), rng.nextFloat()),
                            UVPair.pack(rng.nextFloat(), rng.nextFloat()),
                            UVPair.pack(rng.nextFloat(), rng.nextFloat()),
                            UVPair.pack(rng.nextFloat(), rng.nextFloat()),
                            dir,
                            new BakedQuad.MaterialInfo(null, null, null, null, null, -1, null, emission)
                        );
                        QuadInstance inst = new QuadInstance();
                        inst.setColor(rng.nextInt());
                        inst.setOverlayCoords(pi % 2 == 0 ? 0x800A000B : 0x000A0000);
                        for (int vi = 0; vi < 4; vi++) {
                            inst.setBrightness(vi, (short) rng.nextInt(32768));
                            inst.setLightCoords(vi, (rng.nextInt(16) << 4) | (rng.nextInt(16) << 20));
                        }

                        refBuf.reset();
                        consBuf.reset();
                        vanillaPutBakedQuad(refBuf, pose, quad, inst);
                        check(EntityCullBridge.putBakedQuad(consBuf, pose, quad, inst),
                            "putBakedQuad consumer returns true");
                        byte[] expected = refBuf.snapshotBytes();
                        compareEntityBytes(expected, consBuf.snapshotBytes(), 4,
                            "bakedQuad consumer p=" + pi + " dir=" + dir);

                        if (directMem) {
                            bulkBuf.reset();
                            long prevBulkQuads = EntityCullBridge.fastQuadsBulk();
                            check(EntityCullBridge.tryPutBakedQuadBulk(bulkBuf, pose, quad, inst),
                                "tryPutBakedQuadBulk returns true");
                            check(bulkBuf.reserveCalls == 1 && bulkBuf.lastReservedCount == 4,
                                "bakedQuad reserves exactly 4 vertices");
                            check(EntityCullBridge.fastQuadsBulk() == prevBulkQuads + 1,
                                "fastQuadsBulk incremented");
                            compareEntityBytes(expected, bulkBuf.snapshotBytes(), 4,
                                "bakedQuad bulk align=" + align + " p=" + pi + " dir=" + dir);
                        }
                    }
                }
            }

            if (directMem) {
                BakedQuad q = new BakedQuad(
                    new Vector3f(0, 0, 0), new Vector3f(1, 0, 0), new Vector3f(1, 1, 0), new Vector3f(0, 1, 0),
                    UVPair.pack(0, 0), UVPair.pack(1, 0), UVPair.pack(1, 1), UVPair.pack(0, 1),
                    Direction.SOUTH,
                    new BakedQuad.MaterialInfo(null, null, null, null, null, -1, null, 0)
                );
                QuadInstance qi = new QuadInstance();
                qi.setColor(0xFFFFFFFF);
                RecordingEntityBuffer blockFmt = new RecordingEntityBuffer(64, DefaultVertexFormat.BLOCK, true, 0);
                check(!EntityCullBridge.tryPutBakedQuadBulk(blockFmt, poses.get(0), q, qi),
                    "tryPutBakedQuadBulk rejects non-ENTITY format");
                check(blockFmt.vertices == 0, "non-ENTITY bakedQuad writes 0 vertices");
            }
        } finally {
            EntityCullBridge.enabled = prevEnabled;
            if (prevDisable == null) {
                System.clearProperty("marrow.accel.disable");
            } else {
                System.setProperty("marrow.accel.disable", prevDisable);
            }
            EntityCullBridge.reloadFlags();
        }
    }

    /** Subclass of real {@link BufferBuilder} to verify exact-class guard. */
    private static final class SubclassBufferBuilder extends BufferBuilder {
        int addVertexCalls;

        SubclassBufferBuilder(ByteBufferBuilder buf, PrimitiveTopology topo, VertexFormat fmt) {
            super(buf, topo, fmt);
        }

        @Override
        public void addVertex(
            float x, float y, float z, int color, float u, float v,
            int overlayCoords, int lightCoords, float nx, float ny, float nz
        ) {
            addVertexCalls++;
            super.addVertex(x, y, z, color, u, v, overlayCoords, lightCoords, nx, ny, nz);
        }
    }

    private static byte[] drainMeshBytes(BufferBuilder bb) {
        try (MeshData mesh = bb.build()) {
            if (mesh == null) {
                return new byte[0];
            }
            ByteBuffer vb = mesh.vertexBuffer();
            byte[] out = new byte[vb.remaining()];
            vb.get(out);
            return out;
        }
    }

    private static void zeroByteBufferBuilder(ByteBufferBuilder bbb, int bytes) {
        long ptr = bbb.reserve(bytes);
        MemoryUtil.memSet(ptr, 0, bytes);
        ByteBufferBuilder.Result r = bbb.build();
        if (r != null) {
            r.close();
        }
        bbb.clear();
    }

    /**
     * End-to-end tests against real {@link BufferBuilder} instances on the full 26.4.1 runtime
     * classpath. When {@code BufferBuilder} is patched with {@link MarrowBufferBuilderAccess} (e.g.
     * via {@code -javaagent:marrow-agent-core.jar}), verifies the real bulk path directly against
     * vanilla {@code BufferBuilder.addVertex(11 args)} under {@code MemoryBackendFFM}.
     */
    private static void testRealBufferBuilderRuntime() {
        boolean patched = MarrowBufferBuilderAccess.class.isAssignableFrom(BufferBuilder.class);
        boolean prevEnabled = EntityCullBridge.enabled;
        String prevDisable = System.getProperty("marrow.accel.disable");
        try {
            System.clearProperty("marrow.accel.disable");
            EntityCullBridge.reloadFlags();
            EntityCullBridge.enabled = true;
            EntityCullBridge.resetStats();

            Random rng = new Random(0xF1EA_2641L);
            List<PoseStack.Pose> poses = buildTestPoses(rng);
            List<ModelPart.Cube> cubes = List.of(
                new ModelPart.Cube(0, 0, -4, -8, -4, 8, 8, 8, 0, 0, 0, false, 64, 64, EnumSet.allOf(Direction.class)),
                new ModelPart.Cube(16, 20, -4, 0, -2, 8, 12, 4, 0.5f, 0.5f, 0.5f, true, 64, 32, EnumSet.allOf(Direction.class)),
                buildCustomPolygonCube()
            );

            // 1. Real BufferBuilder (ENTITY) parity including odd-vertex (offset 36 = 4B-aligned) append!
            try (ByteBufferBuilder refMem = new ByteBufferBuilder(65536);
                 ByteBufferBuilder actMem = new ByteBufferBuilder(65536)) {
                zeroByteBufferBuilder(refMem, 65536);
                zeroByteBufferBuilder(actMem, 65536);

                BufferBuilder refBb = new BufferBuilder(refMem, PrimitiveTopology.QUADS, DefaultVertexFormat.ENTITY);
                BufferBuilder actBb = new BufferBuilder(actMem, PrimitiveTopology.QUADS, DefaultVertexFormat.ENTITY);

                // Seed 1 leading vertex so bulk reservation starts at +36 bytes (not 8-byte aligned!).
                refBb.addVertex(1.0f, 2.0f, 3.0f, 0xFF112233, 0.25f, 0.75f, 0x000A0000, 0x00F00080, 0.0f, 1.0f, 0.0f);
                actBb.addVertex(1.0f, 2.0f, 3.0f, 0xFF112233, 0.25f, 0.75f, 0x000A0000, 0x00F00080, 0.0f, 1.0f, 0.0f);

                int expectedVerts = 1;
                for (int pi = 0; pi < poses.size(); pi++) {
                    PoseStack.Pose pose = poses.get(pi);
                    int light = (pi % 2 == 0) ? 0x00F000F0 : 0x80000040;
                    int overlay = (pi % 2 == 0) ? 0x000A0000 : 0x800A000B;
                    int color = 0xFF000000 | (pi * 0x112233);

                    // compilePart across all 3 cubes
                    for (ModelPart.Cube c : cubes) {
                        vanillaCompileCube(c, pose, refBb, light, overlay, color);
                        for (ModelPart.Polygon poly : c.polygons) {
                            expectedVerts += poly.vertices().length;
                        }
                    }
                    check(EntityCullBridge.compilePart(cubes, pose, actBb, light, overlay, color),
                        "real BufferBuilder compilePart");

                    // single compileCube
                    vanillaCompileCube(cubes.get(0), pose, refBb, light, overlay, color);
                    expectedVerts += 24;
                    check(EntityCullBridge.compileCube(cubes.get(0), pose, actBb, light, overlay, color),
                        "real BufferBuilder compileCube");

                    // putBakedQuad
                    BakedQuad q = new BakedQuad(
                        new Vector3f(0, 0, 0), new Vector3f(1, 0, 0), new Vector3f(1, 1, 0), new Vector3f(0, 1, 0),
                        UVPair.pack(0.1f, 0.2f), UVPair.pack(0.8f, 0.2f), UVPair.pack(0.8f, 0.9f), UVPair.pack(0.1f, 0.9f),
                        Direction.values()[pi % 6],
                        new BakedQuad.MaterialInfo(null, null, null, null, null, -1, null, pi % 16)
                    );
                    QuadInstance qi = new QuadInstance();
                    qi.setColor(color);
                    qi.setOverlayCoords(overlay);
                    for (int vi = 0; vi < 4; vi++) {
                        qi.setBrightness(vi, (short) (16000 + vi * 2000));
                        qi.setLightCoords(vi, light);
                    }
                    vanillaPutBakedQuad(refBb, pose, q, qi);
                    expectedVerts += 4;
                    check(EntityCullBridge.putBakedQuad(actBb, pose, q, qi), "real BufferBuilder putBakedQuad");
                }

                if (patched) {
                    check(EntityCullBridge.fastPartsBulk() == poses.size(),
                        "patched BufferBuilder used bulk compilePart for all poses");
                    check(EntityCullBridge.fastCubesBulk() == poses.size() * (cubes.size() + 1L),
                        "patched BufferBuilder used bulk compileCube for all cubes");
                    check(EntityCullBridge.fastQuadsBulk() == poses.size(),
                        "patched BufferBuilder used bulk putBakedQuad for all quads");
                }

                byte[] refBytes = drainMeshBytes(refBb);
                byte[] actBytes = drainMeshBytes(actBb);
                compareEntityBytes(refBytes, actBytes, expectedVerts, "real BufferBuilder ENTITY");
            }

            // 2. Non-ENTITY formats (BLOCK and POSITION_TEX_COLOR_NORMAL) + LINES topology fallback.
            for (VertexFormat nonEntity : new VertexFormat[] {
                DefaultVertexFormat.BLOCK,
                DefaultVertexFormat.POSITION_TEX_COLOR_NORMAL
            }) {
                try (ByteBufferBuilder refMem = new ByteBufferBuilder(8192);
                     ByteBufferBuilder actMem = new ByteBufferBuilder(8192)) {
                    zeroByteBufferBuilder(refMem, 8192);
                    zeroByteBufferBuilder(actMem, 8192);
                    BufferBuilder refBb = new BufferBuilder(refMem, PrimitiveTopology.QUADS, nonEntity);
                    BufferBuilder actBb = new BufferBuilder(actMem, PrimitiveTopology.QUADS, nonEntity);
                    PoseStack.Pose pose = poses.get(2);
                    vanillaCompileCube(cubes.get(0), pose, refBb, 0x00F000F0, 0x000A0000, 0xFFCCDDEE);
                    long prevBulk = EntityCullBridge.fastCubesBulk();
                    check(EntityCullBridge.compileCube(cubes.get(0), pose, actBb, 0x00F000F0, 0x000A0000, 0xFFCCDDEE),
                        "non-ENTITY format falls back cleanly: " + nonEntity);
                    check(EntityCullBridge.fastCubesBulk() == prevBulk, "non-ENTITY format does not increment bulk");
                    byte[] refBytes = drainMeshBytes(refBb);
                    byte[] actBytes = drainMeshBytes(actBb);
                    check(Arrays.equals(refBytes, actBytes), "non-ENTITY format byte-exact match");
                }
            }

            try (ByteBufferBuilder refMem = new ByteBufferBuilder(8192);
                 ByteBufferBuilder actMem = new ByteBufferBuilder(8192)) {
                zeroByteBufferBuilder(refMem, 8192);
                zeroByteBufferBuilder(actMem, 8192);
                BufferBuilder refBb = new BufferBuilder(refMem, PrimitiveTopology.LINES, DefaultVertexFormat.ENTITY);
                BufferBuilder actBb = new BufferBuilder(actMem, PrimitiveTopology.LINES, DefaultVertexFormat.ENTITY);
                PoseStack.Pose pose = poses.get(2);
                vanillaCompileCube(cubes.get(0), pose, refBb, 0x00F000F0, 0x000A0000, 0xFFFFFFFF);
                long prevBulk = EntityCullBridge.fastCubesBulk();
                check(EntityCullBridge.compileCube(cubes.get(0), pose, actBb, 0x00F000F0, 0x000A0000, 0xFFFFFFFF),
                    "LINES topology falls back cleanly");
                check(EntityCullBridge.fastCubesBulk() == prevBulk, "LINES topology does not use bulk");
                check(Arrays.equals(drainMeshBytes(refBb), drainMeshBytes(actBb)), "LINES topology byte-exact");
            }

            // 3. BufferBuilder subclass guard: must NOT bypass overridden addVertex.
            try (ByteBufferBuilder subMem = new ByteBufferBuilder(8192)) {
                SubclassBufferBuilder subBb = new SubclassBufferBuilder(
                    subMem, PrimitiveTopology.QUADS, DefaultVertexFormat.ENTITY);
                long prevBulk = EntityCullBridge.fastCubesBulk();
                check(EntityCullBridge.compileCube(cubes.get(0), poses.get(0), subBb, 0x00F000F0, 0x000A0000, -1),
                    "BufferBuilder subclass falls back cleanly");
                check(EntityCullBridge.fastCubesBulk() == prevBulk, "BufferBuilder subclass does not use bulk");
                check(subBb.addVertexCalls == 24, "BufferBuilder subclass addVertex override invoked 24 times");
                drainMeshBytes(subBb);
            }

            // 4. Incomplete prior vertex preserves vanilla IllegalStateException.
            try (ByteBufferBuilder incMem = new ByteBufferBuilder(4096)) {
                BufferBuilder incBb = new BufferBuilder(incMem, PrimitiveTopology.QUADS, DefaultVertexFormat.ENTITY);
                incBb.addVertex(0.0f, 0.0f, 0.0f); // incomplete vertex (elementsToFill != 0)
                boolean threw = false;
                try {
                    EntityCullBridge.compileCube(cubes.get(0), poses.get(0), incBb, 0x00F000F0, 0x000A0000, -1);
                } catch (IllegalStateException expected) {
                    threw = true;
                }
                check(threw, "incomplete prior vertex throws vanilla IllegalStateException");
            }
        } finally {
            EntityCullBridge.enabled = prevEnabled;
            if (prevDisable == null) {
                System.clearProperty("marrow.accel.disable");
            } else {
                System.setProperty("marrow.accel.disable", prevDisable);
            }
            EntityCullBridge.reloadFlags();
        }
    }

    public static void main(String[] args) {
        boolean runtimeCp = hasRuntimeCp();
        boolean patchedBb = runtimeCp && MarrowBufferBuilderAccess.class.isAssignableFrom(BufferBuilder.class);

        testFlagsAndBareMarrow(runtimeCp);
        testPackNormalAndLayout(runtimeCp);
        testSlimPolygonParity();
        if (runtimeCp) {
            testCubesAndPartsParity(true);
            testBakedQuadParity(true);
            testRealBufferBuilderRuntime();
        }

        System.out.println("[EntityBulkVertexTest] PASS (" + checks + " checks, runtimeCp=" + runtimeCp
            + ", patchedBufferBuilder=" + patchedBb + ")");
    }
}
