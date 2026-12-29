package com.marrow.mc264;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.MarrowBufferBuilderAccess;
import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCoreAgent;
import com.marrow.hostcore.HostCoreRuntime;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3x2fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryUtil;

/**
 * Backend-agnostic Renderpearl frontend and frame-graph optimizations for Minecraft 26.4.1.
 *
 * <p>Contains zero Vulkan imports so every optimization runs identically on Vulkan, Metal 3,
 * and Lavapipe. All hooks are gated on {@link RenderAccelState#stateDedup} and per-feature
 * ablation kill-switches, and preserve exact pixel output.
 */
public final class RenderpearlFrameAccel {

    private RenderpearlFrameAccel() {}

    // =========================================================================
    // FrontendRenderPass state & uniform deduplication (backend-agnostic)
    // =========================================================================

    /** Replaces {@code views.stream().map(GpuTextureView::texture).toList()} in {@code FrontendRenderPass.<init>}. */
    public static List<GpuTexture> extractAttachmentTextures(List<GpuTextureView> views) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FE_DEDUP) {
            return views.stream().map(GpuTextureView::texture).toList();
        }
        int n = views.size();
        if (n == 0) {
            return List.of();
        }
        if (n == 1) {
            GpuTexture t0 = views.get(0).texture();
            return t0 != null ? List.of(t0) : java.util.Collections.singletonList(null);
        }
        if (n == 2) {
            GpuTexture t0 = views.get(0).texture();
            GpuTexture t1 = views.get(1).texture();
            if (t0 != null && t1 != null) {
                return List.of(t0, t1);
            }
        }
        ArrayList<GpuTexture> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(views.get(i).texture());
        }
        return out;
    }

    /** {@code HEAD_VETO} on {@code FrontendRenderPass.setPipeline}. */
    public static boolean shouldSkipFeSetPipeline(Object boundPipeline, CompiledRenderPipeline pipeline) {
        if (RenderAccelState.stateDedup && !RenderAccelState.DISABLE_FE_DEDUP
            && boundPipeline != null && boundPipeline == pipeline) {
            RenderAccelState.fePipelineSkipped++;
            return true;
        }
        return false;
    }

    /**
     * Replaces {@code this.uniforms.forEach(this::setUniform)} in
     * {@code FrontendRenderPass.setPipeline}. Re-pushes active uniforms to {@code backend}
     * without re-inserting every entry into {@code this.uniforms} or traversing the
     * {@code Object2IntMaps$UnmodifiableMap} wrapper when uniform names are unique.
     */
    public static void repushFeUniforms(
        HashMap<String, Object> uniforms,
        FrontendRenderPipeline pipeline,
        RenderPassBackend backend
    ) {
        if (uniforms.isEmpty() || pipeline == null) {
            return;
        }
        Object2IntMap<String> indices = pipeline.uniformIndices();
        if (RenderAccelState.stateDedup && !RenderAccelState.DISABLE_FE_DEDUP) {
            List<CompiledRenderPipeline.CreateInfo.Uniform> pipeUniforms = pipeline.uniforms();
            int n = pipeUniforms.size();
            if (n == 0) {
                return;
            }
            if (indices.size() == n) {
                for (int i = 0; i < n; i++) {
                    CompiledRenderPipeline.CreateInfo.Uniform u = pipeUniforms.get(i);
                    Object val = uniforms.get(u.name());
                    if (val != null) {
                        int binding = u.binding();
                        if (binding != -1) {
                            backend.setUniform(binding, val);
                        }
                    }
                }
                RenderAccelState.feUniformRepushFast++;
                return;
            }
        }
        for (Map.Entry<String, Object> e : uniforms.entrySet()) {
            int idx = indices.getOrDefault(e.getKey(), -1);
            if (idx != -1) {
                backend.setUniform(idx, e.getValue());
            }
        }
    }

    /** {@code HEAD_VETO} on {@code FrontendRenderPass.setUniform(String, GpuTextureView)}. */
    public static boolean shouldSkipFeSetUniformView(
        HashMap<String, Object> uniforms, String name, GpuTextureView view
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FE_DEDUP) {
            return false;
        }
        if (uniforms.get(name) == view) {
            RenderAccelState.feUniformSkipped++;
            return true;
        }
        return false;
    }

    /** {@code HEAD_VETO} on {@code FrontendRenderPass.setUniform(String, GpuTextureView, GpuSampler)}. */
    public static boolean shouldSkipFeSetUniformSampler(
        HashMap<String, Object> uniforms, String name, GpuTextureView view, GpuSampler sampler
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FE_DEDUP) {
            return false;
        }
        if (view == null && sampler == null) {
            if (uniforms.get(name) == null) {
                RenderAccelState.feUniformSkipped++;
                return true;
            }
            return false;
        }
        if (view == null || sampler == null) {
            return false; // Let vanilla throw IllegalArgumentException.
        }
        Object prev = uniforms.get(name);
        if (prev instanceof TextureViewAndSampler tvs && tvs.view() == view && tvs.sampler() == sampler) {
            RenderAccelState.feUniformSkipped++;
            return true;
        }
        return false;
    }

    /** {@code HEAD_VETO} on {@code FrontendRenderPass.setUniform(String, GpuBuffer)}. */
    public static boolean shouldSkipFeSetUniformBuffer(
        HashMap<String, Object> uniforms, String name, GpuBuffer buffer
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FE_DEDUP || buffer == null) {
            return false;
        }
        Object prev = uniforms.get(name);
        if (prev instanceof GpuBufferSlice s && s.buffer() == buffer && s.offset() == 0L && s.length() == buffer.size()) {
            RenderAccelState.feUniformSkipped++;
            return true;
        }
        return false;
    }

    /** {@code HEAD_VETO} on {@code FrontendRenderPass.setUniform(String, GpuBufferSlice)}. */
    public static boolean shouldSkipFeSetUniformSlice(
        HashMap<String, Object> uniforms, String name, GpuBufferSlice slice
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FE_DEDUP || slice == null) {
            return false;
        }
        Object prev = uniforms.get(name);
        if (prev instanceof GpuBufferSlice s
            && s.buffer() == slice.buffer()
            && s.offset() == slice.offset()
            && s.length() == slice.length()) {
            RenderAccelState.feUniformSkipped++;
            return true;
        }
        return false;
    }

    // =========================================================================
    // Texture-write invalidation for water_mask and targets.sky caches
    // =========================================================================

    private static GpuTexture clearedWaterMaskTex;
    private static boolean frameHasWaterMask = true;

    private static GpuTexture cachedSkyTex;
    private static GpuTexture pendingSkyTex;

    /** {@code HEAD} on {@code FrontendCommandEncoder.createRenderPass}. */
    public static void onFrontendCreateRenderPass(RenderPassDescriptor desc) {
        if ((clearedWaterMaskTex == null && cachedSkyTex == null) || desc == null) {
            return;
        }
        List<RenderPassDescriptor.Attachment> atts = desc.attachments();
        for (int i = 0, n = atts.size(); i < n; i++) {
            GpuTextureView v = atts.get(i).textureView();
            if (v != null) {
                onTextureWritten(v.texture());
            }
        }
    }

    /** {@code HEAD} on {@code FrontendCommandEncoder} color-clear / texture-write methods. */
    public static void onTextureWritten(GpuTexture tex) {
        if (tex == null) {
            return;
        }
        if (tex == clearedWaterMaskTex) {
            clearedWaterMaskTex = null;
        }
        if (tex == cachedSkyTex) {
            cachedSkyTex = null;
        }
    }

    /** {@code HEAD} on {@code RenderTargetDescriptor.free(RenderTarget)}. */
    public static void onRenderTargetFree(RenderTarget rt) {
        if (rt != null) {
            onTextureWritten(rt.getColorTexture());
        }
    }

    // =========================================================================
    // (a) Dead full-screen clears (water_mask, render3dHud, pre-GUI, OIT clouds)
    // =========================================================================

    private static boolean deadClearsEnabled() {
        return RenderAccelState.stateDedup && !RenderAccelState.DISABLE_DEAD_CLEARS;
    }

    /** {@code HEAD} on {@code LevelRenderer.addMainPass}. */
    public static void onAddMainPass(FeatureRenderDispatcher.PreparedFrame preparedFrame) {
        frameHasWaterMask = preparedFrame == null || preparedFrame.hasAnyWaterMask();
    }

    private static final long WORLD_DEPTH_HOOKS_MASK =
        HostAbi.HOOK_WORLD_POST
            | HostAbi.HOOK_WORLD_RENDER_INSTANCED
            | HostAbi.HOOK_WORLD_SHADOW
            | HostAbi.HOOK_WORLD_GBUFFER
            | HostAbi.HOOK_WORLD_DEFERRED
            | HostAbi.HOOK_WORLD_TRANSLUCENT;

    /**
     * {@code REDIRECT_INVOKE} on {@code CommandEncoder.createRenderPass} inside
     * {@code LevelRenderer.lambda$addMainPass$0}. Switches the {@code main} color attachment's
     * load op from {@code CLEAR} to {@code DONT_CARE} when {@code improvedFog && shouldRenderSky}
     * (every pixel is overwritten by opaque geometry or {@code blitSky}), and switches the
     * {@code main} depth attachment's store op to {@code DONT_CARE} when nothing reads world
     * depth after the {@code main} pass closes.
     */
    public static RenderPass createMainRenderPass(
        CommandEncoder encoder,
        Supplier<String> label,
        RenderPassLayout layout,
        GpuTextureView colorView,
        Optional<Vector4fc> clearColor,
        GpuTextureView depthView,
        OptionalDouble clearDepth,
        FeatureRenderDispatcher.PreparedFrame preparedFrame,
        boolean useImprovedTransparency,
        boolean hasAlwaysOnTopGizmos,
        boolean hasPostEffectsArg,
        boolean shouldRenderSky,
        OptionsRenderState opts,
        LevelRenderState lrs,
        GameRenderer gameRenderer,
        boolean rendersEntityOutline
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_MAIN_LOAD_STORE
            || colorView == null || depthView == null) {
            return encoder.createRenderPass(label, layout, colorView, clearColor, depthView, clearDepth);
        }
        boolean skipColorClear = opts != null && opts.improvedFog && shouldRenderSky
            && (lrs == null || !lrs.renderWireframeTerrain)
            && clearColor != null && clearColor.isPresent();
        boolean skipDepthStore = !useImprovedTransparency
            && !hasPostEffectsArg
            && !rendersEntityOutline
            && !hasAlwaysOnTopGizmos
            && preparedFrame != null && !preparedFrame.hasAnySeeThrough()
            && !hasActivePostEffects(gameRenderer)
            && !hasActiveWorldDepthHooks()
            && !RenderAccelState.opaqueDepthCaptureArmed
            && clearDepth != null && clearDepth.isPresent();
        if (!skipColorClear && !skipDepthStore) {
            return encoder.createRenderPass(label, layout, colorView, clearColor, depthView, clearDepth);
        }
        RenderPassDescriptor.Builder b = RenderPassDescriptor.builder(label, layout);
        if (skipColorClear) {
            b.withAttachmentDontLoad(colorView);
            RenderAccelState.mainColorClearsSkipped++;
        } else if (clearColor != null && clearColor.isPresent()) {
            b.withAttachment(colorView, clearColor.get());
        } else {
            b.withAttachment(colorView);
        }
        if (skipDepthStore) {
            b.withAttachmentDontStore(depthView, (float) clearDepth.getAsDouble());
            RenderAccelState.mainDepthStoresSkipped++;
        } else if (clearDepth != null && clearDepth.isPresent()) {
            b.withAttachment(depthView, (float) clearDepth.getAsDouble());
        } else {
            b.withAttachment(depthView);
        }
        RenderPass.RenderArea area =
            new RenderPass.RenderArea(0, 0, colorView.getWidth(0), colorView.getHeight(0));
        return encoder.createRenderPass(b.build(area));
    }

    private static boolean hasActivePostEffects(GameRenderer gr) {
        // Note: GameRenderer.END_OF_FRAME_POST_EFFECT is always added to requestedPostEffects;
        // preparePostEffects filters valid chains into appliedPostEffects before renderLevel.
        return gr == null
            || !gr.getAppliedPostEffects().isEmpty()
            || gr.spectatedEntityPostEffect() != null;
    }

    private static boolean hasActiveWorldDepthHooks() {
        long mask = MarrowBridge.activeHooksMask;
        HostCoreRuntime rt = HostCoreAgent.Boot.activeRuntime();
        if (rt != null) {
            mask |= rt.activeHooksMask();
        }
        return (mask & WORLD_DEPTH_HOOKS_MASK) != 0L;
    }

    /** {@code REDIRECT_INVOKE} on {@code CommandEncoder.clearColorTexture} in {@code RenderTargetDescriptor.prepare}. */
    public static void maybeClearPreparedColor(CommandEncoder encoder, GpuTexture tex, Vector4fc color) {
        boolean isWaterMaskClear = tex != null && color != null
            && tex.getFormat() == GpuFormat.R32_FLOAT
            && Float.floatToRawIntBits(color.x()) == 0xBF80_0000; // -1.0f
        if (isWaterMaskClear && deadClearsEnabled() && !frameHasWaterMask
            && tex == clearedWaterMaskTex && !tex.isClosed()) {
            RenderAccelState.clearsSkipped++;
            return;
        }
        encoder.clearColorTexture(tex, color);
        if (isWaterMaskClear && deadClearsEnabled()) {
            clearedWaterMaskTex = tex;
        }
    }

    /** {@code REDIRECT_INVOKE} on {@code CommandEncoder.clearDepthTexture} in {@code GameRenderer.render3dHud}. */
    public static void maybeClear3dHudDepth(
        CommandEncoder encoder,
        GpuTexture depthTex,
        double depth,
        CameraRenderState cam,
        PlayerRenderState player,
        OptionsRenderState opts,
        boolean hasPostEffects,
        GameRenderState grs,
        Minecraft mc
    ) {
        if (deadClearsEnabled() && !hasPostEffects && cam != null && player != null && opts != null && grs != null) {
            boolean hudHidden = grs.guiRenderState.isHudHidden;
            boolean sleeping = cam.entityRenderState.isSleeping;
            boolean willRenderHand = !cam.isPanoramicMode
                && player.hasPlayer
                && grs.optionsRenderState.cameraType.isFirstPerson()
                && !sleeping
                && !hudHidden
                && (mc == null || mc.gameMode == null || mc.gameMode.getPlayerMode() != GameType.SPECTATOR);
            boolean willRenderScreenEffects =
                (!sleeping && player.hasPlayer && player.avatarRenderState != null
                    && (player.blockOverlay != null
                        || (cam.isFirstPerson && !player.avatarRenderState.isSpectator
                            && (player.waterOverlay != null || player.isOnFire))))
                || (!hudHidden && player.itemActivation != null);
            boolean willRenderCrosshair = grs.levelRenderState.render3dCrosshair
                && opts.cameraType.isFirstPerson()
                && !hudHidden;
            if (!willRenderHand && !willRenderScreenEffects && !willRenderCrosshair) {
                RenderAccelState.clearsSkipped++;
                return;
            }
        }
        encoder.clearDepthTexture(depthTex, depth);
    }

    /** {@code REDIRECT_INVOKE} on {@code CommandEncoder.clearDepthTexture} in {@code GameRenderer.render()}. */
    public static void maybeClearPreGuiDepth(CommandEncoder encoder, GpuTexture depthTex, double depth) {
        // GuiRenderer.executeDrawRange, CubeMap.render, and Marrow's 2D UI pipeline are all COLOR_ONLY;
        // GuiItemAtlas and PictureInPicture renderers own separate depth textures.
        if (deadClearsEnabled()) {
            RenderAccelState.clearsSkipped++;
            return;
        }
        encoder.clearDepthTexture(depthTex, depth);
    }

    /** {@code REDIRECT_INVOKE} on {@code CommandEncoder.clearColorAndDepthTextures} in {@code LevelRenderer.lambda$addCloudsPass$0}. */
    public static void maybeClearUnusedOitClouds(
        CommandEncoder encoder, GpuTexture colorTex, Vector4fc color, GpuTexture depthTex, double depth
    ) {
        if (deadClearsEnabled()) {
            RenderAccelState.clearsSkipped++;
            return;
        }
        encoder.clearColorAndDepthTextures(colorTex, color, depthTex, depth);
    }

    /** {@code REDIRECT_INVOKE} on {@code GameRenderer.useImprovedTransparency()} in {@code LevelRenderer.getImprovedFogTextures}. */
    public static boolean shouldAttachCloudsInFog(
        GameRenderer gameRenderer, OptionsRenderState opts, LevelRenderState lrs
    ) {
        if (!gameRenderer.useImprovedTransparency()) {
            return false;
        }
        if (deadClearsEnabled() && opts != null && lrs != null) {
            return opts.cloudStatus != CloudStatus.OFF && ARGB.alpha(lrs.cloudColor) > 0;
        }
        return true;
    }

    // =========================================================================
    // (b) ProjectionMatrixBuffer.writeBuffer(Matrix4f) dedup
    // =========================================================================

    private static final WeakHashMap<ProjectionMatrixBuffer, int[]> PROJ_BITS = new WeakHashMap<>();
    private static final WeakHashMap<GpuBufferSlice, int[]> SLICE_PROJ_BITS = new WeakHashMap<>();
    private static ProjectionMatrixBuffer lastPmb;
    private static int[] lastPmbBits;
    private static GpuBufferSlice lastProjSlice;
    private static int[] lastProjSliceBits;

    /** {@code HEAD_OVERRIDE_REF} on {@code ProjectionMatrixBuffer.writeBuffer(Matrix4f)}. */
    public static GpuBufferSlice maybeSkipProjectionWrite(
        ProjectionMatrixBuffer self, Matrix4f mat, GpuBufferSlice slice
    ) {
        boolean dedup = RenderAccelState.stateDedup && !RenderAccelState.DISABLE_UBO_DEDUP;
        boolean trackForSky = RenderAccelState.stateDedup && !RenderAccelState.DISABLE_SKY_CACHE;
        boolean trackForTerrain = TerrainShaderAccel.terrainMvpActive || RenderpearlTerrainAccel.terrainDrawEnabled;
        if ((!dedup && !trackForSky && !trackForTerrain) || self == null || mat == null || slice == null) {
            if (self != null && !PROJ_BITS.isEmpty()) {
                onProjectionBufferClose(self, slice);
            }
            return null;
        }
        int[] bits = (self == lastPmb) ? lastPmbBits : PROJ_BITS.get(self);
        if (bits != null && matrixMatches(bits, mat)) {
            lastPmb = self;
            lastPmbBits = bits;
            lastProjSlice = slice;
            lastProjSliceBits = bits;
            if (dedup) {
                RenderAccelState.uboWritesSkipped++;
                return slice;
            }
            return null;
        }
        if (bits == null) {
            bits = new int[16];
            PROJ_BITS.put(self, bits);
            SLICE_PROJ_BITS.put(slice, bits);
        }
        storeMatrix(bits, mat);
        lastPmb = self;
        lastPmbBits = bits;
        lastProjSlice = slice;
        lastProjSliceBits = bits;
        return null;
    }

    /**
     * Copies the exact {@code Matrix4f} most recently written to the currently bound
     * {@link RenderSystem#getProjectionMatrixBuffer()} into {@code out}.
     * Returns {@code false} if that slice has not been observed yet.
     */
    public static boolean copyCurrentProjectionMatrix(Matrix4f out) {
        if (out == null) {
            return false;
        }
        GpuBufferSlice slice = RenderSystem.getProjectionMatrixBuffer();
        if (slice == null) {
            return false;
        }
        int[] b = (slice == lastProjSlice) ? lastProjSliceBits : SLICE_PROJ_BITS.get(slice);
        if (b == null) {
            return false;
        }
        out.set(
            Float.intBitsToFloat(b[0]), Float.intBitsToFloat(b[1]),
            Float.intBitsToFloat(b[2]), Float.intBitsToFloat(b[3]),
            Float.intBitsToFloat(b[4]), Float.intBitsToFloat(b[5]),
            Float.intBitsToFloat(b[6]), Float.intBitsToFloat(b[7]),
            Float.intBitsToFloat(b[8]), Float.intBitsToFloat(b[9]),
            Float.intBitsToFloat(b[10]), Float.intBitsToFloat(b[11]),
            Float.intBitsToFloat(b[12]), Float.intBitsToFloat(b[13]),
            Float.intBitsToFloat(b[14]), Float.intBitsToFloat(b[15])
        );
        return true;
    }

    /** {@code HEAD} on {@code ProjectionMatrixBuffer.close()}. */
    public static void onProjectionBufferClose(ProjectionMatrixBuffer self, GpuBufferSlice slice) {
        PROJ_BITS.remove(self);
        if (slice != null) {
            SLICE_PROJ_BITS.remove(slice);
        }
        if (lastPmb == self) {
            lastPmb = null;
            lastPmbBits = null;
        }
        if (lastProjSlice == slice) {
            lastProjSlice = null;
            lastProjSliceBits = null;
        }
    }

    private static boolean matrixMatches(int[] b, Matrix4fc m) {
        return b[0] == Float.floatToRawIntBits(m.m00())
            && b[1] == Float.floatToRawIntBits(m.m01())
            && b[2] == Float.floatToRawIntBits(m.m02())
            && b[3] == Float.floatToRawIntBits(m.m03())
            && b[4] == Float.floatToRawIntBits(m.m10())
            && b[5] == Float.floatToRawIntBits(m.m11())
            && b[6] == Float.floatToRawIntBits(m.m12())
            && b[7] == Float.floatToRawIntBits(m.m13())
            && b[8] == Float.floatToRawIntBits(m.m20())
            && b[9] == Float.floatToRawIntBits(m.m21())
            && b[10] == Float.floatToRawIntBits(m.m22())
            && b[11] == Float.floatToRawIntBits(m.m23())
            && b[12] == Float.floatToRawIntBits(m.m30())
            && b[13] == Float.floatToRawIntBits(m.m31())
            && b[14] == Float.floatToRawIntBits(m.m32())
            && b[15] == Float.floatToRawIntBits(m.m33());
    }

    private static void storeMatrix(int[] b, Matrix4fc m) {
        b[0] = Float.floatToRawIntBits(m.m00());
        b[1] = Float.floatToRawIntBits(m.m01());
        b[2] = Float.floatToRawIntBits(m.m02());
        b[3] = Float.floatToRawIntBits(m.m03());
        b[4] = Float.floatToRawIntBits(m.m10());
        b[5] = Float.floatToRawIntBits(m.m11());
        b[6] = Float.floatToRawIntBits(m.m12());
        b[7] = Float.floatToRawIntBits(m.m13());
        b[8] = Float.floatToRawIntBits(m.m20());
        b[9] = Float.floatToRawIntBits(m.m21());
        b[10] = Float.floatToRawIntBits(m.m22());
        b[11] = Float.floatToRawIntBits(m.m23());
        b[12] = Float.floatToRawIntBits(m.m30());
        b[13] = Float.floatToRawIntBits(m.m31());
        b[14] = Float.floatToRawIntBits(m.m32());
        b[15] = Float.floatToRawIntBits(m.m33());
    }

    // =========================================================================
    // (c) GlobalSettingsUniform.update(...) dedup
    // =========================================================================

    private static GlobalSettingsUniform lastGsu;
    private static int gsuFx, gsuFy, gsuFz, gsuDx, gsuDy, gsuDz;
    private static int gsuGlint, gsuTime, gsuW, gsuH, gsuBlur;
    private static boolean gsuFlag;

    /** {@code HEAD_VETO} on {@code GlobalSettingsUniform.update}. */
    public static boolean shouldSkipGlobalSettingsUpdate(
        GlobalSettingsUniform self,
        GpuBuffer buffer,
        int width,
        int height,
        double glintStrength,
        long gameTime,
        float partialTick,
        int menuBlurRadius,
        Vec3 cameraPos,
        boolean flag
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_UBO_DEDUP || cameraPos == null) {
            lastGsu = null;
            return false;
        }
        int fx = Mth.floor(cameraPos.x);
        int fy = Mth.floor(cameraPos.y);
        int fz = Mth.floor(cameraPos.z);
        int dx = Float.floatToRawIntBits((float) (fx - cameraPos.x));
        int dy = Float.floatToRawIntBits((float) (fy - cameraPos.y));
        int dz = Float.floatToRawIntBits((float) (fz - cameraPos.z));
        int glint = Float.floatToRawIntBits((float) glintStrength);
        int time = Float.floatToRawIntBits(((float) (gameTime % 24000L) + partialTick) / 24000.0f);
        if (lastGsu == self
            && gsuFx == fx && gsuFy == fy && gsuFz == fz
            && gsuDx == dx && gsuDy == dy && gsuDz == dz
            && gsuGlint == glint && gsuTime == time
            && gsuW == width && gsuH == height
            && gsuBlur == menuBlurRadius && gsuFlag == flag) {
            RenderSystem.setGlobalSettingsUniform(buffer);
            RenderAccelState.uboWritesSkipped++;
            return true;
        }
        lastGsu = self;
        gsuFx = fx;
        gsuFy = fy;
        gsuFz = fz;
        gsuDx = dx;
        gsuDy = dy;
        gsuDz = dz;
        gsuGlint = glint;
        gsuTime = time;
        gsuW = width;
        gsuH = height;
        gsuBlur = menuBlurRadius;
        gsuFlag = flag;
        return false;
    }

    /** {@code HEAD} on {@code GlobalSettingsUniform.close()}. */
    public static void onGlobalSettingsClose(GlobalSettingsUniform self) {
        if (lastGsu == self) {
            lastGsu = null;
        }
    }

    // =========================================================================
    // (d) CloudRenderer.endFrame() skip when clouds did not prepare/render
    // =========================================================================

    private static boolean cloudUboUsed;

    /** {@code HEAD} on {@code CloudRenderer.prepare(...)} and {@code CloudRenderer.render(...)}. */
    public static void onCloudUboUsed() {
        cloudUboUsed = true;
    }

    /** {@code HEAD_VETO} on {@code CloudRenderer.endFrame()}. */
    public static boolean shouldSkipCloudEndFrame() {
        if (RenderAccelState.stateDedup && !RenderAccelState.DISABLE_CLOUD_UBO && !cloudUboUsed) {
            RenderAccelState.cloudRotatesSkipped++;
            return true;
        }
        cloudUboUsed = false;
        return false;
    }

    // =========================================================================
    // (e) SDLEventHandler.pollEvents() persistent SDL_Event
    // =========================================================================

    private static SDL_Event sharedSdlEvent;
    private static Thread sdlEventOwner;
    private static boolean sdlEventInUse;

    /** {@code REDIRECT_INVOKE} on {@code SDL_Event.malloc()} in {@code SDLEventHandler.pollEvents()}. */
    public static SDL_Event acquireSdlEvent() {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_SDL_EVENT) {
            return SDL_Event.malloc();
        }
        Thread cur = Thread.currentThread();
        if (sdlEventOwner == null) {
            sdlEventOwner = cur;
        }
        if (sdlEventOwner != cur || sdlEventInUse) {
            return SDL_Event.malloc();
        }
        SDL_Event ev = sharedSdlEvent;
        if (ev == null) {
            ev = SDL_Event.malloc();
            sharedSdlEvent = ev;
        } else {
            RenderAccelState.sdlEventReuses++;
        }
        sdlEventInUse = true;
        return ev;
    }

    /** {@code REDIRECT_INVOKE} on {@code SDL_Event.close()} in {@code SDLEventHandler.pollEvents()}. */
    public static void releaseSdlEvent(SDL_Event ev) {
        if (ev == sharedSdlEvent && ev != null) {
            sdlEventInUse = false;
            return;
        }
        if (ev != null) {
            ev.close();
        }
    }

    // =========================================================================
    // (f) targets.sky caching (improvedFog=true, exact bit-identical snapshot)
    // =========================================================================

    private static SkyRenderer cachedSkyRenderer;
    private static int cachedSkyW, cachedSkyH;
    private static boolean cachedShouldRenderSky;
    private static final int[] cachedSkyMv = new int[16];
    private static final int[] cachedSkyProj = new int[16];
    private static final int[] cachedSkyFloats = new int[27];
    private static DimensionType.Skybox cachedSkybox;
    private static MoonPhase cachedMoonPhase;
    private static boolean cachedHasOccluder;
    private static boolean cachedBossFog;
    private static boolean cachedHasSunrise;
    private static boolean cachedHasSkyColor;
    private static final int[] scratchSkyFloats = new int[27];

    private static boolean computeShouldRenderSky(LevelRenderState lrs) {
        CameraRenderState cam = lrs.cameraRenderState;
        if (cam.fogData.shouldCreateBossFog) {
            return false;
        }
        FogType ft = cam.fogType;
        if (ft == FogType.POWDER_SNOW || ft == FogType.LAVA || cam.entityRenderState.doesMobEffectBlockSky) {
            return false;
        }
        return lrs.skyRenderState.skybox != DimensionType.Skybox.NONE;
    }

    /** {@code HEAD_VETO} on {@code LevelRenderer.lambda$addSkyPass$0}. */
    public static boolean shouldSkipSkyPass(
        GpuBufferSlice fogBuffer,
        LevelTargetBundle targets,
        LevelRenderState lrs,
        SkyRenderer skyRenderer
    ) {
        pendingSkyTex = null;
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_SKY_CACHE
            || targets == null || targets.sky == null || lrs == null) {
            return false;
        }
        RenderTarget skyRt = targets.sky.get();
        GpuTexture skyTex = skyRt != null ? skyRt.getColorTexture() : null;
        if (skyTex == null || skyTex.isClosed()) {
            return false;
        }
        FogData fog = lrs.cameraRenderState.fogData;
        Vector4f fc = fog.color;
        if (fc == null) {
            return false;
        }
        int w = skyTex.getWidth(0);
        int h = skyTex.getHeight(0);
        if (!computeShouldRenderSky(lrs)) {
            return checkNoSkyCache(skyTex, skyRenderer, w, h, fc);
        }
        if (skyRenderer == null) {
            return false;
        }
        GpuBufferSlice projSlice = RenderSystem.getProjectionMatrixBuffer();
        int[] projBits = (projSlice == lastProjSlice) ? lastProjSliceBits : SLICE_PROJ_BITS.get(projSlice);
        if (projBits == null) {
            cachedSkyTex = null;
            RenderAccelState.skyCacheMisses++;
            return false;
        }
        Matrix4fc mv = RenderSystem.getModelViewStack();
        SkyRenderState s = lrs.skyRenderState;
        fillSkyFloats(scratchSkyFloats, fog, fc, s);
        if (skyCacheMatches(skyTex, skyRenderer, w, h, fog, s, projBits, mv)) {
            RenderSystem.setShaderFog(fogBuffer);
            RenderAccelState.skyCacheHits++;
            return true;
        }
        storeSkyCache(skyTex, skyRenderer, w, h, fog, s, projBits, mv);
        RenderAccelState.skyCacheMisses++;
        return false;
    }

    private static boolean checkNoSkyCache(
        GpuTexture skyTex, SkyRenderer skyRenderer, int w, int h, Vector4f fc
    ) {
        int fc0 = Float.floatToRawIntBits(fc.x);
        int fc1 = Float.floatToRawIntBits(fc.y);
        int fc2 = Float.floatToRawIntBits(fc.z);
        int fc3 = Float.floatToRawIntBits(fc.w);
        if (cachedSkyTex == skyTex && cachedSkyW == w && cachedSkyH == h
            && !cachedShouldRenderSky
            && cachedSkyFloats[0] == fc0 && cachedSkyFloats[1] == fc1
            && cachedSkyFloats[2] == fc2 && cachedSkyFloats[3] == fc3) {
            RenderAccelState.skyCacheHits++;
            return true;
        }
        cachedSkyTex = null;
        cachedSkyRenderer = skyRenderer;
        cachedSkyW = w;
        cachedSkyH = h;
        cachedShouldRenderSky = false;
        cachedSkyFloats[0] = fc0;
        cachedSkyFloats[1] = fc1;
        cachedSkyFloats[2] = fc2;
        cachedSkyFloats[3] = fc3;
        pendingSkyTex = skyTex;
        RenderAccelState.skyCacheMisses++;
        return false;
    }

    private static void fillSkyFloats(int[] f, FogData fog, Vector4f fc, SkyRenderState s) {
        f[0] = Float.floatToRawIntBits(fc.x);
        f[1] = Float.floatToRawIntBits(fc.y);
        f[2] = Float.floatToRawIntBits(fc.z);
        f[3] = Float.floatToRawIntBits(fc.w);
        f[4] = Float.floatToRawIntBits(fog.environmentalStart);
        f[5] = Float.floatToRawIntBits(fog.renderDistanceStart);
        f[6] = Float.floatToRawIntBits(fog.environmentalEnd);
        f[7] = Float.floatToRawIntBits(fog.renderDistanceEnd);
        f[8] = Float.floatToRawIntBits(fog.skyEnd);
        f[9] = Float.floatToRawIntBits(fog.cloudEnd);
        f[10] = Float.floatToRawIntBits(s.occluderStartAngle);
        f[11] = Float.floatToRawIntBits(s.occluderEndAngle);
        f[12] = Float.floatToRawIntBits(s.sunAngle);
        f[13] = Float.floatToRawIntBits(s.moonAngle);
        f[14] = Float.floatToRawIntBits(s.starAngle);
        f[15] = Float.floatToRawIntBits(s.rainBrightness);
        f[16] = Float.floatToRawIntBits(s.starBrightness);
        Vector4fc sr = s.sunriseAndSunsetColor;
        f[17] = sr != null ? Float.floatToRawIntBits(sr.x()) : 0;
        f[18] = sr != null ? Float.floatToRawIntBits(sr.y()) : 0;
        f[19] = sr != null ? Float.floatToRawIntBits(sr.z()) : 0;
        f[20] = sr != null ? Float.floatToRawIntBits(sr.w()) : 0;
        Vector3fc sc = s.skyColor;
        f[21] = sc != null ? Float.floatToRawIntBits(sc.x()) : 0;
        f[22] = sc != null ? Float.floatToRawIntBits(sc.y()) : 0;
        f[23] = sc != null ? Float.floatToRawIntBits(sc.z()) : 0;
        f[24] = Float.floatToRawIntBits(s.endFlashIntensity);
        f[25] = Float.floatToRawIntBits(s.endFlashXAngle);
        f[26] = Float.floatToRawIntBits(s.endFlashYAngle);
    }

    private static boolean skyCacheMatches(
        GpuTexture skyTex, SkyRenderer skyRenderer, int w, int h,
        FogData fog, SkyRenderState s, int[] projBits, Matrix4fc mv
    ) {
        return cachedSkyTex == skyTex
            && cachedSkyRenderer == skyRenderer
            && cachedSkyW == w && cachedSkyH == h
            && cachedShouldRenderSky
            && cachedSkybox == s.skybox
            && cachedMoonPhase == s.moonPhase
            && cachedHasOccluder == s.hasSkyOccluder
            && cachedBossFog == fog.shouldCreateBossFog
            && cachedHasSunrise == (s.sunriseAndSunsetColor != null)
            && cachedHasSkyColor == (s.skyColor != null)
            && Arrays.equals(cachedSkyFloats, scratchSkyFloats)
            && Arrays.equals(cachedSkyProj, projBits)
            && matrixMatches(cachedSkyMv, mv);
    }

    private static void storeSkyCache(
        GpuTexture skyTex, SkyRenderer skyRenderer, int w, int h,
        FogData fog, SkyRenderState s, int[] projBits, Matrix4fc mv
    ) {
        cachedSkyTex = null;
        cachedSkyRenderer = skyRenderer;
        cachedSkyW = w;
        cachedSkyH = h;
        cachedShouldRenderSky = true;
        cachedSkybox = s.skybox;
        cachedMoonPhase = s.moonPhase;
        cachedHasOccluder = s.hasSkyOccluder;
        cachedBossFog = fog.shouldCreateBossFog;
        cachedHasSunrise = s.sunriseAndSunsetColor != null;
        cachedHasSkyColor = s.skyColor != null;
        System.arraycopy(scratchSkyFloats, 0, cachedSkyFloats, 0, scratchSkyFloats.length);
        System.arraycopy(projBits, 0, cachedSkyProj, 0, 16);
        storeMatrix(cachedSkyMv, mv);
        pendingSkyTex = skyTex;
    }

    /** {@code TAIL} on {@code LevelRenderer.lambda$addSkyPass$0}. */
    public static void commitSkyCache() {
        GpuTexture tex = pendingSkyTex;
        if (tex != null) {
            pendingSkyTex = null;
            cachedSkyTex = tex;
        }
    }

    // =========================================================================
    // (g) BLIT_SKY writeDepth = false (screentriangle writes z=0.0 with >= on 0.0-cleared depth)
    // =========================================================================

    private static RenderPipeline blitSkyNoDepthWrite;

    /** {@code REDIRECT_INVOKE} on {@code RenderSystem.getCompiledPipeline} in {@code LevelRenderer.blitSky}. */
    public static CompiledRenderPipeline getBlitSkyPipeline(
        RenderPipeline pipeline, RenderPassLayout.Subpass subpass
    ) {
        if (RenderAccelState.stateDedup && !RenderAccelState.DISABLE_BLIT_SKY_DEPTH
            && pipeline == RenderPipelines.BLIT_SKY) {
            RenderPipeline p = blitSkyNoDepthWrite;
            if (p == null) {
                p = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                    .withLocation("pipeline/blit_sky_no_depth_write")
                    .withVertexShader("core/screentriangle")
                    .withFragmentShader("core/blit_screen")
                    .withBindGroupLayout(BindGroupLayouts.IN_SAMPLER)
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                    .withColorTargetState(ColorTargetState.DEFAULT)
                    .build();
                blitSkyNoDepthWrite = p;
            }
            return RenderSystem.getCompiledPipeline(p, subpass);
        }
        return RenderSystem.getCompiledPipeline(pipeline, subpass);
    }

    // =========================================================================
    // (h) Lightmap.render dedup
    // =========================================================================

    private static Lightmap lastLightmap;
    private static final int[] lastLightmapBits = new int[18];
    private static final int[] scratchLightmapBits = new int[18];

    /** {@code HEAD_VETO} on {@code Lightmap.render(LightmapRenderState)}. */
    public static boolean shouldSkipLightmapRender(Lightmap self, LightmapRenderState state) {
        Mc264DetachedCamera.onLightmapRender(state);
        if (state == null || !state.needsUpdate) {
            return false;
        }
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_LIGHTMAP_DEDUP
            || state.blockLightTint == null || state.skyLightColor == null
            || state.ambientColor == null || state.nightVisionColor == null) {
            lastLightmap = null;
            return false;
        }
        int[] b = scratchLightmapBits;
        b[0] = Float.floatToRawIntBits(state.skyFactor);
        b[1] = Float.floatToRawIntBits(state.blockFactor);
        b[2] = Float.floatToRawIntBits(state.nightVisionEffectIntensity);
        b[3] = Float.floatToRawIntBits(state.darknessEffectScale);
        b[4] = Float.floatToRawIntBits(state.bossOverlayWorldDarkening);
        b[5] = Float.floatToRawIntBits(state.brightness);
        b[6] = Float.floatToRawIntBits(state.blockLightTint.x());
        b[7] = Float.floatToRawIntBits(state.blockLightTint.y());
        b[8] = Float.floatToRawIntBits(state.blockLightTint.z());
        b[9] = Float.floatToRawIntBits(state.skyLightColor.x());
        b[10] = Float.floatToRawIntBits(state.skyLightColor.y());
        b[11] = Float.floatToRawIntBits(state.skyLightColor.z());
        b[12] = Float.floatToRawIntBits(state.ambientColor.x());
        b[13] = Float.floatToRawIntBits(state.ambientColor.y());
        b[14] = Float.floatToRawIntBits(state.ambientColor.z());
        b[15] = Float.floatToRawIntBits(state.nightVisionColor.x());
        b[16] = Float.floatToRawIntBits(state.nightVisionColor.y());
        b[17] = Float.floatToRawIntBits(state.nightVisionColor.z());
        if (lastLightmap == self && Arrays.equals(lastLightmapBits, b)) {
            RenderAccelState.lightmapSkipped++;
            return true;
        }
        lastLightmap = self;
        System.arraycopy(b, 0, lastLightmapBits, 0, b.length);
        return false;
    }

    /** {@code HEAD} on {@code Lightmap.close()}. */
    public static void onLightmapClose(Lightmap self) {
        if (lastLightmap == self) {
            lastLightmap = null;
        }
        clearMovingBlockCache();
    }

    // =========================================================================
    // (i) MovingBlockFeatureRenderer exact tessellation & renderer reuse cache
    // =========================================================================

    private static final int MB_CACHE_SLOTS = 64;
    private static final int MB_CACHE_MASK = MB_CACHE_SLOTS - 1;
    private static final int MB_MAX_QUADS = 128;

    private static final VarHandle VH_LLE_BLOCK;
    private static final VarHandle VH_LLE_SKY;
    private static final VarHandle VH_LE_STORAGE;
    private static final VarHandle VH_LLSS_VISIBLE;
    private static final boolean MB_LIGHT_HANDLES_OK;

    static {
        VarHandle lleBlock = null;
        VarHandle lleSky = null;
        VarHandle leStorage = null;
        VarHandle llssVis = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup base = MethodHandles.lookup();
            MethodHandles.Lookup lle = MethodHandles.privateLookupIn(LevelLightEngine.class, base);
            lleBlock = lle.findVarHandle(LevelLightEngine.class, "blockEngine", LightEngine.class);
            lleSky = lle.findVarHandle(LevelLightEngine.class, "skyEngine", LightEngine.class);
            MethodHandles.Lookup le = MethodHandles.privateLookupIn(LightEngine.class, base);
            leStorage = le.findVarHandle(LightEngine.class, "storage", LayerLightSectionStorage.class);
            MethodHandles.Lookup llss = MethodHandles.privateLookupIn(LayerLightSectionStorage.class, base);
            llssVis = llss.findVarHandle(LayerLightSectionStorage.class, "visibleSectionData", DataLayerStorageMap.class);
            ok = true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Fail open to vanilla tessellation if field layout is unavailable.
        }
        VH_LLE_BLOCK = lleBlock;
        VH_LLE_SKY = lleSky;
        VH_LE_STORAGE = leStorage;
        VH_LLSS_VISIBLE = llssVis;
        MB_LIGHT_HANDLES_OK = ok;
    }

    private static final class MovingBlockEntry {
        BlockState state;
        BlockStateModel model;
        BlockColors blockColors;
        boolean ao;
        long posLong;
        long seed;
        Object biome;
        CardinalLighting cardinalLighting;
        LevelLightEngine lightEngine;
        Object blockVis;
        Object skyVis;
        int count;
        float[] xyz;
        BakedQuad[] quads;
        short[] brightness;
        int[] lightCoords;
        int[] overlayAndColor;
    }

    private static final MovingBlockEntry[] MB_CACHE = new MovingBlockEntry[MB_CACHE_SLOTS];
    private static LevelLightEngine mbLastLightEngine;
    private static ModelBlockRenderer mbCachedRenderer;
    private static boolean mbCachedRendererAo;
    private static boolean mbCachedRendererCull;
    private static BlockColors mbCachedRendererColors;
    private static QuadInstance mbScratchQi;

    // Reusable miss-capture buffers (Render thread only).
    private static final float[] MB_CAP_XYZ = new float[MB_MAX_QUADS * 3];
    private static final BakedQuad[] MB_CAP_QUADS = new BakedQuad[MB_MAX_QUADS];
    private static final short[] MB_CAP_BRIGHT = new short[MB_MAX_QUADS * 4];
    private static final int[] MB_CAP_LIGHT = new int[MB_MAX_QUADS * 4];
    private static final int[] MB_CAP_OC = new int[MB_MAX_QUADS * 2];
    private static int mbCapCount;
    private static boolean mbCapOverflow;
    private static BlockQuadOutput mbCapDelegate;
    private static final BlockQuadOutput MB_CAP_OUTPUT = (x, y, z, quad, qi) -> {
        int i = mbCapCount;
        if (!mbCapOverflow) {
            if (i < MB_MAX_QUADS) {
                int p3 = i * 3;
                MB_CAP_XYZ[p3] = x;
                MB_CAP_XYZ[p3 + 1] = y;
                MB_CAP_XYZ[p3 + 2] = z;
                MB_CAP_QUADS[i] = quad;
                int p4 = i * 4;
                MB_CAP_BRIGHT[p4] = qi.getBrightness(0);
                MB_CAP_BRIGHT[p4 + 1] = qi.getBrightness(1);
                MB_CAP_BRIGHT[p4 + 2] = qi.getBrightness(2);
                MB_CAP_BRIGHT[p4 + 3] = qi.getBrightness(3);
                MB_CAP_LIGHT[p4] = qi.getLightCoords(0);
                MB_CAP_LIGHT[p4 + 1] = qi.getLightCoords(1);
                MB_CAP_LIGHT[p4 + 2] = qi.getLightCoords(2);
                MB_CAP_LIGHT[p4 + 3] = qi.getLightCoords(3);
                int p2 = i * 2;
                MB_CAP_OC[p2] = qi.overlayCoords();
                MB_CAP_OC[p2 + 1] = qi.getColor();
                mbCapCount = i + 1;
            } else {
                mbCapOverflow = true;
            }
        }
        mbCapDelegate.put(x, y, z, quad, qi);
    };

    /** Clears cached moving-block quads and the reused {@link ModelBlockRenderer} on level reset. */
    public static void clearMovingBlockCache() {
        Arrays.fill(MB_CACHE, null);
        mbLastLightEngine = null;
        mbCachedRenderer = null;
        mbCachedRendererColors = null;
    }

    /** {@code HEAD_VETO} on {@code MovingBlockFeatureRenderer.buildGroup}. */
    public static boolean shouldSkipEmptyMovingBlockGroup(List<?> submits) {
        return RenderAccelState.stateDedup && !RenderAccelState.DISABLE_MOVING_BLOCK
            && submits != null && submits.isEmpty();
    }

    /**
     * Reuses a single Render-thread {@link ModelBlockRenderer} for
     * {@code MovingBlockFeatureRenderer.buildGroup}. {@code ModelBlockRenderer.tesselateBlock}
     * resets its seed, parts list, and tint cache in a {@code finally} block.
     */
    public static ModelBlockRenderer acquireMovingBlockRenderer(boolean ao, boolean cull, BlockColors blockColors) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_MOVING_BLOCK
            || !RenderSystem.isOnRenderThread()) {
            return new ModelBlockRenderer(ao, cull, blockColors);
        }
        ModelBlockRenderer cached = mbCachedRenderer;
        if (cached != null && mbCachedRendererAo == ao && mbCachedRendererCull == cull
            && mbCachedRendererColors == blockColors) {
            return cached;
        }
        cached = new ModelBlockRenderer(ao, cull, blockColors);
        mbCachedRenderer = cached;
        mbCachedRendererAo = ao;
        mbCachedRendererCull = cull;
        mbCachedRendererColors = blockColors;
        return cached;
    }

    private static Object readVisibleLightData(LevelLightEngine engine, VarHandle engineHandle) {
        if (engine == null || engine == LevelLightEngine.EMPTY) {
            return null;
        }
        LightEngine<?, ?> sub = (LightEngine<?, ?>) engineHandle.get(engine);
        if (sub == null) {
            return null;
        }
        LayerLightSectionStorage<?> storage = (LayerLightSectionStorage<?>) VH_LE_STORAGE.get(sub);
        return storage != null ? VH_LLSS_VISIBLE.getVolatile(storage) : null;
    }

    /**
     * {@code REDIRECT_INVOKE} on {@code ModelBlockRenderer.tesselateBlock} inside
     * {@code MovingBlockFeatureRenderer.buildGroup}. Caches the exact emitted
     * {@code (x, y, z, BakedQuad, QuadInstance)} stream keyed on all inputs plus the immutable
     * copy-on-write {@code LayerLightSectionStorage.visibleSectionData} snapshots for block and
     * sky light, keeping output 100% bit-identical while skipping repeated AO light lookups.
     */
    public static void tesselateMovingBlock(
        ModelBlockRenderer renderer,
        BlockQuadOutput out,
        float ox,
        float oy,
        float oz,
        BlockAndTintGetter getter,
        BlockPos pos,
        BlockState state,
        BlockStateModel model,
        long seed,
        boolean ao,
        FeatureFrameContext ctx
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_MOVING_BLOCK
            || !MB_LIGHT_HANDLES_OK || ox != 0.0f || oy != 0.0f || oz != 0.0f
            || getter == null || getter.getClass() != MovingBlockRenderState.class
            || pos == null || state == null || model == null || ctx == null
            || mbCapDelegate != null || !RenderSystem.isOnRenderThread()) {
            renderer.tesselateBlock(out, ox, oy, oz, getter, pos, state, model, seed);
            return;
        }
        MovingBlockRenderState mrs = (MovingBlockRenderState) getter;
        LevelLightEngine le = mrs.lightEngine;
        if (le != null && le != LevelLightEngine.EMPTY && le.getClass() != LevelLightEngine.class) {
            renderer.tesselateBlock(out, ox, oy, oz, getter, pos, state, model, seed);
            return;
        }
        if (le != null && le != LevelLightEngine.EMPTY && le != mbLastLightEngine) {
            Arrays.fill(MB_CACHE, null);
            mbLastLightEngine = le;
        }
        Object blockVis = readVisibleLightData(le, VH_LLE_BLOCK);
        Object skyVis = readVisibleLightData(le, VH_LLE_SKY);
        BlockColors colors = ctx.blockColors();
        long posLong = pos.asLong();
        Object biome = mrs.biome;
        CardinalLighting card = mrs.cardinalLighting;

        int h = Long.hashCode(posLong) * 31 + System.identityHashCode(state);
        h = h * 31 + Long.hashCode(seed);
        h ^= (h >>> 16);
        int slot = h & MB_CACHE_MASK;

        MovingBlockEntry e = MB_CACHE[slot];
        if (e != null
            && e.state == state
            && e.model == model
            && e.blockColors == colors
            && e.ao == ao
            && e.posLong == posLong
            && e.seed == seed
            && e.biome == biome
            && e.lightEngine == le
            && e.blockVis == blockVis
            && e.skyVis == skyVis
            && Objects.equals(e.cardinalLighting, card)) {
            RenderAccelState.movingBlockHits++;
            QuadInstance qi = mbScratchQi;
            if (qi == null) {
                qi = new QuadInstance();
                mbScratchQi = qi;
            }
            int n = e.count;
            float[] xyz = e.xyz;
            BakedQuad[] quads = e.quads;
            short[] br = e.brightness;
            int[] lc = e.lightCoords;
            int[] oc = e.overlayAndColor;
            for (int i = 0; i < n; i++) {
                int p4 = i * 4;
                qi.setBrightness(0, br[p4]);
                qi.setBrightness(1, br[p4 + 1]);
                qi.setBrightness(2, br[p4 + 2]);
                qi.setBrightness(3, br[p4 + 3]);
                qi.setLightCoords(0, lc[p4]);
                qi.setLightCoords(1, lc[p4 + 1]);
                qi.setLightCoords(2, lc[p4 + 2]);
                qi.setLightCoords(3, lc[p4 + 3]);
                int p2 = i * 2;
                qi.setOverlayCoords(oc[p2]);
                qi.setColor(oc[p2 + 1]);
                int p3 = i * 3;
                out.put(xyz[p3], xyz[p3 + 1], xyz[p3 + 2], quads[i], qi);
            }
            return;
        }

        RenderAccelState.movingBlockMisses++;
        mbCapCount = 0;
        mbCapOverflow = false;
        mbCapDelegate = out;
        try {
            renderer.tesselateBlock(MB_CAP_OUTPUT, 0.0f, 0.0f, 0.0f, getter, pos, state, model, seed);
        } finally {
            mbCapDelegate = null;
        }
        int n = mbCapCount;
        boolean overflow = mbCapOverflow;
        if (!overflow
            && readVisibleLightData(le, VH_LLE_BLOCK) == blockVis
            && readVisibleLightData(le, VH_LLE_SKY) == skyVis) {
            MovingBlockEntry ne = new MovingBlockEntry();
            ne.state = state;
            ne.model = model;
            ne.blockColors = colors;
            ne.ao = ao;
            ne.posLong = posLong;
            ne.seed = seed;
            ne.biome = biome;
            ne.cardinalLighting = card;
            ne.lightEngine = le;
            ne.blockVis = blockVis;
            ne.skyVis = skyVis;
            ne.count = n;
            ne.xyz = Arrays.copyOf(MB_CAP_XYZ, n * 3);
            ne.quads = Arrays.copyOf(MB_CAP_QUADS, n);
            ne.brightness = Arrays.copyOf(MB_CAP_BRIGHT, n * 4);
            ne.lightCoords = Arrays.copyOf(MB_CAP_LIGHT, n * 4);
            ne.overlayAndColor = Arrays.copyOf(MB_CAP_OC, n * 2);
            MB_CACHE[slot] = ne;
        }
        if (n > 0) {
            Arrays.fill(MB_CAP_QUADS, 0, n, null);
        }
    }

    // =========================================================================
    // (j) Fast QuadParticleRenderState vertex emission (basis-axis + bulk write)
    // =========================================================================

    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static final VarHandle INT_LE_BYTES =
        MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final boolean LWJGL_MEM_OK = probeLwjglMemoryUtil();
    private static final int PARTICLE_VERTEX_SIZE = 28;
    private static final int PARTICLE_QUAD_BYTES = 112;
    private static final int MAX_PARTICLE_QUADS_BULK = 16_777_215 / 4;
    private static volatile int particleLayoutState; // 0 = unchecked, 1 = fast ok, -1 = mismatch

    private static boolean probeLwjglMemoryUtil() {
        try {
            return MemoryUtil.memAddress(ByteBuffer.allocateDirect(8)) != 0L;
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
    }

    private static boolean isParticleFastLayoutOk() {
        int s = particleLayoutState;
        if (s != 0) {
            return s > 0;
        }
        boolean ok = false;
        if (IS_LITTLE_ENDIAN) {
            VertexFormat pf = DefaultVertexFormat.PARTICLE;
            if (pf != null && pf.getVertexSize() == PARTICLE_VERTEX_SIZE) {
                VertexFormatElement pos = pf.getElement("Position");
                VertexFormatElement uv0 = pf.getElement("UV0");
                VertexFormatElement col = pf.getElement("Color");
                VertexFormatElement uv2 = pf.getElement("UV2");
                ok = pos != null && pos.offset() == 0
                    && uv0 != null && uv0.offset() == 12
                    && col != null && col.offset() == 20
                    && uv2 != null && uv2.offset() == 24;
            }
        }
        particleLayoutState = ok ? 1 : -1;
        return ok;
    }

    /** Guard called at the head of {@code QuadParticleRenderState.buildLayer}. */
    public static boolean isFastParticlesEnabled() {
        return RenderAccelState.stateDedup && !RenderAccelState.DISABLE_FAST_PARTICLES;
    }

    /**
     * Emits all quads for one {@code QuadParticleRenderState$Storage} layer using once-per-rotation
     * basis-axis math, consecutive quaternion caching, and a single bulk native reservation when
     * writing to {@link BufferBuilder} with {@link DefaultVertexFormat#PARTICLE}.
     */
    public static boolean buildQuadParticleLayer(
        QuadParticleRenderState self,
        VertexConsumer consumer,
        float[] floats,
        int[] ints,
        int count
    ) {
        if (!isFastParticlesEnabled() || self == null || consumer == null) {
            return false;
        }
        if (self.getClass() != QuadParticleRenderState.class) {
            return false;
        }
        if (count <= 0) {
            return true;
        }
        if (floats == null || ints == null || (long) count * 12L > floats.length || (long) count * 2L > ints.length) {
            return false;
        }
        if (count <= MAX_PARTICLE_QUADS_BULK
            && consumer instanceof MarrowBufferBuilderAccess acc
            && (!(consumer instanceof BufferBuilder) || consumer.getClass() == BufferBuilder.class)
            && isParticleFastLayoutOk()) {
            long ptr = acc.marrow$reserveBulkVertices(
                DefaultVertexFormat.PARTICLE, PARTICLE_VERTEX_SIZE, count << 2);
            if (ptr != 0L) {
                emitParticlesDirect(ptr, floats, ints, count);
                RenderAccelState.particleQuadsFast += count;
                RenderAccelState.particleQuadsBulk += count;
                return true;
            }
            if (consumer instanceof BufferBuilder) {
                // Preserve exact vanilla error behavior or custom-format BufferBuilder dispatch.
                return false;
            }
        }
        emitParticlesConsumer(consumer, floats, ints, count);
        RenderAccelState.particleQuadsFast += count;
        return true;
    }

    static void emitParticlesDirect(long ptr, float[] floats, int[] ints, int count) {
        int lastQx = 0;
        int lastQy = 0;
        int lastQz = 0;
        int lastQw = 0;
        boolean hasBasis = false;
        float b0x = 0.0f;
        float b0y = 0.0f;
        float b0z = 0.0f;
        float b1x = 0.0f;
        float b1y = 0.0f;
        float b1z = 0.0f;

        for (int i = 0, fi = 0, ii = 0; i < count; i++, fi += 12, ii += 2) {
            float px = floats[fi];
            float py = floats[fi + 1];
            float pz = floats[fi + 2];
            float qx = floats[fi + 3];
            float qy = floats[fi + 4];
            float qz = floats[fi + 5];
            float qw = floats[fi + 6];
            int qxb = Float.floatToRawIntBits(qx);
            int qyb = Float.floatToRawIntBits(qy);
            int qzb = Float.floatToRawIntBits(qz);
            int qwb = Float.floatToRawIntBits(qw);
            if (!hasBasis || qxb != lastQx || qyb != lastQy || qzb != lastQz || qwb != lastQw) {
                lastQx = qxb;
                lastQy = qyb;
                lastQz = qzb;
                lastQw = qwb;
                hasBasis = true;
                float xx = qx * qx;
                float yy = qy * qy;
                float zz = qz * qz;
                float ww = qw * qw;
                float xy = qx * qy;
                float xz = qx * qz;
                float yz = qy * qz;
                float xw = qx * qw;
                float zw = qz * qw;
                float yw = qy * qw;
                float k = 1.0f / (xx + yy + zz + ww);
                float rx = (xx - yy - zz + ww) * k;
                float ry = 2.0f * (xy + zw) * k;
                float rz = 2.0f * (xz - yw) * k;
                float ux = 2.0f * (xy - zw) * k;
                float uy = (yy - xx - zz + ww) * k;
                float uz = 2.0f * (yz + xw) * k;
                b0x = rx - ux;
                b0y = ry - uy;
                b0z = rz - uz;
                b1x = rx + ux;
                b1y = ry + uy;
                b1z = rz + uz;
            }
            float scale = floats[fi + 7];
            float u0 = floats[fi + 8];
            float u1 = floats[fi + 9];
            float v0 = floats[fi + 10];
            float v1 = floats[fi + 11];
            int color = ints[ii];
            int light = ints[ii + 1];
            int abgr = (color & 0xFF00FF00) | ((color & 0x00FF0000) >>> 16) | ((color & 0xFF) << 16);
            long colLight = (abgr & 0xFFFFFFFFL) | ((long) light << 32);

            float d0x = b0x * scale;
            float d0y = b0y * scale;
            float d0z = b0z * scale;
            float d1x = b1x * scale;
            float d1y = b1y * scale;
            float d1z = b1z * scale;

            // Vertex 0: (+1, -1) -> (u1, v1)
            MemoryUtil.memPutFloatUnaligned(ptr, d0x + px);
            MemoryUtil.memPutFloatUnaligned(ptr + 4L, d0y + py);
            MemoryUtil.memPutFloatUnaligned(ptr + 8L, d0z + pz);
            MemoryUtil.memPutFloatUnaligned(ptr + 12L, u1);
            MemoryUtil.memPutFloatUnaligned(ptr + 16L, v1);
            MemoryUtil.memPutLongUnaligned(ptr + 20L, colLight);

            // Vertex 1: (+1, +1) -> (u1, v0)
            MemoryUtil.memPutFloatUnaligned(ptr + 28L, d1x + px);
            MemoryUtil.memPutFloatUnaligned(ptr + 32L, d1y + py);
            MemoryUtil.memPutFloatUnaligned(ptr + 36L, d1z + pz);
            MemoryUtil.memPutFloatUnaligned(ptr + 40L, u1);
            MemoryUtil.memPutFloatUnaligned(ptr + 44L, v0);
            MemoryUtil.memPutLongUnaligned(ptr + 48L, colLight);

            // Vertex 2: (-1, +1) -> (u0, v0)
            MemoryUtil.memPutFloatUnaligned(ptr + 56L, (-d0x) + px);
            MemoryUtil.memPutFloatUnaligned(ptr + 60L, (-d0y) + py);
            MemoryUtil.memPutFloatUnaligned(ptr + 64L, (-d0z) + pz);
            MemoryUtil.memPutFloatUnaligned(ptr + 68L, u0);
            MemoryUtil.memPutFloatUnaligned(ptr + 72L, v0);
            MemoryUtil.memPutLongUnaligned(ptr + 76L, colLight);

            // Vertex 3: (-1, -1) -> (u0, v1)
            MemoryUtil.memPutFloatUnaligned(ptr + 84L, (-d1x) + px);
            MemoryUtil.memPutFloatUnaligned(ptr + 88L, (-d1y) + py);
            MemoryUtil.memPutFloatUnaligned(ptr + 92L, (-d1z) + pz);
            MemoryUtil.memPutFloatUnaligned(ptr + 96L, u0);
            MemoryUtil.memPutFloatUnaligned(ptr + 100L, v1);
            MemoryUtil.memPutLongUnaligned(ptr + 104L, colLight);

            ptr += PARTICLE_QUAD_BYTES;
        }
    }

    private static void emitParticlesConsumer(VertexConsumer consumer, float[] floats, int[] ints, int count) {
        int lastQx = 0;
        int lastQy = 0;
        int lastQz = 0;
        int lastQw = 0;
        boolean hasBasis = false;
        float b0x = 0.0f;
        float b0y = 0.0f;
        float b0z = 0.0f;
        float b1x = 0.0f;
        float b1y = 0.0f;
        float b1z = 0.0f;

        for (int i = 0, fi = 0, ii = 0; i < count; i++, fi += 12, ii += 2) {
            float px = floats[fi];
            float py = floats[fi + 1];
            float pz = floats[fi + 2];
            float qx = floats[fi + 3];
            float qy = floats[fi + 4];
            float qz = floats[fi + 5];
            float qw = floats[fi + 6];
            int qxb = Float.floatToRawIntBits(qx);
            int qyb = Float.floatToRawIntBits(qy);
            int qzb = Float.floatToRawIntBits(qz);
            int qwb = Float.floatToRawIntBits(qw);
            if (!hasBasis || qxb != lastQx || qyb != lastQy || qzb != lastQz || qwb != lastQw) {
                lastQx = qxb;
                lastQy = qyb;
                lastQz = qzb;
                lastQw = qwb;
                hasBasis = true;
                float xx = qx * qx;
                float yy = qy * qy;
                float zz = qz * qz;
                float ww = qw * qw;
                float xy = qx * qy;
                float xz = qx * qz;
                float yz = qy * qz;
                float xw = qx * qw;
                float zw = qz * qw;
                float yw = qy * qw;
                float k = 1.0f / (xx + yy + zz + ww);
                float rx = (xx - yy - zz + ww) * k;
                float ry = 2.0f * (xy + zw) * k;
                float rz = 2.0f * (xz - yw) * k;
                float ux = 2.0f * (xy - zw) * k;
                float uy = (yy - xx - zz + ww) * k;
                float uz = 2.0f * (yz + xw) * k;
                b0x = rx - ux;
                b0y = ry - uy;
                b0z = rz - uz;
                b1x = rx + ux;
                b1y = ry + uy;
                b1z = rz + uz;
            }
            float scale = floats[fi + 7];
            float u0 = floats[fi + 8];
            float u1 = floats[fi + 9];
            float v0 = floats[fi + 10];
            float v1 = floats[fi + 11];
            int color = ints[ii];
            int light = ints[ii + 1];

            float d0x = b0x * scale;
            float d0y = b0y * scale;
            float d0z = b0z * scale;
            float d1x = b1x * scale;
            float d1y = b1y * scale;
            float d1z = b1z * scale;

            consumer.addVertex(d0x + px, d0y + py, d0z + pz).setUv(u1, v1).setColor(color).setLight(light);
            consumer.addVertex(d1x + px, d1y + py, d1z + pz).setUv(u1, v0).setColor(color).setLight(light);
            consumer.addVertex((-d0x) + px, (-d0y) + py, (-d0z) + pz).setUv(u0, v0).setColor(color).setLight(light);
            consumer.addVertex((-d1x) + px, (-d1y) + py, (-d1z) + pz).setUv(u0, v1).setColor(color).setLight(light);
        }
    }

    /**
     * {@code HEAD_VETO} on {@code QuadParticleRenderState.renderRotatedQuad} for direct callers
     * or subclasses delegating via {@code super.renderRotatedQuad}.
     */
    public static boolean tryRenderRotatedQuad(
        VertexConsumer consumer,
        float px, float py, float pz,
        float qx, float qy, float qz, float qw,
        float scale,
        float u0, float u1, float v0, float v1,
        int color, int light
    ) {
        if (!isFastParticlesEnabled() || consumer == null) {
            return false;
        }
        float xx = qx * qx;
        float yy = qy * qy;
        float zz = qz * qz;
        float ww = qw * qw;
        float xy = qx * qy;
        float xz = qx * qz;
        float yz = qy * qz;
        float xw = qx * qw;
        float zw = qz * qw;
        float yw = qy * qw;
        float k = 1.0f / (xx + yy + zz + ww);
        float rx = (xx - yy - zz + ww) * k;
        float ry = 2.0f * (xy + zw) * k;
        float rz = 2.0f * (xz - yw) * k;
        float ux = 2.0f * (xy - zw) * k;
        float uy = (yy - xx - zz + ww) * k;
        float uz = 2.0f * (yz + xw) * k;
        float d0x = (rx - ux) * scale;
        float d0y = (ry - uy) * scale;
        float d0z = (rz - uz) * scale;
        float d1x = (rx + ux) * scale;
        float d1y = (ry + uy) * scale;
        float d1z = (rz + uz) * scale;

        if (consumer instanceof MarrowBufferBuilderAccess acc
            && (!(consumer instanceof BufferBuilder) || consumer.getClass() == BufferBuilder.class)
            && isParticleFastLayoutOk()) {
            long ptr = acc.marrow$reserveBulkVertices(DefaultVertexFormat.PARTICLE, PARTICLE_VERTEX_SIZE, 4);
            if (ptr != 0L) {
                int abgr = (color & 0xFF00FF00) | ((color & 0x00FF0000) >>> 16) | ((color & 0xFF) << 16);
                long colLight = (abgr & 0xFFFFFFFFL) | ((long) light << 32);

                MemoryUtil.memPutFloatUnaligned(ptr, d0x + px);
                MemoryUtil.memPutFloatUnaligned(ptr + 4L, d0y + py);
                MemoryUtil.memPutFloatUnaligned(ptr + 8L, d0z + pz);
                MemoryUtil.memPutFloatUnaligned(ptr + 12L, u1);
                MemoryUtil.memPutFloatUnaligned(ptr + 16L, v1);
                MemoryUtil.memPutLongUnaligned(ptr + 20L, colLight);

                MemoryUtil.memPutFloatUnaligned(ptr + 28L, d1x + px);
                MemoryUtil.memPutFloatUnaligned(ptr + 32L, d1y + py);
                MemoryUtil.memPutFloatUnaligned(ptr + 36L, d1z + pz);
                MemoryUtil.memPutFloatUnaligned(ptr + 40L, u1);
                MemoryUtil.memPutFloatUnaligned(ptr + 44L, v0);
                MemoryUtil.memPutLongUnaligned(ptr + 48L, colLight);

                MemoryUtil.memPutFloatUnaligned(ptr + 56L, (-d0x) + px);
                MemoryUtil.memPutFloatUnaligned(ptr + 60L, (-d0y) + py);
                MemoryUtil.memPutFloatUnaligned(ptr + 64L, (-d0z) + pz);
                MemoryUtil.memPutFloatUnaligned(ptr + 68L, u0);
                MemoryUtil.memPutFloatUnaligned(ptr + 72L, v0);
                MemoryUtil.memPutLongUnaligned(ptr + 76L, colLight);

                MemoryUtil.memPutFloatUnaligned(ptr + 84L, (-d1x) + px);
                MemoryUtil.memPutFloatUnaligned(ptr + 88L, (-d1y) + py);
                MemoryUtil.memPutFloatUnaligned(ptr + 92L, (-d1z) + pz);
                MemoryUtil.memPutFloatUnaligned(ptr + 96L, u0);
                MemoryUtil.memPutFloatUnaligned(ptr + 100L, v1);
                MemoryUtil.memPutLongUnaligned(ptr + 104L, colLight);

                RenderAccelState.particleQuadsFast++;
                RenderAccelState.particleQuadsBulk++;
                return true;
            }
            if (consumer instanceof BufferBuilder) {
                return false;
            }
        }

        consumer.addVertex(d0x + px, d0y + py, d0z + pz).setUv(u1, v1).setColor(color).setLight(light);
        consumer.addVertex(d1x + px, d1y + py, d1z + pz).setUv(u1, v0).setColor(color).setLight(light);
        consumer.addVertex((-d0x) + px, (-d0y) + py, (-d0z) + pz).setUv(u0, v0).setColor(color).setLight(light);
        consumer.addVertex((-d1x) + px, (-d1y) + py, (-d1z) + pz).setUv(u0, v1).setColor(color).setLight(light);
        RenderAccelState.particleQuadsFast++;
        return true;
    }

    // =========================================================================
    // (k) Fast CloudRenderer.buildMesh traversal & direct memory face emission
    // =========================================================================

    private static final int CLOUD_MAX_CACHED_RADIUS = 512;
    private static final int CLOUD_REL_ABOVE = 0;
    private static final int CLOUD_REL_INSIDE = 1;
    private static final int CLOUD_REL_BELOW = 2;

    // Direction.get3DDataValue() constants verified against Minecraft 26.4.1 Direction.<clinit>:
    // DOWN=0, UP=1, NORTH=2, SOUTH=3, WEST=4, EAST=5.
    private static final int CLOUD_FACE_DOWN = 0 << 16;
    private static final int CLOUD_FACE_UP = 1 << 16;
    private static final int CLOUD_FACE_FLAT = 32 << 16; // DOWN(0) | FLAG_USE_TOP_COLOR(32)
    private static final int CLOUD_INSIDE_0 = 16 << 16;
    private static final int CLOUD_INSIDE_1 = 17 << 16;
    private static final int CLOUD_INSIDE_2 = 18 << 16;
    private static final int CLOUD_INSIDE_3 = 19 << 16;
    private static final int CLOUD_INSIDE_4 = 20 << 16;
    private static final int CLOUD_INSIDE_5 = 21 << 16;

    private static final class CloudRingTable {
        final int radius;
        final long[] entries;
        final int nearEnd;
        final int nearMask;

        CloudRingTable(int radius, long[] entries, int nearEnd, int nearMask) {
            this.radius = radius;
            this.entries = entries;
            this.nearEnd = nearEnd;
            this.nearMask = nearMask;
        }
    }

    private static final class CompactCloudCells {
        final WeakReference<long[]> sourceRef;
        final int width;
        final int height;
        final byte[] compact;

        CompactCloudCells(long[] source, int width, int height, byte[] compact) {
            this.sourceRef = new WeakReference<>(source);
            this.width = width;
            this.height = height;
            this.compact = compact;
        }
    }

    private static final class CloudScratch {
        int[] uLut = new int[0];
        int[] vRowLut = new int[0];
        byte[] outBytes = new byte[0];
        ByteBuffer directBuf;
        long directAddr;
        int directCap;

        void ensureLuts(int span) {
            if (uLut.length < span) {
                uLut = new int[span];
                vRowLut = new int[span];
            }
        }

        byte[] ensureOutBytes(int minBytes) {
            int need = minBytes + 8;
            if (outBytes.length < need) {
                int cap = Math.max(need, outBytes.length << 1);
                outBytes = new byte[cap];
            }
            return outBytes;
        }

        long ensureDirect(int minBytes) {
            int need = minBytes + 8;
            if (directCap < need) {
                int cap = Math.max(need, directCap << 1);
                ByteBuffer bb = ByteBuffer.allocateDirect(cap);
                directBuf = bb;
                directAddr = MemoryUtil.memAddress(bb);
                directCap = cap;
            }
            return directAddr;
        }
    }

    private static volatile Enum<?> cloudRelAbove;
    private static volatile Enum<?> cloudRelInside;
    private static volatile Enum<?> cloudRelBelow;
    private static volatile CloudRingTable cachedCloudRingTable;
    private static volatile CompactCloudCells cachedCloudCells;
    private static final ThreadLocal<CloudScratch> CLOUD_SCRATCH = ThreadLocal.withInitial(CloudScratch::new);

    /** {@code HEAD} on {@code CloudRenderer.close()}. Releases cached ring table, texture mirrors, and thread scratch. */
    public static void onCloudRendererClose() {
        cachedCloudRingTable = null;
        cachedCloudCells = null;
        CLOUD_SCRATCH.remove();
    }

    private static int resolveCloudRelPos(Enum<?> relPos) {
        if (relPos == cloudRelBelow) {
            return CLOUD_REL_BELOW;
        }
        if (relPos == cloudRelAbove) {
            return CLOUD_REL_ABOVE;
        }
        if (relPos == cloudRelInside) {
            return CLOUD_REL_INSIDE;
        }
        String name = relPos.name();
        if ("BELOW_CLOUDS".equals(name)) {
            cloudRelBelow = relPos;
            return CLOUD_REL_BELOW;
        }
        if ("ABOVE_CLOUDS".equals(name)) {
            cloudRelAbove = relPos;
            return CLOUD_REL_ABOVE;
        }
        if ("INSIDE_CLOUDS".equals(name)) {
            cloudRelInside = relPos;
            return CLOUD_REL_INSIDE;
        }
        return -1;
    }

    private static CloudRingTable getCloudRingTable(int radius) {
        CloudRingTable cur = cachedCloudRingTable;
        if (cur != null && cur.radius == radius) {
            return cur;
        }
        int r2 = radius * radius;
        int count = 0;
        for (int d = 0; d <= 2 * radius; d++) {
            for (int dx = -d; dx <= d; dx++) {
                int dz = d - Math.abs(dx);
                if (dz >= 0 && dz <= radius && dx * dx + dz * dz <= r2) {
                    count += (dz != 0) ? 2 : 1;
                }
            }
        }
        long[] entries = new long[count];
        int idx = 0;
        int nearEnd = 0;
        int nearMask = 0;
        for (int d = 0; d <= 2 * radius; d++) {
            for (int dx = -d; dx <= d; dx++) {
                int dz = d - Math.abs(dx);
                if (dz >= 0 && dz <= radius && dx * dx + dz * dz <= r2) {
                    if (dz != 0) {
                        int ndz = -dz;
                        entries[idx] = packCloudRingEntry(dx, ndz, radius);
                        if (Math.abs(dx) <= 1 && Math.abs(ndz) <= 1) {
                            nearMask |= (1 << idx);
                            nearEnd = idx + 1;
                        }
                        idx++;
                    }
                    entries[idx] = packCloudRingEntry(dx, dz, radius);
                    if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) {
                        nearMask |= (1 << idx);
                        nearEnd = idx + 1;
                    }
                    idx++;
                }
            }
        }
        CloudRingTable built = new CloudRingTable(radius, entries, nearEnd, nearMask);
        cachedCloudRingTable = built;
        return built;
    }

    private static long packCloudRingEntry(int dx, int dz, int radius) {
        int b0 = (dx >> 1) & 0xFF;
        int b1 = (dz >> 1) & 0xFF;
        int parity = ((dx & 1) << 7) | ((dz & 1) << 6);
        int qMask = (dz > 0 ? 1 : 0) | (dz < 0 ? 2 : 0) | (dx > 0 ? 4 : 0) | (dx < 0 ? 8 : 0);
        int low32 = b0 | (b1 << 8) | (parity << 16) | (qMask << 24);
        // Signed 16-bit dx in bits 32..47 and signed 16-bit dz in bits 48..63.
        return (low32 & 0xFFFFFFFFL) | (((long) (dx & 0xFFFF)) << 32) | (((long) dz) << 48);
    }

    private static byte[] getCompactCloudCells(long[] rawCells, int width, int height) {
        CompactCloudCells cur = cachedCloudCells;
        if (cur != null && cur.sourceRef.get() == rawCells && cur.width == width && cur.height == height) {
            return cur.compact;
        }
        int total = width * height;
        byte[] compact = new byte[total];
        for (int i = 0; i < total; i++) {
            long cell = rawCells[i];
            if (cell != 0L) {
                // Vanilla bits: bit3=NORTH, bit2=EAST, bit1=SOUTH, bit0=WEST.
                // Remapped: bit0=NORTH, bit1=SOUTH, bit2=WEST, bit3=EAST, bit4=NON_EMPTY.
                int m = 0x10;
                if ((cell & 8L) != 0L) m |= 1;
                if ((cell & 2L) != 0L) m |= 2;
                if ((cell & 1L) != 0L) m |= 4;
                if ((cell & 4L) != 0L) m |= 8;
                compact[i] = (byte) m;
            }
        }
        cachedCloudCells = new CompactCloudCells(rawCells, width, height, compact);
        return compact;
    }

    /**
     * {@code HEAD_VETO} on {@code CloudRenderer.buildMesh}. Replaces the quadratic Manhattan-ring
     * filter and per-cell {@code Math.floorMod} + {@code ByteBuffer.put} loop with a precomputed
     * ring table, wrapped coordinate LUTs, compact L2-resident cell flags, and 32-bit direct
     * memory face emission flushed in one contiguous copy. Preserves byte-for-byte output parity.
     */
    public static boolean tryBuildCloudMesh(
        CloudRenderer.TextureData texture,
        Enum<?> relPos,
        ByteBuffer buf,
        int originX,
        int originZ,
        boolean fancy,
        int radius
    ) {
        if (!RenderAccelState.stateDedup || RenderAccelState.DISABLE_FAST_CLOUDS || !IS_LITTLE_ENDIAN) {
            return false;
        }
        if (texture == null) {
            return true;
        }
        if (relPos == null || buf == null || buf.isReadOnly()) {
            return false;
        }
        if (radius < 0 || radius > CLOUD_MAX_CACHED_RADIUS) {
            return false;
        }
        if ((long) originX - radius < Integer.MIN_VALUE
            || (long) originX + radius > Integer.MAX_VALUE
            || (long) originZ - radius < Integer.MIN_VALUE
            || (long) originZ + radius > Integer.MAX_VALUE) {
            return false;
        }
        int width = texture.width();
        int height = texture.height();
        long[] rawCells = texture.cells();
        if (width <= 0 || height <= 0 || rawCells == null || (long) width * (long) height > rawCells.length) {
            return false;
        }
        int relMode = resolveCloudRelPos(relPos);
        if (relMode < 0) {
            return false;
        }

        CloudRingTable table = getCloudRingTable(radius);
        byte[] compact = getCompactCloudCells(rawCells, width, height);
        long[] entries = table.entries;
        int n = entries.length;
        int maxBytes = (fancy ? (n * 4 + 54) : n) * 3;

        CloudScratch sc = CLOUD_SCRATCH.get();
        boolean pow2 = (width & (width - 1)) == 0 && (height & (height - 1)) == 0;
        int wMask = width - 1;
        int hMask = height - 1;
        int wShift = Integer.numberOfTrailingZeros(width);
        int[] uLut = null;
        int[] vRowLut = null;
        if (!pow2) {
            int span = (radius << 1) + 1;
            sc.ensureLuts(span);
            uLut = sc.uLut;
            vRowLut = sc.vRowLut;
            int u = Math.floorMod(originX - radius, width);
            for (int i = 0; i < span; i++) {
                uLut[i] = u;
                if (++u == width) {
                    u = 0;
                }
            }
            int v = Math.floorMod(originZ - radius, height);
            int vRow = v * width;
            int totalCells = height * width;
            for (int i = 0; i < span; i++) {
                vRowLut[i] = vRow;
                vRow += width;
                if (vRow == totalCells) {
                    vRow = 0;
                }
            }
        }

        if (LWJGL_MEM_OK) {
            long baseAddr = sc.ensureDirect(maxBytes);
            long out;
            if (pow2) {
                if (!fancy) {
                    out = emitCloudPow2FlatDirect(entries, n, compact, wMask, hMask, wShift, originX, originZ, baseAddr);
                } else {
                    int nearEnd = table.nearEnd;
                    int nearMask = table.nearMask;
                    if (relMode == CLOUD_REL_BELOW) {
                        out = emitCloudPow2ExtrudedDirect(
                            entries, n, nearEnd, nearMask, compact, wMask, hMask, wShift,
                            originX, originZ, CLOUD_FACE_DOWN, false, baseAddr);
                    } else if (relMode == CLOUD_REL_ABOVE) {
                        out = emitCloudPow2ExtrudedDirect(
                            entries, n, nearEnd, nearMask, compact, wMask, hMask, wShift,
                            originX, originZ, CLOUD_FACE_UP, false, baseAddr);
                    } else {
                        out = emitCloudPow2ExtrudedDirect(
                            entries, n, nearEnd, nearMask, compact, wMask, hMask, wShift,
                            originX, originZ, CLOUD_FACE_UP, true, baseAddr);
                    }
                }
            } else {
                if (!fancy) {
                    out = emitCloudLutFlatDirect(entries, n, radius, compact, uLut, vRowLut, baseAddr);
                } else {
                    int nearEnd = table.nearEnd;
                    int nearMask = table.nearMask;
                    if (relMode == CLOUD_REL_BELOW) {
                        out = emitCloudLutExtrudedDirect(
                            entries, n, radius, nearEnd, nearMask, compact, uLut, vRowLut,
                            CLOUD_FACE_DOWN, false, baseAddr);
                    } else if (relMode == CLOUD_REL_ABOVE) {
                        out = emitCloudLutExtrudedDirect(
                            entries, n, radius, nearEnd, nearMask, compact, uLut, vRowLut,
                            CLOUD_FACE_UP, false, baseAddr);
                    } else {
                        out = emitCloudLutExtrudedDirect(
                            entries, n, radius, nearEnd, nearMask, compact, uLut, vRowLut,
                            CLOUD_FACE_UP, true, baseAddr);
                    }
                }
            }
            int bytesWritten = (int) (out - baseAddr);
            if (bytesWritten > buf.remaining()) {
                return false;
            }
            if (bytesWritten > 0) {
                if (buf.isDirect()) {
                    long dst = MemoryUtil.memAddress(buf);
                    MemoryUtil.memCopy(baseAddr, dst, bytesWritten);
                    buf.position(buf.position() + bytesWritten);
                } else {
                    buf.put(sc.directBuf.slice(0, bytesWritten));
                }
            }
            RenderAccelState.cloudMeshesFast++;
            return true;
        }

        // Pure-JVM fallback (used when LWJGL native library is not loaded, e.g. slim 18-JAR CI).
        byte[] outBuf = sc.ensureOutBytes(maxBytes);
        int bytesWritten;
        if (pow2) {
            if (!fancy) {
                bytesWritten = emitCloudPow2FlatBytes(entries, n, compact, wMask, hMask, wShift, originX, originZ, outBuf);
            } else {
                int nearEnd = table.nearEnd;
                int nearMask = table.nearMask;
                int mainFace = (relMode == CLOUD_REL_BELOW) ? CLOUD_FACE_DOWN : CLOUD_FACE_UP;
                boolean bothCaps = (relMode == CLOUD_REL_INSIDE);
                bytesWritten = emitCloudPow2ExtrudedBytes(
                    entries, n, nearEnd, nearMask, compact, wMask, hMask, wShift,
                    originX, originZ, mainFace, bothCaps, outBuf);
            }
        } else {
            if (!fancy) {
                bytesWritten = emitCloudLutFlatBytes(entries, n, radius, compact, uLut, vRowLut, outBuf);
            } else {
                int nearEnd = table.nearEnd;
                int nearMask = table.nearMask;
                int mainFace = (relMode == CLOUD_REL_BELOW) ? CLOUD_FACE_DOWN : CLOUD_FACE_UP;
                boolean bothCaps = (relMode == CLOUD_REL_INSIDE);
                bytesWritten = emitCloudLutExtrudedBytes(
                    entries, n, radius, nearEnd, nearMask, compact, uLut, vRowLut,
                    mainFace, bothCaps, outBuf);
            }
        }

        if (bytesWritten > buf.remaining()) {
            return false;
        }
        if (bytesWritten > 0) {
            buf.put(outBuf, 0, bytesWritten);
        }
        RenderAccelState.cloudMeshesFast++;
        return true;
    }

    // ---- Direct MemoryUtil cloud emitters (zero bounds checks; live Minecraft path) ----

    private static long emitCloudNearInsideDirect(int base, long out) {
        MemoryUtil.memPutIntUnaligned(out, base | CLOUD_INSIDE_0);
        MemoryUtil.memPutIntUnaligned(out + 3L, base | CLOUD_INSIDE_1);
        MemoryUtil.memPutIntUnaligned(out + 6L, base | CLOUD_INSIDE_2);
        MemoryUtil.memPutIntUnaligned(out + 9L, base | CLOUD_INSIDE_3);
        MemoryUtil.memPutIntUnaligned(out + 12L, base | CLOUD_INSIDE_4);
        MemoryUtil.memPutIntUnaligned(out + 15L, base | CLOUD_INSIDE_5);
        return out + 18L;
    }

    private static long emitCloudPow2FlatDirect(
        long[] entries, int n, byte[] compact, int wMask, int hMask, int wShift, int ox, int oz, long out
    ) {
        for (int i = 0; i < n; i++) {
            long e = entries[i];
            int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
            MemoryUtil.memPutIntUnaligned(out, ((int) e) | CLOUD_FACE_FLAT);
            out += (c != 0) ? 3L : 0L;
        }
        return out;
    }

    private static long emitCloudPow2ExtrudedDirect(
        long[] entries, int n, int nearEnd, int nearMask, byte[] compact,
        int wMask, int hMask, int wShift, int ox, int oz,
        int mainFace, boolean bothCaps, long out
    ) {
        for (int i = 0; i < nearEnd; i++) {
            long e = entries[i];
            int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            MemoryUtil.memPutIntUnaligned(out, base | mainFace);
            if (bothCaps) {
                MemoryUtil.memPutIntUnaligned(out + 3L, base | CLOUD_FACE_DOWN);
                out += 6L;
            } else {
                out += 3L;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                MemoryUtil.memPutIntUnaligned(out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3L : 0L;
                int we = sm >>> 2;
                MemoryUtil.memPutIntUnaligned(out, base | ((we + 3) << 16));
                out += (we != 0) ? 3L : 0L;
            }
            if ((nearMask & (1 << i)) != 0) {
                out = emitCloudNearInsideDirect(base, out);
            }
        }
        if (bothCaps) {
            for (int i = nearEnd; i < n; i++) {
                long e = entries[i];
                int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
                if (c == 0) {
                    continue;
                }
                int base = (int) e;
                MemoryUtil.memPutIntUnaligned(out, base | CLOUD_FACE_UP);
                MemoryUtil.memPutIntUnaligned(out + 3L, base | CLOUD_FACE_DOWN);
                out += 6L;
                int sm = c & (base >>> 24);
                if (sm != 0) {
                    int ns = sm & 3;
                    MemoryUtil.memPutIntUnaligned(out, base | ((ns + 1) << 16));
                    out += (ns != 0) ? 3L : 0L;
                    int we = sm >>> 2;
                    MemoryUtil.memPutIntUnaligned(out, base | ((we + 3) << 16));
                    out += (we != 0) ? 3L : 0L;
                }
            }
        } else {
            for (int i = nearEnd; i < n; i++) {
                long e = entries[i];
                int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
                if (c == 0) {
                    continue;
                }
                int base = (int) e;
                MemoryUtil.memPutIntUnaligned(out, base | mainFace);
                out += 3L;
                int sm = c & (base >>> 24);
                if (sm != 0) {
                    int ns = sm & 3;
                    MemoryUtil.memPutIntUnaligned(out, base | ((ns + 1) << 16));
                    out += (ns != 0) ? 3L : 0L;
                    int we = sm >>> 2;
                    MemoryUtil.memPutIntUnaligned(out, base | ((we + 3) << 16));
                    out += (we != 0) ? 3L : 0L;
                }
            }
        }
        return out;
    }

    private static long emitCloudLutFlatDirect(
        long[] entries, int n, int radius, byte[] compact, int[] uLut, int[] vRowLut, long out
    ) {
        for (int i = 0; i < n; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            MemoryUtil.memPutIntUnaligned(out, ((int) e) | CLOUD_FACE_FLAT);
            out += (c != 0) ? 3L : 0L;
        }
        return out;
    }

    private static long emitCloudLutExtrudedDirect(
        long[] entries, int n, int radius, int nearEnd, int nearMask, byte[] compact,
        int[] uLut, int[] vRowLut, int mainFace, boolean bothCaps, long out
    ) {
        for (int i = 0; i < nearEnd; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            MemoryUtil.memPutIntUnaligned(out, base | mainFace);
            if (bothCaps) {
                MemoryUtil.memPutIntUnaligned(out + 3L, base | CLOUD_FACE_DOWN);
                out += 6L;
            } else {
                out += 3L;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                MemoryUtil.memPutIntUnaligned(out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3L : 0L;
                int we = sm >>> 2;
                MemoryUtil.memPutIntUnaligned(out, base | ((we + 3) << 16));
                out += (we != 0) ? 3L : 0L;
            }
            if ((nearMask & (1 << i)) != 0) {
                out = emitCloudNearInsideDirect(base, out);
            }
        }
        for (int i = nearEnd; i < n; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            MemoryUtil.memPutIntUnaligned(out, base | mainFace);
            if (bothCaps) {
                MemoryUtil.memPutIntUnaligned(out + 3L, base | CLOUD_FACE_DOWN);
                out += 6L;
            } else {
                out += 3L;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                MemoryUtil.memPutIntUnaligned(out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3L : 0L;
                int we = sm >>> 2;
                MemoryUtil.memPutIntUnaligned(out, base | ((we + 3) << 16));
                out += (we != 0) ? 3L : 0L;
            }
        }
        return out;
    }

    // ---- Pure-JVM VarHandle cloud emitters (used when LWJGL natives are absent) ----

    private static int emitCloudNearInsideBytes(int base, byte[] outBuf, int out) {
        INT_LE_BYTES.set(outBuf, out, base | CLOUD_INSIDE_0);
        INT_LE_BYTES.set(outBuf, out + 3, base | CLOUD_INSIDE_1);
        INT_LE_BYTES.set(outBuf, out + 6, base | CLOUD_INSIDE_2);
        INT_LE_BYTES.set(outBuf, out + 9, base | CLOUD_INSIDE_3);
        INT_LE_BYTES.set(outBuf, out + 12, base | CLOUD_INSIDE_4);
        INT_LE_BYTES.set(outBuf, out + 15, base | CLOUD_INSIDE_5);
        return out + 18;
    }

    private static int emitCloudPow2FlatBytes(
        long[] entries, int n, byte[] compact, int wMask, int hMask, int wShift, int ox, int oz, byte[] outBuf
    ) {
        int out = 0;
        for (int i = 0; i < n; i++) {
            long e = entries[i];
            int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
            INT_LE_BYTES.set(outBuf, out, ((int) e) | CLOUD_FACE_FLAT);
            out += (c != 0) ? 3 : 0;
        }
        return out;
    }

    private static int emitCloudPow2ExtrudedBytes(
        long[] entries, int n, int nearEnd, int nearMask, byte[] compact,
        int wMask, int hMask, int wShift, int ox, int oz,
        int mainFace, boolean bothCaps, byte[] outBuf
    ) {
        int out = 0;
        for (int i = 0; i < nearEnd; i++) {
            long e = entries[i];
            int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            INT_LE_BYTES.set(outBuf, out, base | mainFace);
            if (bothCaps) {
                INT_LE_BYTES.set(outBuf, out + 3, base | CLOUD_FACE_DOWN);
                out += 6;
            } else {
                out += 3;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                INT_LE_BYTES.set(outBuf, out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3 : 0;
                int we = sm >>> 2;
                INT_LE_BYTES.set(outBuf, out, base | ((we + 3) << 16));
                out += (we != 0) ? 3 : 0;
            }
            if ((nearMask & (1 << i)) != 0) {
                out = emitCloudNearInsideBytes(base, outBuf, out);
            }
        }
        for (int i = nearEnd; i < n; i++) {
            long e = entries[i];
            int c = compact[((ox + (short) (e >>> 32)) & wMask) | (((oz + (int) (e >> 48)) & hMask) << wShift)];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            INT_LE_BYTES.set(outBuf, out, base | mainFace);
            if (bothCaps) {
                INT_LE_BYTES.set(outBuf, out + 3, base | CLOUD_FACE_DOWN);
                out += 6;
            } else {
                out += 3;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                INT_LE_BYTES.set(outBuf, out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3 : 0;
                int we = sm >>> 2;
                INT_LE_BYTES.set(outBuf, out, base | ((we + 3) << 16));
                out += (we != 0) ? 3 : 0;
            }
        }
        return out;
    }

    private static int emitCloudLutFlatBytes(
        long[] entries, int n, int radius, byte[] compact, int[] uLut, int[] vRowLut, byte[] outBuf
    ) {
        int out = 0;
        for (int i = 0; i < n; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            INT_LE_BYTES.set(outBuf, out, ((int) e) | CLOUD_FACE_FLAT);
            out += (c != 0) ? 3 : 0;
        }
        return out;
    }

    private static int emitCloudLutExtrudedBytes(
        long[] entries, int n, int radius, int nearEnd, int nearMask, byte[] compact,
        int[] uLut, int[] vRowLut, int mainFace, boolean bothCaps, byte[] outBuf
    ) {
        int out = 0;
        for (int i = 0; i < nearEnd; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            INT_LE_BYTES.set(outBuf, out, base | mainFace);
            if (bothCaps) {
                INT_LE_BYTES.set(outBuf, out + 3, base | CLOUD_FACE_DOWN);
                out += 6;
            } else {
                out += 3;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                INT_LE_BYTES.set(outBuf, out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3 : 0;
                int we = sm >>> 2;
                INT_LE_BYTES.set(outBuf, out, base | ((we + 3) << 16));
                out += (we != 0) ? 3 : 0;
            }
            if ((nearMask & (1 << i)) != 0) {
                out = emitCloudNearInsideBytes(base, outBuf, out);
            }
        }
        for (int i = nearEnd; i < n; i++) {
            long e = entries[i];
            int c = compact[uLut[(short) (e >>> 32) + radius] + vRowLut[(int) (e >> 48) + radius]];
            if (c == 0) {
                continue;
            }
            int base = (int) e;
            INT_LE_BYTES.set(outBuf, out, base | mainFace);
            if (bothCaps) {
                INT_LE_BYTES.set(outBuf, out + 3, base | CLOUD_FACE_DOWN);
                out += 6;
            } else {
                out += 3;
            }
            int sm = c & (base >>> 24);
            if (sm != 0) {
                int ns = sm & 3;
                INT_LE_BYTES.set(outBuf, out, base | ((ns + 1) << 16));
                out += (ns != 0) ? 3 : 0;
                int we = sm >>> 2;
                INT_LE_BYTES.set(outBuf, out, base | ((we + 3) << 16));
                out += (we != 0) ? 3 : 0;
            }
        }
        return out;
    }

    // =========================================================================
    // (l) Fast BakedSheetGlyph bulk vertex emission & 2D GlyphRenderState path
    // =========================================================================

    private static final int GLYPH_FULL_BRIGHT = 15728880; // LightCoordsUtil.FULL_BRIGHT (0xF000F0)
    private static final int GLYPH_PTC_VERTEX_SIZE = 24;   // POSITION_TEX_COLOR: Pos(12) UV0(8) Color(4)
    private static final int GLYPH_PTLC_VERTEX_SIZE = 28;  // POSITION_TEX_LIGHTMAP_COLOR: Pos(12) UV0(8) UV2(4) Color(4)
    private static final int GLYPH_PCTL_VERTEX_SIZE = 28;  // POSITION_COLOR_TEX_LIGHTMAP: Pos(12) Color(4) UV0(8) UV2(4)
    private static final int GLYPH_FMT_NONE = 0;
    private static final int GLYPH_FMT_PTC = 1;
    private static final int GLYPH_FMT_PTLC = 2;
    private static final int GLYPH_FMT_PCTL = 4;
    private static final int FLOAT_ONE_BITS = 0x3F800000;
    private static volatile int glyphLayoutMask = -1; // -1 = unchecked, >= 0 = verified bitmask
    private static volatile Class<?> glyphInstanceClass;
    private static volatile Class<?> effectInstanceClass;

    private static boolean isFastGlyphRenderable(TextRenderable renderable) {
        Class<?> rc = renderable.getClass();
        if (rc == glyphInstanceClass || rc == effectInstanceClass) {
            return true;
        }
        return isFastGlyphRenderableSlow(rc);
    }

    private static boolean isFastGlyphRenderableSlow(Class<?> rc) {
        String name = rc.getName();
        if ("net.minecraft.client.gui.font.glyphs.BakedSheetGlyph$GlyphInstance".equals(name)
            && rc.getClassLoader() == BakedSheetGlyph.class.getClassLoader()) {
            glyphInstanceClass = rc;
            return true;
        }
        if ("net.minecraft.client.gui.font.glyphs.BakedSheetGlyph$EffectInstance".equals(name)
            && rc.getClassLoader() == BakedSheetGlyph.class.getClassLoader()) {
            effectInstanceClass = rc;
            return true;
        }
        return false;
    }

    /**
     * Reusable scratch {@link Matrix4f} carrying the 2D {@link Matrix3x2fc} GUI pose without
     * per-glyph heap allocation or eager 4x4 matrix multiplication. Lazily syncs via
     * {@code identity().mul(srcPose)} if vanilla or a custom {@link TextRenderable} needs full
     * {@link Matrix4fc} semantics.
     */
    private static final class Glyph2dMatrix4f extends Matrix4f {
        private static final long serialVersionUID = 1L;
        transient float p00;
        transient float p01;
        transient float p10;
        transient float p11;
        transient float p20;
        transient float p21;
        transient boolean valid2d;
        transient boolean is2dTranslation;
        transient boolean synced;
        transient boolean inUse;
        transient Matrix3x2fc srcPose;

        public Glyph2dMatrix4f() {}

        void prepare2d(Matrix3x2fc pose) {
            float m00 = pose.m00();
            float m01 = pose.m01();
            float m10 = pose.m10();
            float m11 = pose.m11();
            float m20 = pose.m20();
            float m21 = pose.m21();
            this.srcPose = pose;
            this.synced = false;
            if (Float.isFinite(m00) && Float.isFinite(m01)
                && Float.isFinite(m10) && Float.isFinite(m11)
                && Float.isFinite(m20) && Float.isFinite(m21)) {
                // Match Matrix4f.identity().mul(Matrix3x2fc) IEEE-754 signed-zero semantics exactly.
                float n00 = m00 + 0.0f * m01;
                float n01 = 0.0f * m00 + m01;
                float n10 = m10 + 0.0f * m11;
                float n11 = 0.0f * m10 + m11;
                float n20 = (m20 + 0.0f * m21) + 0.0f;
                float n21 = (0.0f * m20 + m21) + 0.0f;
                this.p00 = n00;
                this.p01 = n01;
                this.p10 = n10;
                this.p11 = n11;
                this.p20 = n20;
                this.p21 = n21;
                this.valid2d = true;
                this.is2dTranslation = Float.floatToRawIntBits(n00) == FLOAT_ONE_BITS
                    && Float.floatToRawIntBits(n01) == 0
                    && Float.floatToRawIntBits(n10) == 0
                    && Float.floatToRawIntBits(n11) == FLOAT_ONE_BITS;
            } else {
                this.valid2d = false;
                this.is2dTranslation = false;
            }
        }

        void ensureSynced() {
            if (!synced && srcPose != null) {
                super.identity().mul(srcPose);
                synced = true;
            }
        }

        @Override
        public int properties() {
            ensureSynced();
            return super.properties();
        }

        @Override
        public Vector3f transformPosition(float x, float y, float z, Vector3f dest) {
            ensureSynced();
            return super.transformPosition(x, y, z, dest);
        }
    }

    private static volatile Thread glyphRenderThread;
    private static final Glyph2dMatrix4f MAIN_GLYPH_2D_MAT = new Glyph2dMatrix4f();
    private static final ThreadLocal<Glyph2dMatrix4f> TL_GLYPH_2D_MAT =
        ThreadLocal.withInitial(Glyph2dMatrix4f::new);

    private static Glyph2dMatrix4f acquireGlyph2dMatrix() {
        Thread cur = Thread.currentThread();
        Thread rt = glyphRenderThread;
        if (rt == null) {
            synchronized (MAIN_GLYPH_2D_MAT) {
                if (glyphRenderThread == null) {
                    glyphRenderThread = cur;
                }
                rt = glyphRenderThread;
            }
        }
        Glyph2dMatrix4f m = (cur == rt) ? MAIN_GLYPH_2D_MAT : TL_GLYPH_2D_MAT.get();
        if (m.inUse) {
            m = new Glyph2dMatrix4f();
        }
        m.inUse = true;
        return m;
    }

    /** Guard called at the head of {@code BakedSheetGlyph} and {@code GlyphRenderState} hooks. */
    public static boolean isFastGlyphsEnabled() {
        return RenderAccelState.stateDedup && !RenderAccelState.DISABLE_FAST_GLYPHS;
    }

    /** Package-private test helper returning an unsynced 2D pose wrapper for parity tests. */
    static Matrix4fc createGlyph2dPoseForTest(Matrix3x2fc pose) {
        Glyph2dMatrix4f m = new Glyph2dMatrix4f();
        m.prepare2d(pose);
        return m;
    }

    /**
     * Package-private test helper exercising the native little-endian char emission kernel
     * directly against an off-heap address (requires LWJGL native {@code MemoryUtil}).
     */
    static int emitGlyphCharDirectForTest(
        long ptr, int fmt, Matrix4fc pose, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1
    ) {
        boolean hasShadow = shadowColor != 0;
        int passCount = (hasShadow ? 2 : 1) * (bold ? 2 : 1);
        emitGlyphCharInternal(ptr, fmt, pose, light, flat, x, y, color, shadowColor,
            italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1, hasShadow);
        return passCount;
    }

    /**
     * Package-private test helper exercising the native little-endian effect emission kernel
     * directly against an off-heap address (requires LWJGL native {@code MemoryUtil}).
     */
    static int emitGlyphEffectDirectForTest(
        long ptr, int fmt, Matrix4fc pose, int light, boolean flat,
        float x0, float y0, float x1, float y1, float depth,
        int color, int shadowColor, float shadowOffset,
        float u0, float u1, float v0, float v1
    ) {
        boolean hasShadow = shadowColor != 0;
        emitGlyphEffectInternal(ptr, fmt, pose, light, flat, x0, y0, x1, y1, depth,
            color, shadowColor, shadowOffset, u0, u1, v0, v1, hasShadow);
        return hasShadow ? 2 : 1;
    }

    private static int glyphFastLayoutMask() {
        int mask = glyphLayoutMask;
        if (mask >= 0) {
            return mask;
        }
        int computed = 0;
        if (IS_LITTLE_ENDIAN) {
            VertexFormat ptc = DefaultVertexFormat.POSITION_TEX_COLOR;
            if (ptc != null && ptc.getVertexSize() == GLYPH_PTC_VERTEX_SIZE) {
                VertexFormatElement pos = ptc.getElement("Position");
                VertexFormatElement uv0 = ptc.getElement("UV0");
                VertexFormatElement col = ptc.getElement("Color");
                if (pos != null && pos.offset() == 0
                    && uv0 != null && uv0.offset() == 12
                    && col != null && col.offset() == 20) {
                    computed |= GLYPH_FMT_PTC;
                }
            }
            VertexFormat ptlc = DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR;
            if (ptlc != null && ptlc.getVertexSize() == GLYPH_PTLC_VERTEX_SIZE) {
                VertexFormatElement pos = ptlc.getElement("Position");
                VertexFormatElement uv0 = ptlc.getElement("UV0");
                VertexFormatElement uv2 = ptlc.getElement("UV2");
                VertexFormatElement col = ptlc.getElement("Color");
                if (pos != null && pos.offset() == 0
                    && uv0 != null && uv0.offset() == 12
                    && uv2 != null && uv2.offset() == 20
                    && col != null && col.offset() == 24) {
                    computed |= GLYPH_FMT_PTLC;
                }
            }
            VertexFormat pctl = DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP;
            if (pctl != null && pctl.getVertexSize() == GLYPH_PCTL_VERTEX_SIZE) {
                VertexFormatElement pos = pctl.getElement("Position");
                VertexFormatElement col = pctl.getElement("Color");
                VertexFormatElement uv0 = pctl.getElement("UV0");
                VertexFormatElement uv2 = pctl.getElement("UV2");
                if (pos != null && pos.offset() == 0
                    && col != null && col.offset() == 12
                    && uv0 != null && uv0.offset() == 16
                    && uv2 != null && uv2.offset() == 24) {
                    computed |= GLYPH_FMT_PCTL;
                }
            }
        }
        glyphLayoutMask = computed;
        return computed;
    }

    /**
     * {@code HEAD_VETO} on {@code GlyphRenderState.buildVertices(VertexConsumer)}.
     * Eliminates per-glyph {@link Matrix4f} heap allocation and skips 4x4 matrix multiplication
     * when {@code renderable} is a {@code BakedSheetGlyph} glyph or effect instance writing to an
     * exact bulk-capable {@link BufferBuilder}. Returns {@code false} for custom renderables or
     * wrapped consumers so the pooled {@link Glyph2dMatrix4f} never escapes.
     */
    public static boolean tryBuildGlyphVertices(
        Matrix3x2fc pose, TextRenderable renderable, VertexConsumer consumer
    ) {
        if (!isFastGlyphsEnabled() || pose == null || renderable == null || consumer == null
            || !isFastGlyphRenderable(renderable) || !isExactBulkConsumer(consumer)) {
            return false;
        }
        Glyph2dMatrix4f m = acquireGlyph2dMatrix();
        try {
            m.prepare2d(pose);
            renderable.render(m, consumer, GLYPH_FULL_BRIGHT, true);
            RenderAccelState.glyph2dFast++;
            return true;
        } finally {
            m.srcPose = null;
            m.inUse = false;
        }
    }

    private static boolean fallbackGlyph(Matrix4fc pose) {
        if (pose instanceof Glyph2dMatrix4f g2d) {
            g2d.ensureSynced();
        }
        return false;
    }

    private static long packUv(float u, float v) {
        return (Float.floatToRawIntBits(u) & 0xFFFFFFFFL)
            | ((long) Float.floatToRawIntBits(v) << 32);
    }

    private static int argbToAbgr(int argb) {
        return (argb & 0xFF00FF00) | ((argb & 0x00FF0000) >>> 16) | ((argb & 0xFF) << 16);
    }

    private static boolean isExactBulkConsumer(VertexConsumer consumer) {
        return consumer instanceof MarrowBufferBuilderAccess
            && (!(consumer instanceof BufferBuilder) || consumer.getClass() == BufferBuilder.class);
    }

    /**
     * Nestmate fast path for {@code BakedSheetGlyph.renderChar}: reserves all 4, 8, or 16 vertices
     * (normal, shadow, bold, shadow+bold) in one bulk call and writes directly to native memory.
     */
    public static boolean tryRenderGlyphChar(
        Matrix4fc pose, VertexConsumer consumer, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1
    ) {
        if (!isFastGlyphsEnabled() || pose == null || consumer == null || !isExactBulkConsumer(consumer)) {
            return fallbackGlyph(pose);
        }
        int mask = glyphFastLayoutMask();
        if (mask == 0) {
            return fallbackGlyph(pose);
        }
        boolean hasShadow = shadowColor != 0;
        int passCount = (hasShadow ? 2 : 1) * (bold ? 2 : 1);
        int vertexCount = passCount << 2;
        MarrowBufferBuilderAccess acc = (MarrowBufferBuilderAccess) consumer;
        boolean preferGuiFmt = flat || (pose instanceof Glyph2dMatrix4f);

        int fmt = GLYPH_FMT_NONE;
        long ptr = 0L;
        if (preferGuiFmt) {
            if ((mask & GLYPH_FMT_PTC) != 0) {
                ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, vertexCount);
                fmt = GLYPH_FMT_PTC;
            }
        } else if ((mask & GLYPH_FMT_PTLC) != 0) {
            ptr = acc.marrow$reserveBulkVertices(
                DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, vertexCount);
            fmt = GLYPH_FMT_PTLC;
        }
        if (ptr == 0L) {
            return tryRenderGlyphCharSlow(acc, mask, preferGuiFmt, passCount, vertexCount, pose, light, flat,
                x, y, color, shadowColor, italic, bold, boldOffset, shadowOffset,
                left, right, up, down, u0, u1, v0, v1, hasShadow);
        }
        emitGlyphCharInternal(ptr, fmt, pose, light, flat, x, y, color, shadowColor,
            italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1, hasShadow);
        RenderAccelState.glyphQuadsFast += passCount;
        RenderAccelState.glyphQuadsBulk += passCount;
        return true;
    }

    private static boolean tryRenderGlyphCharSlow(
        MarrowBufferBuilderAccess acc, int mask, boolean preferGuiFmt, int passCount, int vertexCount,
        Matrix4fc pose, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1, boolean hasShadow
    ) {
        int fmt;
        long ptr;
        if (preferGuiFmt) {
            if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        } else {
            if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        }
        emitGlyphCharInternal(ptr, fmt, pose, light, flat, x, y, color, shadowColor,
            italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1, hasShadow);
        RenderAccelState.glyphQuadsFast += passCount;
        RenderAccelState.glyphQuadsBulk += passCount;
        return true;
    }

    private static void emitGlyphCharInternal(
        long ptr, int fmt, Matrix4fc pose, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1, boolean hasShadow
    ) {
        if (pose instanceof Glyph2dMatrix4f g2d && g2d.valid2d) {
            emitGlyphChar2d(ptr, fmt, g2d, light, flat, x, y, color, shadowColor,
                italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1, hasShadow);
        } else {
            emitGlyphChar3d(ptr, fmt, pose, light, flat, x, y, color, shadowColor,
                italic, bold, boldOffset, shadowOffset, left, right, up, down, u0, u1, v0, v1, hasShadow);
        }
    }

    private static void emitGlyphChar2d(
        long ptr, int fmt, Glyph2dMatrix4f g2d, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1, boolean hasShadow
    ) {
        float shearTop = italic ? (1.0f - 0.25f * up) : 0.0f;
        float shearBottom = italic ? (1.0f - 0.25f * down) : 0.0f;
        long uv00 = packUv(u0, v0);
        long uv01 = packUv(u0, v1);
        long uv11 = packUv(u1, v1);
        long uv10 = packUv(u1, v0);
        int quadBytes = (fmt == GLYPH_FMT_PTC) ? (GLYPH_PTC_VERTEX_SIZE * 4) : (GLYPH_PTLC_VERTEX_SIZE * 4);
        if (bold) {
            emitGlyphCharBold2d(ptr, fmt, g2d, light, flat, x, y, color, shadowColor,
                boldOffset, shadowOffset, left, right, up, down,
                shearTop, shearBottom, uv00, uv01, uv11, uv10, quadBytes, hasShadow);
            return;
        }
        float fgDepth = 0.0f;
        if (hasShadow) {
            int sAbgr = argbToAbgr(shadowColor);
            float sx = x + shadowOffset;
            float sy = y + shadowOffset;
            emitGlyphQuad2d(ptr, fmt, g2d,
                (sx + left) + shearTop, (sx + left) + shearBottom,
                (sx + right) + shearBottom, (sx + right) + shearTop,
                sy + up, sy + down, 0.0f,
                uv00, uv01, uv11, uv10, sAbgr, light);
            ptr += quadBytes;
            fgDepth = flat ? 0.0f : 0.03f;
        }
        emitGlyphQuad2d(ptr, fmt, g2d,
            (x + left) + shearTop, (x + left) + shearBottom,
            (x + right) + shearBottom, (x + right) + shearTop,
            y + up, y + down, fgDepth,
            uv00, uv01, uv11, uv10, argbToAbgr(color), light);
    }

    private static void emitGlyphCharBold2d(
        long ptr, int fmt, Glyph2dMatrix4f g2d, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float shearTop, float shearBottom,
        long uv00, long uv01, long uv11, long uv10, int quadBytes, boolean hasShadow
    ) {
        float depthOffset = flat ? 0.0f : 0.001f;
        float fgDepth = 0.0f;
        if (hasShadow) {
            int sAbgr = argbToAbgr(shadowColor);
            float sx = x + shadowOffset;
            float sy = y + shadowOffset;
            float sbx = (x + boldOffset) + shadowOffset;
            emitGlyphQuad2d(ptr, fmt, g2d,
                (sx + left) + shearTop - 0.1f, (sx + left) + shearBottom - 0.1f,
                (sx + right) + shearBottom + 0.1f, (sx + right) + shearTop + 0.1f,
                (sy + up) - 0.1f, (sy + down) + 0.1f, 0.0f,
                uv00, uv01, uv11, uv10, sAbgr, light);
            ptr += quadBytes;
            emitGlyphQuad2d(ptr, fmt, g2d,
                (sbx + left) + shearTop - 0.1f, (sbx + left) + shearBottom - 0.1f,
                (sbx + right) + shearBottom + 0.1f, (sbx + right) + shearTop + 0.1f,
                (sy + up) - 0.1f, (sy + down) + 0.1f, depthOffset,
                uv00, uv01, uv11, uv10, sAbgr, light);
            ptr += quadBytes;
            fgDepth = flat ? 0.0f : 0.03f;
        }
        int fgAbgr = argbToAbgr(color);
        emitGlyphQuad2d(ptr, fmt, g2d,
            (x + left) + shearTop - 0.1f, (x + left) + shearBottom - 0.1f,
            (x + right) + shearBottom + 0.1f, (x + right) + shearTop + 0.1f,
            (y + up) - 0.1f, (y + down) + 0.1f, fgDepth,
            uv00, uv01, uv11, uv10, fgAbgr, light);
        ptr += quadBytes;
        float bx = x + boldOffset;
        emitGlyphQuad2d(ptr, fmt, g2d,
            (bx + left) + shearTop - 0.1f, (bx + left) + shearBottom - 0.1f,
            (bx + right) + shearBottom + 0.1f, (bx + right) + shearTop + 0.1f,
            (y + up) - 0.1f, (y + down) + 0.1f, fgDepth + depthOffset,
            uv00, uv01, uv11, uv10, fgAbgr, light);
    }

    private static void emitGlyphChar3d(
        long ptr, int fmt, Matrix4fc pose, int light, boolean flat,
        float x, float y, int color, int shadowColor,
        boolean italic, boolean bold, float boldOffset, float shadowOffset,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1, boolean hasShadow
    ) {
        if (pose instanceof Glyph2dMatrix4f g2d) {
            g2d.ensureSynced();
        }
        float shearTop = italic ? (1.0f - 0.25f * up) : 0.0f;
        float shearBottom = italic ? (1.0f - 0.25f * down) : 0.0f;
        float extra = bold ? 0.1f : 0.0f;
        float depthOffset = flat ? 0.0f : 0.001f;
        long uv00 = packUv(u0, v0);
        long uv01 = packUv(u0, v1);
        long uv11 = packUv(u1, v1);
        long uv10 = packUv(u1, v0);
        int quadBytes = (fmt == GLYPH_FMT_PTC) ? (GLYPH_PTC_VERTEX_SIZE * 4) : (GLYPH_PTLC_VERTEX_SIZE * 4);

        int props = pose.properties();
        float m00 = 0.0f, m01 = 0.0f, m02 = 0.0f;
        float m10 = 0.0f, m11 = 0.0f, m12 = 0.0f;
        float m20 = 0.0f, m21 = 0.0f, m22 = 0.0f;
        float m30 = 0.0f, m31 = 0.0f, m32 = 0.0f;
        if ((props & Matrix4fc.PROPERTY_IDENTITY) == 0) {
            m30 = pose.m30();
            m31 = pose.m31();
            m32 = pose.m32();
            if ((props & Matrix4fc.PROPERTY_TRANSLATION) == 0) {
                m00 = pose.m00(); m01 = pose.m01(); m02 = pose.m02();
                m10 = pose.m10(); m11 = pose.m11(); m12 = pose.m12();
                m20 = pose.m20(); m21 = pose.m21(); m22 = pose.m22();
            }
        }
        float fgDepth = 0.0f;
        if (hasShadow) {
            int sAbgr = argbToAbgr(shadowColor);
            float sx = x + shadowOffset;
            float sy = y + shadowOffset;
            emitGlyphQuad3d(ptr, fmt, props,
                m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                (sx + left) + shearTop - extra, (sx + left) + shearBottom - extra,
                (sx + right) + shearBottom + extra, (sx + right) + shearTop + extra,
                (sy + up) - extra, (sy + down) + extra, 0.0f,
                uv00, uv01, uv11, uv10, sAbgr, light);
            ptr += quadBytes;
            if (bold) {
                float sbx = (x + boldOffset) + shadowOffset;
                emitGlyphQuad3d(ptr, fmt, props,
                    m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                    (sbx + left) + shearTop - 0.1f, (sbx + left) + shearBottom - 0.1f,
                    (sbx + right) + shearBottom + 0.1f, (sbx + right) + shearTop + 0.1f,
                    (sy + up) - 0.1f, (sy + down) + 0.1f, depthOffset,
                    uv00, uv01, uv11, uv10, sAbgr, light);
                ptr += quadBytes;
            }
            fgDepth = flat ? 0.0f : 0.03f;
        }
        int fgAbgr = argbToAbgr(color);
        emitGlyphQuad3d(ptr, fmt, props,
            m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
            (x + left) + shearTop - extra, (x + left) + shearBottom - extra,
            (x + right) + shearBottom + extra, (x + right) + shearTop + extra,
            (y + up) - extra, (y + down) + extra, fgDepth,
            uv00, uv01, uv11, uv10, fgAbgr, light);
        if (bold) {
            ptr += quadBytes;
            float bx = x + boldOffset;
            emitGlyphQuad3d(ptr, fmt, props,
                m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                (bx + left) + shearTop - 0.1f, (bx + left) + shearBottom - 0.1f,
                (bx + right) + shearBottom + 0.1f, (bx + right) + shearTop + 0.1f,
                (y + up) - 0.1f, (y + down) + 0.1f, fgDepth + depthOffset,
                uv00, uv01, uv11, uv10, fgAbgr, light);
        }
    }

    /**
     * {@code HEAD_VETO} on {@code BakedSheetGlyph.render} for direct single-quad callers.
     */
    public static boolean tryRenderGlyphQuad(
        Matrix4fc pose, VertexConsumer consumer,
        boolean italic, float x, float y, float z, int color, boolean bold, int light,
        float left, float right, float up, float down,
        float u0, float u1, float v0, float v1
    ) {
        if (!isFastGlyphsEnabled() || pose == null || consumer == null) {
            return fallbackGlyph(pose);
        }
        if (!(consumer instanceof MarrowBufferBuilderAccess acc)
            || (consumer instanceof BufferBuilder && consumer.getClass() != BufferBuilder.class)) {
            return fallbackGlyph(pose);
        }
        int mask = glyphFastLayoutMask();
        if (mask == 0) {
            return fallbackGlyph(pose);
        }
        boolean preferGuiFmt = (pose instanceof Glyph2dMatrix4f) || (z == 0.0f);
        int fmt;
        long ptr;
        if (preferGuiFmt) {
            if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        } else {
            if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        }

        float x0 = x + left;
        float x1 = x + right;
        float y0 = y + up;
        float y1 = y + down;
        float shearTop = italic ? (1.0f - 0.25f * up) : 0.0f;
        float shearBottom = italic ? (1.0f - 0.25f * down) : 0.0f;
        float extra = bold ? 0.1f : 0.0f;
        long uv00 = packUv(u0, v0);
        long uv01 = packUv(u0, v1);
        long uv11 = packUv(u1, v1);
        long uv10 = packUv(u1, v0);
        int abgr = argbToAbgr(color);

        if (pose instanceof Glyph2dMatrix4f g2d && g2d.valid2d && Float.isFinite(z)) {
            emitGlyphQuad2d(ptr, fmt, g2d,
                x0 + shearTop - extra, x0 + shearBottom - extra,
                x1 + shearBottom + extra, x1 + shearTop + extra,
                y0 - extra, y1 + extra, z,
                uv00, uv01, uv11, uv10, abgr, light);
        } else {
            if (pose instanceof Glyph2dMatrix4f g2d) {
                g2d.ensureSynced();
            }
            int props = pose.properties();
            float m00 = 0.0f, m01 = 0.0f, m02 = 0.0f;
            float m10 = 0.0f, m11 = 0.0f, m12 = 0.0f;
            float m20 = 0.0f, m21 = 0.0f, m22 = 0.0f;
            float m30 = 0.0f, m31 = 0.0f, m32 = 0.0f;
            if ((props & Matrix4fc.PROPERTY_IDENTITY) == 0) {
                m30 = pose.m30();
                m31 = pose.m31();
                m32 = pose.m32();
                if ((props & Matrix4fc.PROPERTY_TRANSLATION) == 0) {
                    m00 = pose.m00(); m01 = pose.m01(); m02 = pose.m02();
                    m10 = pose.m10(); m11 = pose.m11(); m12 = pose.m12();
                    m20 = pose.m20(); m21 = pose.m21(); m22 = pose.m22();
                }
            }
            emitGlyphQuad3d(ptr, fmt, props,
                m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                x0 + shearTop - extra, x0 + shearBottom - extra,
                x1 + shearBottom + extra, x1 + shearTop + extra,
                y0 - extra, y1 + extra, z,
                uv00, uv01, uv11, uv10, abgr, light);
        }
        RenderAccelState.glyphQuadsFast++;
        RenderAccelState.glyphQuadsBulk++;
        return true;
    }

    /**
     * Nestmate fast path for {@code BakedSheetGlyph.renderEffect}: reserves 4 or 8 vertices
     * (normal or shadow+normal) in one bulk call and writes directly to native memory.
     */
    public static boolean tryRenderGlyphEffect(
        Matrix4fc pose, VertexConsumer consumer, int light, boolean flat,
        float x0, float y0, float x1, float y1, float depth,
        int color, int shadowColor, float shadowOffset,
        float u0, float u1, float v0, float v1
    ) {
        if (!isFastGlyphsEnabled() || pose == null || consumer == null) {
            return fallbackGlyph(pose);
        }
        if (!(consumer instanceof MarrowBufferBuilderAccess acc)
            || (consumer instanceof BufferBuilder && consumer.getClass() != BufferBuilder.class)) {
            return fallbackGlyph(pose);
        }
        int mask = glyphFastLayoutMask();
        if (mask == 0) {
            return fallbackGlyph(pose);
        }
        boolean hasShadow = shadowColor != 0;
        int passCount = hasShadow ? 2 : 1;
        int vertexCount = passCount << 2;
        boolean preferGuiFmt = flat || (pose instanceof Glyph2dMatrix4f);

        int fmt;
        long ptr;
        if (preferGuiFmt) {
            if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        } else {
            if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, vertexCount)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        }

        emitGlyphEffectInternal(ptr, fmt, pose, light, flat, x0, y0, x1, y1, depth,
            color, shadowColor, shadowOffset, u0, u1, v0, v1, hasShadow);
        RenderAccelState.glyphQuadsFast += passCount;
        RenderAccelState.glyphQuadsBulk += passCount;
        return true;
    }

    private static void emitGlyphEffectInternal(
        long ptr, int fmt, Matrix4fc pose, int light, boolean flat,
        float x0, float y0, float x1, float y1, float depth,
        int color, int shadowColor, float shadowOffset,
        float u0, float u1, float v0, float v1, boolean hasShadow
    ) {
        float z = flat ? 0.0f : depth;
        float zFg = hasShadow ? (z + (flat ? 0.0f : 0.03f)) : z;
        long uv00 = packUv(u0, v0);
        long uv01 = packUv(u0, v1);
        long uv11 = packUv(u1, v1);
        long uv10 = packUv(u1, v0);
        int quadBytes = (fmt == GLYPH_FMT_PTC) ? (GLYPH_PTC_VERTEX_SIZE * 4) : (GLYPH_PTLC_VERTEX_SIZE * 4);

        if (pose instanceof Glyph2dMatrix4f g2d && g2d.valid2d && Float.isFinite(z) && Float.isFinite(zFg)) {
            if (hasShadow) {
                emitEffectQuad2d(ptr, fmt, g2d,
                    x0 + shadowOffset, y0 + shadowOffset, x1 + shadowOffset, y1 + shadowOffset, z,
                    uv00, uv01, uv11, uv10, argbToAbgr(shadowColor), light);
                ptr += quadBytes;
            }
            emitEffectQuad2d(ptr, fmt, g2d,
                x0 + 0.0f, y0 + 0.0f, x1 + 0.0f, y1 + 0.0f, zFg,
                uv00, uv01, uv11, uv10, argbToAbgr(color), light);
        } else {
            if (pose instanceof Glyph2dMatrix4f g2d) {
                g2d.ensureSynced();
            }
            int props = pose.properties();
            float m00 = 0.0f, m01 = 0.0f, m02 = 0.0f;
            float m10 = 0.0f, m11 = 0.0f, m12 = 0.0f;
            float m20 = 0.0f, m21 = 0.0f, m22 = 0.0f;
            float m30 = 0.0f, m31 = 0.0f, m32 = 0.0f;
            if ((props & Matrix4fc.PROPERTY_IDENTITY) == 0) {
                m30 = pose.m30();
                m31 = pose.m31();
                m32 = pose.m32();
                if ((props & Matrix4fc.PROPERTY_TRANSLATION) == 0) {
                    m00 = pose.m00(); m01 = pose.m01(); m02 = pose.m02();
                    m10 = pose.m10(); m11 = pose.m11(); m12 = pose.m12();
                    m20 = pose.m20(); m21 = pose.m21(); m22 = pose.m22();
                }
            }
            if (hasShadow) {
                emitEffectQuad3d(ptr, fmt, props,
                    m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                    x0 + shadowOffset, y0 + shadowOffset, x1 + shadowOffset, y1 + shadowOffset, z,
                    uv00, uv01, uv11, uv10, argbToAbgr(shadowColor), light);
                ptr += quadBytes;
            }
            emitEffectQuad3d(ptr, fmt, props,
                m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                x0 + 0.0f, y0 + 0.0f, x1 + 0.0f, y1 + 0.0f, zFg,
                uv00, uv01, uv11, uv10, argbToAbgr(color), light);
        }
    }

    /**
     * Nestmate fast path for {@code BakedSheetGlyph.buildEffect} for direct single-effect callers.
     */
    public static boolean tryBuildGlyphEffectQuad(
        Matrix4fc pose, VertexConsumer consumer,
        float x0, float y0, float x1, float y1, float offset, float depth,
        int color, int light,
        float u0, float u1, float v0, float v1
    ) {
        if (!isFastGlyphsEnabled() || pose == null || consumer == null) {
            return fallbackGlyph(pose);
        }
        if (!(consumer instanceof MarrowBufferBuilderAccess acc)
            || (consumer instanceof BufferBuilder && consumer.getClass() != BufferBuilder.class)) {
            return fallbackGlyph(pose);
        }
        int mask = glyphFastLayoutMask();
        if (mask == 0) {
            return fallbackGlyph(pose);
        }
        boolean preferGuiFmt = (pose instanceof Glyph2dMatrix4f) || (depth == 0.0f);
        int fmt;
        long ptr;
        if (preferGuiFmt) {
            if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        } else {
            if ((mask & GLYPH_FMT_PTLC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, GLYPH_PTLC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTLC;
            } else if ((mask & GLYPH_FMT_PTC) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_TEX_COLOR, GLYPH_PTC_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PTC;
            } else if ((mask & GLYPH_FMT_PCTL) != 0
                && (ptr = acc.marrow$reserveBulkVertices(
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, GLYPH_PCTL_VERTEX_SIZE, 4)) != 0L) {
                fmt = GLYPH_FMT_PCTL;
            } else {
                return fallbackGlyph(pose);
            }
        }

        long uv00 = packUv(u0, v0);
        long uv01 = packUv(u0, v1);
        long uv11 = packUv(u1, v1);
        long uv10 = packUv(u1, v0);
        int abgr = argbToAbgr(color);
        float rx0 = x0 + offset;
        float ry0 = y0 + offset;
        float rx1 = x1 + offset;
        float ry1 = y1 + offset;

        if (pose instanceof Glyph2dMatrix4f g2d && g2d.valid2d && Float.isFinite(depth)) {
            emitEffectQuad2d(ptr, fmt, g2d, rx0, ry0, rx1, ry1, depth, uv00, uv01, uv11, uv10, abgr, light);
        } else {
            if (pose instanceof Glyph2dMatrix4f g2d) {
                g2d.ensureSynced();
            }
            int props = pose.properties();
            float m00 = 0.0f, m01 = 0.0f, m02 = 0.0f;
            float m10 = 0.0f, m11 = 0.0f, m12 = 0.0f;
            float m20 = 0.0f, m21 = 0.0f, m22 = 0.0f;
            float m30 = 0.0f, m31 = 0.0f, m32 = 0.0f;
            if ((props & Matrix4fc.PROPERTY_IDENTITY) == 0) {
                m30 = pose.m30();
                m31 = pose.m31();
                m32 = pose.m32();
                if ((props & Matrix4fc.PROPERTY_TRANSLATION) == 0) {
                    m00 = pose.m00(); m01 = pose.m01(); m02 = pose.m02();
                    m10 = pose.m10(); m11 = pose.m11(); m12 = pose.m12();
                    m20 = pose.m20(); m21 = pose.m21(); m22 = pose.m22();
                }
            }
            emitEffectQuad3d(ptr, fmt, props,
                m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32,
                rx0, ry0, rx1, ry1, depth, uv00, uv01, uv11, uv10, abgr, light);
        }
        RenderAccelState.glyphQuadsFast++;
        RenderAccelState.glyphQuadsBulk++;
        return true;
    }

    private static void emitGlyphQuad2d(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float vx0, float vx1, float vx2, float vx3,
        float yTop, float yBot, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        if (g2d.is2dTranslation && Float.isFinite(vx0 + vx1 + vx2 + vx3 + yTop + yBot)) {
            float p20 = g2d.p20;
            float p21 = g2d.p21;
            float vz = z + 0.0f;
            float tyTop = yTop + p21;
            float tyBot = yBot + p21;
            writeQuadVertices(ptr, fmt,
                vx0 + p20, tyTop, vz, uv00,
                vx1 + p20, tyBot, vz, uv01,
                vx2 + p20, tyBot, vz, uv11,
                vx3 + p20, tyTop, vz, uv10,
                abgr, light);
            return;
        }
        emitGlyphQuad2dAffine(ptr, fmt, g2d, vx0, vx1, vx2, vx3, yTop, yBot, z,
            uv00, uv01, uv11, uv10, abgr, light);
    }

    private static void emitGlyphQuad2dAffine(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float vx0, float vx1, float vx2, float vx3,
        float yTop, float yBot, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        if (!Float.isFinite(vx0 + vx1 + vx2 + vx3 + yTop + yBot)) {
            emitGlyphQuad2dFallback3d(ptr, fmt, g2d, vx0, vx1, vx2, vx3, yTop, yBot, z,
                uv00, uv01, uv11, uv10, abgr, light);
            return;
        }
        float vz = z + 0.0f;
        float p00 = g2d.p00, p01 = g2d.p01;
        float p10 = g2d.p10, p11 = g2d.p11;
        float p20 = g2d.p20, p21 = g2d.p21;
        float topX = org.joml.Math.fma(p10, yTop, p20);
        float topY = org.joml.Math.fma(p11, yTop, p21);
        float botX = org.joml.Math.fma(p10, yBot, p20);
        float botY = org.joml.Math.fma(p11, yBot, p21);
        writeQuadVertices(ptr, fmt,
            org.joml.Math.fma(p00, vx0, topX), org.joml.Math.fma(p01, vx0, topY), vz, uv00,
            org.joml.Math.fma(p00, vx1, botX), org.joml.Math.fma(p01, vx1, botY), vz, uv01,
            org.joml.Math.fma(p00, vx2, botX), org.joml.Math.fma(p01, vx2, botY), vz, uv11,
            org.joml.Math.fma(p00, vx3, topX), org.joml.Math.fma(p01, vx3, topY), vz, uv10,
            abgr, light);
    }

    private static void emitGlyphQuad2dFallback3d(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float vx0, float vx1, float vx2, float vx3,
        float yTop, float yBot, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        g2d.ensureSynced();
        emitGlyphQuad3d(ptr, fmt, g2d.properties(),
            g2d.m00(), g2d.m01(), g2d.m02(),
            g2d.m10(), g2d.m11(), g2d.m12(),
            g2d.m20(), g2d.m21(), g2d.m22(),
            g2d.m30(), g2d.m31(), g2d.m32(),
            vx0, vx1, vx2, vx3, yTop, yBot, z,
            uv00, uv01, uv11, uv10, abgr, light);
    }

    private static void emitEffectQuad2d(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float rx0, float ry0, float rx1, float ry1, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        // Effect quad order: v0=(rx0,ry1), v1=(rx1,ry1), v2=(rx1,ry0), v3=(rx0,ry0).
        if (g2d.is2dTranslation && Float.isFinite(rx0 + ry0 + rx1 + ry1)) {
            float p20 = g2d.p20;
            float p21 = g2d.p21;
            float vz = z + 0.0f;
            float tx0 = rx0 + p20;
            float tx1 = rx1 + p20;
            float ty1 = ry1 + p21;
            float ty0 = ry0 + p21;
            writeQuadVertices(ptr, fmt,
                tx0, ty1, vz, uv00,
                tx1, ty1, vz, uv01,
                tx1, ty0, vz, uv11,
                tx0, ty0, vz, uv10,
                abgr, light);
            return;
        }
        emitEffectQuad2dAffine(ptr, fmt, g2d, rx0, ry0, rx1, ry1, z,
            uv00, uv01, uv11, uv10, abgr, light);
    }

    private static void emitEffectQuad2dAffine(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float rx0, float ry0, float rx1, float ry1, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        if (!Float.isFinite(rx0 + ry0 + rx1 + ry1)) {
            emitEffectQuad2dFallback3d(ptr, fmt, g2d, rx0, ry0, rx1, ry1, z,
                uv00, uv01, uv11, uv10, abgr, light);
            return;
        }
        float vz = z + 0.0f;
        float p00 = g2d.p00, p01 = g2d.p01;
        float p10 = g2d.p10, p11 = g2d.p11;
        float p20 = g2d.p20, p21 = g2d.p21;
        float botX = org.joml.Math.fma(p10, ry1, p20);
        float botY = org.joml.Math.fma(p11, ry1, p21);
        float topX = org.joml.Math.fma(p10, ry0, p20);
        float topY = org.joml.Math.fma(p11, ry0, p21);
        writeQuadVertices(ptr, fmt,
            org.joml.Math.fma(p00, rx0, botX), org.joml.Math.fma(p01, rx0, botY), vz, uv00,
            org.joml.Math.fma(p00, rx1, botX), org.joml.Math.fma(p01, rx1, botY), vz, uv01,
            org.joml.Math.fma(p00, rx1, topX), org.joml.Math.fma(p01, rx1, topY), vz, uv11,
            org.joml.Math.fma(p00, rx0, topX), org.joml.Math.fma(p01, rx0, topY), vz, uv10,
            abgr, light);
    }

    private static void emitEffectQuad2dFallback3d(
        long ptr, int fmt, Glyph2dMatrix4f g2d,
        float rx0, float ry0, float rx1, float ry1, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        g2d.ensureSynced();
        emitEffectQuad3d(ptr, fmt, g2d.properties(),
            g2d.m00(), g2d.m01(), g2d.m02(),
            g2d.m10(), g2d.m11(), g2d.m12(),
            g2d.m20(), g2d.m21(), g2d.m22(),
            g2d.m30(), g2d.m31(), g2d.m32(),
            rx0, ry0, rx1, ry1, z,
            uv00, uv01, uv11, uv10, abgr, light);
    }

    private static void emitGlyphQuad3d(
        long ptr, int fmt, int props,
        float m00, float m01, float m02,
        float m10, float m11, float m12,
        float m20, float m21, float m22,
        float m30, float m31, float m32,
        float vx0, float vx1, float vx2, float vx3,
        float yTop, float yBot, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
            writeQuadVertices(ptr, fmt,
                vx0, yTop, z, uv00,
                vx1, yBot, z, uv01,
                vx2, yBot, z, uv11,
                vx3, yTop, z, uv10,
                abgr, light);
            return;
        }
        if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
            float tyTop = yTop + m31;
            float tyBot = yBot + m31;
            float tz = z + m32;
            writeQuadVertices(ptr, fmt,
                vx0 + m30, tyTop, tz, uv00,
                vx1 + m30, tyBot, tz, uv01,
                vx2 + m30, tyBot, tz, uv11,
                vx3 + m30, tyTop, tz, uv10,
                abgr, light);
            return;
        }
        float tzX = org.joml.Math.fma(m20, z, m30);
        float tzY = org.joml.Math.fma(m21, z, m31);
        float tzZ = org.joml.Math.fma(m22, z, m32);
        float topX = org.joml.Math.fma(m10, yTop, tzX);
        float topY = org.joml.Math.fma(m11, yTop, tzY);
        float topZ = org.joml.Math.fma(m12, yTop, tzZ);
        float botX = org.joml.Math.fma(m10, yBot, tzX);
        float botY = org.joml.Math.fma(m11, yBot, tzY);
        float botZ = org.joml.Math.fma(m12, yBot, tzZ);
        writeQuadVertices(ptr, fmt,
            org.joml.Math.fma(m00, vx0, topX), org.joml.Math.fma(m01, vx0, topY), org.joml.Math.fma(m02, vx0, topZ), uv00,
            org.joml.Math.fma(m00, vx1, botX), org.joml.Math.fma(m01, vx1, botY), org.joml.Math.fma(m02, vx1, botZ), uv01,
            org.joml.Math.fma(m00, vx2, botX), org.joml.Math.fma(m01, vx2, botY), org.joml.Math.fma(m02, vx2, botZ), uv11,
            org.joml.Math.fma(m00, vx3, topX), org.joml.Math.fma(m01, vx3, topY), org.joml.Math.fma(m02, vx3, topZ), uv10,
            abgr, light);
    }

    private static void emitEffectQuad3d(
        long ptr, int fmt, int props,
        float m00, float m01, float m02,
        float m10, float m11, float m12,
        float m20, float m21, float m22,
        float m30, float m31, float m32,
        float rx0, float ry0, float rx1, float ry1, float z,
        long uv00, long uv01, long uv11, long uv10, int abgr, int light
    ) {
        if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
            writeQuadVertices(ptr, fmt,
                rx0, ry1, z, uv00,
                rx1, ry1, z, uv01,
                rx1, ry0, z, uv11,
                rx0, ry0, z, uv10,
                abgr, light);
            return;
        }
        if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
            float tx0 = rx0 + m30;
            float tx1 = rx1 + m30;
            float ty1 = ry1 + m31;
            float ty0 = ry0 + m31;
            float tz = z + m32;
            writeQuadVertices(ptr, fmt,
                tx0, ty1, tz, uv00,
                tx1, ty1, tz, uv01,
                tx1, ty0, tz, uv11,
                tx0, ty0, tz, uv10,
                abgr, light);
            return;
        }
        float tzX = org.joml.Math.fma(m20, z, m30);
        float tzY = org.joml.Math.fma(m21, z, m31);
        float tzZ = org.joml.Math.fma(m22, z, m32);
        float botX = org.joml.Math.fma(m10, ry1, tzX);
        float botY = org.joml.Math.fma(m11, ry1, tzY);
        float botZ = org.joml.Math.fma(m12, ry1, tzZ);
        float topX = org.joml.Math.fma(m10, ry0, tzX);
        float topY = org.joml.Math.fma(m11, ry0, tzY);
        float topZ = org.joml.Math.fma(m12, ry0, tzZ);
        writeQuadVertices(ptr, fmt,
            org.joml.Math.fma(m00, rx0, botX), org.joml.Math.fma(m01, rx0, botY), org.joml.Math.fma(m02, rx0, botZ), uv00,
            org.joml.Math.fma(m00, rx1, botX), org.joml.Math.fma(m01, rx1, botY), org.joml.Math.fma(m02, rx1, botZ), uv01,
            org.joml.Math.fma(m00, rx1, topX), org.joml.Math.fma(m01, rx1, topY), org.joml.Math.fma(m02, rx1, topZ), uv11,
            org.joml.Math.fma(m00, rx0, topX), org.joml.Math.fma(m01, rx0, topY), org.joml.Math.fma(m02, rx0, topZ), uv10,
            abgr, light);
    }

    private static void writeQuadVertices(
        long ptr, int fmt,
        float x0, float y0, float z0, long uv0,
        float x1, float y1, float z1, long uv1,
        float x2, float y2, float z2, long uv2,
        float x3, float y3, float z3, long uv3,
        int abgr, int light
    ) {
        if (fmt == GLYPH_FMT_PTC) {
            writeQuadPtc(ptr, x0, y0, z0, uv0, x1, y1, z1, uv1, x2, y2, z2, uv2, x3, y3, z3, uv3, abgr);
        } else if (fmt == GLYPH_FMT_PTLC) {
            writeQuadPtlc(ptr, x0, y0, z0, uv0, x1, y1, z1, uv1, x2, y2, z2, uv2, x3, y3, z3, uv3, abgr, light);
        } else {
            writeQuadPctl(ptr, x0, y0, z0, uv0, x1, y1, z1, uv1, x2, y2, z2, uv2, x3, y3, z3, uv3, abgr, light);
        }
    }

    private static void writeQuadPtc(
        long ptr,
        float x0, float y0, float z0, long uv0,
        float x1, float y1, float z1, long uv1,
        float x2, float y2, float z2, long uv2,
        float x3, float y3, float z3, long uv3,
        int abgr
    ) {
        // 24 bytes/vertex: Position (0..12), UV0 (12..20), Color ABGR (20..24)
        MemoryUtil.memPutFloatUnaligned(ptr, x0);
        MemoryUtil.memPutFloatUnaligned(ptr + 4L, y0);
        MemoryUtil.memPutFloatUnaligned(ptr + 8L, z0);
        MemoryUtil.memPutLongUnaligned(ptr + 12L, uv0);
        MemoryUtil.memPutIntUnaligned(ptr + 20L, abgr);

        MemoryUtil.memPutFloatUnaligned(ptr + 24L, x1);
        MemoryUtil.memPutFloatUnaligned(ptr + 28L, y1);
        MemoryUtil.memPutFloatUnaligned(ptr + 32L, z1);
        MemoryUtil.memPutLongUnaligned(ptr + 36L, uv1);
        MemoryUtil.memPutIntUnaligned(ptr + 44L, abgr);

        MemoryUtil.memPutFloatUnaligned(ptr + 48L, x2);
        MemoryUtil.memPutFloatUnaligned(ptr + 52L, y2);
        MemoryUtil.memPutFloatUnaligned(ptr + 56L, z2);
        MemoryUtil.memPutLongUnaligned(ptr + 60L, uv2);
        MemoryUtil.memPutIntUnaligned(ptr + 68L, abgr);

        MemoryUtil.memPutFloatUnaligned(ptr + 72L, x3);
        MemoryUtil.memPutFloatUnaligned(ptr + 76L, y3);
        MemoryUtil.memPutFloatUnaligned(ptr + 80L, z3);
        MemoryUtil.memPutLongUnaligned(ptr + 84L, uv3);
        MemoryUtil.memPutIntUnaligned(ptr + 92L, abgr);
    }

    private static void writeQuadPtlc(
        long ptr,
        float x0, float y0, float z0, long uv0,
        float x1, float y1, float z1, long uv1,
        float x2, float y2, float z2, long uv2,
        float x3, float y3, float z3, long uv3,
        int abgr, int light
    ) {
        // 28 bytes/vertex: Position (0..12), UV0 (12..20), UV2 light (20..24), Color ABGR (24..28)
        long lightCol = (light & 0xFFFFFFFFL) | ((long) abgr << 32);
        MemoryUtil.memPutFloatUnaligned(ptr, x0);
        MemoryUtil.memPutFloatUnaligned(ptr + 4L, y0);
        MemoryUtil.memPutFloatUnaligned(ptr + 8L, z0);
        MemoryUtil.memPutLongUnaligned(ptr + 12L, uv0);
        MemoryUtil.memPutLongUnaligned(ptr + 20L, lightCol);

        MemoryUtil.memPutFloatUnaligned(ptr + 28L, x1);
        MemoryUtil.memPutFloatUnaligned(ptr + 32L, y1);
        MemoryUtil.memPutFloatUnaligned(ptr + 36L, z1);
        MemoryUtil.memPutLongUnaligned(ptr + 40L, uv1);
        MemoryUtil.memPutLongUnaligned(ptr + 48L, lightCol);

        MemoryUtil.memPutFloatUnaligned(ptr + 56L, x2);
        MemoryUtil.memPutFloatUnaligned(ptr + 60L, y2);
        MemoryUtil.memPutFloatUnaligned(ptr + 64L, z2);
        MemoryUtil.memPutLongUnaligned(ptr + 68L, uv2);
        MemoryUtil.memPutLongUnaligned(ptr + 76L, lightCol);

        MemoryUtil.memPutFloatUnaligned(ptr + 84L, x3);
        MemoryUtil.memPutFloatUnaligned(ptr + 88L, y3);
        MemoryUtil.memPutFloatUnaligned(ptr + 92L, z3);
        MemoryUtil.memPutLongUnaligned(ptr + 96L, uv3);
        MemoryUtil.memPutLongUnaligned(ptr + 104L, lightCol);
    }

    private static void writeQuadPctl(
        long ptr,
        float x0, float y0, float z0, long uv0,
        float x1, float y1, float z1, long uv1,
        float x2, float y2, float z2, long uv2,
        float x3, float y3, float z3, long uv3,
        int abgr, int light
    ) {
        // 28 bytes/vertex: Position (0..12), Color ABGR (12..16), UV0 (16..24), UV2 light (24..28)
        MemoryUtil.memPutFloatUnaligned(ptr, x0);
        MemoryUtil.memPutFloatUnaligned(ptr + 4L, y0);
        MemoryUtil.memPutFloatUnaligned(ptr + 8L, z0);
        MemoryUtil.memPutIntUnaligned(ptr + 12L, abgr);
        MemoryUtil.memPutLongUnaligned(ptr + 16L, uv0);
        MemoryUtil.memPutIntUnaligned(ptr + 24L, light);

        MemoryUtil.memPutFloatUnaligned(ptr + 28L, x1);
        MemoryUtil.memPutFloatUnaligned(ptr + 32L, y1);
        MemoryUtil.memPutFloatUnaligned(ptr + 36L, z1);
        MemoryUtil.memPutIntUnaligned(ptr + 40L, abgr);
        MemoryUtil.memPutLongUnaligned(ptr + 44L, uv1);
        MemoryUtil.memPutIntUnaligned(ptr + 52L, light);

        MemoryUtil.memPutFloatUnaligned(ptr + 56L, x2);
        MemoryUtil.memPutFloatUnaligned(ptr + 60L, y2);
        MemoryUtil.memPutFloatUnaligned(ptr + 64L, z2);
        MemoryUtil.memPutIntUnaligned(ptr + 68L, abgr);
        MemoryUtil.memPutLongUnaligned(ptr + 72L, uv2);
        MemoryUtil.memPutIntUnaligned(ptr + 80L, light);

        MemoryUtil.memPutFloatUnaligned(ptr + 84L, x3);
        MemoryUtil.memPutFloatUnaligned(ptr + 88L, y3);
        MemoryUtil.memPutFloatUnaligned(ptr + 92L, z3);
        MemoryUtil.memPutIntUnaligned(ptr + 96L, abgr);
        MemoryUtil.memPutLongUnaligned(ptr + 100L, uv3);
        MemoryUtil.memPutIntUnaligned(ptr + 108L, light);
    }
}
