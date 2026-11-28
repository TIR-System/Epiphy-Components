// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.math

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 三维空间悬浮 2D 平面（`surface = world_plane`）的正交基构建与视线射线求交器（纯数学实现，零 Minecraft 依赖）。
 *
 * 坐标系约定（与 Minecraft 世界渲染及 `GuiGraphics` 2D 局部像素平面一致）：
 * - 世界平面锚点位于 `(planeX, planeY, planeZ)`；
 * - `pixelScale` 表示每 1 个 2D 逻辑像素对应的世界米数（默认 `1px = 1/64m = 0.015625m`）；
 * - 平面局部右轴 `rightVec` 对应 `+u`（向右像素增加），局部下轴 `downVec` 对应 `+v`（向下像素增加），法线 `normalVec` 指向正面观察侧；
 * - 支持三种朝向模式：
 *   1. [BillboardMode.FIXED]：由世界空间 `yawDeg`（绕 +Y 偏航）、`pitchDeg`（俯仰，如 `-90` 平铺地面）与 `rollDeg`（平面内顺时针旋转）确定姿态；
 *   2. [BillboardMode.VERTICAL]：绕世界 +Y 轴水平朝向观察者相机位置，保持垂直竖立，可叠加平面内 `rollDeg`；
 *   3. [BillboardMode.CENTER]：完全朝向观察者视线反方向（或相机连线方向），可叠加平面内 `rollDeg`。
 *
 * 已知边界：
 * - 当视线方向与平面法线近乎垂直（`|dot(rayDir, normal)| < 1e-6`）或交点位于射线起点后方（`t < 0`）时直接返回 `null`；
 * - 本类仅负责几何空间射线与有界矩形平面的精确求交，物理方块遮挡判定需在调用侧结合世界方块射线检测二次核验。
 */
object PlaneRayProjector {

    private const val DEG_TO_RAD = Math.PI / 180.0
    const val DEFAULT_BLOCKS_PER_PIXEL = 1.0 / 64.0

    enum class BillboardMode {
        CENTER,
        VERTICAL,
        FIXED;

        companion object {
            fun fromWire(raw: String?): BillboardMode = when (raw?.trim()?.lowercase()) {
                "center" -> CENTER
                "fixed" -> FIXED
                else -> VERTICAL
            }
        }
    }

    /**
     * 世界平面在当前帧的局部三维正交基向量组（单位长度）。
     */
    data class PlaneBasis(
        val rightX: Double, val rightY: Double, val rightZ: Double,
        val downX: Double, val downY: Double, val downZ: Double,
        val normalX: Double, val normalY: Double, val normalZ: Double
    )

    /**
     * 射线与有界世界 2D 平面的求交结果。
     *
     * @property distance 世界空间交点距离射线起点的欧氏距离（米）
     * @property worldX 交点世界 X 坐标
     * @property worldY 交点世界 Y 坐标
     * @property worldZ 交点世界 Z 坐标
     * @property localX 相对于平面锚点 `(0, 0)` 的局部水平像素坐标（范围 `[-halfWidthPx, +halfWidthPx]` 或对应锚点区间）
     * @property localY 相对于平面锚点 `(0, 0)` 的局部垂直像素坐标（向下为正）
     * @property normalizedU 面板矩形内的归一化横坐标 `[0.0, 1.0]`
     * @property normalizedV 面板矩形内的归一化纵坐标 `[0.0, 1.0]`
     * @property frontFace 是否从平面正面入射
     */
    data class RayHitResult(
        val distance: Double,
        val worldX: Double,
        val worldY: Double,
        val worldZ: Double,
        val localX: Double,
        val localY: Double,
        val normalizedU: Double,
        val normalizedV: Double,
        val frontFace: Boolean
    )

