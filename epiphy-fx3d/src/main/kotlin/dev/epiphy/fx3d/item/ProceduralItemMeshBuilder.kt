// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.item

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 原生程序化物品 3D 几何网格烘焙器（消除“必须在脚本层生成顶点数组才能绑定 3D 物品”的跨界依赖）。
 *
 * 支持直接从声明式参数在 JVM 侧构建 4 类标准基础网格：
 * 1. [buildSurfaceOverlay]：双面微偏移贴合覆层面片（`z = 0.5 ± zOffset`）；
 * 2. [buildRibbonRing]：圆环丝带（围绕局部中心 `(cx, cy, cz)`，支持双面或水平环带）；
 * 3. [buildRibbonHelix]：多股螺旋丝带（围绕指定局部轴攀升）；
 * 4. [buildSpriteCluster]：确定性伪随机分布的三维交叉星芒/精灵面片簇。
 *
 * 已知边界：
 * - 生成坐标位于物品局部 `[0, 1]^3` 模型空间（与 `ItemRenderer` `translate(-0.5, -0.5, -0.5)` 对齐）；
 * - 本类仅在物品模型注册或重载烘焙期执行一次，生成的紧凑 `FloatArray` / `IntArray` 由 `NativeItem3DEngine` 在渲染期直接复用。
 */
object ProceduralItemMeshBuilder {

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

    @JvmStatic
    @JvmOverloads
    fun buildSurfaceOverlay(
        minX: Float = 0.0f,
        minY: Float = 0.0f,
        maxX: Float = 1.0f,
        maxY: Float = 1.0f,
        centerZ: Float = 0.5f,
        thicknessOffset: Float = 0.0325f,
        argbColor: Int = 0xFFFFFFFF.toInt()
    ): BakedMeshArrays {
        val col = argbToPackedRgba(argbColor)
        val zFront = centerZ + thicknessOffset
        val zBack = centerZ - thicknessOffset
        val out = QuadCollector(2)
        // 正面 (+Z)
        out.addQuad(
            minX, minY, zFront, 0f, 1f, col,
            maxX, minY, zFront, 1f, 1f, col,
            maxX, maxY, zFront, 1f, 0f, col,
            minX, maxY, zFront, 0f, 0f, col
        )
        // 背面 (-Z)
        out.addQuad(
            maxX, minY, zBack, 1f, 1f, col,
            minX, minY, zBack, 0f, 1f, col,
            minX, maxY, zBack, 0f, 0f, col,
            maxX, maxY, zBack, 1f, 0f, col
        )
        return out.toArrays()
    }

    @JvmStatic
    @JvmOverloads
    fun buildRibbonRing(
        cx: Float = 0.5f,
        cy: Float = 0.5f,
        cz: Float = 0.5f,
        radius: Float = 0.55f,
        width: Float = 0.06f,
        segments: Int = 24,
        argbColor: Int = 0xFFFFFFFF.toInt()
    ): BakedMeshArrays {
        val segs = segments.coerceIn(6, 96)
        val effR = radius.coerceAtLeast(0.03f)
        val halfW = (width * 0.5f).coerceAtLeast(0.005f)
        val col = argbToPackedRgba(argbColor)
        val out = QuadCollector(segs * 2)
        val step = (PI * 2.0) / segs

        for (i in 0 until segs) {
            val a0 = i * step
            val a1 = (i + 1) * step
            val c0 = cos(a0).toFloat()
            val s0 = sin(a0).toFloat()
            val c1 = cos(a1).toFloat()
            val s1 = sin(a1).toFloat()
            val u0 = i.toFloat() / segs
            val u1 = (i + 1).toFloat() / segs

            // 垂直丝带环面
            out.addQuad(
                cx + c0 * effR, cy - halfW, cz + s0 * effR, u0, 1f, col,
                cx + c1 * effR, cy - halfW, cz + s1 * effR, u1, 1f, col,
                cx + c1 * effR, cy + halfW, cz + s1 * effR, u1, 0f, col,
                cx + c0 * effR, cy + halfW, cz + s0 * effR, u0, 0f, col
            )
            // 水平光盘环面
            val rIn = (effR - halfW).coerceAtLeast(0.01f)
            val rOut = effR + halfW
            out.addQuad(
                cx + c0 * rIn, cy, cz + s0 * rIn, u0, 0f, col,
                cx + c0 * rOut, cy, cz + s0 * rOut, u0, 1f, col,
                cx + c1 * rOut, cy, cz + s1 * rOut, u1, 1f, col,
                cx + c1 * rIn, cy, cz + s1 * rIn, u1, 0f, col
            )
        }
        return out.toArrays()
    }

