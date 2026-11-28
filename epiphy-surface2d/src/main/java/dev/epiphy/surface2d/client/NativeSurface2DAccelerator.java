// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.epiphy.api.cache.BoundedCache;
import dev.epiphy.api.cache.EvictionPolicy;
import dev.epiphy.api.math.PlaneRayProjector;
import dev.epiphy.client.shader.EpiphyCoreShaders;
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks;
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine;
import dev.epiphy.surface2d.client.world.WorldPlaneInteraction;
import dev.epiphy.surface2d.config.Surface2DConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;

import java.util.List;
import java.util.Map;

/**
 * 面向 2D 平面渲染管线的原生加速门面（同时供脚本层 `Epiphy2DRenderer` 与原生调用方使用）：
 * 1. 转发 `GuiInterceptionHooks` 界面隔离纹理重映射与基于资源管理器的纹理存在性缓存（在 F3+T 资源重载时清空）；
 * 2. 提供基于 `Tesselator` 的双色/三色渐变矩形，以及基于 `POSITION_COLOR_TEX` 与双 UV 变换 uniform 的抗锯齿双采样器蒙版填充（`epiphy:ui_masked_fill`）；
 * 3. 转发 `NativeTextBatchEngine` 的逐字富文本预编译与按图集分桶合批接口，以及 `WorldPlaneInteraction` 世界 2D 平面视线求交接口。
 *
 * 已知边界：所有直接操作 `RenderSystem` / `Tesselator` 的绘制方法必须在客户端主渲染线程调用，且调用前若存在未提交的 `GuiGraphics` 批次需由上层先行刷新。
 */
public final class NativeSurface2DAccelerator {

    public static final NativeSurface2DAccelerator INSTANCE = new NativeSurface2DAccelerator();
    public static final ResourceLocation UI_MASKED_FILL_SHADER_ID = new ResourceLocation("epiphy", "ui_masked_fill");
    private static final ResourceLocation WHITE_PIXEL_RL = new ResourceLocation("epiphy", "textures/effect/white_pixel.png");

    private static final BoundedCache<String, Boolean> textureExistsCache =
            new BoundedCache<>(2048, EvictionPolicy.LRU);

    private NativeSurface2DAccelerator() {}

    public void clearResourceCache() {
        textureExistsCache.clear();
        NativeTextBatchEngine.INSTANCE.clearCache();
    }

    public boolean isSurface2DEnabled() {
        return Surface2DConfig.surface2DEnabled;
    }

    public boolean isNativeTextBatcherEnabled() {
        return Surface2DConfig.nativeTextBatcherEnabled;
    }

    public double getFrameBudgetMs() {
        return Surface2DConfig.surface2DFrameBudgetMs;
    }

    public Object compilePerCharScene(
            List<?> rawUnits,
            boolean unifiedFreq,
            double sharedPeriodMs,
            int styleCode,
            double shiftXScale,
            double shiftYScale,
            double swayXScale,
            double swayYScale,
            double rotDegAmp,
            double swayWin,
            boolean isSnap,
            double transWin,
            double jitterWin,
            double maxDxPx,
            double maxDyPx
    ) {
        return NativeTextBatchEngine.INSTANCE.compileScene(
                rawUnits,
                unifiedFreq,
                sharedPeriodMs,
                styleCode,
                shiftXScale,
                shiftYScale,
                swayXScale,
                swayYScale,
                rotDegAmp,
                swayWin,
                isSnap,
                transWin,
                jitterWin,
                maxDxPx,
                maxDyPx
        );
    }

    public boolean renderPerCharScene(
            Object sceneHandle,
            Matrix4f baseItemMat,
            MultiBufferSource bufferSource,
            Font font,
            boolean seeThrough,
            int startSkipVis,
            int keepEndVis,
            double ageMs,
            double activeShakeAmp,
            boolean isPerCharShake,
            boolean shadow,
            String defOutlineModeStr,
            int defOutlineColor,
            float defOutlineWidth,
            boolean inFade,
            String fadeStyleStr,
            float fadeProgress,
            float px,
            float py,
            float mxx,
            float mxy,
            float myx,
            float myy,
            float screenW,
            float screenH,
            float offPadPx
    ) {
        return NativeTextBatchEngine.INSTANCE.renderScene(
                sceneHandle,
                baseItemMat,
                bufferSource,
                font,
                seeThrough,
                startSkipVis,
                keepEndVis,
                ageMs,
                activeShakeAmp,
                isPerCharShake,
                shadow,
                defOutlineModeStr,
                defOutlineColor,
                defOutlineWidth,
                inFade,
                fadeStyleStr,
                fadeProgress,
                px,
                py,
                mxx,
                mxy,
                myx,
                myy,
                screenW,
                screenH,
                offPadPx
        );
    }

