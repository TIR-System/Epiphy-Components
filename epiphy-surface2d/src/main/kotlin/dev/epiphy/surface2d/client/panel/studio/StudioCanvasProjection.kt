// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.api.panel.StudioTransform2D
import kotlin.math.abs

/**
 * Studio 2D 拖拽画布与 Track C GUI 接管预览共用的纯 JVM 坐标投影、9 点锚点吸附与安全区计算核。
 *
 * 工作机制与已知边界：
 * - 将归一化画布空间 `[0.0, 1.0] × [0.0, 1.0]` 无损映射到目标像素视口 `(canvasX, canvasY, canvasW, canvasH)`，保证正逆变换往返误差低于 `1e-4`；
 * - 提供标准 9 点锚点（`top_left`、`top`、`top_right`、`left`、`center`、`right`、`bottom_left`、`bottom`、`bottom_right`）磁吸判定与原版 HUD 避让安全区计算；
 * - 已知边界：纯坐标变换不依赖窗口真实字体行高测量，元素包围盒边界裁剪由外层渲染器负责。
 */
object StudioCanvasProjection {

    data class PixelPoint(val px: Double, val py: Double)

    data class SafeZoneRect(val x: Int, val y: Int, val w: Int, val h: Int)

    data class AnchorTarget(
        val id: String,
        val normX: Double,
        val normY: Double
    )

    val NINE_ANCHORS: List<AnchorTarget> = listOf(
        AnchorTarget("top_left", 0.14, 0.16),
        AnchorTarget("top", 0.50, 0.16),
        AnchorTarget("top_right", 0.86, 0.16),
        AnchorTarget("left", 0.14, 0.50),
        AnchorTarget("center", 0.50, 0.50),
        AnchorTarget("right", 0.86, 0.50),
        AnchorTarget("bottom_left", 0.14, 0.82),
        AnchorTarget("bottom", 0.50, 0.82),
        AnchorTarget("bottom_right", 0.86, 0.82)
    )

    fun toCanvasPixel(
        normX: Double,
        normY: Double,
        canvasX: Double,
        canvasY: Double,
        canvasW: Double,
        canvasH: Double
    ): PixelPoint {
        val cx = canvasX + normX.coerceIn(0.0, 1.0) * canvasW.coerceAtLeast(1.0)
        val cy = canvasY + normY.coerceIn(0.0, 1.0) * canvasH.coerceAtLeast(1.0)
        return PixelPoint(cx, cy)
    }

    fun toNormalizedCoord(
        pixelX: Double,
        pixelY: Double,
        canvasX: Double,
        canvasY: Double,
        canvasW: Double,
        canvasH: Double
    ): StudioTransform2D {
        val nx = ((pixelX - canvasX) / canvasW.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
        val ny = ((pixelY - canvasY) / canvasH.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
        return StudioTransform2D(x = nx, y = ny)
    }

    /**
     * 对给定归一化坐标执行 9 点锚点吸附，返回 `(snappedX, snappedY, matchedAnchorId)`。
     */
    fun snapToAnchor(
        normX: Double,
        normY: Double,
        threshold: Double = 0.035
    ): Triple<Double, Double, String> {
        val cx = normX.coerceIn(0.0, 1.0)
        val cy = normY.coerceIn(0.0, 1.0)
        var bestAnchor: AnchorTarget? = null
        var bestDist = threshold
        for (a in NINE_ANCHORS) {
            val dist = maxOf(abs(cx - a.normX), abs(cy - a.normY))
            if (dist <= bestDist) {
                bestDist = dist
                bestAnchor = a
            }
        }
        return if (bestAnchor != null) {
            Triple(bestAnchor.normX, bestAnchor.normY, bestAnchor.id)
        } else {
            Triple(cx, cy, inferClosestAnchorId(cx, cy))
        }
    }

    fun inferClosestAnchorId(normX: Double, normY: Double): String {
        val col = when {
            normX < 0.34 -> "left"
            normX > 0.66 -> "right"
            else -> "center"
        }
        val row = when {
            normY < 0.34 -> "top"
            normY > 0.66 -> "bottom"
            else -> "middle"
        }
        return when {
            row == "middle" && col == "center" -> "center"
            row == "middle" -> col
            col == "center" -> row
            else -> "${row}_${col}"
        }
    }

    /**
     * 估算在目标画布矩形内部避开原版底部快捷栏与状态栏的安全区范围。
     */
    fun computeVanillaHudSafeZone(canvasX: Int, canvasY: Int, canvasW: Int, canvasH: Int): SafeZoneRect {
        val padX = (canvasW * 0.07).toInt().coerceAtLeast(4)
        val topPad = (canvasH * 0.09).toInt().coerceAtLeast(4)
        val bottomHotbarReserve = (canvasH * 0.22).toInt().coerceAtLeast(10)
        val safeW = (canvasW - padX * 2).coerceAtLeast(16)
        val safeH = (canvasH - topPad - bottomHotbarReserve).coerceAtLeast(16)
        return SafeZoneRect(canvasX + padX, canvasY + topPad, safeW, safeH)
    }
}
