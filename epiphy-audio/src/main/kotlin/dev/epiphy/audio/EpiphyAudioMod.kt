// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio

import com.mojang.logging.LogUtils
import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.audio.client.EpiphyAudioClientBootstrap
import dev.epiphy.audio.config.EpiphyAudioConfig
import dev.epiphy.audio.server.AudioCommands
import dev.epiphy.audio.server.AudioJsFacade
import dev.epiphy.audio.server.AudioServerScheduler
import dev.epiphy.audio.v7.AudioV7Executor
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.i18n.BusMessages
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.event.config.ModConfigEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS
import thedarkcolour.kotlinforforge.forge.MOD_BUS
import thedarkcolour.kotlinforforge.forge.runForDist

/**
 * `epiphy-audio` 独立空间音频与流式声场模组入口（`modId = epiphy_audio`）。
 *
 * 工作机制：
 * - 单向依赖 `epiphy-api`、`epiphy-object-model` 与 `epiphy-core`（共享 `EpiphyNetwork` 与 `NativeBlockTrackerService`），与 `surface2d` / `fx3d` / `bus` 保持零横向依赖；
 * - 注册自身双语语言包至 `BusTextCatalog`，向 `V7ProgramRuntime` 注册 `audio.field@1` 执行器，注册 `/epiphy audio` 指令与独立客户端配置，并导出 `EpiphyAudio` 原生门面。
 *
 * 已知边界：
 * - 双端加载入口通过无客户端参数签名的 [EpiphyAudioClientBootstrap.init] 隔离物理客户端类，Dedicated Server 加载本类零客户端字节码风险。
 */
@Mod(EpiphyAudioMod.ID)
object EpiphyAudioMod {
    const val ID: String = "epiphy_audio"
    const val VERSION: String = EpiphyAudioBuildConstants.MOD_VERSION

    private val LOGGER = LogUtils.getLogger()

    init {
        EpiphyRuntime.ensureInitialized()
        BusMessages.registerModuleBundle(ID, ID, EpiphyAudioMod::class.java.classLoader)

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, EpiphyAudioConfig.CLIENT_SPEC)
        EpiphyConfig.registerSnapshotSupplier(ID, EpiphyAudioConfig::snapshotMap)
        MOD_BUS.addListener(::onConfigLoading)
        MOD_BUS.addListener(::onConfigReloading)

        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = ID,
                displayName = "Epiphy Audio",
                version = VERSION,
                capabilities = setOf(V7Capability.AUDIO_FIELD.id, AcceleratorDomain.AUDIO_CLIENT_ACCESS.domainId),
                capabilityContracts = mapOf(
                    V7Capability.AUDIO_FIELD.id to setOf(1),
                    AcceleratorDomain.AUDIO_CLIENT_ACCESS.domainId to setOf(AcceleratorDomain.AUDIO_CLIENT_ACCESS.contractMajor)
                )
            )
        )

        EpiphyRuntime.v7Runtime.registerExecutor(V7Capability.AUDIO_FIELD, AudioV7Executor)
        EpiphyBridgeRegistry.registerGlobalComponent("EpiphyAudio", AudioJsFacade)
        AudioServerScheduler.registerEvents(FORGE_BUS)
        AudioCommands.registerEvents(FORGE_BUS)

        runForDist(
            clientTarget = {
                EpiphyAudioClientBootstrap.init(MOD_BUS, FORGE_BUS)
            },
            serverTarget = {}
        )

        LOGGER.info("[EpiphyAudio] Native spatial audio module v{} initialized.", VERSION)
    }

    private fun onConfigLoading(event: ModConfigEvent.Loading) {
        if (event.config.modId == ID) {
            EpiphyAudioConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }

    private fun onConfigReloading(event: ModConfigEvent.Reloading) {
        if (event.config.modId == ID) {
            EpiphyAudioConfig.syncFromSpec()
            EpiphyConfig.notifySyncListeners()
        }
    }
}