    public Map<String, Object> getTextBatchStats() {
        return NativeTextBatchEngine.INSTANCE.collectStats();
    }

    public PlaneRayProjector.RayHitResult raycastWorldPlane(
            double planeX, double planeY, double planeZ,
            String billboardMode,
            double yawDeg, double pitchDeg, double rollDeg,
            double minLocalX, double maxLocalX,
            double minLocalY, double maxLocalY,
            double blocksPerPixel,
            double maxDistance,
            boolean seeThrough,
            boolean doubleSided,
            float partialTick
    ) {
        return WorldPlaneInteraction.INSTANCE.raycastFromClientCamera(
                planeX, planeY, planeZ,
                billboardMode,
                yawDeg, pitchDeg, rollDeg,
                minLocalX, maxLocalX,
                minLocalY, maxLocalY,
                blocksPerPixel,
                maxDistance,
                seeThrough,
                doubleSided,
                partialTick
        );
    }

    public boolean checkTextureExists(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return false;
        Boolean cached = textureExistsCache.get(rawPath);
        if (cached != null) return cached;

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getResourceManager() == null) return false;
        ResourceLocation rl = ResourceLocation.tryParse(rawPath.trim());
        if (rl == null) {
            textureExistsCache.set(rawPath, Boolean.FALSE);
            return false;
        }
        boolean exists = mc.getResourceManager().getResource(rl).isPresent();
        textureExistsCache.set(rawPath, exists);
        return exists;
    }

    public boolean setTextureRemap(String origPath, String repPath) {
        if (!Surface2DConfig.guiTextureRemapEnabled) return false;
        if (origPath == null || repPath == null || origPath.isEmpty() || repPath.isEmpty()) return false;
        ResourceLocation origRl = ResourceLocation.tryParse(origPath.trim());
        ResourceLocation repRl = ResourceLocation.tryParse(repPath.trim());
        if (origRl == null || repRl == null) return false;
        GuiInterceptionHooks.setTextureRemap(origRl, repRl);
        return true;
    }

    public void setTextureRemaps(Map<?, ?> replaceMap) {
        if (replaceMap == null || replaceMap.isEmpty()) return;
        for (Map.Entry<?, ?> entry : replaceMap.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String orig = String.valueOf(entry.getKey());
            String rep = String.valueOf(entry.getValue());
            if (checkTextureExists(rep)) {
                setTextureRemap(orig, rep);
            }
        }
    }

    public void clearAllTextureRemaps() {
        GuiInterceptionHooks.clearAllTextureRemaps();
    }

    public boolean hasActiveTextureRemaps() {
        return GuiInterceptionHooks.hasTextureRemaps;
    }

    public void drawGradientRect(
            Matrix4f mat,
            float x, float y, float z, float w, float h,
            int fromArgb, int toArgb,
            boolean vertical,
            boolean hasMid, int midArgb, float midPos
    ) {
        if (mat == null || w <= 0.0f || h <= 0.0f || !RenderSystem.isOnRenderThread()) return;
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

        if (hasMid) {
            float mp = Math.max(0.05f, Math.min(0.95f, midPos));
            if (!vertical) {
                float xm = x + w * mp;
                putColorQuad(buf, mat, z, x, y, xm, y + h, fromArgb, midArgb, fromArgb, midArgb);
                putColorQuad(buf, mat, z, xm, y, x + w, y + h, midArgb, toArgb, midArgb, toArgb);
            } else {
                float ym = y + h * mp;
                putColorQuad(buf, mat, z, x, y, x + w, ym, fromArgb, fromArgb, midArgb, midArgb);
                putColorQuad(buf, mat, z, x, ym, x + w, y + h, midArgb, midArgb, toArgb, toArgb);
            }
        } else {
            int tl = fromArgb;
            int tr = vertical ? fromArgb : toArgb;
            int bl = vertical ? toArgb : fromArgb;
            int br = toArgb;
            putColorQuad(buf, mat, z, x, y, x + w, y + h, tl, tr, bl, br);
        }

        Tesselator.getInstance().end();
    }

    /**
     * 兼容简化签名：单色染色 + 默认柔和羽化（feather = 0.025f）双采样器蒙版填充。
     */
    public boolean drawMaskedRect(
            Matrix4f mat,
            String baseTexPath,
            String maskTexPath,
            float x, float y, float z, float w, float h,
            float u0, float v0, float u1, float v1,
            int tintArgb, float threshold
    ) {
        return drawMaskedGradientRect(
                mat,
                baseTexPath,
                maskTexPath,
                x, y, z, w, h,
                u0, v0, u1, v1,
                0.0f, 0.0f, 1.0f, 1.0f,
                tintArgb, tintArgb, tintArgb, tintArgb,
                threshold,
                0.025f
        );
    }

    /**
     * 完整单 Pass 双采样器异形蒙版填充：
     * - 采用标准 {@link DefaultVertexFormat#POSITION_COLOR_TEX}（顶点 `UV0` 固定为归一化局部 `[0..1]`），避免占用整数光照属性 `UV2`；
     * - 支持基底纹理视差采样区间 `[baseU0..baseU1, baseV0..baseV1]`、遮罩子图区间 `[maskU0..maskU1, maskV0..maskV1]`、四角独立硬件渐变染色，
     *   以及 `[threshold - feather, threshold + feather]` 的 `smoothstep` 边缘抗锯齿羽化。
     */
    public boolean drawMaskedGradientRect(
            Matrix4f mat,
            String baseTexPath,
            String maskTexPath,
            float x, float y, float z, float w, float h,
            float baseU0, float baseV0, float baseU1, float baseV1,
            float maskU0, float maskV0, float maskU1, float maskV1,
            int tlArgb, int trArgb, int blArgb, int brArgb,
            float threshold, float feather
    ) {
        if (mat == null || maskTexPath == null || w <= 0.0f || h <= 0.0f || !RenderSystem.isOnRenderThread()) return false;
        EpiphyCoreShaders.CompiledShaderHandle handle = EpiphyCoreShaders.getShader(UI_MASKED_FILL_SHADER_ID);
        if (handle == null) return false;

        ResourceLocation baseRl = (baseTexPath != null && !baseTexPath.isEmpty())
                ? ResourceLocation.tryParse(baseTexPath.trim())
                : WHITE_PIXEL_RL;
        ResourceLocation maskRl = ResourceLocation.tryParse(maskTexPath.trim());
        if (baseRl == null || maskRl == null) return false;

        float clampedThresh = Math.max(0.0f, Math.min(1.0f, threshold));
        float clampedFeather = Math.max(0.0005f, Math.min(0.5f, feather));
        float lo = Math.max(0.0f, clampedThresh - clampedFeather);
        float hi = Math.min(1.0f, clampedThresh + clampedFeather);

        var threshUniform = handle.uniform("MaskThreshold");
        if (threshUniform != null) {
            threshUniform.set(lo, Math.max(lo + 0.0005f, hi));
        }
        var baseUvUniform = handle.uniform("BaseUvTransform");
        if (baseUvUniform != null) {
            baseUvUniform.set(baseU0, baseV0, baseU1 - baseU0, baseV1 - baseV0);
        }
        var maskUvUniform = handle.uniform("MaskUvTransform");
        if (maskUvUniform != null) {
            maskUvUniform.set(maskU0, maskV0, maskU1 - maskU0, maskV1 - maskV0);
        }

        int prevTex1 = RenderSystem.getShaderTexture(1);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShader(handle::getInstance);
        RenderSystem.setShaderTexture(0, baseRl);
        RenderSystem.setShaderTexture(1, maskRl);

        try {
            BufferBuilder buf = Tesselator.getInstance().getBuilder();
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX);
            putColorTexVert(buf, mat, x, y + h, z, blArgb, 0.0f, 1.0f);
            putColorTexVert(buf, mat, x + w, y + h, z, brArgb, 1.0f, 1.0f);
            putColorTexVert(buf, mat, x + w, y, z, trArgb, 1.0f, 0.0f);
            putColorTexVert(buf, mat, x, y, z, tlArgb, 0.0f, 0.0f);
            Tesselator.getInstance().end();
            return true;
        } finally {
            RenderSystem.setShaderTexture(1, prevTex1);
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        }
    }

    private static void putColorQuad(
            BufferBuilder buf, Matrix4f mat, float z,
            float x0, float y0, float x1, float y1,
            int tl, int tr, int bl, int br
    ) {
        putColorVert(buf, mat, x1, y0, z, tr);
        putColorVert(buf, mat, x0, y0, z, tl);
        putColorVert(buf, mat, x0, y1, z, bl);
        putColorVert(buf, mat, x1, y1, z, br);
    }

    private static void putColorVert(BufferBuilder buf, Matrix4f mat, float x, float y, float z, int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        buf.vertex(mat, x, y, z).color(r, g, b, a).endVertex();
    }

    private static void putColorTexVert(BufferBuilder buf, Matrix4f mat, float x, float y, float z, int argb, float u, float v) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        buf.vertex(mat, x, y, z).color(r, g, b, a).uv(u, v).endVertex();
    }
}