    @JvmStatic
    @JvmOverloads
    fun buildRibbonHelix(
        cx: Float = 0.5f,
        cy: Float = 0.5f,
        cz: Float = 0.5f,
        radius: Float = 0.28f,
        length: Float = 0.85f,
        width: Float = 0.045f,
        turns: Float = 1.5f,
        strands: Int = 2,
        segments: Int = 24,
        argbColor: Int = 0xFFFFFFFF.toInt()
    ): BakedMeshArrays {
        val segs = segments.coerceIn(6, 96)
        val nStrands = strands.coerceIn(1, 6)
        val effR = radius.coerceAtLeast(0.02f)
        val halfLen = length * 0.5f
        val halfW = (width * 0.5f).coerceAtLeast(0.004f)
        val col = argbToPackedRgba(argbColor)
        val out = QuadCollector(segs * nStrands)

        for (st in 0 until nStrands) {
            val phase = (st * 2.0 * PI) / nStrands
            for (i in 0 until segs) {
                val t0 = i.toFloat() / segs
                val t1 = (i + 1).toFloat() / segs
                val a0 = phase + t0 * turns * PI * 2.0
                val a1 = phase + t1 * turns * PI * 2.0
                val y0 = cy - halfLen + t0 * length
                val y1 = cy - halfLen + t1 * length
                val x0 = cx + cos(a0).toFloat() * effR
                val z0 = cz + sin(a0).toFloat() * effR
                val x1 = cx + cos(a1).toFloat() * effR
                val z1 = cz + sin(a1).toFloat() * effR

                out.addQuad(
                    x0, y0 - halfW, z0, t0, 1f, col,
                    x1, y1 - halfW, z1, t1, 1f, col,
                    x1, y1 + halfW, z1, t1, 0f, col,
                    x0, y0 + halfW, z0, t0, 0f, col
                )
            }
        }
        return out.toArrays()
    }

    @JvmStatic
    @JvmOverloads
    fun buildSpriteCluster(
        cx: Float = 0.5f,
        cy: Float = 0.5f,
        cz: Float = 0.5f,
        spreadRadius: Float = 0.42f,
        spriteSize: Float = 0.07f,
        count: Int = 6,
        seed: Int = 1337,
        argbColor: Int = 0xFFFFFFFF.toInt()
    ): BakedMeshArrays {
        val n = count.coerceIn(1, 48)
        val hs = (spriteSize * 0.5f).coerceAtLeast(0.008f)
        val col = argbToPackedRgba(argbColor)
        val out = QuadCollector(n * 2)

        for (i in 0 until n) {
            val u1 = hash01(seed + i * 31)
            val u2 = hash01(seed + i * 73 + 11)
            val u3 = hash01(seed + i * 127 + 29)
            val theta = u1 * PI * 2.0
            val phi = (u2 - 0.5) * PI
            val r = spreadRadius * (0.35f + 0.65f * u3)
            val px = cx + (cos(phi) * cos(theta)).toFloat() * r
            val py = cy + sin(phi).toFloat() * r
            val pz = cz + (cos(phi) * sin(theta)).toFloat() * r

            // 正交双十字面片，使任意观察角度均有立体体积可见性
            out.addQuad(
                px - hs, py - hs, pz, 0f, 1f, col,
                px + hs, py - hs, pz, 1f, 1f, col,
                px + hs, py + hs, pz, 1f, 0f, col,
                px - hs, py + hs, pz, 0f, 0f, col
            )
            out.addQuad(
                px, py - hs, pz - hs, 0f, 1f, col,
                px, py - hs, pz + hs, 1f, 1f, col,
                px, py + hs, pz + hs, 1f, 0f, col,
                px, py + hs, pz - hs, 0f, 0f, col
            )
        }
        return out.toArrays()
    }

    private fun hash01(x: Int): Float {
        var h = x xor (x ushr 16)
        h *= -0x7a143595
        h = h xor (h ushr 13)
        h *= -0x3d4d51cb
        h = h xor (h ushr 16)
        return ((h.toLong() and 0xFFFFFFFFL).toDouble() / 4294967296.0).toFloat()
    }
}
