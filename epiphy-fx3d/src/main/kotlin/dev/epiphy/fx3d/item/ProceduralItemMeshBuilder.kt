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
 * 原生程序化物品 3D 几何网格烘焙器（消除外部脚本预先生成顶点数组的跨界依赖）。
 *
 * 工作机制与坐标系约定：
 * 1. 所有带局部轴变换（`local_axis` / `local_axis_bob`）的轨道几何原语围绕局部原点 `(0, 0, 0)` 烘焙，
 *    并以 **`+X` 轴作为局部主轴**（对齐 [NativeItem3DEngine] 的 `Axis.ZP.rotation(axisAngleRad)` 与 `Axis.XP.rotation(spin)`）：
 *    - [buildRibbonRing]：在 `Y-Z` 平面（法线朝 `+X`）生成连续共享端点的径向/轴向正交双丝带（`v = 0..1` 跨宽度采样柔光中心亮芯，`u = 0..1` 沿弧长延伸），支持非闭合弧段渐隐、椭圆截面、波浪包络、双色渐变与径向刻度；
 *    - [buildRibbonHelix]：沿 `+X` 主轴攀升，支持正弦收尖包络、最小防穿模内径与正交双面丝带；
 *    - [buildSpriteCluster]：围绕 `+X` 主轴分布三正交面片精灵簇，使任意观察视角保持饱满体积且无共面闪烁；
 * 2. [buildSurfaceOverlay]：在 `[0, 1]^3` 模型空间生成前后微偏移（`zFront / zBack`）贴合覆层面片。
 *
 * 已知边界：
 * - 本类仅在物品模型注册或资源重载烘焙期执行一次，产出的紧凑 `FloatArray` / `IntArray` 在渲染期直接复用；
 * - 输入几何参数若含非有限浮点数会在入口钳制回安全默认值，避免非法坐标写入缓冲。
 */
object ProceduralItemMeshBuilder {

    private const val TWO_PI = PI * 2.0

