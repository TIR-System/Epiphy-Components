// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.network.EpiphyNetwork
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus

/**
 * `epiphy-audio` 客户端安全跳板（方法签名不含任何 `@OnlyIn(Dist.CLIENT)` 类型，供 `runForDist` 安全调用）。
 *
 * 已知边界：
 * - 仅在物理客户端加载初始化，专用服务端不会触发本类或其引用的 `Minecraft` / `SoundEngine` 类验证。
 */
object EpiphyAudioClientBootstrap {

    fun init(forgeBus: IEventBus) {
        EpiphyBridgeRegistry.registerAccelerator(AcceleratorDomain.AUDIO_CLIENT_ACCESS, NativeAudioClientAccess.INSTANCE)
        EpiphyNetwork.registerS2CHandler(AudioConstants.SUBCHANNEL_S2C_FRAME) { _, payload ->
            AudioClientPlayerEngine.INSTANCE.onNetworkFrame(payload)
        }
        EpiphyConfig.addSyncListener {
            if (!EpiphyConfig.spatialAudioEnabled || !EpiphyConfig.vanillaMusicDuckingEnabled) {
                NativeAudioClientAccess.INSTANCE.setVanillaMusicDucked(false)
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
