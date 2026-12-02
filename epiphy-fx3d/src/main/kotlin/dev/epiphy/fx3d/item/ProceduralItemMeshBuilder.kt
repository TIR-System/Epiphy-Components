// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 原生程序化物品 3D 几何网格烘焙器（将声明式几何图元直接编译为紧凑顶点与颜色原始数组）。
 *
 * 工作机制与坐标系约定：
 * 1. 所有带局部轴变换（`local_axis` / `local_axis_bob`）的轨道几何原语围绕局部原点 `(0, 0, 0)` 烘焙，
 *    并以 **`+X` 轴作为局部主轴**（对齐 [NativeItem3DEngine] 的 `rotateZ(axisAngleRad)` 与 `rotateX(spin)`）：
 *    - [buildRibbonRing] / [buildRibbonRingMarkers]：在 `Y-Z` 平面（法线朝 `+X`）生成连续共享端点的径向/轴向正交双丝带，
 *      支持非闭合弧段首尾收尖渐隐、椭圆截面、轴向波浪包络、主/芯双色周期渐变、余弦脉动、径向主副刻度与共轨正交精灵标记；
 *    - [buildRibbonHelix] / [buildRibbonHelixNodes]：沿 `+X` 主轴从显式起点 `startOffset`（默认 `0.0`）延伸 `length`，
 *      采用中心差分切向量与 Gram-Schmidt 正交化 Frenet 标架生成双正交丝带，支持多股独立相位/配色、内径包络与共轨精灵节点；
 *    - [buildSpriteCluster]：围绕 `+X` 主轴按确定性伪随机分布生成三正交面片精灵簇，支持多公转分组筛选；
 * 2. [buildSurfaceOverlay]：在 `[0, 1]^3` 模型空间生成前后微偏移（`zFront / zBack`）贴合覆层面片。
 *
 * 已知边界：
 * - 本类仅在物品模型注册或资源重载烘焙期执行，产出的 `FloatArray` / `IntArray` 在渲染期只读复用；
 * - 输入几何参数若含非有限浮点数会在入口钳制回安全默认值，避免非法坐标写入顶点缓冲。
 */
object ProceduralItemMeshBuilder {

    private const val TWO_PI = PI * 2.0

    data class BakedMeshArrays(
        val vertexXyzUv: FloatArray,
        val vertexRgba: IntArray
    ) {
        val vertexCount: Int get() = vertexRgba.size
    }

    /**
     * 多股螺旋丝带的单股纯数据样式与共轨节点描述。
     */
    data class HelixStrandSpec(
        val phaseRad: Float = 0.0f,
        val argbColor: Int = 0xFFFFFFFF.toInt(),
        val argbColorEnd: Int = argbColor,
        val argbCoreColor: Int = argbColor,
        val argbCoreColorEnd: Int = argbColorEnd,
        val crossAlpha: Int = -1,
        val nodes: Int = 0,
        val nodeRadius: Float = 0.025f,
        val nodeAlpha: Int = 168
    )

    private class QuadCollector(expectedQuads: Int) {
        private var xyzUv = FloatArray(max(16, expectedQuads * 20))
        private var rgba = IntArray(max(4, expectedQuads * 4))
        private var floatCursor = 0
        private var vertCursor = 0

        fun addQuad(
            x0: Float, y0: Float, z0: Float, u0: Float, v0: Float, c0: Int,
            x1: Float, y1: Float, z1: Float, u1: Float, v1: Float, c1: Int,
            x2: Float, y2: Float, z2: Float, u2: Float, v2: Float, c2: Int,
            x3: Float, y3: Float, z3: Float, u3: Float, v3: Float, c3: Int
        ) {
            if (!x0.isFinite() || !y0.isFinite() || !z0.isFinite() ||
                !x1.isFinite() || !y1.isFinite() || !z1.isFinite() ||
                !x2.isFinite() || !y2.isFinite() || !z2.isFinite() ||
                !x3.isFinite() || !y3.isFinite() || !z3.isFinite()
            ) {
                return
            }
            ensureCapacity(1)
            pushVert(x0, y0, z0, u0, v0, c0)
            pushVert(x1, y1, z1, u1, v1, c1)
            pushVert(x2, y2, z2, u2, v2, c2)
            pushVert(x3, y3, z3, u3, v3, c3)
        }

