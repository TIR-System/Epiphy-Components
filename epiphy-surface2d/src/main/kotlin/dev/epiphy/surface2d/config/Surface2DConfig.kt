// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.config

import net.minecraftforge.common.ForgeConfigSpec
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `epiphy-surface2d` 独立模块客户端配置定义（生成于 `<gameDir>/config/epiphy_surface2d-client.toml`）。
 *
 * 已知边界：
 * - 本类位于双端可加载包 `dev.epiphy.surface2d.config`，不引入任何 `net.minecraft.client.*` 类型以保证专用服务端安全加载；
 * - 热路径直接读取 `@Volatile` 镜像字段，修改配置后通过 [syncFromSpec] 或 [saveAndSync] 更新镜像并触发回调。
 */
object Surface2DConfig {

    enum class TextOutlineQuality(val levelCode: Int, val translationKey: String) {
        /** 完整采样：glow 4 向柔光，stroke 8 向外环 + 大半径 4 向内环桥接 */
        HIGH(3, "epiphy.config.enum.outline.high"),
        /** 均衡采样：glow 4 向柔光，stroke 标准 8 向外环 */
        BALANCED(2, "epiphy.config.enum.outline.balanced"),
        /** 性能优先：glow 与 stroke 均收敛为轻量 4 向采样 */
        PERFORMANCE(1, "epiphy.config.enum.outline.performance"),
        /** 关闭文字描边与外发光采样，仅保留正文与基础阴影 */
        OFF(0, "epiphy.config.enum.outline.off");

        fun next(): TextOutlineQuality {
            val all = entries
            return all[(ordinal + 1) % all.size]
        }
    }

    class ClientValues internal constructor(builder: ForgeConfigSpec.Builder) {
        val enableSurface2D: ForgeConfigSpec.BooleanValue
        val enableNativeTextBatcher: ForgeConfigSpec.BooleanValue
        val textOutlineQuality: ForgeConfigSpec.EnumValue<TextOutlineQuality>
        val enableFboCache: ForgeConfigSpec.BooleanValue
        val enableGuiTextureRemap: ForgeConfigSpec.BooleanValue
        val surface2DFrameBudgetMs: ForgeConfigSpec.DoubleValue

        init {
            builder.comment("Epiphy Surface2D Declarative Compositor & Rich-Text Batching | 2D 平面合成与富文本渲染")
                .push("surface2d")

            enableSurface2D = builder
                .comment("Master switch for 2D overlays, HUD panels, GUI/slot layers, and world planes | 启用 2D 平面、弹幕、HUD 与槽位叠加渲染总开关")
                .translation("epiphy.config.client.enableSurface2D")
                .define("enableSurface2D", true)

            enableNativeTextBatcher = builder
                .comment("Enable native glyph quad capture & atlas-bucketed per-character batching | 启用原生字形捕获与图集分桶逐字合批加速")
                .translation("epiphy.config.client.enableNativeTextBatcher")
                .define("enableNativeTextBatcher", true)

            textOutlineQuality = builder
                .comment("Sampling quality tier for rich-text stroke & glow outlines | 富文本描边与外发光采样精度档位")
                .translation("epiphy.config.client.textOutlineQuality")
                .defineEnum("textOutlineQuality", TextOutlineQuality.HIGH)

            enableFboCache = builder
                .comment("Enable off-screen FBO caching pool for static declarative node subtrees | 启用静态声明式节点树离屏 FBO 缓存池")
                .translation("epiphy.config.client.enableFboCache")
                .define("enableFboCache", true)

            enableGuiTextureRemap = builder
                .comment("Allow session-scoped GUI texture remapping without mutating global TextureManager | 允许界面级 GUI 纹理重映射")
                .translation("epiphy.config.client.enableGuiTextureRemap")
                .define("enableGuiTextureRemap", true)

            surface2DFrameBudgetMs = builder
                .comment("Per-frame CPU time budget (ms) before throttling low-priority overlays | 低优先级普通弹幕单帧耗时熔断预算 (毫秒)")
                .translation("epiphy.config.client.surface2DFrameBudgetMs")
                .defineInRange("surface2DFrameBudgetMs", 4.0, 0.5, 16.0)

            builder.pop()
        }
    }

    val CLIENT: ClientValues
    val CLIENT_SPEC: ForgeConfigSpec

    init {
        val pair = ForgeConfigSpec.Builder().configure(::ClientValues)
        CLIENT = pair.left
        CLIENT_SPEC = pair.right
    }

    @Volatile @JvmField var surface2DEnabled: Boolean = true
    @Volatile @JvmField var nativeTextBatcherEnabled: Boolean = true
    @Volatile @JvmField var outlineQualityLevel: Int = TextOutlineQuality.HIGH.levelCode
    @Volatile @JvmField var fboCacheEnabled: Boolean = true
    @Volatile @JvmField var guiTextureRemapEnabled: Boolean = true
    @Volatile @JvmField var surface2DFrameBudgetMs: Double = 4.0

    private val syncListeners = CopyOnWriteArrayList<Runnable>()

    fun addSyncListener(listener: Runnable) {
        syncListeners.add(listener)
    }

    fun syncFromSpec() {
        runCatching {
            if (CLIENT_SPEC.isLoaded) {
                surface2DEnabled = CLIENT.enableSurface2D.get()
                nativeTextBatcherEnabled = CLIENT.enableNativeTextBatcher.get()
                outlineQualityLevel = CLIENT.textOutlineQuality.get().levelCode
                fboCacheEnabled = CLIENT.enableFboCache.get()
                guiTextureRemapEnabled = CLIENT.enableGuiTextureRemap.get()
                surface2DFrameBudgetMs = CLIENT.surface2DFrameBudgetMs.get().coerceIn(0.5, 16.0)
            }
        }
        for (listener in syncListeners) {
            runCatching { listener.run() }
        }
    }

    fun saveAndSync() {
        runCatching {
            if (CLIENT_SPEC.isLoaded) CLIENT_SPEC.save()
        }
        syncFromSpec()
    }

    fun snapshotMap(): Map<String, Any> = linkedMapOf(
        "surface2DEnabled" to surface2DEnabled,
        "nativeTextBatcherEnabled" to nativeTextBatcherEnabled,
        "outlineQualityLevel" to outlineQualityLevel,
        "fboCacheEnabled" to fboCacheEnabled,
        "guiTextureRemapEnabled" to guiTextureRemapEnabled,
        "surface2DFrameBudgetMs" to surface2DFrameBudgetMs
    )
}