    /**
     * 根据朝向模式与姿态角构建世界平面的三维正交单位基。
     */
    fun computeBasis(
        mode: BillboardMode,
        planeX: Double, planeY: Double, planeZ: Double,
        cameraX: Double, cameraY: Double, cameraZ: Double,
        yawDeg: Double = 0.0,
        pitchDeg: Double = 0.0,
        rollDeg: Double = 0.0
    ): PlaneBasis {
        var nx: Double
        var ny: Double
        var nz: Double
        var rx: Double
        var ry: Double
        var rz: Double
        var ux: Double
        var uy: Double
        var uz: Double

        when (mode) {
            BillboardMode.VERTICAL -> {
                val dx = cameraX - planeX
                val dz = cameraZ - planeZ
                val horizLen = hypot(dx, dz)
                if (horizLen > 1e-6) {
                    nx = dx / horizLen
                    ny = 0.0
                    nz = dz / horizLen
                } else {
                    nx = 0.0
                    ny = 0.0
                    nz = 1.0
                }
                // 世界 +Y 叉乘 normal 得到观察者视角右侧基向量：up(0,1,0) x (nx,0,nz) = (nz, 0, -nx)?
                // 验证：当观察者在 (0, 0, +10) 看原点平面时，normal = (0, 0, 1)，观察者看向 -Z，其右手边为 -X！
                // cross(worldUp(0,1,0), normal(0,0,1)) = (1, 0, 0)，而从 +Z 往原点看时屏幕右方是 -X，因此 right = cross(normal, worldUp) = (-nz, 0, nx) -> 在 normal=(0,0,1) 时为 (-1, 0, 0)！
                rx = -nz
                ry = 0.0
                rz = nx
                ux = 0.0
                uy = 1.0
                uz = 0.0
            }

            BillboardMode.CENTER -> {
                val dx = cameraX - planeX
                val dy = cameraY - planeY
                val dz = cameraZ - planeZ
                val len = sqrt(dx * dx + dy * dy + dz * dz)
                if (len > 1e-6) {
                    nx = dx / len
                    ny = dy / len
                    nz = dz / len
                } else {
                    nx = 0.0
                    ny = 0.0
                    nz = 1.0
                }
                // right = normalize(cross(normal, worldUp))；若 normal 近乎平行于 ±Y，则退回使用 +Z 作为参考轴
                if (abs(ny) < 0.999) {
                    val crx = -nz
                    val crz = nx
                    val rLen = hypot(crx, crz)
                    rx = crx / rLen
                    ry = 0.0
                    rz = crz / rLen
                } else {
                    rx = 1.0
                    ry = 0.0
                    rz = 0.0
                }
                // up = cross(right, normal)
                ux = ry * nz - rz * ny
                uy = rz * nx - rx * nz
                uz = rx * ny - ry * nx
            }

            BillboardMode.FIXED -> {
                // Minecraft 约定：yaw=0 朝向 +Z，yaw=90 朝向 -X；pitch=0 水平，pitch=-90 法线朝上 (+Y，地面平铺法阵)
                val yawRad = yawDeg * DEG_TO_RAD
                val pitchRad = pitchDeg * DEG_TO_RAD
                val cy = cos(yawRad)
                val sy = sin(yawRad)
                val cp = cos(pitchRad)
                val sp = sin(pitchRad)

                nx = -sy * cp
                ny = -sp
                nz = cy * cp

                // 初始水平右轴（未叠加 pitch/roll 时，yaw=0 -> normal=(0,0,1)，观察者从 +Z 看向原点时右方为 (-1,0,0)）
                rx = -cy
                ry = 0.0
                rz = -sy

                // up = cross(right, normal)
                ux = ry * nz - rz * ny
                uy = rz * nx - rx * nz
                uz = rx * ny - ry * nx
            }
        }

        // 局部 +v 为向下轴：down = -up
        var dxAxis = -ux
        var dyAxis = -uy
        var dzAxis = -uz

        if (abs(rollDeg) > 1e-6) {
            val rollRad = rollDeg * DEG_TO_RAD
            val cr = cos(rollRad)
            val sr = sin(rollRad)
            val nRx = rx * cr + dxAxis * sr
            val nRy = ry * cr + dyAxis * sr
            val nRz = rz * cr + dzAxis * sr

            val nDx = -rx * sr + dxAxis * cr
            val nDy = -ry * sr + dyAxis * cr
            val nDz = -rz * sr + dzAxis * cr

            rx = nRx; ry = nRy; rz = nRz
            dxAxis = nDx; dyAxis = nDy; dzAxis = nDz
        }

        return PlaneBasis(rx, ry, rz, dxAxis, dyAxis, dzAxis, nx, ny, nz)
    }

    /**
     * 对世界 2D 平面上的有界像素矩形 `[minLocalX..maxLocalX] × [minLocalY..maxLocalY]` 执行射线求交。
     */
    fun intersectRay(
        rayOriginX: Double, rayOriginY: Double, rayOriginZ: Double,
        rayDirX: Double, rayDirY: Double, rayDirZ: Double,
        planeX: Double, planeY: Double, planeZ: Double,
        basis: PlaneBasis,
        minLocalX: Double, maxLocalX: Double,
        minLocalY: Double, maxLocalY: Double,
        blocksPerPixel: Double = DEFAULT_BLOCKS_PER_PIXEL,
        maxDistance: Double = 64.0,
        doubleSided: Boolean = true
    ): RayHitResult? {
        if (blocksPerPixel <= 0.0 || maxLocalX <= minLocalX || maxLocalY <= minLocalY) return null
        val dirLen = sqrt(rayDirX * rayDirX + rayDirY * rayDirY + rayDirZ * rayDirZ)
        if (dirLen <= 1e-9) return null
        val dx = rayDirX / dirLen
        val dy = rayDirY / dirLen
        val dz = rayDirZ / dirLen

        val denom = dx * basis.normalX + dy * basis.normalY + dz * basis.normalZ
        if (abs(denom) <= 1e-6) return null

        val frontFace = denom < 0.0
        if (!doubleSided && !frontFace) return null

        val diffX = planeX - rayOriginX
        val diffY = planeY - rayOriginY
        val diffZ = planeZ - rayOriginZ
        val t = (diffX * basis.normalX + diffY * basis.normalY + diffZ * basis.normalZ) / denom
        if (!t.isFinite() || t < 0.0 || t > maxDistance) return null

        val hitX = rayOriginX + dx * t
        val hitY = rayOriginY + dy * t
        val hitZ = rayOriginZ + dz * t

        val relX = hitX - planeX
        val relY = hitY - planeY
        val relZ = hitZ - planeZ

        val localX = (relX * basis.rightX + relY * basis.rightY + relZ * basis.rightZ) / blocksPerPixel
        val localY = (relX * basis.downX + relY * basis.downY + relZ * basis.downZ) / blocksPerPixel

        if (localX < minLocalX || localX > maxLocalX || localY < minLocalY || localY > maxLocalY) {
            return null
        }

        val u = (localX - minLocalX) / (maxLocalX - minLocalX)
        val v = (localY - minLocalY) / (maxLocalY - minLocalY)

        return RayHitResult(
            distance = t,
            worldX = hitX,
            worldY = hitY,
            worldZ = hitZ,
            localX = localX,
            localY = localY,
            normalizedU = u.coerceIn(0.0, 1.0),
            normalizedV = v.coerceIn(0.0, 1.0),
            frontFace = frontFace
        )
    }
}
