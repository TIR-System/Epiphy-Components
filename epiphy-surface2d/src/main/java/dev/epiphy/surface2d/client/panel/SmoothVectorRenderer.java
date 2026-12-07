// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;

/**
 * 面向工业平面 UI 原语的屏幕物理像素自适应羽化抗锯齿（Subpixel Analytic Feathering）矢量渲染器（纯 Java 17 实现）。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>根据当前窗口 {@code guiScale} 动态换算约 {@code 0.92} 个屏幕物理像素对应的逻辑羽化半宽，为凸多边形、斜切几何块（{@code 45°} chamfer）、
 *       圆点、同心天体刻度弧、斜纹剖面条与拓扑箭头连线生成实心核心与一圈线性 Alpha 衰减裙边，消除高缩放倍率下的阶梯锯齿；</li>
 *   <li>全部顶点直接写入 {@link GuiGraphics#bufferSource()} 的 {@link RenderType#gui()} 原生批次缓冲（与 {@code GuiGraphics.fill} 共用同一
 *       {@code POSITION_COLOR} 四边形批次），配合调用方局部 {@code drawManaged} 作用域合并为单次提交，消除独立 {@code Tesselator.end()} 与多余
 *       {@code flush()} 引发的管线冲洗开销；</li>
 *   <li>已知边界：仅限客户端渲染线程调用；在 {@code drawManaged} 外部单独调用时由调用方或本类按需触发单次提交，所有几何均写入 {@code z = 0} 平面。</li>
 * </ul>
 */
public final class SmoothVectorRenderer {

    private static final int MAX_POLY_VERTS = 24;
    private static final float[] SCRATCH_NX = new float[MAX_POLY_VERTS];
    private static final float[] SCRATCH_NY = new float[MAX_POLY_VERTS];
    private static final float[] SCRATCH_IX = new float[MAX_POLY_VERTS];
    private static final float[] SCRATCH_IY = new float[MAX_POLY_VERTS];
    private static final float[] SCRATCH_OX = new float[MAX_POLY_VERTS];
    private static final float[] SCRATCH_OY = new float[MAX_POLY_VERTS];
    private static final float[] POLY_X = new float[MAX_POLY_VERTS];
    private static final float[] POLY_Y = new float[MAX_POLY_VERTS];

    private static float cachedFeatherUnits = 0.46f;

    private SmoothVectorRenderer() {
    }

