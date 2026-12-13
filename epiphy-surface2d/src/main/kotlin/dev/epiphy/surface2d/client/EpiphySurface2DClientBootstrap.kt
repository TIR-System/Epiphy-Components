// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.logging.LogUtils
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDiagnosticsContributor
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelOverviewStat
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPresetOption
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7Values
import dev.epiphy.api.perf.PerfSubsystemProvider
import dev.epiphy.api.perf.SubsystemLatencySnapshot
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.shader.EpiphyCoreShaders
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.network.EpiphyNetwork
import dev.epiphy.surface2d.EpiphySurface2DMod
import dev.epiphy.surface2d.client.compat.Surface2DCompatModule
import dev.epiphy.surface2d.client.fbo.FboCachePool
import dev.epiphy.surface2d.client.fbo.SurfaceFboCompositor
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.epiphy.surface2d.client.world.WorldPlaneInteraction
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.config.Surface2DConfig
import dev.epiphy.surface2d.config.Surface2DConfig.TextOutlineQuality
import dev.epiphy.surface2d.server.Surface2DCommands
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.server.packs.resources.ResourceManagerReloadListener
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.InputEvent
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.client.settings.KeyConflictContext
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent
import org.lwjgl.glfw.GLFW
import java.util.Locale
import java.util.ServiceLoader

/**
 * `epiphy-surface2d` 客户端初始化入口。
 *
 * 负责以单一事实源向 [ControlPanelRegistry] 与 [EpiphyConfigSectionRegistry] 注册配置与操作分区、挂载 [EpiphyControlPanelScreen] 宿主界面、
 * 注册快捷键与 S2C 面板打开通道、注册五元组遥测采样源、`epiphy:ui_masked_fill` 核心着色器与客户端全载体合成引擎 [Surface2DClientEngine]，
 * 并在检测到 ModernUI 安装时启用 SDF 字形捕获适配层。
 *
 * 已知边界：
 * - 仅在物理客户端 `Dist.CLIENT` 初始化，所有渲染状态与 FBO 缓冲均绑定客户端渲染线程生命周期；
 * - 控制面板宿主只通过 `epiphy-api` 契约消费各模块贡献，不反向引用 `epiphy-bus`、`epiphy-fx3d` 或 `epiphy-audio`。
 */
object EpiphySurface2DClientBootstrap {
    private val LOGGER = LogUtils.getLogger()
    private const val REMOTE_PANEL_OPEN_COOLDOWN_MS = 1_000L

    @Volatile
    private var lastRemotePanelOpenMs: Long = 0L

    private val fboPoolLazy = lazy { FboCachePool() }
    val sharedFboPool: FboCachePool get() = fboPoolLazy.value

    private val fboCompositorLazy = lazy { SurfaceFboCompositor(sharedFboPool) }
    val sharedFboCompositor: SurfaceFboCompositor get() = fboCompositorLazy.value

    private var fboPurgeTickCounter: Int = 0

    val openPanelKeyMapping: KeyMapping = KeyMapping(
        "epiphy_surface2d.key.openPanel",
        KeyConflictContext.IN_GAME,
        InputConstants.Type.KEYSYM,
        GLFW.GLFW_KEY_NUM_LOCK,
        "epiphy_surface2d.key.category"
    )

    private object Surface2DPanelContributor : PanelSectionContributor {
        override val sectionId: String = "surface2d"
        override val moduleId: String = EpiphySurface2DMod.ID
        override val indexBadge: String = "S2D-01"
        override val sortOrder: Int = 100
        override val titleKey: String = "epiphy_surface2d.config.category"
        override val subtitleKey: String = "epiphy_surface2d.panel.card.s2d.sub"

        private var draftSurface2D: Boolean = true
        private var draftNativeTextBatcher: Boolean = true
        private var draftOutlineQuality: TextOutlineQuality = TextOutlineQuality.HIGH
        private var draftFboCache: Boolean = true
        private var draftGuiTextureRemap: Boolean = true
        private var draftFrameBudgetMs: Double = 4.0

        override fun loadDrafts() {
            draftSurface2D = Surface2DConfig.surface2DEnabled
            draftNativeTextBatcher = Surface2DConfig.nativeTextBatcherEnabled
            draftOutlineQuality = runCatching { Surface2DConfig.CLIENT.textOutlineQuality.get() }
                .getOrDefault(TextOutlineQuality.HIGH)
            draftFboCache = Surface2DConfig.fboCacheEnabled
            draftGuiTextureRemap = Surface2DConfig.guiTextureRemapEnabled
            draftFrameBudgetMs = Surface2DConfig.surface2DFrameBudgetMs
        }

        override fun resetDraftsToDefault() {
            draftSurface2D = true
            draftNativeTextBatcher = true
            draftOutlineQuality = TextOutlineQuality.HIGH
            draftFboCache = true
            draftGuiTextureRemap = true
            draftFrameBudgetMs = 4.0
        }

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.StatBadge(
                id = "s2d.active_overlays",
                labelKey = "epiphy_surface2d.panel.s2d.activeOverlays",
                tooltipKey = "epiphy_surface2d.panel.s2d.activeOverlays.tooltip",
                tone = PanelMetricTone.ACCENT_CYAN,
                valueSupplier = { "${Surface2DClientEngine.activeCount()}" }
            ),
            PanelControlItem.StatBadge(
                id = "s2d.fbo_active",
                labelKey = "epiphy_surface2d.panel.s2d.fboActive",
                tooltipKey = "epiphy_surface2d.panel.s2d.fboActive.tooltip",
                tone = PanelMetricTone.HEALTHY_MINT,
                valueSupplier = { "${if (fboPoolLazy.isInitialized()) sharedFboPool.activeCount else 0}" }
            ),
            PanelControlItem.Toggle(
                id = "s2d.enable_surface2d",
                labelKey = "epiphy_surface2d.config.enableSurface2D",
                defaultValue = true,
                getter = { draftSurface2D },
                setter = { draftSurface2D = it }
            ),
            PanelControlItem.Toggle(
                id = "s2d.enable_native_text_batcher",
                labelKey = "epiphy_surface2d.config.enableNativeTextBatcher",
                defaultValue = true,
                getter = { draftNativeTextBatcher },
                setter = { draftNativeTextBatcher = it }
            ),
            PanelControlItem.Choice(
                id = "s2d.text_outline_quality",
                labelKey = "epiphy_surface2d.config.textOutlineQuality",
                options = listOf(
                    PanelChoiceOption(TextOutlineQuality.HIGH.name, TextOutlineQuality.HIGH.translationKey, PanelMetricTone.ACCENT_CYAN),
                    PanelChoiceOption(TextOutlineQuality.BALANCED.name, TextOutlineQuality.BALANCED.translationKey, PanelMetricTone.HEALTHY_MINT),
                    PanelChoiceOption(TextOutlineQuality.PERFORMANCE.name, TextOutlineQuality.PERFORMANCE.translationKey, PanelMetricTone.WARNING_AMBER),
                    PanelChoiceOption(TextOutlineQuality.OFF.name, TextOutlineQuality.OFF.translationKey, PanelMetricTone.NEUTRAL)
                ),
                defaultOptionId = TextOutlineQuality.HIGH.name,
                getter = { draftOutlineQuality.name },
                setter = { nextId ->
                    draftOutlineQuality = TextOutlineQuality.entries.firstOrNull { it.name.equals(nextId, ignoreCase = true) }
                        ?: TextOutlineQuality.HIGH
                }
            ),
            PanelControlItem.Toggle(
                id = "s2d.enable_fbo_cache",
                labelKey = "epiphy_surface2d.config.enableFboCache",
                defaultValue = true,
                getter = { draftFboCache },
                setter = { draftFboCache = it }
            ),
            PanelControlItem.Toggle(
                id = "s2d.enable_gui_texture_remap",
                labelKey = "epiphy_surface2d.config.enableGuiTextureRemap",
                defaultValue = true,
                getter = { draftGuiTextureRemap },
                setter = { draftGuiTextureRemap = it }
            ),
            PanelControlItem.RangeNumber(
                id = "s2d.frame_budget_ms",
                labelKey = "epiphy_surface2d.config.surface2DFrameBudgetMs",
                min = 0.5,
                max = 16.0,
                step = 0.25,
                defaultValue = 4.0,
                unitSuffix = "ms",
                decimals = 2,
                getter = { draftFrameBudgetMs },
                setter = { draftFrameBudgetMs = it }
            ),
            PanelControlItem.ActionTrigger(
                id = "s2d.clear_local_overlays",
                labelKey = "epiphy_surface2d.panel.s2d.clearOverlaysAction",
                buttonLabelKey = "epiphy_surface2d.panel.s2d.clearOverlaysBtn",
                onInvoke = {
                    Surface2DClientEngine.clearAll()
                    PanelActionFeedback(true, "epiphy_surface2d.debug.cleared")
                }
            )
        )

