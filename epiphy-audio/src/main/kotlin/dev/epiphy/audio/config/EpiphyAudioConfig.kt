// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.config

import net.minecraftforge.common.ForgeConfigSpec
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `epiphy-audio` 独立模块客户端配置定义（生成于 `<gameDir>/config/epiphy_audio-client.toml`）。
 *
 * 已知边界：
 * - 本类位于双端可加载包 `dev.epiphy.audio.config`，零客户端渲染类引用，确保 Dedicated Server 安全加载；
 * - 热路径直接读取 `@Volatile` 镜像字段，配置修改后通过 [syncFromSpec] 或 [saveAndSync] 刷新镜像并触发监听回调。
 */
object EpiphyAudioConfig {

    class ClientValues internal constructor(builder: ForgeConfigSpec.Builder) {
        val enableSpatialAudio: ForgeConfigSpec.BooleanValue
        val enableVanillaMusicDucking: ForgeConfigSpec.BooleanValue

        init {
            builder.comment("Epiphy Spatial Audio Client Settings")
                .push("audio")

            enableSpatialAudio = builder
                .comment("Enable client spatial audio controller")
                .translation("epiphy_audio.config.enableSpatialAudio")
                .define("enableSpatialAudio", true)

            enableVanillaMusicDucking = builder
                .comment("Gently duck vanilla background music while active Epiphy music streams play")
                .translation("epiphy_audio.config.enableVanillaMusicDucking")
                .define("enableVanillaMusicDucking", true)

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

    @Volatile @JvmField var spatialAudioEnabled: Boolean = true
    @Volatile @JvmField var vanillaMusicDuckingEnabled: Boolean = true

    private val syncListeners = CopyOnWriteArrayList<Runnable>()

    fun addSyncListener(listener: Runnable) {
        syncListeners.add(listener)
    }

    fun syncFromSpec() {
        runCatching {
            if (CLIENT_SPEC.isLoaded) {
                spatialAudioEnabled = CLIENT.enableSpatialAudio.get()
                vanillaMusicDuckingEnabled = CLIENT.enableVanillaMusicDucking.get()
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
        "spatialAudioEnabled" to spatialAudioEnabled,
        "vanillaMusicDuckingEnabled" to vanillaMusicDuckingEnabled
    )
}