        private fun pushVert(x: Float, y: Float, z: Float, u: Float, v: Float, packedRgba: Int) {
            xyzUv[floatCursor++] = x
            xyzUv[floatCursor++] = y
            xyzUv[floatCursor++] = z
            xyzUv[floatCursor++] = u
            xyzUv[floatCursor++] = v
            rgba[vertCursor++] = packedRgba
        }

        private fun ensureCapacity(extraQuads: Int) {
            val neededVerts = vertCursor + extraQuads * 4
            if (neededVerts > rgba.size) {
                val nextVerts = max(neededVerts, rgba.size * 2)
                rgba = rgba.copyOf(nextVerts)
                xyzUv = xyzUv.copyOf(nextVerts * 5)
            }
        }

        fun toArrays(): BakedMeshArrays = BakedMeshArrays(
            vertexXyzUv = xyzUv.copyOf(floatCursor),
            vertexRgba = rgba.copyOf(vertCursor)
        )
    }

    /**
     * 将 `0xAARRGGBB` 转为 `NativeItem3DEngine` 约定的 `(R << 24) | (G << 16) | (B << 8) | A` 打包格式。
     */
    @JvmStatic
    fun argbToPackedRgba(argb: Int): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val effA = if (a == 0 && argb != 0) 255 else a
        return (r shl 24) or (g shl 16) or (b shl 8) or effA
    }

    private fun packRgbWithAlpha(rgb: Int, alphaByte: Int): Int {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        val a = alphaByte.coerceIn(0, 255)
        return (r shl 24) or (g shl 16) or (b shl 8) or a
    }

    private fun lerpRgb(c0: Int, c1: Int, t: Double): Int {
        val f = t.coerceIn(0.0, 1.0)
        val r0 = (c0 ushr 16) and 0xFF
        val g0 = (c0 ushr 8) and 0xFF
        val b0 = c0 and 0xFF
        val r1 = (c1 ushr 16) and 0xFF
        val g1 = (c1 ushr 8) and 0xFF
        val b1 = c1 and 0xFF
        val r = (r0 + (r1 - r0) * f).roundToInt().coerceIn(0, 255)
        val g = (g0 + (g1 - g0) * f).roundToInt().coerceIn(0, 255)
        val b = (b0 + (b1 - b0) * f).roundToInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    private fun fractSin(arg: Double, mul: Double): Float {
        val v = sin(arg) * mul
        return (v - floor(v)).toFloat()
    }

    /**
     * 共享端点的连续柔光丝带段：`v = 0..1` 跨越丝带宽度（适配中心亮芯柔光贴图），`u = 0..1` 沿路径延伸。
     */
    private fun pushConnectedRibbonQuad(
        out: QuadCollector,
        ax: Float, ay: Float, az: Float,
        nxA: Float, nyA: Float, nzA: Float, hwA: Float,
        bx: Float, by: Float, bz: Float,
        nxB: Float, nyB: Float, nzB: Float, hwB: Float,
        rgbaA: Int, rgbaB: Int
    ) {
        val oxA = nxA * hwA
        val oyA = nyA * hwA
        val ozA = nzA * hwA
        val oxB = nxB * hwB
        val oyB = nyB * hwB
        val ozB = nzB * hwB
        out.addQuad(
            ax - oxA, ay - oyA, az - ozA, 0f, 0f, rgbaA,
            ax + oxA, ay + oyA, az + ozA, 0f, 1f, rgbaA,
            bx + oxB, by + oyB, bz + ozB, 1f, 1f, rgbaB,
            bx - oxB, by - oyB, bz - ozB, 1f, 0f, rgbaB
        )
    }

    /**
     * 三片正交柔光精灵面片（任意三维观察视角均饱满且配合加法混合无共面闪烁）。
     */
    private fun pushOrthoSpriteQuads(
        out: QuadCollector,
        px: Float, py: Float, pz: Float,
        a1x: Float, a1y: Float, a1z: Float,
        a2x: Float, a2y: Float, a2z: Float,
        a3x: Float, a3y: Float, a3z: Float,
        radius: Float,
        rgba: Int
    ) {
        fun emitPlane(ux0: Float, uy0: Float, uz0: Float, vx0: Float, vy0: Float, vz0: Float) {
            val ux = ux0 * radius
            val uy = uy0 * radius
            val uz = uz0 * radius
            val vx = vx0 * radius
            val vy = vy0 * radius
            val vz = vz0 * radius
            out.addQuad(
                px - ux - vx, py - uy - vy, pz - uz - vz, 0f, 0f, rgba,
                px + ux - vx, py + uy - vy, pz + uz - vz, 1f, 0f, rgba,
                px + ux + vx, py + uy + vy, pz + uz + vz, 1f, 1f, rgba,
                px - ux + vx, py - uy + vy, pz - uz + vz, 0f, 1f, rgba
            )
        }
        emitPlane(a1x, a1y, a1z, a2x, a2y, a2z)
        emitPlane(a2x, a2y, a2z, a3x, a3y, a3z)
        emitPlane(a1x, a1y, a1z, a3x, a3y, a3z)
    }

    @JvmStatic
    @JvmOverloads
    fun buildSurfaceOverlay(
        minX: Float = 0.0f,
        minY: Float = 0.0f,
        maxX: Float = 1.0f,
        maxY: Float = 1.0f,
        centerZ: Float = 0.5f,
        thicknessOffset: Float = 0.0318f,
        argbColor: Int = 0xFFFFFFFF.toInt(),
        front: Boolean = true,
        back: Boolean = true
    ): BakedMeshArrays {
        val col = argbToPackedRgba(argbColor)
        val zFront = centerZ + thicknessOffset
        val zBack = centerZ - thicknessOffset
        val out = QuadCollector(2)
        if (front) {
            out.addQuad(
                minX, minY, zFront, 0f, 1f, col,
                maxX, minY, zFront, 1f, 1f, col,
                maxX, maxY, zFront, 1f, 0f, col,
                minX, maxY, zFront, 0f, 0f, col
            )
        }
        if (back) {
            out.addQuad(
                minX, maxY, zBack, 0f, 0f, col,
                maxX, maxY, zBack, 1f, 0f, col,
                maxX, minY, zBack, 1f, 1f, col,
                minX, minY, zBack, 0f, 1f, col
            )
        }
        return out.toArrays()
    }

    /**
     * 在局部 `Y-Z` 平面（法线朝 `+X` 主轴）烘焙连续圆环/弧段正交双丝带。
     */
    @JvmStatic
    @JvmOverloads
    fun buildRibbonRing(
        cx: Float = 0.0f,
        cy: Float = 0.0f,
        cz: Float = 0.0f,
        radius: Float = 0.16f,
        width: Float = 0.01f,
        segments: Int = 32,
        argbColor: Int = 0xFFFFFFFF.toInt(),
        argbColorEnd: Int = argbColor,
        ellipticZ: Float = 1.0f,
        arcStartRad: Float = 0.0f,
        arcSpanRad: Float = TWO_PI.toFloat(),
        waveAmp: Float = 0.0f,
        waveFreq: Float = 3.0f,
        crossPlane: Boolean = true,
        ticks: Int = 0,
        argbCoreColor: Int = argbColor,
        argbCoreColorEnd: Int = argbColorEnd,
        crossAlpha: Int = -1,
        gradientCycles: Float = Float.NaN,
        pulseAmp: Float = 0.0f,
        pulseFreq: Float = 2.0f,
        tickWidthRatio: Float = 0.44f,
        tickMajorOut: Float = -1f,
        tickMinorOut: Float = -1f,
        tickMajorIn: Float = -1f,
        tickMinorIn: Float = -1f
    ): BakedMeshArrays {
        val segs = segments.coerceIn(6, 96)
        val effR = radius.coerceAtLeast(0.008f)
        val halfW = width.coerceAtLeast(0.002f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val isFull = abs(arcSpanRad.toDouble()) >= (TWO_PI - 1e-4)

        val baseA = ((argbColor ushr 24) and 0xFF).let { if (it == 0 && argbColor != 0) 168 else it }
        val axisA = if (crossAlpha >= 0) crossAlpha.coerceIn(0, 255) else (baseA * 0.68f).roundToInt().coerceIn(8, 255)
        val rgbStart = argbColor and 0x00FFFFFF
        val rgbEnd = argbColorEnd and 0x00FFFFFF
        val rgbCoreStart = argbCoreColor and 0x00FFFFFF
        val rgbCoreEnd = argbCoreColorEnd and 0x00FFFFFF
        val effGradCycles = if (gradientCycles.isFinite() && gradientCycles > 0f) {
            gradientCycles.toDouble()
        } else {
            if (isFull) 2.0 else 1.0
        }
        val clampedPulseAmp = if (pulseAmp.isFinite()) pulseAmp.coerceIn(0.0f, 0.65f).toDouble() else 0.0
        val effPulseFreq = if (pulseFreq.isFinite()) pulseFreq.toDouble() else 2.0

        val px = FloatArray(segs + 1)
        val py = FloatArray(segs + 1)
        val pz = FloatArray(segs + 1)
        val ryArr = FloatArray(segs + 1)
        val rzArr = FloatArray(segs + 1)
        val hwArr = FloatArray(segs + 1)
        val colMain = IntArray(segs + 1)
        val colCross = IntArray(segs + 1)

        for (i in 0..segs) {
            val frac = i.toDouble() / segs
            val ang = arcStartRad + frac * arcSpanRad
            val ca = cos(ang).toFloat()
            val sa = sin(ang).toFloat()
            val wx = if (waveAmp != 0f) (sin(ang * waveFreq) * waveAmp).toFloat() else 0f

            px[i] = cx + wx
            py[i] = cy + effR * ca
            pz[i] = cz + effR * ellZ * sa

            var nry = ca
            var nrz = sa * ellZ
            val nLen = sqrt((nry * nry + nrz * nrz).toDouble()).toFloat()
            if (nLen > 1e-6f) {
                nry /= nLen
                nrz /= nLen
            }
            ryArr[i] = nry
            rzArr[i] = nrz

            val env = if (isFull) 1.0 else max(0.0, sin(frac * PI)).pow(0.72)
            val pulse = if (clampedPulseAmp > 0.0) {
                1.0 - clampedPulseAmp + clampedPulseAmp * (0.5 + 0.5 * cos(frac * TWO_PI * effPulseFreq))
            } else {
                1.0
            }
            val gradT = if (isFull) (0.5 - 0.5 * cos(frac * TWO_PI * effGradCycles)) else frac
            val rgbCur = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, gradT) else rgbStart
            val rgbCoreCur = if (rgbCoreStart != rgbCoreEnd) lerpRgb(rgbCoreStart, rgbCoreEnd, gradT) else rgbCoreStart

            hwArr[i] = (halfW * (if (isFull) 1.0 else (0.36 + 0.64 * env))).toFloat()
            colMain[i] = packRgbWithAlpha(rgbCur, (baseA * env * pulse).roundToInt())
            colCross[i] = packRgbWithAlpha(rgbCoreCur, (axisA * env * pulse).roundToInt())
        }

        val clampedTicks = ticks.coerceIn(0, 32)
        val out = QuadCollector(segs * 2 + clampedTicks * 2)
        for (i in 0 until segs) {
            pushConnectedRibbonQuad(
                out,
                px[i], py[i], pz[i], 0f, ryArr[i], rzArr[i], hwArr[i],
                px[i + 1], py[i + 1], pz[i + 1], 0f, ryArr[i + 1], rzArr[i + 1], hwArr[i + 1],
                colMain[i], colMain[i + 1]
            )
            if (crossPlane) {
                pushConnectedRibbonQuad(
                    out,
                    px[i], py[i], pz[i], 1f, 0f, 0f, hwArr[i] * 0.82f,
                    px[i + 1], py[i + 1], pz[i + 1], 1f, 0f, 0f, hwArr[i + 1] * 0.82f,
                    colCross[i], colCross[i + 1]
                )
            }
        }

        if (clampedTicks > 0) {
            val effTickRatio = if (tickWidthRatio.isFinite() && tickWidthRatio > 0.05f) tickWidthRatio else 0.44f
            val tickW = halfW * effTickRatio
            val majOut = if (tickMajorOut > 0f) tickMajorOut else (effR * 0.1085f)
            val minOut = if (tickMinorOut > 0f) tickMinorOut else (effR * 0.064f)
            val majIn = if (tickMajorIn > 0f) tickMajorIn else (effR * 0.049f)
            val minIn = if (tickMinorIn > 0f) tickMinorIn else (effR * 0.0236f)
            val rgbaTk = packRgbWithAlpha(rgbCoreStart, (baseA * 0.96f).roundToInt().coerceAtMost(255))
            val rgbaTip = packRgbWithAlpha(rgbStart, 24)
            for (tk in 0 until clampedTicks) {
                val tFrac = if (isFull) (tk.toDouble() / clampedTicks) else ((tk + 0.5) / clampedTicks)
                val ta = arcStartRad + tFrac * arcSpanRad
                val tc = cos(ta).toFloat()
                val ts = sin(ta).toFloat()
                val twx = cx + (if (waveAmp != 0f) (sin(ta * waveFreq) * waveAmp).toFloat() else 0f)
                val isMajor = (tk % 4) == 0
                val extOut = if (isMajor) majOut else minOut
                val extIn = if (isMajor) majIn else minIn
                val midY = cy + effR * tc
                val midZ = cz + effR * ellZ * ts
                pushConnectedRibbonQuad(
                    out,
                    twx, midY, midZ, 0f, -ts, tc, tickW,
                    twx, cy + (effR + extOut) * tc, cz + (effR + extOut) * ellZ * ts, 0f, -ts, tc, tickW * 0.55f,
                    rgbaTk, rgbaTip
                )
                pushConnectedRibbonQuad(
                    out,
                    twx, midY, midZ, 0f, -ts, tc, tickW,
                    twx, cy + (effR - extIn) * tc, cz + (effR - extIn) * ellZ * ts, 0f, -ts, tc, tickW * 0.55f,
                    rgbaTk, rgbaTip
                )
            }
        }
        return out.toArrays()
    }

    /**
     * 在圆环或弧段上烘焙共轨三正交精灵标记点（共享圆环局部变换以同步公转）。
     */
    @JvmStatic
    @JvmOverloads
    fun buildRibbonRingMarkers(
        cx: Float = 0.0f,
        cy: Float = 0.0f,
        cz: Float = 0.0f,
        radius: Float = 0.16f,
        ellipticZ: Float = 1.0f,
        markers: Int = 0,
        markerRadius: Float = 0.034f,
        arcStartRad: Float = 0.0f,
        arcSpanRad: Float = TWO_PI.toFloat(),
        markerPhase: Float = 0.35f,
        waveAmp: Float = 0.0f,
        waveFreq: Float = 3.0f,
        argbMarkerColor: Int = 0xA2FFFFFF.toInt()
    ): BakedMeshArrays {
        val clamped = markers.coerceIn(0, 16)
        if (clamped <= 0) return BakedMeshArrays(FloatArray(0), IntArray(0))
        val effR = radius.coerceAtLeast(0.008f)
        val mR = markerRadius.coerceAtLeast(0.004f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val isFull = abs(arcSpanRad.toDouble()) >= (TWO_PI - 1e-4)
        val baseA = ((argbMarkerColor ushr 24) and 0xFF).let { if (it == 0 && argbMarkerColor != 0) 162 else it }
        val rgba = packRgbWithAlpha(argbMarkerColor and 0x00FFFFFF, baseA)

        val out = QuadCollector(clamped * 3)
        for (pk in 0 until clamped) {
            val pa = if (isFull) {
                arcStartRad + (pk.toDouble() / clamped) * TWO_PI + markerPhase
            } else {
                arcStartRad + ((pk + 0.5) / clamped) * arcSpanRad
            }
            val pc = cos(pa).toFloat()
            val ps = sin(pa).toFloat()
            val wx = cx + (if (waveAmp != 0f) (sin(pa * waveFreq) * waveAmp).toFloat() else 0f)
            pushOrthoSpriteQuads(
                out,
                wx, cy + effR * pc, cz + effR * ellZ * ps,
                0f, pc, ps,
                0f, -ps, pc,
                1f, 0f, 0f,
                mR,
                rgba
            )
        }
        return out.toArrays()
    }

    /**
     * 沿局部 `+X` 主轴烘焙多股 Frenet 正交双面螺旋柔光丝带。
     */
    @JvmStatic
    @JvmOverloads
    fun buildRibbonHelix(
        cx: Float = 0.0f,
        cy: Float = 0.0f,
        cz: Float = 0.0f,
        radius: Float = 0.14f,
        length: Float = 0.70f,
        width: Float = 0.008f,
        turns: Float = 1.8f,
        strands: Int = 2,
        segments: Int = 36,
        argbColor: Int = 0xFFFFFFFF.toInt(),
        argbColorEnd: Int = argbColor,
        minRadius: Float = -1f,
        ellipticZ: Float = 1.0f,
        taperPower: Float = 0.78f,
        startOffset: Float = 0.0f,
        freqPerUnit: Float = Float.NaN,
        pulseAmp: Float = 0.0f,
        pulseFreq: Float = 2.0f,
        crossPlane: Boolean = true,
        strandSpecs: List<HelixStrandSpec>? = null
    ): BakedMeshArrays {
        val segs = segments.coerceIn(8, 96)
        val radMax = radius.coerceAtLeast(0.01f)
        val radMin = if (minRadius >= 0f) minRadius else (radMax * 0.28f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val halfW = width.coerceAtLeast(0.002f)
        val effStart = if (startOffset.isFinite()) startOffset else 0.0f
        val effTaper = if (taperPower.isFinite() && taperPower > 0.05f) taperPower.toDouble() else 0.78
        val clampedPulse = if (pulseAmp.isFinite()) pulseAmp.coerceIn(0.0f, 0.60f).toDouble() else 0.0
        val effPulseFreq = if (pulseFreq.isFinite()) pulseFreq.toDouble() else 2.0
        val useWaveFreq = freqPerUnit.isFinite() && abs(freqPerUnit) > 1e-5f

        val effectiveStrands: List<HelixStrandSpec> = if (!strandSpecs.isNullOrEmpty()) {
            strandSpecs.take(8)
        } else {
            val n = strands.coerceIn(1, 6)
            List(n) { idx ->
                HelixStrandSpec(
                    phaseRad = ((idx * TWO_PI) / n).toFloat(),
                    argbColor = argbColor,
                    argbColorEnd = argbColorEnd
                )
            }
        }

        val px = FloatArray(segs + 1)
        val py = FloatArray(segs + 1)
        val pz = FloatArray(segs + 1)
        val radY = FloatArray(segs + 1)
        val radZ = FloatArray(segs + 1)
        val envs = DoubleArray(segs + 1)
        val n1xArr = FloatArray(segs + 1)
        val n1yArr = FloatArray(segs + 1)
        val n1zArr = FloatArray(segs + 1)
        val n2xArr = FloatArray(segs + 1)
        val n2yArr = FloatArray(segs + 1)
        val n2zArr = FloatArray(segs + 1)
        val hwArr = FloatArray(segs + 1)
        val col1Arr = IntArray(segs + 1)
        val col2Arr = IntArray(segs + 1)

        val out = QuadCollector(segs * effectiveStrands.size * 2)
        for (st in effectiveStrands) {
            val baseA = ((st.argbColor ushr 24) and 0xFF).let { if (it == 0 && st.argbColor != 0) 162 else it }
            val crossA = if (st.crossAlpha >= 0) st.crossAlpha.coerceIn(0, 255) else (baseA * 0.65f).roundToInt().coerceIn(8, 255)
            val rgbStart = st.argbColor and 0x00FFFFFF
            val rgbEnd = st.argbColorEnd and 0x00FFFFFF
            val rgbCoreStart = st.argbCoreColor and 0x00FFFFFF
            val rgbCoreEnd = st.argbCoreColorEnd and 0x00FFFFFF

            for (i in 0..segs) {
                val frac = i.toDouble() / segs
                val uNorm = effStart + (frac * length).toFloat()
                val env = max(0.0, sin(frac * PI)).pow(effTaper)
                val r = (radMin + (radMax - radMin) * env).toFloat()
                val ang = if (useWaveFreq) {
                    st.phaseRad.toDouble() + uNorm.toDouble() * freqPerUnit.toDouble()
                } else {
                    st.phaseRad.toDouble() + frac * turns * TWO_PI
                }
                val ca = cos(ang).toFloat()
                val sa = sin(ang).toFloat()
                px[i] = cx + uNorm
                py[i] = cy + r * ca
                pz[i] = cz + r * ellZ * sa
                radY[i] = ca
                radZ[i] = sa * ellZ
                envs[i] = env
            }

            for (i in 0..segs) {
                val frac = i.toDouble() / segs
                val prevIdx = if (i > 0) i - 1 else 0
                val nextIdx = if (i < segs) i + 1 else segs
                var tx = px[nextIdx] - px[prevIdx]
                var ty = py[nextIdx] - py[prevIdx]
                var tz = pz[nextIdx] - pz[prevIdx]
                val tLen = sqrt((tx * tx + ty * ty + tz * tz).toDouble()).toFloat()
                if (tLen < 1e-6f) {
                    tx = 1f; ty = 0f; tz = 0f
                } else {
                    tx /= tLen; ty /= tLen; tz /= tLen
                }

                val ry = radY[i]
                val rz = radZ[i]
                val dot = ry * ty + rz * tz
                var n1x = -dot * tx
                var n1y = ry - dot * ty
                var n1z = rz - dot * tz
                val n1Len = sqrt((n1x * n1x + n1y * n1y + n1z * n1z).toDouble()).toFloat()
                if (n1Len < 1e-5f) {
                    n1x = 0f; n1y = 1f; n1z = 0f
                } else {
                    n1x /= n1Len; n1y /= n1Len; n1z /= n1Len
                }

                var n2x = ty * n1z - tz * n1y
                var n2y = tz * n1x - tx * n1z
                var n2z = tx * n1y - ty * n1x
                val n2Len = sqrt((n2x * n2x + n2y * n2y + n2z * n2z).toDouble()).toFloat()
                if (n2Len > 1e-5f) {
                    n2x /= n2Len; n2y /= n2Len; n2z /= n2Len
                }

                val env = envs[i]
                val pulse = if (clampedPulse > 0.0) {
                    1.0 - clampedPulse + clampedPulse * (0.5 + 0.5 * sin(frac * TWO_PI * effPulseFreq))
                } else {
                    1.0
                }
                val col1 = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, frac) else rgbStart
                val col2 = if (rgbCoreStart != rgbCoreEnd) lerpRgb(rgbCoreStart, rgbCoreEnd, frac) else rgbCoreStart

                n1xArr[i] = n1x; n1yArr[i] = n1y; n1zArr[i] = n1z
                n2xArr[i] = n2x; n2yArr[i] = n2y; n2zArr[i] = n2z
                hwArr[i] = (halfW * (0.42 + 0.58 * env)).toFloat()
                col1Arr[i] = packRgbWithAlpha(col1, (baseA * env * pulse).roundToInt())
                col2Arr[i] = packRgbWithAlpha(col2, (crossA * env * pulse).roundToInt())
            }

            for (i in 0 until segs) {
                pushConnectedRibbonQuad(
                    out,
                    px[i], py[i], pz[i], n1xArr[i], n1yArr[i], n1zArr[i], hwArr[i],
                    px[i + 1], py[i + 1], pz[i + 1], n1xArr[i + 1], n1yArr[i + 1], n1zArr[i + 1], hwArr[i + 1],
                    col1Arr[i], col1Arr[i + 1]
                )
                if (crossPlane) {
                    pushConnectedRibbonQuad(
                        out,
                        px[i], py[i], pz[i], n2xArr[i], n2yArr[i], n2zArr[i], hwArr[i] * 0.82f,
                        px[i + 1], py[i + 1], pz[i + 1], n2xArr[i + 1], n2yArr[i + 1], n2zArr[i + 1], hwArr[i + 1] * 0.82f,
                        col2Arr[i], col2Arr[i + 1]
                    )
                }
            }
        }
        return out.toArrays()
    }

    /**
     * 沿多股螺旋丝带共轨镶嵌三正交柔光精灵节点（随螺旋同步盘旋）。
     */
    @JvmStatic
    @JvmOverloads
    fun buildRibbonHelixNodes(
        cx: Float = 0.0f,
        cy: Float = 0.0f,
        cz: Float = 0.0f,
        radius: Float = 0.14f,
        length: Float = 0.70f,
        turns: Float = 1.8f,
        minRadius: Float = -1f,
        ellipticZ: Float = 1.0f,
        taperPower: Float = 0.78f,
        startOffset: Float = 0.0f,
        freqPerUnit: Float = Float.NaN,
        strandSpecs: List<HelixStrandSpec>
    ): BakedMeshArrays {
        if (strandSpecs.isEmpty()) return BakedMeshArrays(FloatArray(0), IntArray(0))
        val radMax = radius.coerceAtLeast(0.01f)
        val radMin = if (minRadius >= 0f) minRadius else (radMax * 0.28f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val effStart = if (startOffset.isFinite()) startOffset else 0.0f
        val effTaper = if (taperPower.isFinite() && taperPower > 0.05f) taperPower.toDouble() else 0.78
        val useWaveFreq = freqPerUnit.isFinite() && abs(freqPerUnit) > 1e-5f

        val totalNodes = strandSpecs.sumOf { it.nodes.coerceIn(0, 8) }
        if (totalNodes <= 0) return BakedMeshArrays(FloatArray(0), IntArray(0))

        val out = QuadCollector(totalNodes * 3)
        for (st in strandSpecs.take(8)) {
            val nCount = st.nodes.coerceIn(0, 8)
            if (nCount <= 0) continue
            val nRad = st.nodeRadius.coerceAtLeast(0.004f)
            val aNode = st.nodeAlpha.coerceIn(0, 255)
            val rgbStart = st.argbColor and 0x00FFFFFF
            val rgbEnd = st.argbColorEnd and 0x00FFFFFF

            for (ni in 0 until nCount) {
                val frac = (ni + 1).toDouble() / (nCount + 1).toDouble()
                val uNorm = effStart + (frac * length).toFloat()
                val env = max(0.0, sin(frac * PI)).pow(effTaper)
                val r = (radMin + (radMax - radMin) * env).toFloat()
                val ang = if (useWaveFreq) {
                    st.phaseRad.toDouble() + uNorm.toDouble() * freqPerUnit.toDouble()
                } else {
                    st.phaseRad.toDouble() + frac * turns * TWO_PI
                }
                val ca = cos(ang).toFloat()
                val sa = sin(ang).toFloat()
                val col = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, frac) else rgbStart
                val rgba = packRgbWithAlpha(col, (aNode * (0.65 + 0.35 * env)).roundToInt())
                pushOrthoSpriteQuads(
                    out,
                    cx + uNorm, cy + r * ca, cz + r * ellZ * sa,
                    0f, ca, sa,
                    0f, -sa, ca,
                    1f, 0f, 0f,
                    nRad,
                    rgba
                )
            }
        }
        return out.toArrays()
    }

    /**
     * 围绕局部 `+X` 主轴烘焙三正交面片精灵轨道簇（支持多公转分组筛选）。
     */
    @JvmStatic
    @JvmOverloads
    fun buildSpriteCluster(
        cx: Float = 0.0f,
        cy: Float = 0.0f,
        cz: Float = 0.0f,
        spreadRadius: Float = 0.18f,
        spriteSize: Float = 0.038f,
        count: Int = 6,
        seed: Int = 0,
        argbColor: Int = 0xFFFFFFFF.toInt(),
        orbitMin: Float = -1f,
        spriteMin: Float = -1f,
        spanStart: Float = 0.0f,
        spanLength: Float = 0.50f,
        ellipticZ: Float = 1.0f,
        palette: IntArray? = null,
        groupIndex: Int = 0,
        groupCount: Int = 1
    ): BakedMeshArrays {
        val n = count.coerceIn(1, 48)
        val effGroups = groupCount.coerceIn(1, 8)
        val effGroupIdx = groupIndex.coerceIn(0, effGroups - 1)
        val rMax = spreadRadius.coerceAtLeast(0.01f)
        val rMin = if (orbitMin >= 0f) minOf(orbitMin, rMax) else (rMax * 0.35f)
        // spriteSize/spriteMax 与 spriteMin 若表示精灵半径或直径：当 spriteMin 显式给定时，与原版正交精灵半宽语义对齐
        val spMax = (if (spriteMin > 0f) spriteSize else spriteSize * 0.5f).coerceAtLeast(0.006f)
        val spMin = if (spriteMin > 0f) minOf(spriteMin, spMax) else (spMax * 0.65f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val baseA = ((argbColor ushr 24) and 0xFF).let { if (it == 0 && argbColor != 0) 155 else it }
        val baseRgb = argbColor and 0x00FFFFFF
        val seedBias = if (seed == 0 || seed == 1337) 0.0 else (seed % 997) * 0.017

        val out = QuadCollector(max(1, (n + effGroups - 1) / effGroups) * 3)
        for (i in 0 until n) {
            if ((i % effGroups) != effGroupIdx) continue
            val h1 = fractSin(i * 17.31 + 2.13 + seedBias, 43758.5453)
            val h2 = fractSin(i * 71.19 + 5.47 + seedBias * 1.7, 19283.1234)
            val h3 = fractSin(i * 43.87 + 1.91 + seedBias * 2.3, 28411.9812)

            val uPos = cx + spanStart + h1 * spanLength
            val orbR = rMin + h2 * (rMax - rMin)
            val ang = h3 * TWO_PI
            val c0 = cos(ang).toFloat()
            val s0 = sin(ang).toFloat()
            val rSpr = spMin + h2 * (spMax - spMin)
            val rgb = if (palette != null && palette.isNotEmpty()) (palette[i % palette.size] and 0x00FFFFFF) else baseRgb
            val rgba = packRgbWithAlpha(rgb, baseA)

            pushOrthoSpriteQuads(
                out,
                uPos, cy + orbR * c0, cz + orbR * ellZ * s0,
                0f, c0, s0,
                0f, -s0, c0,
                1f, 0f, 0f,
                rSpr,
                rgba
            )
        }
        return out.toArrays()
    }
}
