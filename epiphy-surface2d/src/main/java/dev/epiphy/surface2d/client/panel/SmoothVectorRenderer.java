// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;

/**
 * 面向工业平面 UI 原语的屏幕物理像素自适应羽化抗锯齿（Subpixel Analytic Feathering）矢量渲染器（纯 Java 17 实现）。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>根据当前窗口 {@code guiScale} 动态换算约 {@code 0.95} 个屏幕物理像素对应的逻辑羽化半宽，为凸多边形、斜切几何块（{@code 45°} chamfer）、
 *       圆点、同心天体刻度弧、斜纹剖面条与拓扑箭头连线生成实心核心与一圈线性 Alpha 衰减裙边，消除在高缩放倍率下的阶梯锯齿；</li>
 *   <li>全部计算直接使用原始 {@code float} 栈变量与可复用工作数组写入 {@link BufferBuilder}，零每帧包装对象分配；</li>
 *   <li>已知边界：仅限客户端渲染线程调用，调用前会自动 {@code graphics.flush()} 刷写已排队的 GUI 批次，并保持标准混合状态。</li>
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

    private SmoothVectorRenderer() {
    }

    public static float resolvePhysicalFeatherUnits() {
        double scale = 2.0;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getWindow() != null) {
                scale = Math.max(1.0, mc.getWindow().getGuiScale());
            }
        } catch (Throwable ignored) {
        }
        return (float) (0.92 / scale);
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

        drawSmoothConvexPolygon(g, POLY_X, POLY_Y, n, fillArgb);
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

        float a = alpha / 255f;
        float r = ((strokeArgb >>> 16) & 0xFF) / 255f;
        float gr = ((strokeArgb >>> 8) & 0xFF) / 255f;
        float b = (strokeArgb & 0xFF) / 255f;
        float feather = resolvePhysicalFeatherUnits();

        g.flush();
        Matrix4f pose = g.pose().last().pose();
        beginColorQuads();
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder buf = tess.getBuilder();
        for (int i = 0; i < n; i++) {
            int next = (i + 1) % n;
            emitFeatheredSegment(buf, pose, POLY_X[i], POLY_Y[i], POLY_X[next], POLY_Y[next], strokeWidth, feather, r, gr, b, a);
        }
        tess.end();
    }

    /**
     * 绘制抗锯齿实心圆点或指示信标。
     */
    public static void drawSmoothDisc(GuiGraphics g, float cx, float cy, float radius, int fillArgb) {
        if (radius <= 0.2f) {
            return;
        }
        int segs = radius <= 3.5f ? 12 : 18;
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
     * 绘制任意凸多边形并附加 1 物理像素抗锯齿羽化边缘。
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

        // 确定多边形环绕方向（屏幕坐标 Y 向下，signedArea > 0 为顺时针）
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
                // 屏幕坐标系顺时针边的外法线为 (dy, -dx) * orient / len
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

        g.flush();
        Matrix4f pose = g.pose().last().pose();
        beginColorQuads();
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder buf = tess.getBuilder();

        // 1. 实心内核心扇（以退化四顶点填充三角扇，绕序与外围羽化裙边保持一致）
        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            if (orient > 0f) {
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
            } else {
                buf.vertex(pose, cx, cy, 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[next], SCRATCH_IY[next], 0f).color(r, gr, b, a).endVertex();
                buf.vertex(pose, SCRATCH_IX[i], SCRATCH_IY[i], 0f).color(r, gr, b, a).endVertex();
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

        tess.end();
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

        g.flush();
        Matrix4f pose = g.pose().last().pose();
        beginColorQuads();
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder buf = tess.getBuilder();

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
        tess.end();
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

        g.flush();
        Matrix4f pose = g.pose().last().pose();
        beginColorQuads();
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder buf = tess.getBuilder();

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
        tess.end();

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
     * 在主画布底层绘制融合「终末地精密工业标尺」与「星空 NASA 天体测绘仪」的动态抗锯齿环境装饰层。
     */
    public static void drawIndustrialAstrolabeBackdrop(
            GuiGraphics g,
            float vx,
            float vy,
            float vw,
            float vh,
            double ageSeconds,
            int primaryLineArgb,
            int accentHintArgb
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

        float cx = vx + vw * 0.78f;
        float cy = vy + vh * 0.56f;
        float baseR = Math.min(vw, vh) * 0.46f;
        float rInner = baseR * 0.64f;
        float rOuter = baseR * 1.28f;

        g.flush();
        Matrix4f pose = g.pose().last().pose();
        beginColorQuads();
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder buf = tess.getBuilder();

        // 1. 工业十字轴基准线与边缘游标刻度尺
        emitFeatheredSegment(buf, pose, vx + 16f, cy, vx + vw - 16f, cy, 0.75f, feather, pr, pg, pb, pa * 0.55f);
        emitFeatheredSegment(buf, pose, cx, vy + 12f, cx, vy + vh - 12f, 0.75f, feather, pr, pg, pb, pa * 0.55f);

        // 底部与右侧精密工业等距短齿刻度条
        float rulerY = vy + vh - 8f;
        for (float rx = vx + 24f; rx < vx + vw - 24f; rx += 12f) {
            boolean major = (((int) ((rx - vx) / 12f)) % 5) == 0;
            float tickH = major ? 4.5f : 2.2f;
            emitFeatheredSegment(buf, pose, rx, rulerY - tickH, rx, rulerY, 0.8f, feather, pr, pg, pb, pa * (major ? 0.9f : 0.55f));
        }

        // 2. 主方位角刻度环（固定环 + 36 枚机械分度齿）
        emitArcSegments(buf, pose, cx, cy, baseR, 0f, (float) (Math.PI * 2.0), 56, false, 0.9f, feather, pr, pg, pb, pa * 0.85f);
        for (int t = 0; t < 36; t++) {
            double ang = (Math.PI * 2.0 * t) / 36.0;
            float cosA = (float) Math.cos(ang);
            float sinA = (float) Math.sin(ang);
            float tickLen = (t % 3 == 0) ? 5.0f : 2.5f;
            emitFeatheredSegment(
                    buf,
                    pose,
                    cx + cosA * (baseR - tickLen),
                    cy + sinA * (baseR - tickLen),
                    cx + cosA * (baseR + 1.2f),
                    cy + sinA * (baseR + 1.2f),
                    0.85f,
                    feather,
                    pr,
                    pg,
                    pb,
                    pa * (t % 9 == 0 ? 1.0f : 0.65f)
            );
        }

        // 3. 顺时针缓慢旋转的双扇区工业追星弧（NASA 轨道倾角弧）
        float slowCw = (float) (ageSeconds * 0.085);
        emitArcSegments(buf, pose, cx, cy, rOuter, slowCw, slowCw + 1.35f, 24, false, 1.15f, feather, pr, pg, pb, pa * 0.95f);
        emitArcSegments(
                buf,
                pose,
                cx,
                cy,
                rOuter,
                slowCw + (float) Math.PI,
                slowCw + (float) Math.PI + 1.10f,
                20,
                false,
                1.05f,
                feather,
                ar,
                ag,
                ab,
                aa * 0.85f
        );

        // 4. 逆时针差速旋转的内层测距虚线环
        float slowCcw = (float) (-ageSeconds * 0.13);
        emitArcSegments(buf, pose, cx, cy, rInner, slowCcw, slowCcw + (float) (Math.PI * 2.0), 40, true, 0.9f, feather, pr, pg, pb, pa * 0.8f);

        tess.end();

        // 5. 沿外环与内环静谧巡航的两枚抗锯齿卫星菱形游标
        float sat1X = cx + (float) Math.cos(slowCw + 1.35f) * rOuter;
        float sat1Y = cy + (float) Math.sin(slowCw + 1.35f) * rOuter;
        drawSmoothRotatedDiamond(g, sat1X, sat1Y, 3.2f, slowCw + 0.78f, accentHintArgb);

        float sat2X = cx + (float) Math.cos(slowCcw + 0.6f) * rInner;
        float sat2Y = cy + (float) Math.sin(slowCcw + 0.6f) * rInner;
        drawSmoothDisc(g, sat2X, sat2Y, 2.3f, primaryLineArgb);
    }

    private static void emitArcSegments(
            BufferBuilder buf,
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
            BufferBuilder buf,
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

        // 中心实心脊
        buf.vertex(pose, x0 + nx * coreHalf, y0 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x0 - nx * coreHalf, y0 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 - nx * coreHalf, y1 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 + nx * coreHalf, y1 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();

        // 正法线侧羽化翼
        buf.vertex(pose, x0 + nx * outerHalf, y0 + ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x0 + nx * coreHalf, y0 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 + nx * coreHalf, y1 + ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x1 + nx * outerHalf, y1 + ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();

        // 负法线侧羽化翼
        buf.vertex(pose, x0 - nx * coreHalf, y0 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
        buf.vertex(pose, x0 - nx * outerHalf, y0 - ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x1 - nx * outerHalf, y1 - ny * outerHalf, 0f).color(r, g, b, 0f).endVertex();
        buf.vertex(pose, x1 - nx * coreHalf, y1 - ny * coreHalf, 0f).color(r, g, b, a).endVertex();
    }

    private static void beginColorQuads() {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        Tesselator.getInstance().getBuilder().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
    }

    private static float clamp(float v, float minVal, float maxVal) {
        return Math.max(minVal, Math.min(maxVal, v));
    }
}
