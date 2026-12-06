// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.fbo

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import dev.epiphy.surface2d.config.Surface2DConfig
import java.util.concurrent.atomic.AtomicLong

/**
 * 声明式 2D 节点子树离屏合成门面（封装 [FboCachePool]，提供按 `cacheKey + revision` 驱动的整树/子树烘焙与单 Quad 复用）。
 *
 * 工作机制：
 * - 当 `Surface2DConfig.fboCacheEnabled` 为 `true` 时，首次绘制或 `revision` 递增（例如收到 `action: 'patch'`）时在离屏 `TextureTarget` 中执行一次 `subtreeRenderer`，
 *   后续帧直接通过预乘 Alpha 混合贴回单个纹理矩形；
 * - 当用户在配置中关闭离屏 FBO 缓存时，自动直通在当前目标帧缓冲上执行 `subtreeRenderer`，调用方无需编写分支逻辑。
 *
 * 已知边界：
 * - 仅限客户端主渲染线程调用；包含逐帧连续时间动画（如高频视差滚动或逐字抖动）的子树不宜开启静态 FBO 缓存，否则每帧推进 `revision` 反而增加一次离屏切换开销。
 */
class SurfaceFboCompositor(val pool: FboCachePool) {

    val cacheHits = AtomicLong(0L)
    val cacheMissBakes = AtomicLong(0L)
    val directFallbacks = AtomicLong(0L)

    fun renderCachedOrDirect(
        cacheKey: String,
        logicalWidth: Int,
        logicalHeight: Int,
        revision: Long,
        poseStack: PoseStack,
        drawX: Float,
        drawY: Float,
        alpha: Float = 1.0f,
        backingWidth: Int = logicalWidth,
        backingHeight: Int = logicalHeight,
        beforeOffscreenBind: (() -> Unit)? = null,
        directRenderer: (() -> Unit)? = null,
        subtreeRenderer: () -> Unit
    ) {
        if (!Surface2DConfig.fboCacheEnabled || cacheKey.isBlank() || logicalWidth <= 0 || logicalHeight <= 0 || !RenderSystem.isOnRenderThread()) {
            directFallbacks.incrementAndGet()
            (directRenderer ?: subtreeRenderer)()
            return
        }

        beforeOffscreenBind?.invoke()
        var bakedThisFrame = false
        val surface = pool.acquireOrRender(
            cacheKey,
            backingWidth.coerceAtLeast(1),
            backingHeight.coerceAtLeast(1),
            revision
        ) {
            bakedThisFrame = true
            subtreeRenderer()
        }

        if (bakedThisFrame) {
            cacheMissBakes.incrementAndGet()
        } else {
            cacheHits.incrementAndGet()
        }

        pool.blitPremultiplied(
            surface,
            poseStack,
            drawX,
            drawY,
            logicalWidth.toFloat(),
            logicalHeight.toFloat(),
            alpha
        )
    }

    fun collectStats(): Map<String, Any> = linkedMapOf(
        "enabled" to Surface2DConfig.fboCacheEnabled,
        "activeEntries" to pool.activeCount,
        "cacheHits" to cacheHits.get(),
        "cacheMissBakes" to cacheMissBakes.get(),
        "directFallbacks" to directFallbacks.get()
    )
}
