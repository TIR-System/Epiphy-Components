// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.config.EpiphyAudioConfig
import dev.epiphy.client.config.EpiphyConfigScreen
import dev.epiphy.client.config.EpiphyConfigSectionBuilder
import dev.epiphy.client.config.EpiphyConfigSectionContributor
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.network.EpiphyNetwork
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext

/**
 * `epiphy-audio` 客户端安全跳板（方法签名不含任何 `@OnlyIn(Dist.CLIENT)` 类型，供 `runForDist` 安全调用）。
 *
 * 已知边界：
 * - 仅在物理客户端加载初始化，专用服务端不会触发本类或其引用的 `Minecraft` / `SoundEngine` 类验证。
 */
object EpiphyAudioClientBootstrap {

    private object AudioConfigContributor : EpiphyConfigSectionContributor {
        override val sectionId: String = "epiphy_audio"
        override val sortOrder: Int = 250
        override val categoryTitleKey: String = "epiphy_audio.config.category"

        private var draftSpatialAudio: Boolean = true
        private var draftMusicDucking: Boolean = true

        override fun loadDrafts() {
            draftSpatialAudio = EpiphyAudioConfig.spatialAudioEnabled
            draftMusicDucking = EpiphyAudioConfig.vanillaMusicDuckingEnabled
        }

        override fun resetDraftsToDefault() {
            draftSpatialAudio = true
            draftMusicDucking = true
        }

        override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
            builder.addBoolean("epiphy_audio.config.enableSpatialAudio", { draftSpatialAudio }) { draftSpatialAudio = it }
            builder.addBoolean("epiphy_audio.config.enableVanillaMusicDucking", { draftMusicDucking }) { draftMusicDucking = it }
        }

        override fun commitAndSave() {
            runCatching {
                if (EpiphyAudioConfig.CLIENT_SPEC.isLoaded) {
                    EpiphyAudioConfig.CLIENT.enableSpatialAudio.set(draftSpatialAudio)
                    EpiphyAudioConfig.CLIENT.enableVanillaMusicDucking.set(draftMusicDucking)
                }
            }
            EpiphyAudioConfig.spatialAudioEnabled = draftSpatialAudio
            EpiphyAudioConfig.vanillaMusicDuckingEnabled = draftMusicDucking
            EpiphyAudioConfig.saveAndSync()
        }
    }

    fun init(forgeBus: IEventBus) {
        EpiphyConfigSectionRegistry.register(AudioConfigContributor)
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy_audio", "epiphy_audio.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("audio", "epiphy_audio.panel.health.group.audio")
        ControlPanelRegistry.registerHealthCheckLabelKey("audio", "audio_handle_headroom", "epiphy_audio.panel.health.check.audioHandleHeadroom")
        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyConfigScreen(parent, focusSectionId = "epiphy_audio")
            }
        }
        EpiphyBridgeRegistry.registerAccelerator(AcceleratorDomain.AUDIO_CLIENT_ACCESS, NativeAudioClientAccess.INSTANCE)
        EpiphyNetwork.registerS2CHandler(AudioConstants.SUBCHANNEL_S2C_FRAME) { _, payload ->
            AudioClientPlayerEngine.INSTANCE.onNetworkFrame(payload)
        }
        EpiphyAudioConfig.addSyncListener {
            if (!EpiphyAudioConfig.spatialAudioEnabled || !EpiphyAudioConfig.vanillaMusicDuckingEnabled) {
                net.minecraft.client.Minecraft.getInstance().execute {
                    NativeAudioClientAccess.INSTANCE.setVanillaMusicDucked(false)
                }
            }
        }
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onClientLoggingOut)
    }

    private fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            AudioClientPlayerEngine.INSTANCE.onClientTick()
        }
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        AudioClientPlayerEngine.INSTANCE.resetSession()
    }
}
