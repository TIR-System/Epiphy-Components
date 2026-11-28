// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.config

import net.minecraftforge.common.ForgeConfigSpec
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `epiphy-fx3d` 独立模块客户端配置定义（生成于 `<gameDir>/config/epiphy_fx3d-client.toml`）。
 *
 * 已知边界：
 * - 本类位于双端可加载包 `dev.epiphy.fx3d.config`，不引入任何 `net.minecraft.client.*` 类型以保证专用服务端安全加载；
 * - 热路径直接读取 `@Volatile` 镜像字段，修改配置后通过 [syncFromSpec] 或 [saveAndSync] 更新镜像并触发回调。
 */
object Fx3DConfig {

    class ClientValues internal constructor(builder: ForgeConfigSpec.Builder) {
        val enableItem3D: ForgeConfigSpec.BooleanValue
        val enableItem3DOverlays: ForgeConfigSpec.BooleanValue
        val enableItem3DGeometry: ForgeConfigSpec.BooleanValue
        val item3DGuiScale: ForgeConfigSpec.DoubleValue
        val enableWorld3D: ForgeConfigSpec.BooleanValue

        init {
            builder.comment("Epiphy 3DFX Item & Spatial FX Pipeline | 3D 物品与空间特效管线")
                .push("fx3d")

            enableItem3D = builder
                .comment("Master switch for native 3D item rendering layers | 启用原生物品三维渲染总开关")
                .translation("epiphy.config.client.enableItem3D")
                .define("enableItem3D", true)

            enableItem3DOverlays = builder
                .comment("Enable custom shader surface overlays on bound 3D items | 启用物品表面着色器覆层")
                .translation("epiphy.config.client.enableItem3DOverlays")
                .define("enableItem3DOverlays", true)

            enableItem3DGeometry = builder
                .comment("Enable 3D procedural geometry layers (ribbons, helices, sprite clusters) on bound items | 启用物品三维环绕几何图层")
                .translation("epiphy.config.client.enableItem3DGeometry")
                .define("enableItem3DGeometry", true)

            item3DGuiScale = builder
                .comment("Global scale multiplier for 3D item geometry layers inside GUI slots | 背包/快捷栏槽位内物品 3D 几何层全局缩放倍率")
                .translation("epiphy.config.client.item3DGuiScale")
                .defineInRange("item3DGuiScale", 1.0, 0.25, 2.0)

            enableWorld3D = builder
                .comment("Enable world-space 3D spatial FX rendering | 启用世界空间三维特效渲染")
                .translation("epiphy.config.client.enableWorld3D")
                .define("enableWorld3D", true)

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

    @Volatile @JvmField var item3DEnabled: Boolean = true
    @Volatile @JvmField var item3DOverlaysEnabled: Boolean = true
    @Volatile @JvmField var item3DGeometryEnabled: Boolean = true
    @Volatile @JvmField var item3DGuiScale: Float = 1.0f
    @Volatile @JvmField var world3DEnabled: Boolean = true

    private val syncListeners = CopyOnWriteArrayList<Runnable>()

    fun addSyncListener(listener: Runnable) {
        syncListeners.add(listener)
    }

    fun syncFromSpec() {
        runCatching {
            if (CLIENT_SPEC.isLoaded) {
                item3DEnabled = CLIENT.enableItem3D.get()
                item3DOverlaysEnabled = CLIENT.enableItem3DOverlays.get()
                item3DGeometryEnabled = CLIENT.enableItem3DGeometry.get()
                item3DGuiScale = CLIENT.item3DGuiScale.get().toFloat().coerceIn(0.25f, 2.0f)
                world3DEnabled = CLIENT.enableWorld3D.get()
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
        "item3DEnabled" to item3DEnabled,
        "item3DOverlaysEnabled" to item3DOverlaysEnabled,
        "item3DGeometryEnabled" to item3DGeometryEnabled,
        "item3DGuiScale" to item3DGuiScale,
        "world3DEnabled" to world3DEnabled
    )
}