    data class BakedMeshArrays(
        val vertexXyzUv: FloatArray,
        val vertexRgba: IntArray
    ) {
        val vertexCount: Int get() = vertexRgba.size
    }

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
        ticks: Int = 0
    ): BakedMeshArrays {
        val segs = segments.coerceIn(6, 96)
        val effR = radius.coerceAtLeast(0.008f)
        val halfW = width.coerceAtLeast(0.002f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val isFull = abs(arcSpanRad.toDouble()) >= (TWO_PI - 1e-4)

        val baseA = ((argbColor ushr 24) and 0xFF).let { if (it == 0 && argbColor != 0) 168 else it }
        val axisA = (baseA * 0.68f).roundToInt().coerceIn(8, 255)
        val rgbStart = argbColor and 0x00FFFFFF
        val rgbEnd = argbColorEnd and 0x00FFFFFF
        val gradCycles = if (isFull) 2.0 else 1.0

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
            val gradT = if (isFull) (0.5 - 0.5 * cos(frac * TWO_PI * gradCycles)) else frac
            val rgbCur = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, gradT) else rgbStart

            hwArr[i] = (halfW * (if (isFull) 1.0 else (0.36 + 0.64 * env))).toFloat()
            colMain[i] = packRgbWithAlpha(rgbCur, (baseA * env).roundToInt())
            colCross[i] = packRgbWithAlpha(rgbCur, (axisA * env).roundToInt())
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
            val tickW = halfW * 0.44f
            val majOut = effR * 0.11f
            val minOut = effR * 0.065f
            val majIn = effR * 0.05f
            val minIn = effR * 0.025f
            val rgbaTk = packRgbWithAlpha(rgbStart, (baseA * 0.9f).roundToInt())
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
     * 沿局部 `+X` 主轴烘焙多股螺旋柔光丝带（支持首尾收尖与防穿模最小内径）。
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
        startOffset: Float = Float.NaN
    ): BakedMeshArrays {
        val segs = segments.coerceIn(8, 96)
        val nStrands = strands.coerceIn(1, 6)
        val radMax = radius.coerceAtLeast(0.01f)
        val radMin = if (minRadius >= 0f) minRadius else (radMax * 0.28f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val halfW = width.coerceAtLeast(0.002f)
        val xStart = if (startOffset.isFinite()) (cx + startOffset) else (cx - length * 0.5f)

        val baseA = ((argbColor ushr 24) and 0xFF).let { if (it == 0 && argbColor != 0) 156 else it }
        val crossA = (baseA * 0.72f).roundToInt().coerceIn(8, 255)
        val rgbStart = argbColor and 0x00FFFFFF
        val rgbEnd = argbColorEnd and 0x00FFFFFF

        val out = QuadCollector(segs * nStrands * 2)
        for (st in 0 until nStrands) {
            val phase = (st * TWO_PI) / nStrands
            for (i in 0 until segs) {
                val f0 = i.toDouble() / segs
                val f1 = (i + 1).toDouble() / segs
                val env0 = max(0.0, sin(f0 * PI)).pow(taperPower.toDouble())
                val env1 = max(0.0, sin(f1 * PI)).pow(taperPower.toDouble())
                val r0 = (radMin + (radMax - radMin) * env0).toFloat()
                val r1 = (radMin + (radMax - radMin) * env1).toFloat()
                val a0 = phase + f0 * turns * TWO_PI
                val a1 = phase + f1 * turns * TWO_PI
                val c0 = cos(a0).toFloat()
                val s0 = sin(a0).toFloat()
                val c1 = cos(a1).toFloat()
                val s1 = sin(a1).toFloat()

                val x0 = xStart + (f0 * length).toFloat()
                val y0 = cy + r0 * c0
                val z0 = cz + r0 * ellZ * s0
                val x1 = xStart + (f1 * length).toFloat()
                val y1 = cy + r1 * c1
                val z1 = cz + r1 * ellZ * s1

                val hw0 = (halfW * (0.35 + 0.65 * env0)).toFloat()
                val hw1 = (halfW * (0.35 + 0.65 * env1)).toFloat()
                val col0 = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, f0) else rgbStart
                val col1 = if (rgbStart != rgbEnd) lerpRgb(rgbStart, rgbEnd, f1) else rgbStart

                val rgba0 = packRgbWithAlpha(col0, (baseA * env0).roundToInt())
                val rgba1 = packRgbWithAlpha(col1, (baseA * env1).roundToInt())
                val rgbaCross0 = packRgbWithAlpha(col0, (crossA * env0).roundToInt())
                val rgbaCross1 = packRgbWithAlpha(col1, (crossA * env1).roundToInt())

                pushConnectedRibbonQuad(
                    out,
                    x0, y0, z0, 0f, c0, s0 * ellZ, hw0,
                    x1, y1, z1, 0f, c1, s1 * ellZ, hw1,
                    rgba0, rgba1
                )
                pushConnectedRibbonQuad(
                    out,
                    x0, y0, z0, 1f, 0f, 0f, hw0 * 0.8f,
                    x1, y1, z1, 1f, 0f, 0f, hw1 * 0.8f,
                    rgbaCross0, rgbaCross1
                )
            }
        }
        return out.toArrays()
    }

    /**
     * 围绕局部 `+X` 主轴烘焙三正交面片精灵轨道簇。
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
        seed: Int = 1337,
        argbColor: Int = 0xFFFFFFFF.toInt(),
        orbitMin: Float = -1f,
        spriteMin: Float = -1f,
        spanStart: Float = -0.25f,
        spanLength: Float = 0.50f,
        ellipticZ: Float = 1.0f,
        palette: IntArray? = null
    ): BakedMeshArrays {
        val n = count.coerceIn(1, 48)
        val rMax = spreadRadius.coerceAtLeast(0.01f)
        val rMin = if (orbitMin >= 0f) minOf(orbitMin, rMax) else (rMax * 0.35f)
        val spMax = (spriteSize * 0.5f).coerceAtLeast(0.006f)
        val spMin = if (spriteMin > 0f) minOf(spriteMin * 0.5f, spMax) else (spMax * 0.65f)
        val ellZ = if (ellipticZ.isFinite() && abs(ellipticZ) > 0.05f) ellipticZ else 1.0f
        val baseA = ((argbColor ushr 24) and 0xFF).let { if (it == 0 && argbColor != 0) 155 else it }
        val baseRgb = argbColor and 0x00FFFFFF

        val out = QuadCollector(n * 3)
        for (i in 0 until n) {
            val h1 = fractSin(i * 17.31 + 2.13 + seed * 0.017, 43758.5453)
            val h2 = fractSin(i * 71.19 + 5.47 + seed * 0.031, 19283.1234)
            val h3 = fractSin(i * 43.87 + 1.91 + seed * 0.053, 28411.9812)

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

    private fun fractSin(arg: Double, mul: Double): Float {
        val v = sin(arg) * mul
        return (v - floor(v)).toFloat()
    }
}
