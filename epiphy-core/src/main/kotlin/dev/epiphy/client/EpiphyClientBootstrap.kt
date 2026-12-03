// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client

import com.mojang.logging.LogUtils
import dev.epiphy.api.bus.CoreShaderReadView
import dev.epiphy.client.config.EpiphyConfigScreen
import dev.epiphy.client.config.EpiphyConfigSectionBuilder
import dev.epiphy.client.config.EpiphyConfigSectionContributor
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.shader.EpiphyCoreShaders
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.kernel.CoreKernelBridge
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent

/**
 * `epiphy-core` 客户端底座隔离启动入口。
 *
 * 模块边界说明：
 * - `init(IEventBus, IEventBus)` 方法签名仅使用双端共享的 `IEventBus` 接口，避免专用服务端在类验证阶段触碰客户端类；
 * - 本类仅初始化核心配置界面容器、通用着色器注册服务、五元组性能报告聚合器与当前仍在底座内的客户端音频访问器，
 *   不直接引用 `epiphy-surface2d` 或 `epiphy-fx3d` 中的具体渲染类。
 */
object EpiphyClientBootstrap {
    private val LOGGER = LogUtils.getLogger()

    private object CoreConfigContributor : EpiphyConfigSectionContributor {
        override val sectionId: String = "core_debug"
        override val sortOrder: Int = 300
        override val categoryTitleKey: String = "epiphy.config.category.audio_debug"

        private var draftDebugPerf: Boolean = false
        private var draftAsyncLog: Boolean = true
        private var draftDeprecationWarn: Boolean = false

        override fun loadDrafts() {
            draftDebugPerf = EpiphyConfig.debugPerfSamplingEnabled
            draftAsyncLog = EpiphyConfig.asyncFileLogging
            draftDeprecationWarn = EpiphyConfig.deprecationWarnings
        }

        override fun resetDraftsToDefault() {
            draftDebugPerf = false
            draftAsyncLog = true
            draftDeprecationWarn = false
        }

        override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
            builder.addBoolean("epiphy.config.client.debugPerfSampling", { draftDebugPerf }) { draftDebugPerf = it }
            builder.addActionButton(
                translationKey = "epiphy.config.client.exportPerfReport",
                buttonLabel = BusMessages.ui("epiphy.config.button.exportReport").withStyle(ChatFormatting.GOLD)
            ) { btn ->
                val ok = runCatching { EpiphyRenderPerfReporter.exportMarkdownReport() }.isSuccess
                btn.message = BusMessages.ui(
                    if (ok) "epiphy.config.button.exportedOk" else "epiphy.config.button.exportFailed"
                ).withStyle(if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
            }
            builder.addBoolean("epiphy.config.common.enableAsyncFileLogging", { draftAsyncLog }) { draftAsyncLog = it }
            builder.addBoolean("epiphy.config.common.logDeprecationWarnings", { draftDeprecationWarn }) { draftDeprecationWarn = it }
        }

        override fun commitAndSave() {
            runCatching {
                if (EpiphyConfig.CLIENT_SPEC.isLoaded) {
                    EpiphyConfig.CLIENT.debugPerfSampling.set(draftDebugPerf)
                }
                if (EpiphyConfig.COMMON_SPEC.isLoaded) {
                    EpiphyConfig.COMMON.enableAsyncFileLogging.set(draftAsyncLog)
                    EpiphyConfig.COMMON.logDeprecationWarnings.set(draftDeprecationWarn)
                }
            }
            EpiphyConfig.debugPerfSamplingEnabled = draftDebugPerf
            EpiphyConfig.asyncFileLogging = draftAsyncLog
            EpiphyConfig.deprecationWarnings = draftDeprecationWarn
            EpiphyConfig.saveClientAndSync()
        }
    }

    fun init(modBus: IEventBus, forgeBus: IEventBus) {
        modBus.addListener(::onClientSetup)
        modBus.addListener(EpiphyCoreShaders::onRegisterShaders)
        forgeBus.addListener(::onClientLoggingOut)
        forgeBus.addListener(::onRenderTick)

        EpiphyConfigSectionRegistry.register(CoreConfigContributor)

        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent -> EpiphyConfigScreen(parent) }
        }

        EpiphyConfig.addSyncListener {
            applyCoreClientConfigNow()
        }
        applyCoreClientConfigNow()
        EpiphyRenderPerfReporter.registerToDebugHub()

        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SHADER_REGISTRY, EpiphyCoreShaders.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.DEBUG_RENDER_PERF, EpiphyRenderPerfReporter)

        dev.epiphy.core.network.EpiphyNetwork.registerS2CHandler("core/renderperf_cmd") { _, payload ->
            val op = String(payload, Charsets.UTF_8).trim().lowercase()
            when (op) {
                "on" -> {
                    EpiphyConfig.debugPerfSamplingEnabled = true
                    if (EpiphyConfig.CLIENT_SPEC.isLoaded) EpiphyConfig.CLIENT.debugPerfSampling.set(true)
                }
                "off" -> {
                    EpiphyConfig.debugPerfSamplingEnabled = false
                    if (EpiphyConfig.CLIENT_SPEC.isLoaded) EpiphyConfig.CLIENT.debugPerfSampling.set(false)
                }
                "reset" -> {
                    for (p in EpiphyRenderPerfReporter.snapshotProvidersSorted()) {
                        runCatching { p.resetBaseline() }
                    }
                }
                "dump" -> {
                    val path = runCatching { EpiphyRenderPerfReporter.exportMarkdownReport() }.getOrNull()
                    val mc = net.minecraft.client.Minecraft.getInstance()
                    if (path != null) {
                        mc.player?.sendSystemMessage(Component.literal("§a[Epiphy RenderPerf] Exported -> $path"))
                    }
                }
            }
        }

        CoreKernelBridge.registerClientShaderReadView(object : CoreShaderReadView {
            override fun hasShader(shaderId: String): Boolean = EpiphyCoreShaders.getShaderByString(shaderId) != null
            override fun resolveShaderHandle(shaderId: String): Any? = EpiphyCoreShaders.getShaderByString(shaderId)
            override fun registeredShaderIds(): Set<String> = EpiphyCoreShaders.listRegisteredShaderIds().toSet()
        })
    }

    private fun applyCoreClientConfigNow() {
        // 音频静音与原版音乐避让配置由独立子模块 epiphy-audio 监听 EpiphyConfig 同步事件自行响应
    }

    private fun onClientSetup(event: FMLClientSetupEvent) {
        event.enqueueWork {
            EpiphyConfig.syncFromSpecs()
            LOGGER.info("[EpiphyCoreClient] Core client infrastructure initialized (shaderRegistry, configHub, perfTelemetry).")
        }
    }

    private fun onRenderTick(event: TickEvent.RenderTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            EpiphyRenderPerfReporter.onRenderFrameEnd()
        }
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        // 客户端音频会话清理由 epiphy-audio 自行监听处理
    }
}
