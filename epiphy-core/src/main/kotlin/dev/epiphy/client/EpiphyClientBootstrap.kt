// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client

import com.mojang.logging.LogUtils
import dev.epiphy.api.bus.CoreShaderReadView
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelOnboardingStep
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.shader.EpiphyCoreShaders
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.kernel.CoreKernelBridge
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
 * 模块边界与已知边界：
 * - `init(IEventBus, IEventBus)` 方法签名仅使用双端共享的 `IEventBus` 接口，避免专用服务端在类验证阶段触碰客户端类；
 * - 本类以单一事实源向 [ControlPanelRegistry] 注册核心基础设施分区与分步引导流，并经 [EpiphyPanelHostBridge] 自动适配基础兜底界面，
 *   不直接引用 `epiphy-surface2d` 或 `epiphy-fx3d` 中的具体渲染类；
 * - 已知边界：本对象仅在物理客户端 `Dist.CLIENT` 下执行初始化，不承担服务端持久化或权限裁决职责。
 */
object EpiphyClientBootstrap {
    private val LOGGER = LogUtils.getLogger()
    private const val REMOTE_PERF_DUMP_COOLDOWN_MS = 5_000L

    @Volatile
    private var lastRemotePerfDumpMs: Long = 0L

    private object CorePanelContributor : PanelSectionContributor {
        override val sectionId: String = "core_debug"
        override val moduleId: String = "epiphy"
        override val indexBadge: String = "CORE-01"
        override val sortOrder: Int = 50
        override val titleKey: String = "epiphy.config.category.audio_debug"
        override val subtitleKey: String = "epiphy.panel.core.subtitle"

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

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.StatBadge(
                id = "core.loaded_modules",
                labelKey = "epiphy.panel.core.loadedModules",
                tooltipKey = "epiphy.panel.core.loadedModules.tooltip",
                tone = PanelMetricTone.ACCENT_CYAN,
                valueSupplier = { "${EpiphyModuleRegistry.snapshotAll().size}" }
            ),
            PanelControlItem.StatBadge(
                id = "core.registered_shaders",
                labelKey = "epiphy.panel.core.registeredShaders",
                tooltipKey = "epiphy.panel.core.registeredShaders.tooltip",
                tone = PanelMetricTone.HEALTHY_MINT,
                valueSupplier = { "${EpiphyCoreShaders.listRegisteredShaderIds().size}" }
            ),
            PanelControlItem.Toggle(
                id = "core.debug_perf_sampling",
                labelKey = "epiphy.config.client.debugPerfSampling",
                defaultValue = false,
                getter = { draftDebugPerf },
                setter = { draftDebugPerf = it }
            ),
            PanelControlItem.Toggle(
                id = "core.async_file_logging",
                labelKey = "epiphy.config.common.enableAsyncFileLogging",
                defaultValue = true,
                getter = { draftAsyncLog },
                setter = { draftAsyncLog = it }
            ),
            PanelControlItem.Toggle(
                id = "core.log_deprecation_warnings",
                labelKey = "epiphy.config.common.logDeprecationWarnings",
                defaultValue = false,
                getter = { draftDeprecationWarn },
                setter = { draftDeprecationWarn = it }
            ),
            PanelControlItem.ActionTrigger(
                id = "core.export_perf_report",
                labelKey = "epiphy.config.client.exportPerfReport",
                buttonLabelKey = "epiphy.config.button.exportReport",
                onInvoke = {
                    val ok = runCatching { EpiphyRenderPerfReporter.exportMarkdownReport() }.isSuccess
                    if (ok) {
                        PanelActionFeedback(true, "epiphy.config.button.exportedOk")
                    } else {
                        PanelActionFeedback(false, "epiphy.config.button.exportFailed")
                    }
                }
            )
        )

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

    private fun registerDefaultOnboardingSteps() {
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep(
                stepId = "guide_01_mode",
                indexCode = "01",
                titleKey = "epiphy.panel.guide.step1.title",
                summaryKey = "epiphy.panel.guide.step1.summary",
                detailKey = "epiphy.panel.guide.step1.detail",
                targetTab = PanelWorkspaceTab.OVERVIEW_GUIDE
            )
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep(
                stepId = "guide_02_controls",
                indexCode = "02",
                titleKey = "epiphy.panel.guide.step2.title",
                summaryKey = "epiphy.panel.guide.step2.summary",
                detailKey = "epiphy.panel.guide.step2.detail",
                targetTab = PanelWorkspaceTab.MODULE_CONTROLS,
                targetSectionId = "core_debug"
            )
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep(
                stepId = "guide_03_eom",
                indexCode = "03",
                titleKey = "epiphy.panel.guide.step3.title",
                summaryKey = "epiphy.panel.guide.step3.summary",
                detailKey = "epiphy.panel.guide.step3.detail",
                targetTab = PanelWorkspaceTab.EOM_TOPOLOGY
            )
        )
        ControlPanelRegistry.registerOnboardingStep(
            PanelOnboardingStep(
                stepId = "guide_04_debug",
                indexCode = "04",
                titleKey = "epiphy.panel.guide.step4.title",
                summaryKey = "epiphy.panel.guide.step4.summary",
                detailKey = "epiphy.panel.guide.step4.detail",
                targetTab = PanelWorkspaceTab.DEBUG_WORKBENCH
            )
        )
    }

    fun init(modBus: IEventBus, forgeBus: IEventBus) {
        modBus.addListener(::onClientSetup)
        modBus.addListener(EpiphyCoreShaders::onRegisterShaders)
        forgeBus.addListener(::onClientLoggingOut)
        forgeBus.addListener(::onRenderTick)

        ControlPanelRegistry.registerSection(CorePanelContributor)
        EpiphyConfigSectionRegistry.register(EpiphyPanelHostBridge.adaptToLegacySection(CorePanelContributor))
        dev.epiphy.client.config.CoreEomPanelContributors.registerAll()
        registerDefaultOnboardingSteps()

        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyPanelHostBridge.createBestConfigScreen(parent, focusSectionId = null)
            }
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
                // 服务端远端指令仅切换运行期内存态，绝不污染玩家本地持久化配置文件
                "on" -> EpiphyConfig.debugPerfSamplingEnabled = true
                "off" -> EpiphyConfig.debugPerfSamplingEnabled = false
                "reset" -> {
                    for (p in EpiphyRenderPerfReporter.snapshotProvidersSorted()) {
                        runCatching { p.resetBaseline() }
                    }
                }
                "dump" -> {
                    val now = System.currentTimeMillis()
                    if (now - lastRemotePerfDumpMs < REMOTE_PERF_DUMP_COOLDOWN_MS) return@registerS2CHandler
                    lastRemotePerfDumpMs = now
                    val mc = net.minecraft.client.Minecraft.getInstance()
                    mc.execute {
                        EpiphyRenderPerfReporter.exportMarkdownReportAsync { path ->
                            if (path != null) {
                                mc.execute {
                                    mc.player?.sendSystemMessage(
                                        Component.translatable("epiphy.perf.exported", path.toString())
                                    )
                                }
                            }
                        }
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
        dev.epiphy.core.network.EpiphyAssetDistributionService.resetClientSession()
    }
}
