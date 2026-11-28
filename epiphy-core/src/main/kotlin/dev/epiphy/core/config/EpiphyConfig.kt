// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.config

import net.minecraftforge.common.ForgeConfigSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Epiphy Core 双端通用与客户端底座配置定义（基于 `ForgeConfigSpec`，生成于 `<gameDir>/config/`，独立于世界存档目录）。
 *
 * 模块边界说明：
 * - `epiphy-core` 仅管理通用日志/兼容告警、客户端遥测采样开关以及当前仍在底座内的音频控制项；
 * - 同级独立模块（如 `epiphy-surface2d`、`epiphy-fx3d`）各自维护独立的 `ForgeConfigSpec` 配置文件，
 *   并通过 [registerSnapshotSupplier] 将运行期配置键值汇入统一诊断快照，避免核心底座反向绑定子模块配置字段。
 *
 * 已知边界：
 * - 本类位于双端共享包 `dev.epiphy.core.config`，不得引入 `net.minecraft.client.*` 或 `com.mojang.blaze3d.*` 等客户端专属类型，以保证专用服务端（Dedicated Server）正常加载；
 * - 热路径直接读取 `@Volatile` 镜像字段以减少每帧穿过 `ConfigValue.get()` 的读取开销，修改配置值后需调用 [syncFromSpecs] 或 [saveAndSync] 刷新镜像并通知监听器。
 */
object EpiphyConfig {

    class CommonValues internal constructor(builder: ForgeConfigSpec.Builder) {
        val enableAsyncFileLogging: ForgeConfigSpec.BooleanValue
        val logDeprecationWarnings: ForgeConfigSpec.BooleanValue

        init {
            builder.comment("Epiphy Core Common Infrastructure Settings | 通用底座与日志设置")
                .push("infrastructure")

            enableAsyncFileLogging = builder
                .comment("Enable asynchronous file logging under <gameDir>/epiphy-data/ | 启用 epiphy-data/ 异步运行日志落盘")
                .translation("epiphy.config.common.enableAsyncFileLogging")
                .define("enableAsyncFileLogging", true)

            logDeprecationWarnings = builder
                .comment("Log one-time migration hints when legacy protocol aliases are encountered | 记录旧版协议别名一次性迁移提示")
                .translation("epiphy.config.common.logDeprecationWarnings")
                .define("logDeprecationWarnings", false)

            builder.pop()
        }
    }

    class ClientValues internal constructor(builder: ForgeConfigSpec.Builder) {
        val enableSpatialAudio: ForgeConfigSpec.BooleanValue
        val enableVanillaMusicDucking: ForgeConfigSpec.BooleanValue
        val debugPerfSampling: ForgeConfigSpec.BooleanValue

        init {
            builder.comment("Spatial Audio & Diagnostics | 空间音频与性能诊断")
                .push("audio_and_debug")

            enableSpatialAudio = builder
                .comment("Enable client spatial audio controller | 启用客户端三维空间音频控制")
                .translation("epiphy.config.client.enableSpatialAudio")
                .define("enableSpatialAudio", true)

            enableVanillaMusicDucking = builder
                .comment("Gently duck vanilla background music while active Epiphy music streams play | 播放受管音乐声源时自动温和避让原版背景音乐")
                .translation("epiphy.config.client.enableVanillaMusicDucking")
                .define("enableVanillaMusicDucking", true)

            debugPerfSampling = builder
                .comment("Collect microsecond-level native render performance telemetry | 启用客户端微秒级渲染耗时遥测采样")
                .translation("epiphy.config.client.debugPerfSampling")
                .define("debugPerfSampling", false)

            builder.pop()
        }
    }

    val COMMON: CommonValues
    val COMMON_SPEC: ForgeConfigSpec

    val CLIENT: ClientValues
    val CLIENT_SPEC: ForgeConfigSpec

    init {
        val commonPair = ForgeConfigSpec.Builder().configure(::CommonValues)
        COMMON = commonPair.left
        COMMON_SPEC = commonPair.right

        val clientPair = ForgeConfigSpec.Builder().configure(::ClientValues)
        CLIENT = clientPair.left
        CLIENT_SPEC = clientPair.right
    }

    @Volatile @JvmField var asyncFileLogging: Boolean = true
    @Volatile @JvmField var deprecationWarnings: Boolean = false
    @Volatile @JvmField var spatialAudioEnabled: Boolean = true
    @Volatile @JvmField var vanillaMusicDuckingEnabled: Boolean = true
    @Volatile @JvmField var debugPerfSamplingEnabled: Boolean = false

    @Volatile @JvmField var revision: Long = 1L

    private val syncListeners = CopyOnWriteArrayList<Runnable>()
    private val moduleSnapshotSuppliers = ConcurrentHashMap<String, () -> Map<String, Any>>()

    fun addSyncListener(listener: Runnable) {
        syncListeners.add(listener)
    }

    fun registerSnapshotSupplier(moduleId: String, supplier: () -> Map<String, Any>) {
        moduleSnapshotSuppliers[moduleId.trim().lowercase()] = supplier
    }

    fun syncFromSpecs() {
        runCatching {
            if (COMMON_SPEC.isLoaded) {
                asyncFileLogging = COMMON.enableAsyncFileLogging.get()
                deprecationWarnings = COMMON.logDeprecationWarnings.get()
            }
        }
        runCatching {
            if (CLIENT_SPEC.isLoaded) {
                spatialAudioEnabled = CLIENT.enableSpatialAudio.get()
                vanillaMusicDuckingEnabled = CLIENT.enableVanillaMusicDucking.get()
                debugPerfSamplingEnabled = CLIENT.debugPerfSampling.get()
            }
        }
        notifySyncListeners()
    }

    fun notifySyncListeners() {
        revision++
        for (listener in syncListeners) {
            runCatching { listener.run() }
        }
    }

    fun saveClientAndSync() {
        runCatching {
            if (CLIENT_SPEC.isLoaded) CLIENT_SPEC.save()
        }
        runCatching {
            if (COMMON_SPEC.isLoaded) COMMON_SPEC.save()
        }
        syncFromSpecs()
    }

    fun snapshotMap(): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        out["revision"] = revision
        out["asyncFileLogging"] = asyncFileLogging
        out["deprecationWarnings"] = deprecationWarnings
        out["spatialAudioEnabled"] = spatialAudioEnabled
        out["vanillaMusicDuckingEnabled"] = vanillaMusicDuckingEnabled
        out["debugPerfSamplingEnabled"] = debugPerfSamplingEnabled
        for ((_, supplier) in moduleSnapshotSuppliers.entries.sortedBy { it.key }) {
            runCatching { out.putAll(supplier.invoke()) }
        }
        return out
    }
}
