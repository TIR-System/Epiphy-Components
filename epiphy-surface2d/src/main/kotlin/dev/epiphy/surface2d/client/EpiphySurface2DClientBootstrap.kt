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
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7TypedValue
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
import dev.epiphy.surface2d.config.Surface2DConfig
import dev.epiphy.surface2d.config.Surface2DConfig.TextOutlineQuality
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
        ControlPanelRegistry.registerStudioTarget(Surface2DBlockStudioTarget)
        ControlPanelRegistry.registerSection(Surface2DPanelContributor)
        EpiphyConfigSectionRegistry.register(EpiphyPanelHostBridge.adaptToLegacySection(Surface2DPanelContributor))
        EpiphyPanelHostBridge.preferredPanelScreenFactory = { parent, focusSectionId ->
            EpiphyControlPanelScreen(parent, initialFocusSectionId = focusSectionId)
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

    private object Surface2DBlockStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "surface2d.block"
        override val moduleId: String = "epiphy_surface2d"
        override val sortOrder: Int = 120
        override val titleKey: String = "epiphy_surface2d.studio.block.title"
        override val subtitleKey: String = "epiphy_surface2d.studio.block.sub"
        override val v7OnTarget: String = "surface2d.block"

        private val params = listOf(
            StudioParamSpec.Text("target", "epiphy_surface2d.studio.block.param.target", "minecraft:stone"),
            StudioParamSpec.Text("title", "epiphy_surface2d.studio.block.param.title", "BLOCK STATUS"),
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
            StudioParamSpec.Range("range", "epiphy_surface2d.studio.block.param.range", 4.0, 64.0, 2.0, " block", 24.0),
            StudioParamSpec.Range("scale", "epiphy_surface2d.studio.block.param.scale", 0.5, 2.5, 0.1, "x", 1.0),
            StudioParamSpec.Toggle("seeThrough", "epiphy_surface2d.studio.block.param.seeThrough", false)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val target = requireNotNull(net.minecraft.resources.ResourceLocation.tryParse((values["target"] as? String).orEmpty().trim())).toString()
            val title = (values["title"] as? String).orEmpty()
            val v7 = V7CanonicalExporter.exportStepJson(
                v7OnTarget, "bind", target,
                mapOf(
                    "surface" to V7TypedValue.Text("world_plane"),
                    "billboard" to V7TypedValue.Text((values["face"] as? String) ?: "center"),
                    "radius" to V7TypedValue.WorldLength((values["range"] as? Number)?.toDouble() ?: 24.0),
                    "scale" to V7TypedValue.Scalar((values["scale"] as? Number)?.toDouble() ?: 1.0),
                    "seeThrough" to V7TypedValue.Flag((values["seeThrough"] as? Boolean) ?: false),
                    "title" to V7TypedValue.Text(title)
                )
            )
            val programId = "studio:surface2d/${target.replace(':', '/')}"
            val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: "$programId", run: [$v7] });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs)
        }
    }
}