    /**
     * 每帧渲染开始时刷新一次物理像素羽化半宽，避免单帧内反复查询窗口缩放倍率。
     */
    public static void refreshFrameFeatherCache() {
        double scale = 2.0;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getWindow() != null) {
                scale = Math.max(1.0, mc.getWindow().getGuiScale());
            }
        } catch (Throwable ignored) {
        }
        cachedFeatherUnits = (float) (0.92 / scale);
    }

    public static float resolvePhysicalFeatherUnits() {
        return cachedFeatherUnits;
    }

    /**
     * 绘制带屏幕亚像素平滑羽化边缘的斜切几何块（支持左上与右下独立 {@code 45°} 斜切）。
     */
    public static void drawSmoothChamferedBox(
            GuiGraphics g,
            float x,
            float y,
            float w,
            float h,
            float chamferTopLeft,
            float chamferBottomRight,
            int fillArgb
    ) {
        if (w <= 0.5f || h <= 0.5f) {
            return;
        }
        int alpha = (fillArgb >>> 24) & 0xFF;
        if (alpha == 0) {
            return;
        }
        int n = buildChamferPolygon(x, y, w, h, chamferTopLeft, chamferBottomRight);
        drawSmoothConvexPolygon(g, POLY_X, POLY_Y, n, fillArgb);
    }

    /**
     * 纯几何抗锯齿机械横向擦入填充（兼容单向擦入调用，委托给穿出式双边几何求解）。
     */
    public static void drawSmoothChamferedWipe(
            GuiGraphics g,
            float x,
            float y,
            float w,
            float h,
            float chamferBottomRight,
            float progress,
            int fillArgb,
            int sheenArgb
    ) {
        drawSmoothChamferedPassThroughWipe(
                g, x, y, w, h, chamferBottomRight,
                0f, progress, fillArgb, sheenArgb, sheenArgb
        );
    }

    /**
     * 穿出式纯几何抗锯齿擦入/退场填充：
     * - 进入悬停：`[0, rightRatio]` 从左向右推进铺满；
     * - 移出退场：`[leftRatio, 1]` 左边界继续向右推进将色块顺向推出右侧（不倒放回缩，且零 `enableScissor` 无闪空）；
     * - 过渡期间在活跃运动前沿叠加 1.2px 浅蓝扫描线与 3 条间距递增的地形深度尾迹细纹。
     */
    public static void drawSmoothChamferedPassThroughWipe(
            GuiGraphics g,
            float x,
            float y,
            float w,
            float h,
            float chamferBottomRight,
            float leftRatio,
            float rightRatio,
            int fillArgb,
            int scanLineArgb,
            int sheenArgb
    ) {
        if (w <= 1f || h <= 1f) {
            return;
        }
        float l = clamp(leftRatio, 0f, 1f);
        float r = clamp(rightRatio, 0f, 1f);
        if (r - l <= 0.01f) {
            return;
        }
        float cbr = clamp(chamferBottomRight, 0f, Math.min(w, h) - 0.5f);
        float xL = x + w * l;
        float xR = x + w * r;
        if (xR - xL < 0.7f) {
            return;
        }

        float chamferStartX = x + w - cbr;
        int n = 0;
        POLY_X[n] = xL;
        POLY_Y[n++] = y;
        POLY_X[n] = xR;
        POLY_Y[n++] = y;

        if (cbr <= 0.05f || xR <= chamferStartX) {
            POLY_X[n] = xR;
            POLY_Y[n++] = y + h;
            POLY_X[n] = xL;
            POLY_Y[n++] = y + h;
        } else if (xL < chamferStartX) {
            float cutR = xR - chamferStartX;
            POLY_X[n] = xR;
            POLY_Y[n++] = y + h - cutR;
            POLY_X[n] = chamferStartX;
            POLY_Y[n++] = y + h;
            POLY_X[n] = xL;
            POLY_Y[n++] = y + h;
        } else {
            float cutR = xR - chamferStartX;
            float cutL = xL - chamferStartX;
            POLY_X[n] = xR;
            POLY_Y[n++] = y + h - cutR;
            POLY_X[n] = xL;
            POLY_Y[n++] = y + h - cutL;
        }
        drawSmoothConvexPolygon(g, POLY_X, POLY_Y, n, fillArgb);

        boolean isExiting = l > 0.015f;
        boolean inMotion = (!isExiting && r > 0.02f && r < 0.985f) || (isExiting && l < 0.985f);
        if (!inMotion) {
            return;
        }

        // 2. 斜角高光扫光带 + 3 道间距递增的地形扫描尾迹纹
        float phase = isExiting ? l : r;
        float bell = (float) Math.sin(phase * Math.PI);
        float activeEdgeX = isExiting ? xL : xR;

        if (((sheenArgb >>> 24) & 0xFF) > 0) {
            float sheenW = Math.min(18f, w * 0.26f);
            float skew = Math.min(h * 0.42f, 8.5f);
            float topLeft = isExiting ? activeEdgeX : Math.max(xL, activeEdgeX - sheenW);
            float topRight = isExiting ? Math.min(xR, activeEdgeX + sheenW) : activeEdgeX;
            float botLeft = clamp(topLeft - skew, xL, xR);
            float botRight = clamp(topRight - skew, xL, xR);

            int baseA = (sheenArgb >>> 24) & 0xFF;
            int outA = clampInt(Math.round(baseA * bell), 0, 255);
            if (outA > 2 && topRight - topLeft > 0.8f) {
                int dynSheen = (outA << 24) | (sheenArgb & 0xFFFFFF);
                float maxBotR = (cbr > 0.05f && botRight > chamferStartX) ? (y + h - (botRight - chamferStartX) - 0.5f) : (y + h - 0.6f);
                float maxBotL = (cbr > 0.05f && botLeft > chamferStartX) ? (y + h - (botLeft - chamferStartX) - 0.5f) : (y + h - 0.6f);
                POLY_X[0] = topLeft;
                POLY_Y[0] = y + 0.6f;
                POLY_X[1] = topRight;
                POLY_Y[1] = y + 0.6f;
                POLY_X[2] = botRight;
                POLY_Y[2] = Math.max(y + 1f, maxBotR);
                POLY_X[3] = botLeft;
                POLY_Y[3] = Math.max(y + 1f, maxBotL);
                drawSmoothConvexPolygon(g, POLY_X, POLY_Y, 4, dynSheen);
            }
        }

        if (((scanLineArgb >>> 24) & 0xFF) > 0) {
            Matrix4f pose = g.pose().last().pose();
            VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());
            float feather = resolvePhysicalFeatherUnits();
            float sR = ((scanLineArgb >>> 16) & 0xFF) / 255f;
            float sG = ((scanLineArgb >>> 8) & 0xFF) / 255f;
            float sB = (scanLineArgb & 0xFF) / 255f;
            float sA = (((scanLineArgb >>> 24) & 0xFF) / 255f) * (0.45f + 0.55f * bell);

            float edgeBotY = (cbr > 0.05f && activeEdgeX > chamferStartX)
                    ? Math.max(y + 1f, y + h - (activeEdgeX - chamferStartX))
                    : (y + h - 0.4f);
            emitFeatheredSegment(buf, pose, activeEdgeX, y + 0.4f, activeEdgeX, edgeBotY, 1.35f, feather, sR, sG, sB, sA);

            // 后方拖曳 3 道间距递增、透明度递减的深度扫描细纹
            float dir = isExiting ? 1f : -1f;
            float[] offsets = {3.5f, 8.0f, 14.0f};
            for (int i = 0; i < offsets.length; i++) {
                float tx = activeEdgeX + dir * offsets[i];
                if (tx <= xL + 0.8f || tx >= xR - 0.8f) continue;
                float tBotY = (cbr > 0.05f && tx > chamferStartX)
                        ? Math.max(y + 1.5f, y + h - (tx - chamferStartX))
                        : (y + h - 1.2f);
                float trailA = sA * (0.42f - i * 0.11f);
                if (trailA > 0.03f) {
                    emitFeatheredSegment(buf, pose, tx, y + 1.2f, tx - 2.2f, tBotY, 0.80f, feather, sR, sG, sB, trailA);
                }
            }
        }
    }

    /**
     * 绘制柔和抗锯齿三次贝塞尔曲线连接线（含末端切向实心箭头与可选沿曲线定向能量流束），避免多节点连线堆叠成垂直实心柱。
     */
    public static void drawSmoothCubicBezier(
            GuiGraphics g,
            float x0,
            float y0,
            float cx0,
            float cy0,
            float cx1,
            float cy1,
            float x1,
            float y1,
            int argb,
            float strokeWidth,
            boolean dashed,
            boolean arrowAtEnd,
            boolean animatePulse,
            float pulsePhase,
            int beamCoreArgb,
            int beamGlowArgb
    ) {
        int alphaInt = (argb >>> 24) & 0xFF;
        if (alphaInt == 0) {
            return;
        }
        float a = alphaInt / 255f;
        float r = ((argb >>> 16) & 0xFF) / 255f;
        float gr = ((argb >>> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        float feather = resolvePhysicalFeatherUnits();

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        int steps = 14;
        float endT = arrowAtEnd ? 0.965f : 1.0f;
        float prevX = x0;
        float prevY = y0;
        float lastDx = x1 - cx1;
        float lastDy = y1 - cy1;

        for (int i = 1; i <= steps; i++) {
            float t = (endT * i) / steps;
            float inv = 1f - t;
            float inv2 = inv * inv;
            float t2 = t * t;
            float px = inv2 * inv * x0 + 3f * inv2 * t * cx0 + 3f * inv * t2 * cx1 + t2 * t * x1;
            float py = inv2 * inv * y0 + 3f * inv2 * t * cy0 + 3f * inv * t2 * cy1 + t2 * t * y1;
            if (!dashed || (i % 2 == 1)) {
                emitFeatheredSegment(buf, pose, prevX, prevY, px, py, strokeWidth, feather, r, gr, b, a);
            }
            if (i == steps) {
                lastDx = px - prevX;
                lastDy = py - prevY;
            }
            prevX = px;
            prevY = py;
        }

        // 沿贝塞尔曲线切向流动的定向微光流束
        if (animatePulse && !dashed) {
            float headT = clamp(pulsePhase, 0.04f, 0.96f);
            float ga = ((beamGlowArgb >>> 24) & 0xFF) / 255f;
            float gR = ((beamGlowArgb >>> 16) & 0xFF) / 255f;
            float gG = ((beamGlowArgb >>> 8) & 0xFF) / 255f;
            float gB = (beamGlowArgb & 0xFF) / 255f;

            float ca = ((beamCoreArgb >>> 24) & 0xFF) / 255f;
            float cR = ((beamCoreArgb >>> 16) & 0xFF) / 255f;
            float cG = ((beamCoreArgb >>> 8) & 0xFF) / 255f;
            float cB = (beamCoreArgb & 0xFF) / 255f;

            for (int seg = 0; seg < 3; seg++) {
                float tEnd = headT - seg * 0.055f;
                float tStart = Math.max(0f, tEnd - 0.068f);
                if (tEnd <= 0.02f || tEnd - tStart < 0.005f) continue;
                float sx = evalCubic(x0, cx0, cx1, x1, tStart);
                float sy = evalCubic(y0, cy0, cy1, y1, tStart);
                float ex = evalCubic(x0, cx0, cx1, x1, tEnd);
                float ey = evalCubic(y0, cy0, cy1, y1, tEnd);
                float fade = 1f - seg * 0.30f;
                emitFeatheredSegment(buf, pose, sx, sy, ex, ey, strokeWidth * (1.75f - seg * 0.2f), feather, gR, gG, gB, ga * fade * 0.55f);
                emitFeatheredSegment(buf, pose, sx, sy, ex, ey, strokeWidth * (1.05f - seg * 0.15f), feather, cR, cG, cB, ca * fade * 0.92f);
            }
            float hx = evalCubic(x0, cx0, cx1, x1, headT);
            float hy = evalCubic(y0, cy0, cy1, y1, headT);
            float tx = evalCubic(x0, cx0, cx1, x1, Math.min(1f, headT + 0.02f)) - hx;
            float ty = evalCubic(y0, cy0, cy1, y1, Math.min(1f, headT + 0.02f)) - hy;
            drawSmoothRotatedDiamond(g, hx, hy, strokeWidth * 1.45f, (float) Math.atan2(ty, tx), beamCoreArgb);
        }

        // 末端切向实心抗锯齿三角箭头
        if (arrowAtEnd) {
            float dLen = (float) Math.hypot(lastDx, lastDy);
            if (dLen > 0.05f) {
                float ux = lastDx / dLen;
                float uy = lastDy / dLen;
                float baseLen = 5.2f;
                float halfWing = 2.7f;
                float bx = x1 - ux * baseLen;
                float by = y1 - uy * baseLen;
                float nx = -uy;
                float ny = ux;
                POLY_X[0] = x1;
                POLY_Y[0] = y1;
                POLY_X[1] = bx - nx * halfWing;
                POLY_Y[1] = by - ny * halfWing;
                POLY_X[2] = bx + nx * halfWing;
                POLY_Y[2] = by + ny * halfWing;
                drawSmoothConvexPolygon(g, POLY_X, POLY_Y, 3, argb);
            }
        }
    }

    private static float evalCubic(float p0, float p1, float p2, float p3, float t) {
        float inv = 1f - t;
        float inv2 = inv * inv;
        float t2 = t * t;
        return inv2 * inv * p0 + 3f * inv2 * t * p1 + 3f * inv * t2 * p2 + t2 * t * p3;
    }

    private static int clampInt(int v, int minVal, int maxVal) {
        return Math.max(minVal, Math.min(maxVal, v));
    }

    /**
     * 绘制贴合斜切几何块外轮廓的抗锯齿细描边。
     */
    public static void drawSmoothChamferedOutline(
            GuiGraphics g,
            float x,
            float y,
            float w,
            float h,
            float chamferTopLeft,
            float chamferBottomRight,
            float strokeWidth,
            int strokeArgb
    ) {
        if (w <= 1f || h <= 1f) {
            return;
        }
        int alpha = (strokeArgb >>> 24) & 0xFF;
        if (alpha == 0) {
            return;
        }
        int n = buildChamferPolygon(x, y, w, h, chamferTopLeft, chamferBottomRight);
        float a = alpha / 255f;
        float r = ((strokeArgb >>> 16) & 0xFF) / 255f;
        float gr = ((strokeArgb >>> 8) & 0xFF) / 255f;
        float b = (strokeArgb & 0xFF) / 255f;
        float feather = resolvePhysicalFeatherUnits();

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());
        for (int i = 0; i < n; i++) {
            int next = (i + 1) % n;
            emitFeatheredSegment(buf, pose, POLY_X[i], POLY_Y[i], POLY_X[next], POLY_Y[next], strokeWidth, feather, r, gr, b, a);
        }
    }

    /**
     * 绘制抗锯齿实心圆点或指示信标。
     */
    public static void drawSmoothDisc(GuiGraphics g, float cx, float cy, float radius, int fillArgb) {
        if (radius <= 0.2f) {
            return;
        }
        int segs = radius <= 3.5f ? 8 : 14;
        for (int i = 0; i < segs; i++) {
            double ang = (Math.PI * 2.0 * i) / segs;
            POLY_X[i] = cx + (float) Math.cos(ang) * radius;
            POLY_Y[i] = cy + (float) Math.sin(ang) * radius;
        }
        drawSmoothConvexPolygon(g, POLY_X, POLY_Y, segs, fillArgb);
    }

    /**
     * 绘制带旋转角度的抗锯齿实心菱形/方形信标。
     */
    public static void drawSmoothRotatedDiamond(GuiGraphics g, float cx, float cy, float radius, float angleRad, int fillArgb) {
        if (radius <= 0.2f) {
            return;
        }
        for (int i = 0; i < 4; i++) {
            double ang = angleRad + i * (Math.PI * 0.5);
            POLY_X[i] = cx + (float) Math.cos(ang) * radius;
            POLY_Y[i] = cy + (float) Math.sin(ang) * radius;
        }
        drawSmoothConvexPolygon(g, POLY_X, POLY_Y, 4, fillArgb);
    }

    /**
     * 绘制任意凸多边形并附加 1 物理像素抗锯齿羽化边缘（直接写入 {@link RenderType#gui()} 批次流）。
     */
    public static void drawSmoothConvexPolygon(GuiGraphics g, float[] xs, float[] ys, int count, int fillArgb) {
        if (count < 3 || count > MAX_POLY_VERTS) {
            return;
        }
        int alphaInt = (fillArgb >>> 24) & 0xFF;
        if (alphaInt == 0) {
            return;
        }
        float a = alphaInt / 255f;
        float r = ((fillArgb >>> 16) & 0xFF) / 255f;
        float gr = ((fillArgb >>> 8) & 0xFF) / 255f;
        float b = (fillArgb & 0xFF) / 255f;

        float signedArea2 = 0f;
        float cx = 0f;
        float cy = 0f;
        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            signedArea2 += (xs[i] * ys[next] - xs[next] * ys[i]);
            cx += xs[i];
            cy += ys[i];
        }
        if (Math.abs(signedArea2) < 0.01f) {
            return;
        }
        cx /= count;
        cy /= count;
        float orient = signedArea2 > 0f ? 1f : -1f;

        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            float dx = xs[next] - xs[i];
            float dy = ys[next] - ys[i];
            float len = (float) Math.hypot(dx, dy);
            if (len < 1e-4f) {
                SCRATCH_NX[i] = 0f;
                SCRATCH_NY[i] = 0f;
            } else {
                SCRATCH_NX[i] = (dy * orient) / len;
                SCRATCH_NY[i] = (-dx * orient) / len;
            }
        }

        float halfFeather = resolvePhysicalFeatherUnits() * 0.52f;
        for (int i = 0; i < count; i++) {
            int prev = (i + count - 1) % count;
            float mx = SCRATCH_NX[prev] + SCRATCH_NX[i];
            float my = SCRATCH_NY[prev] + SCRATCH_NY[i];
            float mLen = (float) Math.hypot(mx, my);
            float miterX;
            float miterY;
            if (mLen < 1e-4f) {
                miterX = SCRATCH_NX[i];
                miterY = SCRATCH_NY[i];
            } else {
                mx /= mLen;
                my /= mLen;
                float cosHalf = Math.max(0.45f, mx * SCRATCH_NX[i] + my * SCRATCH_NY[i]);
                miterX = mx / cosHalf;
                miterY = my / cosHalf;
            }
            SCRATCH_IX[i] = xs[i] - miterX * halfFeather;
            SCRATCH_IY[i] = ys[i] - miterY * halfFeather;
            SCRATCH_OX[i] = xs[i] + miterX * halfFeather;
            SCRATCH_OY[i] = ys[i] + miterY * halfFeather;
        }

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        // 1. 实心内核心扇（严格采用屏幕逆时针正面绕序 signedArea2 < 0，与 GuiGraphics.fill 一致，避免背面剔除）
        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            if (orient > 0f) {
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
            } else {
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
            }
        }

        // 2. 沿轮廓外扩 1 物理像素的平滑羽化裙边
        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            if (orient > 0f) {
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_OX[next], SCRATCH_OY[next], 0f).color(r, gr, b, 0f).endVertex();
                buf.vertex(pose, SCRATCH_OX[i], SCRATCH_OY[i], 0f).color(r, gr, b, 0f).endVertex();
            } else {
                buf.vertex(pose, SCRATCH_OX[i], SCRATCH_OY[i], 0f).color(r, gr, b, 0f).endVertex();
                buf.vertex(pose, SCRATCH_OX[next], SCRATCH_OY[next], 0f).color(r, gr, b, 0f).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
            }
        }
    }

    /**
     * 绘制抗锯齿的 {@code 45°} 平行工业斜纹剖面条（支持动态呼吸相位）。
     */
    public static void drawSmoothDiagonalHatch(
            GuiGraphics g,
            float x,
            float y,
            float w,
            float h,
            int argb,
            float stepPx,
            float strokeWidth,
            float phaseOffsetPx
    ) {
        if (w <= 2f || h <= 2f) {
            return;
        }
        int alphaInt = (argb >>> 24) & 0xFF;
        if (alphaInt == 0) {
            return;
        }
        float a = alphaInt / 255f;
        float r = ((argb >>> 16) & 0xFF) / 255f;
        float gr = ((argb >>> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        float feather = resolvePhysicalFeatherUnits();

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        float step = Math.max(3.5f, stepPx);
        float modPhase = ((phaseOffsetPx % step) + step) % step;
        float span = w + h;
        for (float offset = -h + modPhase; offset <= span; offset += step) {
            float xBottom = x + offset;
            float xTop = x + offset + h;
            float dx = xTop - xBottom;
            float t0 = 0f;
            float t1 = 1f;
            if (dx > 0.001f) {
                t0 = Math.max(t0, (x - xBottom) / dx);
                t1 = Math.min(t1, (x + w - xBottom) / dx);
            }
            if (t1 > t0) {
                float px0 = xBottom + dx * t0;
                float py0 = (y + h) - h * t0;
                float px1 = xBottom + dx * t1;
                float py1 = (y + h) - h * t1;
                emitFeatheredSegment(buf, pose, px0, py0, px1, py1, strokeWidth, feather, r, gr, b, a);
            }
        }
    }

    /**
     * 绘制带平滑羽化边缘的实线/虚线与终点实心抗锯齿三角箭头。
     */
    public static void drawSmoothConnector(
            GuiGraphics g,
            float x0,
            float y0,
            float x1,
            float y1,
            int argb,
            float strokeWidth,
            boolean dashed,
            boolean arrowAtEnd
    ) {
        float len = (float) Math.hypot(x1 - x0, y1 - y0);
        if (len < 0.8f) {
            return;
        }
        int alphaInt = (argb >>> 24) & 0xFF;
        if (alphaInt == 0) {
            return;
        }
        float a = alphaInt / 255f;
        float r = ((argb >>> 16) & 0xFF) / 255f;
        float gr = ((argb >>> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        float feather = resolvePhysicalFeatherUnits();

        float ux = (x1 - x0) / len;
        float uy = (y1 - y0) / len;
        float lineEnd = (arrowAtEnd && len > 6f) ? (len - 4.2f) : len;

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        if (!dashed) {
            emitFeatheredSegment(buf, pose, x0, y0, x0 + ux * lineEnd, y0 + uy * lineEnd, strokeWidth, feather, r, gr, b, a);
        } else {
            float dashLen = 4.5f;
            float gapLen = 3.2f;
            for (float d = 0f; d < lineEnd; d += (dashLen + gapLen)) {
                float dEnd = Math.min(lineEnd, d + dashLen);
                emitFeatheredSegment(
                        buf,
                        pose,
                        x0 + ux * d,
                        y0 + uy * d,
                        x0 + ux * dEnd,
                        y0 + uy * dEnd,
                        strokeWidth,
                        feather,
                        r,
                        gr,
                        b,
                        a
                );
            }
        }

        if (arrowAtEnd && len >= 5.8f) {
            float baseLen = 5.4f;
            float halfWing = 2.9f;
            float bx = x1 - ux * baseLen;
            float by = y1 - uy * baseLen;
            float nx = -uy;
            float ny = ux;
            POLY_X[0] = x1;
            POLY_Y[0] = y1;
            POLY_X[1] = bx - nx * halfWing;
            POLY_Y[1] = by - ny * halfWing;
            POLY_X[2] = bx + nx * halfWing;
            POLY_Y[2] = by + ny * halfWing;
            drawSmoothConvexPolygon(g, POLY_X, POLY_Y, 3, argb);
        }
    }

    /**
     * 沿有向线段绘制工业定向能量流束（3 段渐隐光带尾迹 + 前端微光菱形脉冲切片），替代简陋单点圆球。
     */
    public static void drawDirectionalEnergyBeam(
            GuiGraphics g,
            float x0,
            float y0,
            float x1,
            float y1,
            float headT,
            int coreArgb,
            int glowArgb,
            float beamWidth
    ) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 3.0f) {
            return;
        }
        float clampedT = clamp(headT, 0f, 1f);
        float ux = dx / len;
        float uy = dy / len;
        float feather = resolvePhysicalFeatherUnits();
        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        float ga = ((glowArgb >>> 24) & 0xFF) / 255f;
        float gr = ((glowArgb >>> 16) & 0xFF) / 255f;
        float gg = ((glowArgb >>> 8) & 0xFF) / 255f;
        float gb = (glowArgb & 0xFF) / 255f;

        float ca = ((coreArgb >>> 24) & 0xFF) / 255f;
        float cr = ((coreArgb >>> 16) & 0xFF) / 255f;
        float cg = ((coreArgb >>> 8) & 0xFF) / 255f;
        float cb = (coreArgb & 0xFF) / 255f;

        float headDist = clampedT * len;
        float trailTotal = Math.min(len * 0.42f, 24.0f);

        // 1. 三段逐级衰减的宽幅光带尾迹
        for (int seg = 0; seg < 3; seg++) {
            float dEnd = headDist - seg * (trailTotal / 3.0f);
            float dStart = Math.max(0f, dEnd - (trailTotal / 3.0f) * 1.15f);
            if (dEnd <= 0.5f || dEnd - dStart < 0.6f) {
                continue;
            }
            float fade = (1.0f - seg * 0.30f);
            float sx = x0 + ux * dStart;
            float sy = y0 + uy * dStart;
            float ex = x0 + ux * dEnd;
            float ey = y0 + uy * dEnd;
            emitFeatheredSegment(buf, pose, sx, sy, ex, ey, beamWidth * (1.85f - seg * 0.25f), feather, gr, gg, gb, ga * fade * 0.58f);
            emitFeatheredSegment(buf, pose, sx, sy, ex, ey, beamWidth * (1.05f - seg * 0.18f), feather, cr, cg, cb, ca * fade * 0.92f);
        }

        // 2. 流束前端定向菱形工业信标切片（随线段方向对齐）
        float hx = x0 + ux * headDist;
        float hy = y0 + uy * headDist;
        float angle = (float) Math.atan2(uy, ux);
        drawSmoothRotatedDiamond(g, hx, hy, beamWidth * 1.45f, angle, coreArgb);
    }

    /**
     * 绘制清晰可读的闭合工程地形等高线簇与高程测量准星（仅概览控制中心使用，含首曲线与加粗计曲线层次）。
     */
    public static void drawTopographicContourLines(
            GuiGraphics g,
            float vx,
            float vy,
            float vw,
            float vh,
            double ageSeconds,
            int baseLineArgb,
            int skyHintArgb
    ) {
        if (vw < 140f || vh < 90f) {
            return;
        }
        float feather = resolvePhysicalFeatherUnits();
        float ba = ((baseLineArgb >>> 24) & 0xFF) / 255f;
        float br = ((baseLineArgb >>> 16) & 0xFF) / 255f;
        float bg = ((baseLineArgb >>> 8) & 0xFF) / 255f;
        float bb = (baseLineArgb & 0xFF) / 255f;

        float sa = ((skyHintArgb >>> 24) & 0xFF) / 255f;
        float sr = ((skyHintArgb >>> 16) & 0xFF) / 255f;
        float sg = ((skyHintArgb >>> 8) & 0xFF) / 255f;
        float sb = (skyHintArgb & 0xFF) / 255f;

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        float[][] clusters = new float[][] {
            { vx + vw * 0.22f, vy + vh * 0.28f, Math.min(vw, vh) * 0.54f, 0.4f },
            { vx + vw * 0.80f, vy + vh * 0.68f, Math.min(vw, vh) * 0.58f, 1.9f },
            { vx + vw * 0.52f, vy + vh * 0.46f, Math.max(vw, vh) * 0.44f, 3.2f }
        };
        float drift = (float) (ageSeconds * 0.14);
        int segs = 44;

        for (int c = 0; c < clusters.length; c++) {
            float ccx = clusters[c][0];
            float ccy = clusters[c][1];
            float maxR = clusters[c][2];
            float seed = clusters[c][3];
            int rings = (c == 2) ? 5 : 6;
            for (int ring = 1; ring <= rings; ring++) {
                float rBase = maxR * ((float) ring / (float) rings);
                boolean indexContour = (ring % 3 == 0);
                boolean skyTint = (c == 1 && ring % 2 == 0) || (c == 2 && ring == 3);
                float strokeW = indexContour ? 1.35f : 0.85f;
                float cr = skyTint ? sr : br;
                float cg = skyTint ? sg : bg;
                float cb = skyTint ? sb : bb;
                float ca = skyTint
                    ? Math.min(0.62f, sa * (indexContour ? 1.35f : 0.92f))
                    : Math.min(0.68f, ba * (indexContour ? 1.15f : 0.78f));

                float prevX = 0f;
                float prevY = 0f;
                for (int s = 0; s <= segs; s++) {
                    double theta = (Math.PI * 2.0 * s) / segs;
                    float mod = 1.0f
                        + 0.14f * (float) Math.sin(theta * 2.0 + seed + ring * 0.45f + drift * 0.35f)
                        + 0.08f * (float) Math.cos(theta * 3.0 - seed * 0.7f - drift * 0.25f);
                    float rr = rBase * mod;
                    float px = ccx + (float) Math.cos(theta) * rr * 1.18f;
                    float py = ccy + (float) Math.sin(theta) * rr * 0.82f;
                    if (s > 0) {
                        emitFeatheredSegment(buf, pose, prevX, prevY, px, py, strokeW, feather, cr, cg, cb, ca);
                    }
                    prevX = px;
                    prevY = py;
                }
            }
            // 高程测量中心十字标
            emitFeatheredSegment(buf, pose, ccx - 5f, ccy, ccx + 5f, ccy, 0.9f, feather, sr, sg, sb, Math.min(0.75f, sa * 1.35f));
            emitFeatheredSegment(buf, pose, ccx, ccy - 5f, ccx, ccy + 5f, 0.9f, feather, sr, sg, sb, Math.min(0.75f, sa * 1.35f));
        }
    }

    /**
     * 在主画布底层绘制融合「终末地精密工业标尺」与「星空 NASA 天体测绘仪」的动态抗锯齿环境装饰层（含浅蓝轨道点缀）。
     */
    public static void drawIndustrialAstrolabeBackdrop(
            GuiGraphics g,
            float vx,
            float vy,
            float vw,
            float vh,
            double ageSeconds,
            int primaryLineArgb,
            int accentHintArgb,
            int skyAccentArgb
    ) {
        if (vw < 120f || vh < 80f) {
            return;
        }
        float feather = resolvePhysicalFeatherUnits();
        float pa = ((primaryLineArgb >>> 24) & 0xFF) / 255f;
        float pr = ((primaryLineArgb >>> 16) & 0xFF) / 255f;
        float pg = ((primaryLineArgb >>> 8) & 0xFF) / 255f;
        float pb = (primaryLineArgb & 0xFF) / 255f;

        float aa = ((accentHintArgb >>> 24) & 0xFF) / 255f;
        float ar = ((accentHintArgb >>> 16) & 0xFF) / 255f;
        float ag = ((accentHintArgb >>> 8) & 0xFF) / 255f;
        float ab = (accentHintArgb & 0xFF) / 255f;

        float sa = ((skyAccentArgb >>> 24) & 0xFF) / 255f;
        float sr = ((skyAccentArgb >>> 16) & 0xFF) / 255f;
        float sg = ((skyAccentArgb >>> 8) & 0xFF) / 255f;
        float sb = (skyAccentArgb & 0xFF) / 255f;

        float cx = vx + vw * 0.78f;
        float cy = vy + vh * 0.56f;
        float baseR = Math.min(vw, vh) * 0.46f;
        float rInner = baseR * 0.64f;
        float rOuter = baseR * 1.28f;

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        // 1. 终末地风格工业十字轴基准线与底部游标刻度尺
        emitFeatheredSegment(buf, pose, vx + 16f, cy, vx + vw - 16f, cy, 0.75f, feather, pr, pg, pb, pa * 0.50f);
        emitFeatheredSegment(buf, pose, cx, vy + 12f, cx, vy + vh - 12f, 0.75f, feather, pr, pg, pb, pa * 0.50f);

        float rulerY = vy + vh - 8f;
        for (float rx = vx + 24f; rx < vx + vw - 24f; rx += 16f) {
            boolean major = (((int) ((rx - vx) / 16f)) % 4) == 0;
            float tickH = major ? 4.5f : 2.2f;
            if (major) {
                emitFeatheredSegment(buf, pose, rx, rulerY - tickH, rx, rulerY, 0.85f, feather, sr, sg, sb, sa * 0.85f);
            } else {
                emitFeatheredSegment(buf, pose, rx, rulerY - tickH, rx, rulerY, 0.75f, feather, pr, pg, pb, pa * 0.55f);
            }
        }

        // 2. 主方位角刻度环（40 段主环 + 24 枚机械分度齿）
        emitArcSegments(buf, pose, cx, cy, baseR, 0f, (float) (Math.PI * 2.0), 40, false, 0.9f, feather, pr, pg, pb, pa * 0.82f);
        for (int t = 0; t < 24; t++) {
            double ang = (Math.PI * 2.0 * t) / 24.0;
            float cosA = (float) Math.cos(ang);
            float sinA = (float) Math.sin(ang);
            boolean major = (t % 3 == 0);
            float tickLen = major ? 5.2f : 2.5f;
            emitFeatheredSegment(
                    buf,
                    pose,
                    cx + cosA * (baseR - tickLen),
                    cy + sinA * (baseR - tickLen),
                    cx + cosA * (baseR + 1.2f),
                    cy + sinA * (baseR + 1.2f),
                    0.85f,
                    feather,
                    major ? sr : pr,
                    major ? sg : pg,
                    major ? sb : pb,
                    major ? sa * 0.92f : pa * 0.62f
            );
        }

        // 3. 顺时针缓慢旋转的双扇区追星弧（宇航橙 + 浅蓝轨道双色）
        float slowCw = (float) (ageSeconds * 0.085);
        emitArcSegments(buf, pose, cx, cy, rOuter, slowCw, slowCw + 1.35f, 18, false, 1.15f, feather, sr, sg, sb, sa * 0.92f);
        emitArcSegments(
                buf,
                pose,
                cx,
                cy,
                rOuter,
                slowCw + (float) Math.PI,
                slowCw + (float) Math.PI + 1.10f,
                16,
                false,
                1.05f,
                feather,
                ar,
                ag,
                ab,
                aa * 0.85f
        );

        // 4. 逆时针差速旋转的浅蓝内测距虚线环 + 4 段缓慢旋转扫描扇区弧
        float slowCcw = (float) (-ageSeconds * 0.13);
        float breathe = 0.74f + 0.26f * (float) Math.sin(ageSeconds * 1.15);
        emitArcSegments(buf, pose, cx, cy, rInner, slowCcw, slowCcw + (float) (Math.PI * 2.0), 28, true, 0.9f, feather, sr, sg, sb, sa * 0.72f * breathe);

        float scanAng = (float) (ageSeconds * 0.34);
        for (int s = 0; s < 4; s++) {
            float a0 = scanAng - s * 0.12f;
            float a1 = a0 - 0.12f;
            float fade = (1.0f - s * 0.22f) * 0.45f;
            emitArcSegments(buf, pose, cx, cy, baseR * 0.84f, a1, a0, 3, false, 1.35f, feather, ar, ag, ab, aa * fade);
        }

        // 5. 沿外环与内环巡航的两枚抗锯齿卫星菱形游标（宇航橙 + 浅蓝点缀）
        float sat1X = cx + (float) Math.cos(slowCw + 1.35f) * rOuter;
        float sat1Y = cy + (float) Math.sin(slowCw + 1.35f) * rOuter;
        drawSmoothRotatedDiamond(g, sat1X, sat1Y, 3.2f, slowCw + 0.78f, accentHintArgb);

        float sat2X = cx + (float) Math.cos(slowCcw + 0.6f) * rInner;
        float sat2Y = cy + (float) Math.sin(slowCcw + 0.6f) * rInner;
        drawSmoothRotatedDiamond(g, sat2X, sat2Y, 2.5f, slowCcw + 0.78f, skyAccentArgb);
    }

    private static int buildChamferPolygon(float x, float y, float w, float h, float chamferTopLeft, float chamferBottomRight) {
        float maxC = Math.max(0f, Math.min(w, h) - 0.5f);
        float ctl = clamp(chamferTopLeft, 0f, maxC);
        float cbr = clamp(chamferBottomRight, 0f, maxC);

        int n = 0;
        if (ctl > 0.05f) {
            POLY_X[n] = x + ctl;
            POLY_Y[n++] = y;
        } else {
            POLY_X[n] = x;
            POLY_Y[n++] = y;
        }
        POLY_X[n] = x + w;
        POLY_Y[n++] = y;

        if (cbr > 0.05f) {
            POLY_X[n] = x + w;
            POLY_Y[n++] = y + h - cbr;
            POLY_X[n] = x + w - cbr;
            POLY_Y[n++] = y + h;
        } else {
            POLY_X[n] = x + w;
            POLY_Y[n++] = y + h;
        }

        POLY_X[n] = x;
        POLY_Y[n++] = y + h;

        if (ctl > 0.05f) {
            POLY_X[n] = x;
            POLY_Y[n++] = y + ctl;
        }
        return n;
    }

    private static void emitArcSegments(
            VertexConsumer buf,
            Matrix4f pose,
            float cx,
            float cy,
            float radius,
            float startAng,
            float endAng,
            int steps,
            boolean dashed,
            float strokeWidth,
            float feather,
            float r,
            float g,
            float b,
            float a
    ) {
        float prevX = cx + (float) Math.cos(startAng) * radius;
        float prevY = cy + (float) Math.sin(startAng) * radius;
        for (int s = 1; s <= steps; s++) {
            float t = (float) s / (float) steps;
            float ang = startAng + (endAng - startAng) * t;
            float curX = cx + (float) Math.cos(ang) * radius;
            float curY = cy + (float) Math.sin(ang) * radius;
            if (!dashed || (s % 2 == 1)) {
                emitFeatheredSegment(buf, pose, prevX, prevY, curX, curY, strokeWidth, feather, r, g, b, a);
            }
            prevX = curX;
            prevY = curY;
        }
    }

    private static void emitFeatheredSegment(
            VertexConsumer buf,
            Matrix4f pose,
            float x0,
            float y0,
            float x1,
            float y1,
            float strokeWidth,
            float feather,
            float r,
            float g,
            float b,
            float a
    ) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 0.04f) {
            return;
        }
        float nx = -dy / len;
        float ny = dx / len;
        float coreHalf = Math.max(0.18f, (strokeWidth - feather * 0.5f) * 0.5f);
        float outerHalf = coreHalf + feather;

        // 中心实心脊（屏幕逆时针正面绕序 signedArea2 < 0，避免 RenderType.gui() 背面剔除）
        buf.vertex(pose, x0 - nx * coreHalf, y0 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x0 + nx * coreHalf, y0 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 + nx * coreHalf, y1 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 - nx * coreHalf, y1 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();

        // 正法线侧羽化翼（coreHalf -> outerHalf）
        buf.vertex(pose, x0 + nx * coreHalf, y0 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x0 + nx * outerHalf, y0 + ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x1 + nx * outerHalf, y1 + ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x1 + nx * coreHalf, y1 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();

        // 负法线侧羽化翼（-outerHalf -> -coreHalf）
        buf.vertex(pose, x0 - nx * outerHalf, y0 - ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x0 - nx * coreHalf, y0 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 - nx * coreHalf, y1 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 - nx * outerHalf, y1 - ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
    }

    /**
     * 在概览控制中心左侧绘制精密双环同心刻度盘、等高引导弧与测量准星。
     */
    public static void drawOverviewControlDial(
            GuiGraphics g,
            float cx,
            float cy,
            float radius,
            double ageSeconds,
            int ringArgb,
            int accentArgb,
            int skyArgb
    ) {
        if (radius < 20f) {
            return;
        }
        float feather = resolvePhysicalFeatherUnits();
        float ra = ((ringArgb >>> 24) & 0xFF) / 255f;
        float rr = ((ringArgb >>> 16) & 0xFF) / 255f;
        float rg = ((ringArgb >>> 8) & 0xFF) / 255f;
        float rb = (ringArgb & 0xFF) / 255f;

        float aa = ((accentArgb >>> 24) & 0xFF) / 255f;
        float ar = ((accentArgb >>> 16) & 0xFF) / 255f;
        float ag = ((accentArgb >>> 8) & 0xFF) / 255f;
        float ab = (accentArgb & 0xFF) / 255f;

        float sa = ((skyArgb >>> 24) & 0xFF) / 255f;
        float sr = ((skyArgb >>> 16) & 0xFF) / 255f;
        float sg = ((skyArgb >>> 8) & 0xFF) / 255f;
        float sb = (skyArgb & 0xFF) / 255f;

        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());

        float innerR = radius * 0.58f;
        float outerR = radius * 1.18f;
        // 外内双同心环与虚线内轨
        emitArcSegments(buf, pose, cx, cy, radius, 0f, (float) (Math.PI * 2.0), 40, false, 0.85f, feather, rr, rg, rb, ra);
        emitArcSegments(buf, pose, cx, cy, innerR, 0f, (float) (Math.PI * 2.0), 32, true, 0.75f, feather, sr, sg, sb, sa * 0.75f);

        // 36 枚机械分度刻度齿（每 3 枚主刻度高亮）
        for (int i = 0; i < 36; i++) {
            double ang = (Math.PI * 2.0 * i) / 36.0;
            float cosA = (float) Math.cos(ang);
            float sinA = (float) Math.sin(ang);
            boolean major = (i % 3 == 0);
            float len = major ? 5.0f : 2.2f;
            emitFeatheredSegment(
                    buf,
                    pose,
                    cx + cosA * (radius - len),
                    cy + sinA * (radius - len),
                    cx + cosA * (radius + 0.8f),
                    cy + sinA * (radius + 0.8f),
                    0.75f,
                    feather,
                    major ? ar : rr,
                    major ? ag : rg,
                    major ? ab : rb,
                    major ? aa * 0.85f : ra * 0.72f
            );
        }

        // 等高渐变外圈对称扫描弧
        float slowDrift = (float) (ageSeconds * 0.06);
        emitArcSegments(buf, pose, cx, cy, outerR, slowDrift, slowDrift + 0.95f, 16, false, 1.0f, feather, ar, ag, ab, aa * 0.72f);
        emitArcSegments(buf, pose, cx, cy, outerR, slowDrift + (float) Math.PI, slowDrift + (float) Math.PI + 0.95f, 16, false, 1.0f, feather, sr, sg, sb, sa * 0.78f);

        // 十字基准准星
        emitFeatheredSegment(buf, pose, cx - radius * 1.05f, cy, cx + radius * 1.05f, cy, 0.7f, feather, rr, rg, rb, ra * 0.65f);
        emitFeatheredSegment(buf, pose, cx, cy - radius * 1.05f, cx, cy + radius * 1.05f, 0.7f, feather, rr, rg, rb, ra * 0.65f);
    }

    /**
     * 单批快速绘制等距点阵背景（仅获取一次 `RenderType.gui()` 缓冲，避免逐点调用 `GuiGraphics.fill`）。
     */
    public static void drawSmoothDotGrid(
            GuiGraphics g,
            int startX,
            int startY,
            int endX,
            int endY,
            int step,
            float dotSize,
            int argb
    ) {
        int aInt = (argb >>> 24) & 0xFF;
        if (aInt == 0 || step < 4 || endX <= startX || endY <= startY) {
            return;
        }
        float a = aInt / 255f;
        float r = ((argb >>> 16) & 0xFF) / 255f;
        float gr = ((argb >>> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());
        for (int gy = startY; gy < endY; gy += step) {
            float y0 = gy;
            float y1 = gy + dotSize;
            for (int gx = startX; gx < endX; gx += step) {
                float x0 = gx;
                float x1 = gx + dotSize;
                buf.vertex(pose, x0, y1, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, x1, y1, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, x1, y0, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, x0, y0, 0f).color(r, gr, b, a).endVertex();
            }
        }
    }

    /**
     * 发出四角独立 ARGB 颜色的 GPU 硬件双线性平滑渐变四边形，用于无色阶方块感的拾色器光谱面板与拉杆条。
     */
    public static void drawGradientQuad(
            GuiGraphics g,
            float x0,
            float y0,
            float x1,
            float y1,
            int colTL,
            int colTR,
            int colBR,
            int colBL
    ) {
        if (x1 <= x0 || y1 <= y0) {
            return;
        }
        Matrix4f pose = g.pose().last().pose();
        VertexConsumer buf = g.bufferSource().getBuffer(RenderType.gui());
        buf.vertex(pose, x0, y1, 0f)
                .color(((colBL >>> 16) & 0xFF) / 255f, ((colBL >>> 8) & 0xFF) / 255f, (colBL & 0xFF) / 255f, ((colBL >>> 24) & 0xFF) / 255f)
                .endVertex();
        buf.vertex(pose, x1, y1, 0f)
                .color(((colBR >>> 16) & 0xFF) / 255f, ((colBR >>> 8) & 0xFF) / 255f, (colBR & 0xFF) / 255f, ((colBR >>> 24) & 0xFF) / 255f)
                .endVertex();
        buf.vertex(pose, x1, y0, 0f)
                .color(((colTR >>> 16) & 0xFF) / 255f, ((colTR >>> 8) & 0xFF) / 255f, (colTR & 0xFF) / 255f, ((colTR >>> 24) & 0xFF) / 255f)
                .endVertex();
        buf.vertex(pose, x0, y0, 0f)
                .color(((colTL >>> 16) & 0xFF) / 255f, ((colTL >>> 8) & 0xFF) / 255f, (colTL & 0xFF) / 255f, ((colTL >>> 24) & 0xFF) / 255f)
                .endVertex();
    }

    private static float clamp(float v, float minVal, float maxVal) {
        return Math.max(minVal, Math.min(maxVal, v));
    }
}
