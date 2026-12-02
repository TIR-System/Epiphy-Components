// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 原生程序化物品 3D 几何网格烘焙器（将声明式几何图元直接编译为紧凑 {@code float[]} / {@code int[]} 原始数组）。
 *
 * <p>工作机制与坐标系约定：
 * <ol>
 *   <li>所有带局部轴变换（{@code local_axis} / {@code local_axis_bob}）的轨道几何原语围绕局部原点 {@code (0, 0, 0)} 烘焙，
 *       并以 {@code +X} 轴作为局部主轴（对齐 {@code NativeItem3DEngine} 的 {@code rotateZ(axisAngleRad)} 与 {@code rotateX(spin)}）：
 *       <ul>
 *         <li>{@link #buildRibbonRing} / {@link #buildRibbonRingMarkers}：在 {@code Y-Z} 平面（法线朝 {@code +X}）生成连续共享端点的径向/轴向正交双丝带及共轨正交精灵标记；</li>
 *         <li>{@link #buildRibbonHelix} / {@link #buildRibbonHelixNodes}：沿 {@code +X} 主轴从显式起点 {@code startOffset} 延伸 {@code length}，采用中心差分切向量与 Gram-Schmidt 正交化标架生成多股双面螺旋丝带及共轨节点；</li>
 *         <li>{@link #buildSpriteCluster}：围绕 {@code +X} 主轴按确定性伪随机分布生成三正交面片精灵簇，支持多公转分组筛选；</li>
 *       </ul>
 *   </li>
 *   <li>{@link #buildSurfaceOverlay}：在 {@code [0, 1]^3} 模型空间生成前后微偏移贴合覆层面片。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>本类仅在物品模型注册或资源重载烘焙期执行，产出的原始数组在渲染期只读复用；</li>
 *   <li>输入几何参数若含非有限浮点数会在入口钳制回安全默认值，避免非法坐标写入顶点缓冲。</li>
 * </ul>
 */
public final class ProceduralItemMeshBuilder {

    public static final ProceduralItemMeshBuilder INSTANCE = new ProceduralItemMeshBuilder();
    public static final double TWO_PI = Math.PI * 2.0;

    private ProceduralItemMeshBuilder() {}

    public static final class BakedMeshArrays {
        public final float[] vertexXyzUv;
        public final int[] vertexRgba;

        public BakedMeshArrays(float[] vertexXyzUv, int[] vertexRgba) {
            this.vertexXyzUv = vertexXyzUv != null ? vertexXyzUv : new float[0];
            this.vertexRgba = vertexRgba != null ? vertexRgba : new int[0];
        }

        public int getVertexCount() {
            return vertexRgba.length;
        }
    }

    /**
     * 多股螺旋丝带的单股纯数据样式与共轨节点描述。
     */
    public static final class HelixStrandSpec {
        public final float phaseRad;
        public final int argbColor;
        public final int argbColorEnd;
        public final int argbCoreColor;
        public final int argbCoreColorEnd;
        public final int crossAlpha;
        public final int nodes;
        public final float nodeRadius;
        public final int nodeAlpha;

        public HelixStrandSpec(float phaseRad, int argbColor, int argbColorEnd) {
            this(phaseRad, argbColor, argbColorEnd, argbColor, argbColorEnd, -1, 0, 0.025f, 168);
        }

        public HelixStrandSpec(
                float phaseRad,
                int argbColor,
                int argbColorEnd,
                int argbCoreColor,
                int argbCoreColorEnd,
                int crossAlpha,
                int nodes,
                float nodeRadius,
                int nodeAlpha
        ) {
            this.phaseRad = phaseRad;
            this.argbColor = argbColor;
            this.argbColorEnd = argbColorEnd;
            this.argbCoreColor = argbCoreColor;
            this.argbCoreColorEnd = argbCoreColorEnd;
            this.crossAlpha = crossAlpha;
            this.nodes = nodes;
            this.nodeRadius = nodeRadius;
            this.nodeAlpha = nodeAlpha;
        }
    }

    private static final class QuadCollector {
        private float[] xyzUv;
        private int[] rgba;
        private int floatCursor;
        private int vertCursor;

        QuadCollector(int expectedQuads) {
            this.xyzUv = new float[Math.max(16, expectedQuads * 20)];
            this.rgba = new int[Math.max(4, expectedQuads * 4)];
        }

        void addQuad(
                float x0, float y0, float z0, float u0, float v0, int c0,
                float x1, float y1, float z1, float u1, float v1, int c1,
                float x2, float y2, float z2, float u2, float v2, int c2,
                float x3, float y3, float z3, float u3, float v3, int c3
        ) {
            if (!Float.isFinite(x0) || !Float.isFinite(y0) || !Float.isFinite(z0)
                    || !Float.isFinite(x1) || !Float.isFinite(y1) || !Float.isFinite(z1)
                    || !Float.isFinite(x2) || !Float.isFinite(y2) || !Float.isFinite(z2)
                    || !Float.isFinite(x3) || !Float.isFinite(y3) || !Float.isFinite(z3)) {
                return;
            }
            ensureCapacity(1);
            pushVert(x0, y0, z0, u0, v0, c0);
            pushVert(x1, y1, z1, u1, v1, c1);
            pushVert(x2, y2, z2, u2, v2, c2);
            pushVert(x3, y3, z3, u3, v3, c3);
        }

        private void pushVert(float x, float y, float z, float u, float v, int packedRgba) {
            xyzUv[floatCursor++] = x;
            xyzUv[floatCursor++] = y;
            xyzUv[floatCursor++] = z;
            xyzUv[floatCursor++] = u;
            xyzUv[floatCursor++] = v;
            rgba[vertCursor++] = packedRgba;
        }

        private void ensureCapacity(int extraQuads) {
            int neededVerts = vertCursor + extraQuads * 4;
            if (neededVerts > rgba.length) {
                int nextVerts = Math.max(neededVerts, rgba.length * 2);
                rgba = Arrays.copyOf(rgba, nextVerts);
                xyzUv = Arrays.copyOf(xyzUv, nextVerts * 5);
            }
        }

        BakedMeshArrays toArrays() {
            return new BakedMeshArrays(
                    Arrays.copyOf(xyzUv, floatCursor),
                    Arrays.copyOf(rgba, vertCursor)
            );
        }
    }

    public static int argbToPackedRgba(int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        int effA = (a == 0 && argb != 0) ? 255 : a;
        return (r << 24) | (g << 16) | (b << 8) | effA;
    }

    private static int packRgbWithAlpha(int rgb, int alphaByte) {
        int r = (rgb >>> 16) & 0xFF;
        int g = (rgb >>> 8) & 0xFF;
        int b = rgb & 0xFF;
        int a = clampInt(alphaByte, 0, 255);
        return (r << 24) | (g << 16) | (b << 8) | a;
    }

    private static int lerpRgb(int c0, int c1, double t) {
        double f = Math.max(0.0, Math.min(1.0, t));
        int r0 = (c0 >>> 16) & 0xFF;
        int g0 = (c0 >>> 8) & 0xFF;
        int b0 = c0 & 0xFF;
        int r1 = (c1 >>> 16) & 0xFF;
        int g1 = (c1 >>> 8) & 0xFF;
        int b1 = c1 & 0xFF;
        int r = clampInt((int) Math.round(r0 + (r1 - r0) * f), 0, 255);
        int g = clampInt((int) Math.round(g0 + (g1 - g0) * f), 0, 255);
        int b = clampInt((int) Math.round(b0 + (b1 - b0) * f), 0, 255);
        return (r << 16) | (g << 8) | b;
    }

    private static float fractSin(double arg, double mul) {
        double v = Math.sin(arg) * mul;
        return (float) (v - Math.floor(v));
    }

    private static void pushConnectedRibbonQuad(
            QuadCollector out,
            float ax, float ay, float az,
            float nxA, float nyA, float nzA, float hwA,
            float bx, float by, float bz,
            float nxB, float nyB, float nzB, float hwB,
            int rgbaA, int rgbaB
    ) {
        float oxA = nxA * hwA;
        float oyA = nyA * hwA;
        float ozA = nzA * hwA;
        float oxB = nxB * hwB;
        float oyB = nyB * hwB;
        float ozB = nzB * hwB;
        out.addQuad(
                ax - oxA, ay - oyA, az - ozA, 0f, 0f, rgbaA,
                ax + oxA, ay + oyA, az + ozA, 0f, 1f, rgbaA,
                bx + oxB, by + oyB, bz + ozB, 1f, 1f, rgbaB,
                bx - oxB, by - oyB, bz - ozB, 1f, 0f, rgbaB
        );
    }

    private static void emitSpritePlane(
            QuadCollector out,
            float px, float py, float pz,
            float ux0, float uy0, float uz0,
            float vx0, float vy0, float vz0,
            float radius,
            int rgba
    ) {
        float ux = ux0 * radius;
        float uy = uy0 * radius;
        float uz = uz0 * radius;
        float vx = vx0 * radius;
        float vy = vy0 * radius;
        float vz = vz0 * radius;
        out.addQuad(
                px - ux - vx, py - uy - vy, pz - uz - vz, 0f, 0f, rgba,
                px + ux - vx, py + uy - vy, pz + uz - vz, 1f, 0f, rgba,
                px + ux + vx, py + uy + vy, pz + uz + vz, 1f, 1f, rgba,
                px - ux + vx, py - uy + vy, pz - uz + vz, 0f, 1f, rgba
        );
    }

    private static void pushOrthoSpriteQuads(
            QuadCollector out,
            float px, float py, float pz,
            float a1x, float a1y, float a1z,
            float a2x, float a2y, float a2z,
            float a3x, float a3y, float a3z,
            float radius,
            int rgba
    ) {
        emitSpritePlane(out, px, py, pz, a1x, a1y, a1z, a2x, a2y, a2z, radius, rgba);
        emitSpritePlane(out, px, py, pz, a2x, a2y, a2z, a3x, a3y, a3z, radius, rgba);
        emitSpritePlane(out, px, py, pz, a1x, a1y, a1z, a3x, a3y, a3z, radius, rgba);
    }

    public static BakedMeshArrays buildSurfaceOverlay(
            float minX,
            float minY,
            float maxX,
            float maxY,
            float centerZ,
            float thicknessOffset,
            int argbColor,
            boolean front,
            boolean back
    ) {
        int col = argbToPackedRgba(argbColor);
        float zFront = centerZ + thicknessOffset;
        float zBack = centerZ - thicknessOffset;
        QuadCollector out = new QuadCollector(2);
        if (front) {
            out.addQuad(
                    minX, minY, zFront, 0f, 1f, col,
                    maxX, minY, zFront, 1f, 1f, col,
                    maxX, maxY, zFront, 1f, 0f, col,
                    minX, maxY, zFront, 0f, 0f, col
            );
        }
        if (back) {
            out.addQuad(
                    minX, maxY, zBack, 0f, 0f, col,
                    maxX, maxY, zBack, 1f, 0f, col,
                    maxX, minY, zBack, 1f, 1f, col,
                    minX, minY, zBack, 0f, 1f, col
            );
        }
        return out.toArrays();
    }

    public static BakedMeshArrays buildRibbonRing(
            float cx, float cy, float cz,
            float radius, float width, int segments,
            int argbColor, int argbColorEnd,
            float ellipticZ, float arcStartRad, float arcSpanRad,
            float waveAmp, float waveFreq,
            boolean crossPlane, int ticks
    ) {
        return buildRibbonRing(
                cx, cy, cz, radius, width, segments,
                argbColor, argbColorEnd,
                ellipticZ, arcStartRad, arcSpanRad,
                waveAmp, waveFreq, crossPlane, ticks,
                argbColor, argbColorEnd, -1, Float.NaN,
                0.0f, 2.0f, 0.44f, -1f, -1f, -1f, -1f
        );
    }

    public static BakedMeshArrays buildRibbonRing(
            float cx, float cy, float cz,
            float radius, float width, int segments,
            int argbColor, int argbColorEnd,
            float ellipticZ, float arcStartRad, float arcSpanRad,
            float waveAmp, float waveFreq,
            boolean crossPlane, int ticks,
            int argbCoreColor, int argbCoreColorEnd,
            int crossAlpha, float gradientCycles,
            float pulseAmp, float pulseFreq,
            float tickWidthRatio,
            float tickMajorOut, float tickMinorOut,
            float tickMajorIn, float tickMinorIn
    ) {
        int segs = clampInt(segments, 6, 96);
        float effR = Math.max(0.008f, radius);
        float halfW = Math.max(0.002f, width);
        float ellZ = (Float.isFinite(ellipticZ) && Math.abs(ellipticZ) > 0.05f) ? ellipticZ : 1.0f;
        boolean isFull = Math.abs((double) arcSpanRad) >= (TWO_PI - 1e-4);

        int rawA = (argbColor >>> 24) & 0xFF;
        int baseA = (rawA == 0 && argbColor != 0) ? 168 : rawA;
        int axisA = crossAlpha >= 0 ? clampInt(crossAlpha, 0, 255) : clampInt(Math.round(baseA * 0.68f), 8, 255);
        int rgbStart = argbColor & 0x00FFFFFF;
        int rgbEnd = argbColorEnd & 0x00FFFFFF;
        int rgbCoreStart = argbCoreColor & 0x00FFFFFF;
        int rgbCoreEnd = argbCoreColorEnd & 0x00FFFFFF;
        double effGradCycles = (Float.isFinite(gradientCycles) && gradientCycles > 0f)
                ? gradientCycles
                : (isFull ? 2.0 : 1.0);
        double clampedPulseAmp = Float.isFinite(pulseAmp) ? Math.max(0.0, Math.min(0.65, pulseAmp)) : 0.0;
        double effPulseFreq = Float.isFinite(pulseFreq) ? pulseFreq : 2.0;

        float[] px = new float[segs + 1];
        float[] py = new float[segs + 1];
        float[] pz = new float[segs + 1];
        float[] ryArr = new float[segs + 1];
        float[] rzArr = new float[segs + 1];
        float[] hwArr = new float[segs + 1];
        int[] colMain = new int[segs + 1];
        int[] colCross = new int[segs + 1];

        for (int i = 0; i <= segs; i++) {
            double frac = (double) i / segs;
            double ang = arcStartRad + frac * arcSpanRad;
            float ca = (float) Math.cos(ang);
            float sa = (float) Math.sin(ang);
            float wx = waveAmp != 0f ? (float) (Math.sin(ang * waveFreq) * waveAmp) : 0f;

            px[i] = cx + wx;
            py[i] = cy + effR * ca;
            pz[i] = cz + effR * ellZ * sa;

            float nry = ca;
            float nrz = sa * ellZ;
            float nLen = (float) Math.sqrt((double) nry * nry + (double) nrz * nrz);
            if (nLen > 1e-6f) {
                nry /= nLen;
                nrz /= nLen;
            }
            ryArr[i] = nry;
            rzArr[i] = nrz;

            double env = isFull ? 1.0 : Math.pow(Math.max(0.0, Math.sin(frac * Math.PI)), 0.72);
            double pulse = clampedPulseAmp > 0.0
                    ? (1.0 - clampedPulseAmp + clampedPulseAmp * (0.5 + 0.5 * Math.cos(frac * TWO_PI * effPulseFreq)))
                    : 1.0;
            double gradT = isFull ? (0.5 - 0.5 * Math.cos(frac * TWO_PI * effGradCycles)) : frac;
            int rgbCur = rgbStart != rgbEnd ? lerpRgb(rgbStart, rgbEnd, gradT) : rgbStart;
            int rgbCoreCur = rgbCoreStart != rgbCoreEnd ? lerpRgb(rgbCoreStart, rgbCoreEnd, gradT) : rgbCoreStart;

            hwArr[i] = (float) (halfW * (isFull ? 1.0 : (0.36 + 0.64 * env)));
            colMain[i] = packRgbWithAlpha(rgbCur, (int) Math.round(baseA * env * pulse));
            colCross[i] = packRgbWithAlpha(rgbCoreCur, (int) Math.round(axisA * env * pulse));
        }

        int clampedTicks = clampInt(ticks, 0, 32);
        QuadCollector out = new QuadCollector(segs * 2 + clampedTicks * 2);
        for (int i = 0; i < segs; i++) {
            pushConnectedRibbonQuad(
                    out,
                    px[i], py[i], pz[i], 0f, ryArr[i], rzArr[i], hwArr[i],
                    px[i + 1], py[i + 1], pz[i + 1], 0f, ryArr[i + 1], rzArr[i + 1], hwArr[i + 1],
                    colMain[i], colMain[i + 1]
            );
            if (crossPlane) {
                pushConnectedRibbonQuad(
                        out,
                        px[i], py[i], pz[i], 1f, 0f, 0f, hwArr[i] * 0.82f,
                        px[i + 1], py[i + 1], pz[i + 1], 1f, 0f, 0f, hwArr[i + 1] * 0.82f,
                        colCross[i], colCross[i + 1]
                );
            }
        }

        if (clampedTicks > 0) {
            float effTickRatio = (Float.isFinite(tickWidthRatio) && tickWidthRatio > 0.05f) ? tickWidthRatio : 0.44f;
            float tickW = halfW * effTickRatio;
            float majOut = tickMajorOut > 0f ? tickMajorOut : (effR * 0.1085f);
            float minOut = tickMinorOut > 0f ? tickMinorOut : (effR * 0.064f);
            float majIn = tickMajorIn > 0f ? tickMajorIn : (effR * 0.049f);
            float minIn = tickMinorIn > 0f ? tickMinorIn : (effR * 0.0236f);
            int rgbaTk = packRgbWithAlpha(rgbCoreStart, Math.min(255, Math.round(baseA * 0.96f)));
            int rgbaTip = packRgbWithAlpha(rgbStart, 24);
            for (int tk = 0; tk < clampedTicks; tk++) {
                double tFrac = isFull ? ((double) tk / clampedTicks) : ((tk + 0.5) / clampedTicks);
                double ta = arcStartRad + tFrac * arcSpanRad;
                float tc = (float) Math.cos(ta);
                float ts = (float) Math.sin(ta);
                float twx = cx + (waveAmp != 0f ? (float) (Math.sin(ta * waveFreq) * waveAmp) : 0f);
                boolean isMajor = (tk % 4) == 0;
                float extOut = isMajor ? majOut : minOut;
                float extIn = isMajor ? majIn : minIn;
                float midY = cy + effR * tc;
                float midZ = cz + effR * ellZ * ts;
                pushConnectedRibbonQuad(
                        out,
                        twx, midY, midZ, 0f, -ts, tc, tickW,
                        twx, cy + (effR + extOut) * tc, cz + (effR + extOut) * ellZ * ts, 0f, -ts, tc, tickW * 0.55f,
                        rgbaTk, rgbaTip
                );
                pushConnectedRibbonQuad(
                        out,
                        twx, midY, midZ, 0f, -ts, tc, tickW,
                        twx, cy + (effR - extIn) * tc, cz + (effR - extIn) * ellZ * ts, 0f, -ts, tc, tickW * 0.55f,
                        rgbaTk, rgbaTip
                );
            }
        }
        return out.toArrays();
    }

    public static BakedMeshArrays buildRibbonRingMarkers(
            float cx, float cy, float cz,
            float radius, float ellipticZ,
            int markers, float markerRadius,
            float arcStartRad, float arcSpanRad,
            float markerPhase, float waveAmp, float waveFreq,
            int argbMarkerColor
    ) {
        int clamped = clampInt(markers, 0, 16);
        if (clamped <= 0) {
            return new BakedMeshArrays(new float[0], new int[0]);
        }
        float effR = Math.max(0.008f, radius);
        float mR = Math.max(0.004f, markerRadius);
        float ellZ = (Float.isFinite(ellipticZ) && Math.abs(ellipticZ) > 0.05f) ? ellipticZ : 1.0f;
        boolean isFull = Math.abs((double) arcSpanRad) >= (TWO_PI - 1e-4);
        int rawA = (argbMarkerColor >>> 24) & 0xFF;
        int baseA = (rawA == 0 && argbMarkerColor != 0) ? 162 : rawA;
        int rgba = packRgbWithAlpha(argbMarkerColor & 0x00FFFFFF, baseA);

        QuadCollector out = new QuadCollector(clamped * 3);
        for (int pk = 0; pk < clamped; pk++) {
            double pa = isFull
                    ? (arcStartRad + ((double) pk / clamped) * TWO_PI + markerPhase)
                    : (arcStartRad + ((pk + 0.5) / clamped) * arcSpanRad);
            float pc = (float) Math.cos(pa);
            float ps = (float) Math.sin(pa);
            float wx = cx + (waveAmp != 0f ? (float) (Math.sin(pa * waveFreq) * waveAmp) : 0f);
            pushOrthoSpriteQuads(
                    out,
                    wx, cy + effR * pc, cz + effR * ellZ * ps,
                    0f, pc, ps,
                    0f, -ps, pc,
                    1f, 0f, 0f,
                    mR,
                    rgba
            );
        }
        return out.toArrays();
    }

    public static BakedMeshArrays buildRibbonHelix(
            float cx, float cy, float cz,
            float radius, float length, float width,
            float turns, int strands, int segments,
            int argbColor, int argbColorEnd,
            float minRadius, float ellipticZ, float taperPower, float startOffset
    ) {
        return buildRibbonHelix(
                cx, cy, cz, radius, length, width,
                turns, strands, segments,
                argbColor, argbColorEnd,
                minRadius, ellipticZ, taperPower, startOffset,
                Float.NaN, 0.0f, 2.0f, true, null
        );
    }

    public static BakedMeshArrays buildRibbonHelix(
            float cx, float cy, float cz,
            float radius, float length, float width,
            float turns, int strands, int segments,
            int argbColor, int argbColorEnd,
            float minRadius, float ellipticZ, float taperPower, float startOffset,
            float freqPerUnit, float pulseAmp, float pulseFreq,
            boolean crossPlane, List<HelixStrandSpec> strandSpecs
    ) {
        int segs = clampInt(segments, 8, 96);
        float radMax = Math.max(0.01f, radius);
        float radMin = minRadius >= 0f ? minRadius : (radMax * 0.28f);
        float ellZ = (Float.isFinite(ellipticZ) && Math.abs(ellipticZ) > 0.05f) ? ellipticZ : 1.0f;
        float halfW = Math.max(0.002f, width);
        float effStart = Float.isFinite(startOffset) ? startOffset : 0.0f;
        double effTaper = (Float.isFinite(taperPower) && taperPower > 0.05f) ? taperPower : 0.78;
        double clampedPulse = Float.isFinite(pulseAmp) ? Math.max(0.0, Math.min(0.60, pulseAmp)) : 0.0;
        double effPulseFreq = Float.isFinite(pulseFreq) ? pulseFreq : 2.0;
        boolean useWaveFreq = Float.isFinite(freqPerUnit) && Math.abs(freqPerUnit) > 1e-5f;

        List<HelixStrandSpec> effectiveStrands;
        if (strandSpecs != null && !strandSpecs.isEmpty()) {
            int lim = Math.min(8, strandSpecs.size());
            effectiveStrands = strandSpecs.subList(0, lim);
        } else {
            int n = clampInt(strands, 1, 6);
            effectiveStrands = new ArrayList<>(n);
            for (int idx = 0; idx < n; idx++) {
                effectiveStrands.add(new HelixStrandSpec(
                        (float) ((idx * TWO_PI) / n),
                        argbColor,
                        argbColorEnd
                ));
            }
        }

        float[] px = new float[segs + 1];
        float[] py = new float[segs + 1];
        float[] pz = new float[segs + 1];
        float[] radY = new float[segs + 1];
        float[] radZ = new float[segs + 1];
        double[] envs = new double[segs + 1];
        float[] n1xArr = new float[segs + 1];
        float[] n1yArr = new float[segs + 1];
        float[] n1zArr = new float[segs + 1];
        float[] n2xArr = new float[segs + 1];
        float[] n2yArr = new float[segs + 1];
        float[] n2zArr = new float[segs + 1];
        float[] hwArr = new float[segs + 1];
        int[] col1Arr = new int[segs + 1];
        int[] col2Arr = new int[segs + 1];

        QuadCollector out = new QuadCollector(segs * effectiveStrands.size() * 2);
        for (HelixStrandSpec st : effectiveStrands) {
            int rawA = (st.argbColor >>> 24) & 0xFF;
            int baseA = (rawA == 0 && st.argbColor != 0) ? 162 : rawA;
            int crossA = st.crossAlpha >= 0 ? clampInt(st.crossAlpha, 0, 255) : clampInt(Math.round(baseA * 0.65f), 8, 255);
            int rgbStart = st.argbColor & 0x00FFFFFF;
            int rgbEnd = st.argbColorEnd & 0x00FFFFFF;
            int rgbCoreStart = st.argbCoreColor & 0x00FFFFFF;
            int rgbCoreEnd = st.argbCoreColorEnd & 0x00FFFFFF;

            for (int i = 0; i <= segs; i++) {
                double frac = (double) i / segs;
                float uNorm = effStart + (float) (frac * length);
                double env = Math.pow(Math.max(0.0, Math.sin(frac * Math.PI)), effTaper);
                float r = (float) (radMin + (radMax - radMin) * env);
                double ang = useWaveFreq
                        ? ((double) st.phaseRad + (double) uNorm * (double) freqPerUnit)
                        : ((double) st.phaseRad + frac * turns * TWO_PI);
                float ca = (float) Math.cos(ang);
                float sa = (float) Math.sin(ang);
                px[i] = cx + uNorm;
                py[i] = cy + r * ca;
                pz[i] = cz + r * ellZ * sa;
                radY[i] = ca;
                radZ[i] = sa * ellZ;
                envs[i] = env;
            }

            for (int i = 0; i <= segs; i++) {
                double frac = (double) i / segs;
                int prevIdx = i > 0 ? i - 1 : 0;
                int nextIdx = i < segs ? i + 1 : segs;
                float tx = px[nextIdx] - px[prevIdx];
                float ty = py[nextIdx] - py[prevIdx];
                float tz = pz[nextIdx] - pz[prevIdx];
                float tLen = (float) Math.sqrt((double) tx * tx + (double) ty * ty + (double) tz * tz);
                if (tLen < 1e-6f) {
                    tx = 1f;
                    ty = 0f;
                    tz = 0f;
                } else {
                    tx /= tLen;
                    ty /= tLen;
                    tz /= tLen;
                }

                float ry = radY[i];
                float rz = radZ[i];
                float dot = ry * ty + rz * tz;
                float n1x = -dot * tx;
                float n1y = ry - dot * ty;
                float n1z = rz - dot * tz;
                float n1Len = (float) Math.sqrt((double) n1x * n1x + (double) n1y * n1y + (double) n1z * n1z);
                if (n1Len < 1e-5f) {
                    n1x = 0f;
                    n1y = 1f;
                    n1z = 0f;
                } else {
                    n1x /= n1Len;
                    n1y /= n1Len;
                    n1z /= n1Len;
                }

                float n2x = ty * n1z - tz * n1y;
                float n2y = tz * n1x - tx * n1z;
                float n2z = tx * n1y - ty * n1x;
                float n2Len = (float) Math.sqrt((double) n2x * n2x + (double) n2y * n2y + (double) n2z * n2z);
                if (n2Len > 1e-5f) {
                    n2x /= n2Len;
                    n2y /= n2Len;
                    n2z /= n2Len;
                }

                double env = envs[i];
                double pulse = clampedPulse > 0.0
                        ? (1.0 - clampedPulse + clampedPulse * (0.5 + 0.5 * Math.sin(frac * TWO_PI * effPulseFreq)))
                        : 1.0;
                int col1 = rgbStart != rgbEnd ? lerpRgb(rgbStart, rgbEnd, frac) : rgbStart;
                int col2 = rgbCoreStart != rgbCoreEnd ? lerpRgb(rgbCoreStart, rgbCoreEnd, frac) : rgbCoreStart;

                n1xArr[i] = n1x;
                n1yArr[i] = n1y;
                n1zArr[i] = n1z;
                n2xArr[i] = n2x;
                n2yArr[i] = n2y;
                n2zArr[i] = n2z;
                hwArr[i] = (float) (halfW * (0.42 + 0.58 * env));
                col1Arr[i] = packRgbWithAlpha(col1, (int) Math.round(baseA * env * pulse));
                col2Arr[i] = packRgbWithAlpha(col2, (int) Math.round(crossA * env * pulse));
            }

            for (int i = 0; i < segs; i++) {
                pushConnectedRibbonQuad(
                        out,
                        px[i], py[i], pz[i], n1xArr[i], n1yArr[i], n1zArr[i], hwArr[i],
                        px[i + 1], py[i + 1], pz[i + 1], n1xArr[i + 1], n1yArr[i + 1], n1zArr[i + 1], hwArr[i + 1],
                        col1Arr[i], col1Arr[i + 1]
                );
                if (crossPlane) {
                    pushConnectedRibbonQuad(
                            out,
                            px[i], py[i], pz[i], n2xArr[i], n2yArr[i], n2zArr[i], hwArr[i] * 0.82f,
                            px[i + 1], py[i + 1], pz[i + 1], n2xArr[i + 1], n2yArr[i + 1], n2zArr[i + 1], hwArr[i + 1] * 0.82f,
                            col2Arr[i], col2Arr[i + 1]
                    );
                }
            }
        }
        return out.toArrays();
    }

    public static BakedMeshArrays buildRibbonHelixNodes(
            float cx, float cy, float cz,
            float radius, float length, float turns,
            float minRadius, float ellipticZ, float taperPower,
            float startOffset, float freqPerUnit,
            List<HelixStrandSpec> strandSpecs
    ) {
        if (strandSpecs == null || strandSpecs.isEmpty()) {
            return new BakedMeshArrays(new float[0], new int[0]);
        }
        float radMax = Math.max(0.01f, radius);
        float radMin = minRadius >= 0f ? minRadius : (radMax * 0.28f);
        float ellZ = (Float.isFinite(ellipticZ) && Math.abs(ellipticZ) > 0.05f) ? ellipticZ : 1.0f;
        float effStart = Float.isFinite(startOffset) ? startOffset : 0.0f;
        double effTaper = (Float.isFinite(taperPower) && taperPower > 0.05f) ? taperPower : 0.78;
        boolean useWaveFreq = Float.isFinite(freqPerUnit) && Math.abs(freqPerUnit) > 1e-5f;

        int lim = Math.min(8, strandSpecs.size());
        int totalNodes = 0;
        for (int s = 0; s < lim; s++) {
            totalNodes += clampInt(strandSpecs.get(s).nodes, 0, 8);
        }
        if (totalNodes <= 0) {
            return new BakedMeshArrays(new float[0], new int[0]);
        }

        QuadCollector out = new QuadCollector(totalNodes * 3);
        for (int s = 0; s < lim; s++) {
            HelixStrandSpec st = strandSpecs.get(s);
            int nCount = clampInt(st.nodes, 0, 8);
            if (nCount <= 0) {
                continue;
            }
            float nRad = Math.max(0.004f, st.nodeRadius);
            int aNode = clampInt(st.nodeAlpha, 0, 255);
            int rgbStart = st.argbColor & 0x00FFFFFF;
            int rgbEnd = st.argbColorEnd & 0x00FFFFFF;

            for (int ni = 0; ni < nCount; ni++) {
                double frac = (double) (ni + 1) / (double) (nCount + 1);
                float uNorm = effStart + (float) (frac * length);
                double env = Math.pow(Math.max(0.0, Math.sin(frac * Math.PI)), effTaper);
                float r = (float) (radMin + (radMax - radMin) * env);
                double ang = useWaveFreq
                        ? ((double) st.phaseRad + (double) uNorm * (double) freqPerUnit)
                        : ((double) st.phaseRad + frac * turns * TWO_PI);
                float ca = (float) Math.cos(ang);
                float sa = (float) Math.sin(ang);
                int col = rgbStart != rgbEnd ? lerpRgb(rgbStart, rgbEnd, frac) : rgbStart;
                int rgba = packRgbWithAlpha(col, (int) Math.round(aNode * (0.65 + 0.35 * env)));
                pushOrthoSpriteQuads(
                        out,
                        cx + uNorm, cy + r * ca, cz + r * ellZ * sa,
                        0f, ca, sa,
                        0f, -sa, ca,
                        1f, 0f, 0f,
                        nRad,
                        rgba
                );
            }
        }
        return out.toArrays();
    }

    public static BakedMeshArrays buildSpriteCluster(
            float cx, float cy, float cz,
            float spreadRadius, float spriteSize,
            int count, int seed, int argbColor,
            float orbitMin, float spriteMin,
            float spanStart, float spanLength,
            float ellipticZ, int[] palette
    ) {
        return buildSpriteCluster(
                cx, cy, cz, spreadRadius, spriteSize,
                count, seed, argbColor,
                orbitMin, spriteMin,
                spanStart, spanLength,
                ellipticZ, palette, 0, 1
        );
    }

    public static BakedMeshArrays buildSpriteCluster(
            float cx, float cy, float cz,
            float spreadRadius, float spriteSize,
            int count, int seed, int argbColor,
            float orbitMin, float spriteMin,
            float spanStart, float spanLength,
            float ellipticZ, int[] palette,
            int groupIndex, int groupCount
    ) {
        int n = clampInt(count, 1, 48);
        int effGroups = clampInt(groupCount, 1, 8);
        int effGroupIdx = clampInt(groupIndex, 0, effGroups - 1);
        float rMax = Math.max(0.01f, spreadRadius);
        float rMin = orbitMin >= 0f ? Math.min(orbitMin, rMax) : (rMax * 0.35f);
        float spMax = Math.max(0.006f, spriteMin > 0f ? spriteSize : spriteSize * 0.5f);
        float spMin = spriteMin > 0f ? Math.min(spriteMin, spMax) : (spMax * 0.65f);
        float ellZ = (Float.isFinite(ellipticZ) && Math.abs(ellipticZ) > 0.05f) ? ellipticZ : 1.0f;
        int rawA = (argbColor >>> 24) & 0xFF;
        int baseA = (rawA == 0 && argbColor != 0) ? 155 : rawA;
        int baseRgb = argbColor & 0x00FFFFFF;
        double seedBias = (seed == 0 || seed == 1337) ? 0.0 : (seed % 997) * 0.017;

        QuadCollector out = new QuadCollector(Math.max(1, (n + effGroups - 1) / effGroups) * 3);
        for (int i = 0; i < n; i++) {
            if ((i % effGroups) != effGroupIdx) {
                continue;
            }
            float h1 = fractSin(i * 17.31 + 2.13 + seedBias, 43758.5453);
            float h2 = fractSin(i * 71.19 + 5.47 + seedBias * 1.7, 19283.1234);
            float h3 = fractSin(i * 43.87 + 1.91 + seedBias * 2.3, 28411.9812);

            float uPos = cx + spanStart + h1 * spanLength;
            float orbR = rMin + h2 * (rMax - rMin);
            double ang = h3 * TWO_PI;
            float c0 = (float) Math.cos(ang);
            float s0 = (float) Math.sin(ang);
            float rSpr = spMin + h2 * (spMax - spMin);
            int rgb = (palette != null && palette.length > 0) ? (palette[i % palette.length] & 0x00FFFFFF) : baseRgb;
            int rgba = packRgbWithAlpha(rgb, baseA);

            pushOrthoSpriteQuads(
                    out,
                    uPos, cy + orbR * c0, cz + orbR * ellZ * s0,
                    0f, c0, s0,
                    0f, -s0, c0,
                    1f, 0f, 0f,
                    rSpr,
                    rgba
            );
        }
        return out.toArrays();
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