        override fun commitAndSave() {
            runCatching {
                if (Surface2DConfig.CLIENT_SPEC.isLoaded) {
                    Surface2DConfig.CLIENT.enableSurface2D.set(draftSurface2D)
                    Surface2DConfig.CLIENT.enableNativeTextBatcher.set(draftNativeTextBatcher)
                    Surface2DConfig.CLIENT.textOutlineQuality.set(draftOutlineQuality)
                    Surface2DConfig.CLIENT.enableFboCache.set(draftFboCache)
                    Surface2DConfig.CLIENT.enableGuiTextureRemap.set(draftGuiTextureRemap)
                    Surface2DConfig.CLIENT.surface2DFrameBudgetMs.set(draftFrameBudgetMs.coerceIn(0.5, 16.0))
                }
            }
            Surface2DConfig.surface2DEnabled = draftSurface2D
            Surface2DConfig.nativeTextBatcherEnabled = draftNativeTextBatcher
            Surface2DConfig.outlineQualityLevel = draftOutlineQuality.levelCode
            Surface2DConfig.fboCacheEnabled = draftFboCache
            Surface2DConfig.guiTextureRemapEnabled = draftGuiTextureRemap
            Surface2DConfig.surface2DFrameBudgetMs = draftFrameBudgetMs.coerceIn(0.5, 16.0)
            Surface2DConfig.saveAndSync()
            EpiphyConfig.notifySyncListeners()
        }
    }

    private object Surface2DPerfProvider : PerfSubsystemProvider {
        override val subsystemId: String = "surface2d.text_batch"
        override val displayLabel: String = "NativeTextBatchEngine (CPU Submit)"
        override val sortOrder: Int = 10

        private val sampler = RollingNanoSampler(512)
        private var prevFrames: Long = 0L
        private var prevTotalNanos: Long = 0L

        override fun resetBaseline() {
            val stats = NativeTextBatchEngine.INSTANCE.collectStats()
            prevFrames = (stats["framesRendered"] as? Number)?.toLong() ?: 0L
            prevTotalNanos = (stats["totalRenderNanos"] as? Number)?.toLong() ?: 0L
        }

        override fun onRenderFrameEnd() {
            val stats = NativeTextBatchEngine.INSTANCE.collectStats()
            val curFrames = (stats["framesRendered"] as? Number)?.toLong() ?: 0L
            val curTotalNanos = (stats["totalRenderNanos"] as? Number)?.toLong() ?: 0L
            if (curFrames > prevFrames) {
                val deltaNanos = (curTotalNanos - prevTotalNanos).coerceAtLeast(0L)
                prevFrames = curFrames
                prevTotalNanos = curTotalNanos
                sampler.recordNanos(deltaNanos)
            }
        }

        override fun captureSnapshot(): SubsystemLatencySnapshot {
            val snap = sampler.snapshot()
            val txtCounters = NativeTextBatchEngine.INSTANCE.collectStats()
            val counters = linkedMapOf<String, Any?>(
                "activeOverlays" to Surface2DClientEngine.activeCount(),
                "framesRendered" to txtCounters["framesRendered"],
                "quadsSubmitted" to txtCounters["quadsSubmitted"],
                "bucketFlushes" to txtCounters["bucketFlushes"],
                "fboActive" to (if (fboPoolLazy.isInitialized()) sharedFboPool.activeCount else 0)
            )
            return SubsystemLatencySnapshot(
                subsystemId = subsystemId,
                displayLabel = displayLabel,
                windowSamples = snap.windowSamples,
                totalCalls = snap.totalCalls,
                avgMs = snap.avgMs,
                p50Ms = snap.p50Ms,
                p95Ms = snap.p95Ms,
                p99Ms = snap.p99Ms,
                maxMs = snap.maxMs,
                workloadCounters = counters
            )
        }
    }

    fun init(modBus: IEventBus, forgeBus: IEventBus) {
        EpiphyCoreShaders.registerShaderSpec(
            NativeSurface2DAccelerator.UI_MASKED_FILL_SHADER_ID,
            DefaultVertexFormat.POSITION_COLOR_TEX,
            listOf("MaskThreshold", "BaseUvTransform", "MaskUvTransform")
        )

        Surface2DClientBridgeHooks.enqueueLocalEnvelope = Surface2DClientEngine::enqueueEnvelope
        Surface2DClientBridgeHooks.clearLocalByNamespace = Surface2DClientEngine::clearByOwnerNamespace
        Surface2DClientBridgeHooks.clearAllLocal = Surface2DClientEngine::clearAll
        Surface2DClientBridgeHooks.collectClientStats = {
            linkedMapOf(
                "activeOverlays" to Surface2DClientEngine.activeCount(),
                "circuitBreakerTripped" to (Surface2DClientEngine.circuitBreaker.isTripped || GuiInterceptionHooks.circuitBreaker.isTripped),
                "fbo" to (if (fboCompositorLazy.isInitialized()) sharedFboCompositor.collectStats() else emptyMap<String, Any>()),
                "textBatch" to NativeTextBatchEngine.INSTANCE.collectStats()
            )
        }

        modBus.addListener(::onClientSetup)
        modBus.addListener(::onRegisterReloadListeners)
        modBus.addListener(::onRegisterKeyMappings)
        GuiInterceptionHooks.registerForgeEvents(forgeBus)
        Surface2DClientEngine.initClient(forgeBus)
        forgeBus.addListener(::onClientLoggingOut)
        forgeBus.addListener(::onKeyInput)
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onRenderTick)

        // 模块自身向通用 GUI 基座注册配置分区、概览指标、域状态、自有注入点标题键、声明式导出目标与熔断复位器
        registerSurface2DPanelContributions()
        ControlPanelRegistry.registerStudioTarget(Surface2DHudStudioTarget)
        ControlPanelRegistry.registerStudioTarget(Surface2DBlockStudioTarget)
        ControlPanelRegistry.registerSection(Surface2DPanelContributor)
        EpiphyConfigSectionRegistry.register(EpiphyPanelHostBridge.adaptToLegacySection(Surface2DPanelContributor))
        EpiphyPanelHostBridge.preferredPanelScreenFactory = { parent, focusSectionId ->
            EpiphyControlPanelScreen(parent, initialFocusSectionId = focusSectionId)
        }
        EpiphyPanelHostBridge.preferredStudioScreenFactory = { parent, initialTargetId ->
            dev.epiphy.surface2d.client.panel.studio.EpiphyStudioScreen(parent, initialTargetId = initialTargetId)
        }
        EpiphyRenderPerfReporter.registerSubsystem(Surface2DPerfProvider)

        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyControlPanelScreen(parent, initialFocusSectionId = "surface2d")
            }
        }

        EpiphyNetwork.registerS2CHandler("surface2d/open_panel") { _, payload ->
            val now = System.currentTimeMillis()
            if (now - lastRemotePanelOpenMs < REMOTE_PANEL_OPEN_COOLDOWN_MS) return@registerS2CHandler
            lastRemotePanelOpenMs = now
            val rawTab = String(payload, Charsets.UTF_8).trim().lowercase(Locale.ROOT)
            if (rawTab == "studio" || rawTab.startsWith("studio:")) {
                val targetArg = rawTab.substringAfter(':', "").ifBlank { null }
                val mc = Minecraft.getInstance()
                mc.execute {
                    val cur = mc.screen
                    if (cur is net.minecraft.client.gui.screens.PauseScreen || cur is dev.epiphy.surface2d.client.panel.studio.EpiphyStudioScreen) {
                        return@execute
                    }
                    mc.setScreen(dev.epiphy.surface2d.client.panel.studio.EpiphyStudioScreen(cur, initialTargetId = targetArg))
                }
                return@registerS2CHandler
            }
            val resolvedTab = when (rawTab) {
                "controls", "config" -> PanelWorkspaceTab.MODULE_CONTROLS
                "eom", "topology" -> PanelWorkspaceTab.EOM_TOPOLOGY
                "debug", "workbench" -> PanelWorkspaceTab.DEBUG_WORKBENCH
                else -> PanelWorkspaceTab.OVERVIEW_GUIDE
            }
            val mc = Minecraft.getInstance()
            mc.execute {
                val cur = mc.screen
                // 严禁在玩家暂停菜单或已打开本控制台时强行覆盖屏幕
                if (cur is net.minecraft.client.gui.screens.PauseScreen || cur is EpiphyControlPanelScreen) {
                    return@execute
                }
                mc.setScreen(EpiphyControlPanelScreen(cur, initialTab = resolvedTab))
            }
        }

        Surface2DConfig.addSyncListener(::applyConfigNow)
        applyConfigNow()

        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO, sharedFboPool)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO_COMPOSITOR, sharedFboCompositor)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS, GuiInterceptionHooks.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL, NativeSurface2DAccelerator.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_WORLD_RAYCAST, WorldPlaneInteraction)
    }

    private fun registerSurface2DPanelContributions() {
        ControlPanelRegistry.registerModuleShortLabelKey(EpiphySurface2DMod.ID, "epiphy_surface2d.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("surface2d", "epiphy_surface2d.panel.health.group.surface2d")
        ControlPanelRegistry.registerHealthCheckLabelKey("surface2d", "v7_executors_registered", "epiphy_surface2d.panel.health.check.v7ExecutorsRegistered")
        ControlPanelRegistry.registerHealthCheckLabelKey("surface2d", "compositor_circuit_breaker", "epiphy_surface2d.panel.health.check.compositorCircuitBreaker")
        ControlPanelRegistry.registerTargetPointTitleKey(
            "minecraft.container_screen.render_slot_head",
            "epiphy_surface2d.hook.slotHead"
        )
        ControlPanelRegistry.registerTargetPointTitleKey(
            "minecraft.container_screen.render_slot_return",
            "epiphy_surface2d.hook.slotReturn"
        )
        ControlPanelRegistry.registerTargetPointTitleKey(
            "minecraft.gui_graphics.inner_blit_plain",
            "epiphy_surface2d.hook.blitPlain"
        )
        ControlPanelRegistry.registerTargetPointTitleKey(
            "minecraft.gui_graphics.inner_blit_tinted",
            "epiphy_surface2d.hook.blitTinted"
        )

        ControlPanelRegistry.registerOverviewStat(
            PanelOverviewStat(
                statId = "surface2d.active_overlays",
                moduleId = EpiphySurface2DMod.ID,
                sortOrder = 30,
                labelKey = "epiphy_surface2d.panel.stat.overlays",
                valueSupplier = { "${Surface2DClientEngine.activeCount()}" }
            )
        )
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "surface2d.compositor",
                moduleId = EpiphySurface2DMod.ID,
                sortOrder = 30,
                titleKey = "epiphy_surface2d.panel.domain.s2d",
                statusSupplier = {
                    val tripped = Surface2DClientEngine.circuitBreaker.isTripped || GuiInterceptionHooks.circuitBreaker.isTripped
                    PanelActionFeedback(
                        ok = !tripped,
                        messageKey = if (!tripped) "epiphy_surface2d.panel.domain.stateReady" else "epiphy_surface2d.panel.domain.stateTripped"
                    )
                }
            )
        )
        ControlPanelRegistry.registerDiagnosticsContributor(object : PanelDiagnosticsContributor {
            override val contributorId: String = "surface2d.breakers"
            override val moduleId: String = EpiphySurface2DMod.ID
            override val sortOrder: Int = 30

            override fun resetCircuitBreakers() {
                Surface2DClientEngine.circuitBreaker.reset()
                GuiInterceptionHooks.resetCircuitBreaker()
            }
        })
    }

    private fun onRegisterKeyMappings(event: RegisterKeyMappingsEvent) {
        event.register(openPanelKeyMapping)
    }

    private fun onKeyInput(event: InputEvent.Key) {
        if (event.action != GLFW.GLFW_PRESS) return
        val mc = Minecraft.getInstance()
        if (mc.screen != null) return
        val pressedKey = InputConstants.getKey(event.key, event.scanCode)
        if (pressedKey != InputConstants.UNKNOWN && openPanelKeyMapping.key == pressedKey) {
            while (openPanelKeyMapping.consumeClick()) {
                // 排空同帧点击计数，避免 Tick 二次触发
            }
            mc.setScreen(EpiphyControlPanelScreen(null))
        }
    }

    private fun applyConfigNow() {
        if (!Surface2DConfig.fboCacheEnabled && fboPoolLazy.isInitialized()) {
            val mc = runCatching { Minecraft.getInstance() }.getOrNull()
            if (mc != null && !mc.isSameThread) {
                mc.execute { runCatching { sharedFboPool.destroyAll() } }
            } else {
                runCatching { sharedFboPool.destroyAll() }
            }
        }
        if (!Surface2DConfig.guiTextureRemapEnabled) {
            GuiInterceptionHooks.clearAllTextureRemaps()
        }
    }

    private fun onClientSetup(event: FMLClientSetupEvent) {
        event.enqueueWork {
            Surface2DConfig.syncFromSpec()
            Surface2DClientEngine.bindControlBusWindows()
            val activeCompat = ArrayList<String>()
            runCatching {
                val loader = ServiceLoader.load(
                    Surface2DCompatModule::class.java,
                    EpiphySurface2DClientBootstrap::class.java.classLoader
                )
                for (mod in loader) {
                    if (runCatching { mod.onClientSetup() }.getOrDefault(false)) {
                        activeCompat.add(mod.id)
                    }
                }
            }
            LOGGER.info(
                "[EpiphySurface2D] Initialized standalone 2D surface module & control panel host v{} (compat={}).",
                EpiphySurface2DMod.VERSION,
                activeCompat
            )
        }
    }

    private fun onRegisterReloadListeners(event: RegisterClientReloadListenersEvent) {
        event.registerReloadListener(ResourceManagerReloadListener {
            if (fboPoolLazy.isInitialized()) {
                sharedFboPool.destroyAll()
            }
            NativeSurface2DAccelerator.INSTANCE.clearResourceCache()
            GuiInterceptionHooks.resetCircuitBreaker()
            Surface2DClientEngine.circuitBreaker.reset()
        })
    }

    private fun onRenderTick(event: TickEvent.RenderTickEvent) {
        if (event.phase == TickEvent.Phase.START) {
            NativeTextBatchEngine.INSTANCE.beginRenderFrame()
        }
    }

    private fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        while (openPanelKeyMapping.consumeClick()) {
            val mc = Minecraft.getInstance()
            if (mc.screen == null) {
                mc.setScreen(EpiphyControlPanelScreen(null))
            }
        }
        fboPurgeTickCounter++
        if (fboPurgeTickCounter >= 200) {
            fboPurgeTickCounter = 0
            if (fboPoolLazy.isInitialized() && RenderSystem.isOnRenderThread()) {
                sharedFboPool.purgeIdle()
            }
        }
    }

    private fun onClientLoggingOut(@Suppress("UNUSED_PARAMETER") event: ClientPlayerNetworkEvent.LoggingOut) {
        Surface2DClientEngine.clearAll()
        GuiInterceptionHooks.clearAllTextureRemaps()
        NativeSurface2DAccelerator.INSTANCE.clearResourceCache()
        if (fboPoolLazy.isInitialized()) {
            if (RenderSystem.isOnRenderThread()) {
                sharedFboPool.destroyAll()
            } else {
                Minecraft.getInstance().execute { runCatching { sharedFboPool.destroyAll() } }
            }
        }
    }

    private const val STUDIO_PREVIEW_NAMESPACE = "studio_preview"
    private val STUDIO_GSON = com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    internal object Surface2DHudStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "surface2d.hud"
        override val moduleId: String = "epiphy_surface2d"
        override val sortOrder: Int = 110
        override val titleKey: String = "epiphy_surface2d.studio.hud.title"
        override val subtitleKey: String = "epiphy_surface2d.studio.hud.sub"
        override val v7OnTarget: String = "surface2d.hud"
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(
            StudioPreviewCapability.CANVAS_2D_GIZMO,
            StudioPreviewCapability.WORLD_LIVE_PREVIEW
        )

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_surface2d.studio.hud.param.op",
                options = listOf(
                    PanelChoiceOption("push", "epiphy_surface2d.studio.hud.op.push"),
                    PanelChoiceOption("open", "epiphy_surface2d.studio.hud.op.open"),
                    PanelChoiceOption("patch", "epiphy_surface2d.studio.hud.op.patch"),
                    PanelChoiceOption("close", "epiphy_surface2d.studio.hud.op.close")
                ),
                defaultOptionId = "push"
            ),
            StudioParamSpec.Text("slotId", "epiphy_surface2d.studio.hud.param.slotId", "studio_hud", 64),
            StudioParamSpec.PresetRef(
                paramId = "preset",
                labelKey = "epiphy_surface2d.studio.hud.param.preset",
                domainId = "surface",
                defaultPresetId = "",
                optionsSupplier = {
                    listOf(StudioPresetOption("", labelKey = "epiphy_surface2d.studio.preset.none")) +
                        dev.epiphy.api.preset.PresetRegistry.domain<Map<String, Any?>>("surface").listIds().map { id ->
                            StudioPresetOption(id, rawLabel = id)
                        }
                }
            ),
            StudioParamSpec.GroupHeader("layout", "epiphy_surface2d.studio.group.layout"),
            StudioParamSpec.Transform2D(
                paramId = "transform",
                labelKey = "epiphy_surface2d.studio.hud.param.transform",
                defaultTransform = StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0),
                groupId = "layout"
            ),
            StudioParamSpec.GroupHeader("content", "epiphy_surface2d.studio.group.content"),
            StudioParamSpec.Text("title", "epiphy_surface2d.studio.block.param.title", "EPIPHY HUD", 128, groupId = "content"),
            StudioParamSpec.Text("sub", "epiphy_surface2d.studio.hud.param.sub", "", 128, groupId = "content"),
            StudioParamSpec.Color("color", "epiphy_surface2d.studio.param.color", "#FFFFFF", groupId = "content"),
            StudioParamSpec.Color("subColor", "epiphy_surface2d.studio.hud.param.subColor", "#B8C2CC", groupId = "content"),
            StudioParamSpec.Choice(
                paramId = "nodeTemplate",
                labelKey = "epiphy_surface2d.studio.hud.param.nodeTemplate",
                options = listOf(
                    PanelChoiceOption("none", "epiphy_surface2d.studio.hud.nodes.none"),
                    PanelChoiceOption("status_badge", "epiphy_surface2d.studio.hud.nodes.badge"),
                    PanelChoiceOption("progress_bar", "epiphy_surface2d.studio.hud.nodes.progressBar")
                ),
                defaultOptionId = "none",
                groupId = "content"
            ),
            StudioParamSpec.Choice(
                paramId = "trackPreset",
                labelKey = "epiphy_surface2d.studio.hud.param.trackPreset",
                options = listOf(
                    PanelChoiceOption("none", "epiphy_surface2d.studio.hud.track.none"),
                    PanelChoiceOption("smooth_lerp", "epiphy_surface2d.studio.hud.track.lerp"),
                    PanelChoiceOption("trail_gauge", "epiphy_surface2d.studio.hud.track.trail"),
                    PanelChoiceOption("flash_impulse", "epiphy_surface2d.studio.hud.track.impulse")
                ),
                defaultOptionId = "none",
                groupId = "content"
            ),
            StudioParamSpec.GroupHeader("motion", "epiphy_surface2d.studio.group.motion"),
            StudioParamSpec.Range("stay", "epiphy_surface2d.studio.hud.param.stay", 1.0, 30.0, 1.0, " s", 4.0, groupId = "motion"),
            StudioParamSpec.Choice(
                paramId = "fadeStyle",
                labelKey = "epiphy_surface2d.studio.hud.param.fadeStyle",
                options = listOf(
                    PanelChoiceOption("shrink", "epiphy_surface2d.studio.fade.shrink"),
                    PanelChoiceOption("char_first", "epiphy_surface2d.studio.fade.char_first"),
                    PanelChoiceOption("char_last", "epiphy_surface2d.studio.fade.char_last"),
                    PanelChoiceOption("blink", "epiphy_surface2d.studio.fade.blink"),
                    PanelChoiceOption("shatter", "epiphy_surface2d.studio.fade.shatter"),
                    PanelChoiceOption("blur", "epiphy_surface2d.studio.fade.blur"),
                    PanelChoiceOption("split", "epiphy_surface2d.studio.fade.split")
                ),
                defaultOptionId = "shrink",
                groupId = "motion"
            ),
            StudioParamSpec.Choice(
                paramId = "shakeMode",
                labelKey = "epiphy_surface2d.studio.hud.param.shakeMode",
                options = listOf(
                    PanelChoiceOption("none", "epiphy_surface2d.studio.shake.none"),
                    PanelChoiceOption("constant", "epiphy_surface2d.studio.shake.constant"),
                    PanelChoiceOption("decay", "epiphy_surface2d.studio.shake.decay"),
                    PanelChoiceOption("fade_in", "epiphy_surface2d.studio.shake.fade_in"),
                    PanelChoiceOption("pulse", "epiphy_surface2d.studio.shake.pulse"),
                    PanelChoiceOption("per_char", "epiphy_surface2d.studio.shake.per_char")
                ),
                defaultOptionId = "none",
                groupId = "motion"
            ),
            StudioParamSpec.Choice(
                paramId = "outlineMode",
                labelKey = "epiphy_surface2d.studio.hud.param.outlineMode",
                options = listOf(
                    PanelChoiceOption("none", "epiphy_surface2d.studio.outline.none"),
                    PanelChoiceOption("stroke", "epiphy_surface2d.studio.outline.stroke"),
                    PanelChoiceOption("glow", "epiphy_surface2d.studio.outline.glow"),
                    PanelChoiceOption("mui_stroke", "epiphy_surface2d.studio.outline.mui_stroke")
                ),
                defaultOptionId = "none",
                groupId = "motion"
            ),
            StudioParamSpec.Toggle("typewriter", "epiphy_surface2d.studio.hud.param.typewriter", false, groupId = "motion"),
            StudioParamSpec.Choice(
                paramId = "lifeMode",
                labelKey = "epiphy_surface2d.studio.hud.param.lifeMode",
                options = listOf(
                    PanelChoiceOption("timed", "epiphy_surface2d.studio.life.timed"),
                    PanelChoiceOption("active", "epiphy_surface2d.studio.life.active"),
                    PanelChoiceOption("persistent", "epiphy_surface2d.studio.life.persistent")
                ),
                defaultOptionId = "timed",
                groupId = "motion"
            )
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val id = spec.paramId
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "push"
            return when (op) {
                "close" -> id == "op" || id == "slotId"
                "patch" -> id in setOf("op", "slotId", "title", "color", "transform", "layout", "content")
                else -> true
            }
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "push"
            if (formatId == "define" && (op == "close" || op == "patch")) {
                return "epiphy_surface2d.studio.export.noDefineForLifecycle" to listOf(op)
            }
            return null
        }

        private fun sanitizeSlotId(raw: String?): String =
            raw.orEmpty().trim().replace(Regex("[^A-Za-z0-9_.:-]"), "").ifEmpty { "studio_hud" }.take(64)

        private fun buildNodesForTemplate(nodeTemplate: String, title: String, accentHex: String): List<Map<String, Any?>> =
            when (nodeTemplate) {
                "status_badge" -> listOf(
                    linkedMapOf<String, Any?>(
                        "id" to "badge_bg",
                        "type" to "rect",
                        "x" to -68.0,
                        "y" to -12.0,
                        "w" to 136.0,
                        "h" to 24.0,
                        "fill" to mapOf("mode" to "outline", "color" to accentHex, "thickness" to 1.25)
                    ),
                    linkedMapOf<String, Any?>(
                        "id" to "badge_label",
                        "type" to "text",
                        "x" to 0.0,
                        "y" to -4.0,
                        "anchor" to "top_center",
                        "text" to title,
                        "color" to accentHex
                    )
                )
                "progress_bar" -> listOf(
                    linkedMapOf<String, Any?>(
                        "id" to "bar_frame",
                        "type" to "rect",
                        "x" to -70.0,
                        "y" to 12.0,
                        "w" to 140.0,
                        "h" to 8.0,
                        "fill" to mapOf("mode" to "solid", "color" to "#33161B26")
                    ),
                    linkedMapOf<String, Any?>(
                        "id" to "bar_fill",
                        "type" to "rect",
                        "x" to -68.0,
                        "y" to 14.0,
                        "w" to 136.0,
                        "h" to 4.0,
                        "fill" to mapOf("mode" to "solid", "color" to accentHex),
                        "bind" to mapOf("w" to "\$vars.progress")
                    )
                )
                else -> emptyList()
            }

        private fun buildTracksForPreset(trackPreset: String): Map<String, Map<String, Any?>> =
            when (trackPreset) {
                "smooth_lerp" -> mapOf(
                    "hud_track" to mapOf("from" to "progress", "mode" to "lerp", "durationMs" to 240.0, "easing" to "out_cubic")
                )
                "trail_gauge" -> mapOf(
                    "hud_track" to mapOf("from" to "progress", "mode" to "trail", "durationMs" to 320.0, "delayMs" to 220.0, "easing" to "out_quad")
                )
                "flash_impulse" -> mapOf(
                    "hud_track" to mapOf("from" to "progress", "mode" to "impulse", "decayMs" to 420.0, "easing" to "linear")
                )
                else -> emptyMap()
            }

        private fun toJsonValue(value: Any?): com.google.gson.JsonElement = when (value) {
            null -> com.google.gson.JsonNull.INSTANCE
            is Boolean -> com.google.gson.JsonPrimitive(value)
            is Number -> com.google.gson.JsonPrimitive(value)
            is String -> com.google.gson.JsonPrimitive(value)
            is Map<*, *> -> com.google.gson.JsonObject().apply {
                for ((k, v) in value) {
                    if (k != null) add(k.toString(), toJsonValue(v))
                }
            }
            is Iterable<*> -> com.google.gson.JsonArray().apply {
                for (item in value) add(toJsonValue(item))
            }
            else -> com.google.gson.JsonPrimitive(value.toString())
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val rawOp = ((values["op"] as? String) ?: "push").trim().lowercase(Locale.ROOT)
            val op = if (rawOp in setOf("open", "push", "patch", "close")) rawOp else "push"
            val slotId = sanitizeSlotId(values["slotId"] as? String)
            val tf = (values["transform"] as? StudioTransform2D) ?: StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0)
            val title = ((values["title"] as? String) ?: "EPIPHY HUD").ifBlank { "EPIPHY HUD" }
            val sub = (values["sub"] as? String).orEmpty()
            val color = V7Values.color((values["color"] as? String) ?: "#FFFFFF")
            val subColor = V7Values.color((values["subColor"] as? String) ?: "#B8C2CC")
            val stay = ((values["stay"] as? Number)?.toDouble() ?: 4.0).coerceIn(1.0, 30.0)
            val fadeStyle = (values["fadeStyle"] as? String) ?: "shrink"
            val shakeMode = (values["shakeMode"] as? String) ?: "none"
            val outlineMode = (values["outlineMode"] as? String) ?: "none"
            val typewriter = (values["typewriter"] as? Boolean) ?: false
            val lifeMode = (values["lifeMode"] as? String) ?: "timed"
            val presetRef = (values["preset"] as? String).orEmpty().trim()
            val nodeTemplate = ((values["nodeTemplate"] as? String) ?: "none").trim().lowercase(Locale.ROOT)
            val trackPreset = ((values["trackPreset"] as? String) ?: "none").trim().lowercase(Locale.ROOT)

            if (op == "close") {
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "close", slotId, emptyMap())
                val flat = "/epiphy surface2d stop $slotId"
                val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: "studio:surface2d/hud_close", run: [$v7] });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            if (op == "patch") {
                val patchParams = linkedMapOf<String, V7TypedValue>(
                    "text" to V7TypedValue.Text(title),
                    "angle" to V7TypedValue.Angle(Math.toRadians(tf.angle)),
                    "color" to color
                )
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "patch", slotId, patchParams)
                val qTitle = com.google.gson.JsonPrimitive(title).toString()
                val flat = "/epiphy surface2d patch epiphy_cmd $slotId title=$qTitle color=${color.toHexString()} angle=${String.format(Locale.ROOT, "%.1f", tf.angle)}"
                val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: "studio:surface2d/hud_patch", run: [$v7] });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            val v7Params = linkedMapOf<String, V7TypedValue>(
                "text" to V7TypedValue.Text(title),
                "pos" to V7TypedValue.Text(tf.anchor),
                "rx" to V7TypedValue.Scalar(tf.x),
                "ry" to V7TypedValue.Scalar(tf.y),
                "scale" to V7TypedValue.Scalar(tf.scale),
                "angle" to V7TypedValue.Angle(Math.toRadians(tf.angle)),
                "color" to color,
                "duration" to V7Values.seconds(stay),
                "fadeStyle" to V7TypedValue.Text(fadeStyle),
                "shakeMode" to V7TypedValue.Text(shakeMode),
                "outlineMode" to V7TypedValue.Text(outlineMode),
                "typewriter" to V7TypedValue.Flag(typewriter),
                "lifeMode" to V7TypedValue.Text(lifeMode)
            )
            if (presetRef.isNotEmpty()) {
                v7Params["preset"] = V7TypedValue.Text(presetRef)
            }
            if (sub.isNotEmpty()) {
                v7Params["sub"] = V7TypedValue.Text(sub)
                v7Params["subColor"] = subColor
            }
            val rawBaseV7 = if (op == "open") {
                V7CanonicalExporter.exportStepJson(v7OnTarget, "open", slotId, v7Params)
            } else {
                V7CanonicalExporter.exportStepJson(v7OnTarget, "push", v7Params)
            }

            val nodesList = buildNodesForTemplate(nodeTemplate, title, color.toHexString())
            val tracksMap = buildTracksForPreset(trackPreset)
            val v7 = if (nodesList.isEmpty() && tracksMap.isEmpty()) {
                rawBaseV7
            } else {
                val rootObj = com.google.gson.JsonParser.parseString(rawBaseV7).asJsonObject
                val paramsObj = rootObj.getAsJsonObject("params") ?: com.google.gson.JsonObject().also { rootObj.add("params", it) }
                if (nodesList.isNotEmpty()) {
                    paramsObj.add("nodes", toJsonValue(nodesList))
                }
                if (tracksMap.isNotEmpty()) {
                    paramsObj.add("vars", toJsonValue(mapOf("progress" to 0.72)))
                    paramsObj.add("tracks", toJsonValue(tracksMap))
                }
                STUDIO_GSON.toJson(rootObj)
            }

            val scaleStr = String.format(Locale.ROOT, "%.2f", tf.scale)
            val angleStr = String.format(Locale.ROOT, "%.1f", tf.angle)
            val rxStr = String.format(Locale.ROOT, "%.3f", tf.x)
            val ryStr = String.format(Locale.ROOT, "%.3f", tf.y)
            val stayStr = String.format(Locale.ROOT, "%.0f", stay)
            val qTitle = com.google.gson.JsonPrimitive(title).toString()
            val subPart = if (sub.isNotEmpty()) {
                " sub=${com.google.gson.JsonPrimitive(sub)} subColor=${subColor.toHexString()}"
            } else {
                ""
            }
            val presetPart = if (presetRef.isNotEmpty()) " preset=${com.google.gson.JsonPrimitive(presetRef)}" else ""
            val flat = "/epiphy surface2d self title=$qTitle$subPart$presetPart pos=${tf.anchor} rx=$rxStr ry=$ryStr scale=$scaleStr angle=$angleStr color=${color.toHexString()} stay=${stayStr}s key=$slotId fadeStyle=$fadeStyle shakeMode=$shakeMode outlineMode=$outlineMode typewriter=$typewriter lifeMode=$lifeMode"
            val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: "studio:surface2d/hud", run: [$v7] });"""

            val presetObj = com.google.gson.JsonObject().apply {
                addProperty("capability", v7OnTarget)
                if (presetRef.isNotEmpty()) addProperty("preset", presetRef)
                addProperty("title", title)
                if (sub.isNotEmpty()) addProperty("sub", sub)
                addProperty("pos", tf.anchor)
                addProperty("rx", tf.x)
                addProperty("ry", tf.y)
                addProperty("scale", tf.scale)
                addProperty("angle", "$angleStr deg")
                addProperty("color", color.toHexString())
                addProperty("subColor", subColor.toHexString())
                addProperty("stay", "$stayStr s")
                addProperty("fadeStyle", fadeStyle)
                addProperty("shakeMode", shakeMode)
                addProperty("outlineMode", outlineMode)
                addProperty("typewriter", typewriter)
                addProperty("lifeMode", lifeMode)
                if (nodesList.isNotEmpty()) add("nodes", toJsonValue(nodesList))
                if (tracksMap.isNotEmpty()) {
                    add("vars", toJsonValue(mapOf("progress" to 0.72)))
                    add("tracks", toJsonValue(tracksMap))
                }
            }
            val defineManifest = com.google.gson.JsonObject().apply {
                addProperty("owner", "studio")
                addProperty("programId", "studio:surface2d/hud_preset")
                add("define", com.google.gson.JsonObject().apply {
                    add("presets", com.google.gson.JsonObject().apply {
                        add("studio:hud_preset", presetObj)
                    })
                })
            }.toString()

            return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = defineManifest)
        }

        override fun triggerPreview(values: Map<String, Any>): PanelActionFeedback {
            val op = ((values["op"] as? String) ?: "push").trim().lowercase(Locale.ROOT)
            if (op == "close") {
                stopPreview()
                return PanelActionFeedback(true, "epiphy_surface2d.studio.toast.previewStopped")
            }
            val tf = (values["transform"] as? StudioTransform2D) ?: StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0)
            val staySec = ((values["stay"] as? Number)?.toDouble() ?: 4.0).coerceIn(1.0, 30.0)
            val title = ((values["title"] as? String) ?: "EPIPHY HUD").ifBlank { "EPIPHY HUD" }
            val colorHex = (values["color"] as? String) ?: "#FFFFFF"
            val nodeTemplate = ((values["nodeTemplate"] as? String) ?: "none").trim().lowercase(Locale.ROOT)
            val trackPreset = ((values["trackPreset"] as? String) ?: "none").trim().lowercase(Locale.ROOT)
            val nodesList = buildNodesForTemplate(nodeTemplate, title, colorHex)
            val tracksMap = buildTracksForPreset(trackPreset)

            val envMap = linkedMapOf<String, Any?>(
                "action" to "push",
                "surface" to "screen",
                "namespace" to STUDIO_PREVIEW_NAMESPACE,
                "group" to "studio_hud",
                "slotId" to "studio_hud_preview",
                "key" to "studio_hud_preview",
                "title" to title,
                "sub" to (values["sub"] as? String).orEmpty(),
                "rx" to tf.x,
                "ry" to tf.y,
                "scale" to tf.scale,
                "angle" to tf.angle,
                "color" to colorHex,
                "subColor" to ((values["subColor"] as? String) ?: "#B8C2CC"),
                "stay" to "$staySec s",
                "fadeStyle" to ((values["fadeStyle"] as? String) ?: "shrink"),
                "shakeMode" to ((values["shakeMode"] as? String) ?: "none"),
                "outlineMode" to ((values["outlineMode"] as? String) ?: "none"),
                "typewriter" to ((values["typewriter"] as? Boolean) ?: false),
                "lifeMode" to ((values["lifeMode"] as? String) ?: "timed"),
                "showInGui" to true,
                "renderPriority" to 200
            )
            if (nodesList.isNotEmpty()) envMap["nodes"] = nodesList
            if (tracksMap.isNotEmpty()) {
                envMap["vars"] = mapOf("progress" to 0.72)
                envMap["tracks"] = tracksMap
            }
            Surface2DClientEngine.enqueueEnvelope(Surface2DEnvelopeParser.parsePureEnvelope(envMap))
            return PanelActionFeedback(true, "epiphy_surface2d.studio.toast.previewStarted")
        }

        override fun stopPreview() {
            Surface2DClientEngine.clearByOwnerNamespace(STUDIO_PREVIEW_NAMESPACE)
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()
            val obj = parseStudioJsonOrNull(trimmed)
            if (obj != null) {
                val stepNode = resolveStepNodeForCap(obj, "surface2d.hud")
                val stepOrPreset = extractStepParamsOrPreset(obj, "surface2d.hud") ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
                if (stepNode != null) {
                    val rawOp = stepNode.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    if (rawOp !in setOf("open", "push", "patch", "close")) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
                    }
                    out["op"] = rawOp
                    stepNode.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["slotId"] = sanitizeSlotId(it) }
                } else {
                    out["op"] = "push"
                }
                stepOrPreset["preset"]?.toString()?.let { out["preset"] = it }
                var tf = StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0)
                stepOrPreset["pos"]?.toString()?.let { tf = tf.copy(anchor = it) }
                (stepOrPreset["rx"] as? Number)?.toDouble()?.let { tf = tf.copy(x = it.coerceIn(0.0, 1.0)) }
                (stepOrPreset["ry"] as? Number)?.toDouble()?.let { tf = tf.copy(y = it.coerceIn(0.0, 1.0)) }
                (stepOrPreset["scale"] as? Number)?.toDouble()?.let { tf = tf.copy(scale = it.coerceIn(0.4, 2.5)) }
                parseNumericScalarOrAngle(stepOrPreset["angle"])?.let { tf = tf.copy(angle = it.coerceIn(-45.0, 45.0)) }
                out["transform"] = tf
                (stepOrPreset["text"] ?: stepOrPreset["title"])?.toString()?.let { out["title"] = it }
                stepOrPreset["sub"]?.toString()?.let { out["sub"] = it }
                stepOrPreset["color"]?.toString()?.let { out["color"] = it }
                stepOrPreset["subColor"]?.toString()?.let { out["subColor"] = it }
                parseDurationSec(stepOrPreset["duration"] ?: stepOrPreset["stay"])?.let { out["stay"] = it }
                stepOrPreset["fadeStyle"]?.toString()?.let { out["fadeStyle"] = it }
                stepOrPreset["shakeMode"]?.toString()?.let { out["shakeMode"] = it }
                stepOrPreset["outlineMode"]?.toString()?.let { out["outlineMode"] = it }
                (stepOrPreset["typewriter"] as? Boolean)?.let { out["typewriter"] = it }
                stepOrPreset["lifeMode"]?.toString()?.let { out["lifeMode"] = it }
                val rawParamsObj = (stepNode ?: obj).get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: extractPresetNodeForCap(obj, "surface2d.hud")
                val nodesArr = rawParamsObj?.get("nodes")?.takeIf { it.isJsonArray }?.asJsonArray
                if (nodesArr != null && nodesArr.size() > 0) {
                    val hasBar = nodesArr.any { el ->
                        el.isJsonObject && el.asJsonObject.get("id")?.takeIf { it.isJsonPrimitive }?.asString == "bar_fill"
                    }
                    out["nodeTemplate"] = if (hasBar) "progress_bar" else "status_badge"
                }
                val tracksObj = rawParamsObj?.get("tracks")?.takeIf { it.isJsonObject }?.asJsonObject
                val hudTrack = tracksObj?.get("hud_track")?.takeIf { it.isJsonObject }?.asJsonObject
                val tMode = hudTrack?.get("mode")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase(Locale.ROOT)
                if (tMode != null) {
                    out["trackPreset"] = when (tMode) {
                        "trail" -> "trail_gauge"
                        "impulse" -> "flash_impulse"
                        else -> "smooth_lerp"
                    }
                }
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }

            val cmdMatch = Regex("""^/?epiphy\s+(?:surface2d|danmaku)(?:\s+(.*))?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (cmdMatch != null) {
                val after = cmdMatch.groupValues[1].trim()
                if (after.isEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf("<empty>"))
                }
                val verb = after.substringBefore(' ').lowercase(Locale.ROOT)
                if (verb in setOf("status", "panel", "studio", "help")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.queryNotEditable", listOf(verb))
                }
                if (verb == "clear") {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf("clear"))
                }
                if (verb == "stop") {
                    val slotToken = after.removePrefix(after.substringBefore(' ')).trim().substringBefore(' ').trim()
                    if (slotToken.isEmpty() || slotToken == "*") {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf("stop *"))
                    }
                    out["op"] = "close"
                    out["slotId"] = sanitizeSlotId(slotToken)
                    return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                }
                if (verb == "patch") {
                    val parts = after.removePrefix(after.substringBefore(' ')).trim().split(Regex("""\s+"""), limit = 3)
                    if (parts.size < 3) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf("patch"))
                    }
                    out["op"] = "patch"
                    out["slotId"] = sanitizeSlotId(parts[1])
                    val parsedPatch = V7FlatSpecParser.parse(parts[2], Surface2DCommands.SPEC_SCHEMA)
                    var tf = StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0)
                    if (parsedPatch.has("angle")) tf = tf.copy(angle = parsedPatch.getRangeOrDouble("angle", tf.angle).coerceIn(-45.0, 45.0))
                    out["transform"] = tf
                    if (parsedPatch.has("title")) out["title"] = parsedPatch.getString("title", "")
                    if (parsedPatch.has("color")) out["color"] = String.format(Locale.ROOT, "#%06X", parsedPatch.getColorRgb("color", 0xFFFFFF) and 0xFFFFFF)
                    return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                }
                if (verb !in setOf("self", "push", "player", "here", "pos")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf(verb))
                }
                out["op"] = "push"
                val tail = stripCommandRoutingTokens(trimmed, setOf("surface2d", "danmaku"), setOf("self", "push", "here", "all", "player", "players", "pos"))
                val parsed = V7FlatSpecParser.parse(tail, Surface2DCommands.SPEC_SCHEMA)
                if (parsed.unknownKeys().isNotEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf(parsed.unknownKeys().first()))
                }
                var tf = StudioTransform2D(0.5, 0.35, "center", 1.0, 0.0)
                if (parsed.has("pos")) tf = tf.copy(anchor = parsed.getString("pos", tf.anchor))
                if (parsed.has("rx")) tf = tf.copy(x = parsed.getDouble("rx", tf.x).coerceIn(0.0, 1.0))
                if (parsed.has("ry")) tf = tf.copy(y = parsed.getDouble("ry", tf.y).coerceIn(0.0, 1.0))
                if (parsed.has("scale")) tf = tf.copy(scale = parsed.getRangeOrDouble("scale", tf.scale).coerceIn(0.4, 2.5))
                if (parsed.has("angle")) tf = tf.copy(angle = parsed.getRangeOrDouble("angle", tf.angle).coerceIn(-45.0, 45.0))
                out["transform"] = tf
                val free = parsed.freeText().trim()
                val rawTitle = if (parsed.has("title")) parsed.getString("title", "") else free
                if (rawTitle.isNotEmpty()) out["title"] = rawTitle
                if (parsed.has("sub")) out["sub"] = parsed.getString("sub", "")
                if (parsed.has("preset")) out["preset"] = parsed.getString("preset", "")
                if (parsed.has("key")) out["slotId"] = sanitizeSlotId(parsed.getString("key", "studio_hud"))
                if (parsed.has("color")) out["color"] = String.format(Locale.ROOT, "#%06X", parsed.getColorRgb("color", 0xFFFFFF) and 0xFFFFFF)
                if (parsed.has("subColor")) out["subColor"] = String.format(Locale.ROOT, "#%06X", parsed.getColorRgb("subColor", 0xB8C2CC) and 0xFFFFFF)
                if (parsed.has("stay")) out["stay"] = (parsed.getDurationMs("stay", 4000) / 1000.0).coerceIn(1.0, 30.0)
                if (parsed.has("fadeStyle")) out["fadeStyle"] = parsed.getString("fadeStyle", "shrink")
                if (parsed.has("shakeMode")) out["shakeMode"] = parsed.getString("shakeMode", "none")
                if (parsed.has("outlineMode")) out["outlineMode"] = parsed.getString("outlineMode", "none")
                if (parsed.has("typewriter")) out["typewriter"] = parsed.getBoolean("typewriter", false)
                if (parsed.has("lifeMode")) out["lifeMode"] = parsed.getString("lifeMode", "timed")
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }
            return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values
    }

    internal object Surface2DBlockStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "surface2d.block"
        override val moduleId: String = "epiphy_surface2d"
        override val sortOrder: Int = 120
        override val titleKey: String = "epiphy_surface2d.studio.block.title"
        override val subtitleKey: String = "epiphy_surface2d.studio.block.sub"
        override val v7OnTarget: String = "surface2d.block"
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(
            StudioPreviewCapability.MINI_3D_VIEWPORT,
            StudioPreviewCapability.WORLD_LIVE_PREVIEW
        )

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_surface2d.studio.block.param.op",
                options = listOf(
                    PanelChoiceOption("bind", "epiphy_surface2d.studio.block.op.bind"),
                    PanelChoiceOption("unbind", "epiphy_surface2d.studio.block.op.unbind")
                ),
                defaultOptionId = "bind"
            ),
            StudioParamSpec.BlockRef("target", "epiphy_surface2d.studio.block.param.target", "minecraft:stone"),
            StudioParamSpec.Text("title", "epiphy_surface2d.studio.block.param.title", "BLOCK STATUS", 128),
            StudioParamSpec.Choice(
                paramId = "face",
                labelKey = "epiphy_surface2d.studio.block.param.face",
                options = listOf(
                    PanelChoiceOption("center", "epiphy_surface2d.studio.block.face.billboard"),
                    PanelChoiceOption("vertical", "epiphy_surface2d.studio.block.face.vertical"),
                    PanelChoiceOption("fixed", "epiphy_surface2d.studio.block.face.fixed")
                ),
                defaultOptionId = "center"
            ),
            StudioParamSpec.Choice(
                paramId = "conflictMode",
                labelKey = "epiphy_surface2d.studio.block.param.conflictMode",
                options = listOf(
                    PanelChoiceOption("merge", "epiphy_surface2d.studio.block.conflict.merge"),
                    PanelChoiceOption("overlap", "epiphy_surface2d.studio.block.conflict.overlap"),
                    PanelChoiceOption("nearest", "epiphy_surface2d.studio.block.conflict.nearest"),
                    PanelChoiceOption("latest", "epiphy_surface2d.studio.block.conflict.latest"),
                    PanelChoiceOption("stagger", "epiphy_surface2d.studio.block.conflict.stagger")
                ),
                defaultOptionId = "merge"
            ),
            StudioParamSpec.Range("range", "epiphy_surface2d.studio.block.param.range", 4.0, 64.0, 2.0, " block", 24.0),
            StudioParamSpec.Range("interval", "epiphy_surface2d.studio.block.param.interval", 1.0, 60.0, 1.0, " s", 5.0),
            StudioParamSpec.Range("scale", "epiphy_surface2d.studio.block.param.scale", 0.5, 2.5, 0.1, "x", 1.0),
            StudioParamSpec.Color("color", "epiphy_surface2d.studio.param.color", "#D65A31"),
            StudioParamSpec.Toggle("seeThrough", "epiphy_surface2d.studio.block.param.seeThrough", false),
            StudioParamSpec.Toggle("clearOnBreak", "epiphy_surface2d.studio.block.param.clearOnBreak", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "bind"
            return if (op == "unbind") spec.paramId == "op" || spec.paramId == "target" else true
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            if (formatId == "cmd" || formatId == "define") {
                return "epiphy_surface2d.studio.export.blockBindOnlyReason" to emptyList()
            }
            return null
        }

        private fun sanitizeBlockId(raw: String?): String {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return "minecraft:stone"
            val rl = net.minecraft.resources.ResourceLocation.tryParse(clean) ?: return "minecraft:stone"
            return if (rl.namespace.isNotEmpty() && rl.path.isNotEmpty()) rl.toString() else "minecraft:stone"
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val op = if ((values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) == "unbind") "unbind" else "bind"
            val target = sanitizeBlockId(values["target"] as? String)
            val programId = "studio:surface2d/${target.replace(':', '/')}"
            val qProg = com.google.gson.JsonPrimitive(programId).toString()

            if (op == "unbind") {
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "unbind", target, emptyMap())
                val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
            }

            val title = (values["title"] as? String).orEmpty()
            val face = (values["face"] as? String) ?: "center"
            val conflictMode = (values["conflictMode"] as? String) ?: "merge"
            val range = ((values["range"] as? Number)?.toDouble() ?: 24.0).coerceIn(4.0, 64.0)
            val interval = ((values["interval"] as? Number)?.toDouble() ?: 5.0).coerceIn(1.0, 60.0)
            val scale = ((values["scale"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.5, 2.5)
            val color = V7Values.color((values["color"] as? String) ?: "#D65A31")
            val seeThrough = (values["seeThrough"] as? Boolean) ?: false
            val clearOnBreak = (values["clearOnBreak"] as? Boolean) ?: true
            val v7 = V7CanonicalExporter.exportStepJson(
                v7OnTarget, "bind", target,
                mapOf(
                    "surface" to V7TypedValue.Text("world_plane"),
                    "billboard" to V7TypedValue.Text(face),
                    "conflictMode" to V7TypedValue.Text(conflictMode),
                    "radius" to V7TypedValue.WorldLength(range),
                    "interval" to V7Values.seconds(interval),
                    "scale" to V7TypedValue.Scalar(scale),
                    "color" to color,
                    "seeThrough" to V7TypedValue.Flag(seeThrough),
                    "clearOnBreak" to V7TypedValue.Flag(clearOnBreak),
                    "title" to V7TypedValue.Text(title)
                )
            )
            val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
        }

        override fun triggerPreview(values: Map<String, Any>): PanelActionFeedback {
            val op = ((values["op"] as? String) ?: "bind").trim().lowercase(Locale.ROOT)
            if (op == "unbind") {
                stopPreview()
                return PanelActionFeedback(true, "epiphy_surface2d.studio.toast.previewStopped")
            }
            val mc = Minecraft.getInstance()
            val player = mc.player ?: return PanelActionFeedback(false, "epiphy_surface2d.studio.toast.needWorld")
            val level = mc.level ?: return PanelActionFeedback(false, "epiphy_surface2d.studio.toast.needWorld")
            val hit = mc.hitResult
            val (wx, wy, wz) = if (hit is net.minecraft.world.phys.BlockHitResult && hit.type == net.minecraft.world.phys.HitResult.Type.BLOCK) {
                val bp = hit.blockPos
                Triple(bp.x + 0.5, bp.y + 1.25, bp.z + 0.5)
            } else {
                val look = player.lookAngle
                Triple(player.x + look.x * 2.5, player.y + 1.4, player.z + look.z * 2.5)
            }
            val envMap = linkedMapOf<String, Any?>(
                "action" to "push",
                "surface" to "world_plane",
                "namespace" to STUDIO_PREVIEW_NAMESPACE,
                "group" to "studio_block",
                "slotId" to "studio_block_preview",
                "key" to "studio_block_preview",
                "dimension" to level.dimension().location().toString(),
                "worldX" to wx,
                "worldY" to wy,
                "worldZ" to wz,
                "billboard" to ((values["face"] as? String) ?: "center"),
                "scale" to ((values["scale"] as? Number)?.toDouble() ?: 1.0),
                "color" to ((values["color"] as? String) ?: "#D65A31"),
                "seeThrough" to ((values["seeThrough"] as? Boolean) ?: false),
                "stay" to "5 s",
                "title" to ((values["title"] as? String) ?: "BLOCK STATUS").ifBlank { "BLOCK STATUS" }
            )
            Surface2DClientEngine.enqueueEnvelope(Surface2DEnvelopeParser.parsePureEnvelope(envMap))
            return PanelActionFeedback(true, "epiphy_surface2d.studio.toast.blockPreviewStarted")
        }

        override fun stopPreview() {
            Surface2DClientEngine.clearByOwnerNamespace(STUDIO_PREVIEW_NAMESPACE)
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val obj = parseStudioJsonOrNull(rawText.trim()) ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val stepNode = resolveStepNodeForCap(obj, "surface2d.block")
            val stepOrPreset = extractStepParamsOrPreset(obj, "surface2d.block") ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()
            if (stepNode != null) {
                val rawOp = stepNode.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (rawOp !in setOf("bind", "unbind")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_surface2d.studio.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
                }
                out["op"] = rawOp
            } else {
                out["op"] = "bind"
            }
            (stepOrPreset["_target"] ?: stepOrPreset["target"])?.toString()?.let { out["target"] = sanitizeBlockId(it) }
            stepOrPreset["title"]?.toString()?.let { out["title"] = it }
            stepOrPreset["billboard"]?.toString()?.let { out["face"] = it }
            stepOrPreset["conflictMode"]?.toString()?.let { out["conflictMode"] = it }
            parseNumericScalarOrAngle(stepOrPreset["radius"])?.let { out["range"] = it.coerceIn(4.0, 64.0) }
            parseDurationSec(stepOrPreset["interval"])?.let { out["interval"] = it.coerceIn(1.0, 60.0) }
            parseNumericScalarOrAngle(stepOrPreset["scale"])?.let { out["scale"] = it.coerceIn(0.5, 2.5) }
            stepOrPreset["color"]?.toString()?.let { out["color"] = it }
            (stepOrPreset["seeThrough"] as? Boolean)?.let { out["seeThrough"] = it }
            (stepOrPreset["clearOnBreak"] as? Boolean)?.let { out["clearOnBreak"] = it }
            return if (out.isEmpty()) dev.epiphy.api.panel.StudioImportOutcome.Unmatched else dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values
    }

    private fun parseStudioJsonOrNull(text: String): com.google.gson.JsonObject? = runCatching {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            return@runCatching com.google.gson.JsonParser.parseString(trimmed).asJsonObject
        }
        val match = Regex("""^Epiphy(?:Native|ControlBus)\.(?:upsertV7Program|submitV7Program|loadV7Program|upsertV7|submitV7)\(\s*(\{[\s\S]*\})\s*\)\s*;?$""")
            .matchEntire(trimmed)
        if (match != null) {
            return@runCatching com.google.gson.JsonParser.parseString(match.groupValues[1]).asJsonObject
        }
        null
    }.getOrNull()

    private fun resolveStepNodeForCap(root: com.google.gson.JsonObject, capability: String): com.google.gson.JsonObject? {
        if (root.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == capability) return root
        val runArr = root.get("run")?.takeIf { it.isJsonArray }?.asJsonArray
        if (runArr != null && runArr.size() > 0) {
            val first = runArr[0]?.takeIf { it.isJsonObject }?.asJsonObject
            if (first?.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == capability) return first
        }
        return null
    }

    private fun extractPresetNodeForCap(root: com.google.gson.JsonObject, capability: String): com.google.gson.JsonObject? {
        val presets = root.getAsJsonObject("define")?.getAsJsonObject("presets") ?: return null
        for ((_, el) in presets.entrySet()) {
            val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (pObj.get("capability")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == capability) return pObj
        }
        return null
    }

    private fun extractStepParamsOrPreset(root: com.google.gson.JsonObject, capability: String): Map<String, Any>? {
        val out = LinkedHashMap<String, Any>()
        fun absorbJsonObj(obj: com.google.gson.JsonObject) {
            for ((k, el) in obj.entrySet()) {
                if (el.isJsonPrimitive) {
                    val p = el.asJsonPrimitive
                    when {
                        p.isBoolean -> out[k] = p.asBoolean
                        p.isNumber -> out[k] = p.asDouble
                        p.isString -> out[k] = p.asString
                    }
                }
            }
        }
        val on = root.get("on")?.asString?.trim()
        if (on == capability) {
            root.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["_target"] = it }
            root.getAsJsonObject("params")?.let(::absorbJsonObj)
            return out
        }
        val runArr = root.getAsJsonArray("run")
        if (runArr != null && runArr.size() > 0) {
            val first = runArr[0]?.asJsonObject
            if (first != null && first.get("on")?.asString?.trim() == capability) {
                first.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["_target"] = it }
                first.getAsJsonObject("params")?.let(::absorbJsonObj)
                return out
            }
        }
        val presets = root.getAsJsonObject("define")?.getAsJsonObject("presets")
        if (presets != null) {
            for ((_, el) in presets.entrySet()) {
                val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (pObj.get("capability")?.asString?.trim() == capability) {
                    absorbJsonObj(pObj)
                    return out
                }
            }
        }
        return null
    }

    private fun parseNumericScalarOrAngle(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun parseDurationSec(raw: Any?): Double? {
        if (raw is Number) return raw.toDouble().takeIf { it.isFinite() }
        val s = raw?.toString()?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.div(1000.0)
            s.endsWith("tick") -> s.removeSuffix("tick").trim().toDoubleOrNull()?.div(20.0)
            s.endsWith("t") -> s.removeSuffix("t").trim().toDoubleOrNull()?.div(20.0)
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()
            else -> s.toDoubleOrNull()
        }?.takeIf { it.isFinite() }
    }

    private fun stripCommandRoutingTokens(cmd: String, moduleAliases: Set<String>, subVerbs: Set<String>): String {
        val tokens = cmd.trim().removePrefix("/").split(Regex("""\s+""")).toMutableList()
        if (tokens.firstOrNull()?.equals("epiphy", ignoreCase = true) == true) tokens.removeAt(0)
        if (tokens.firstOrNull()?.lowercase(java.util.Locale.ROOT) in moduleAliases) tokens.removeAt(0)
        if (tokens.firstOrNull()?.lowercase(java.util.Locale.ROOT) in subVerbs) {
            val verb = tokens.removeAt(0).lowercase(java.util.Locale.ROOT)
            if (verb == "here" && tokens.isNotEmpty() && tokens.first().toDoubleOrNull() != null) {
                tokens.removeAt(0)
            } else if (verb == "pos") {
                repeat(5) { if (tokens.isNotEmpty()) tokens.removeAt(0) }
            }
        }
        return tokens.joinToString(" ")
    }
}
