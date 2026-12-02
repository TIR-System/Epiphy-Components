// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.logging.LogUtils
import dev.epiphy.api.perf.PerfSubsystemProvider
import dev.epiphy.api.perf.SubsystemLatencySnapshot
import dev.epiphy.client.config.EpiphyConfigScreen
import dev.epiphy.client.config.EpiphyConfigSectionBuilder
import dev.epiphy.client.config.EpiphyConfigSectionContributor
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.shader.EpiphyCoreShaders
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.EpiphySurface2DMod
import dev.epiphy.surface2d.client.compat.Surface2DCompatModule
import dev.epiphy.surface2d.client.fbo.FboCachePool
import dev.epiphy.surface2d.client.fbo.SurfaceFboCompositor
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.epiphy.surface2d.client.world.WorldPlaneInteraction
import dev.epiphy.surface2d.config.Surface2DConfig
import dev.epiphy.surface2d.config.Surface2DConfig.TextOutlineQuality
import dev.epiphy.surface2d.v7.Surface2DClientBridgeHooks
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.packs.resources.ResourceManagerReloadListener
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent
import java.util.Locale
import java.util.ServiceLoader

/**
 * `epiphy-surface2d` 客户端初始化入口。
 *
 * 负责向 `epiphy-core` 注册配置分区、五元组遥测采样源、`epiphy:ui_masked_fill` 核心着色器与客户端全载体合成引擎 [Surface2DClientEngine]，
 * 并在检测到 ModernUI 安装时启用 SDF 字形捕获适配层。
 */
object EpiphySurface2DClientBootstrap {
    private val LOGGER = LogUtils.getLogger()

    private val fboPoolLazy = lazy { FboCachePool() }
    val sharedFboPool: FboCachePool get() = fboPoolLazy.value

    private val fboCompositorLazy = lazy { SurfaceFboCompositor(sharedFboPool) }
    val sharedFboCompositor: SurfaceFboCompositor get() = fboCompositorLazy.value

    private var fboPurgeTickCounter: Int = 0

    private object Surface2DConfigContributor : EpiphyConfigSectionContributor {
        override val sectionId: String = "surface2d"
        override val sortOrder: Int = 100
        override val categoryTitleKey: String = "epiphy_surface2d.config.category"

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

        override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
            builder.addBoolean("epiphy_surface2d.config.enableSurface2D", { draftSurface2D }) { draftSurface2D = it }
            builder.addBoolean("epiphy_surface2d.config.enableNativeTextBatcher", { draftNativeTextBatcher }) { draftNativeTextBatcher = it }
            builder.addCycle(
                translationKey = "epiphy_surface2d.config.textOutlineQuality",
                getter = { draftOutlineQuality },
                nextValue = { it.next() },
                formatter = ::formatOutlineQualityLabel,
                setter = { draftOutlineQuality = it }
            )
            builder.addBoolean("epiphy_surface2d.config.enableFboCache", { draftFboCache }) { draftFboCache = it }
            builder.addBoolean("epiphy_surface2d.config.enableGuiTextureRemap", { draftGuiTextureRemap }) { draftGuiTextureRemap = it }
            builder.addRangeSlider(
                translationKey = "epiphy_surface2d.config.surface2DFrameBudgetMs",
                minVal = 0.5,
                maxVal = 16.0,
                step = 0.25,
                initial = draftFrameBudgetMs,
                formatter = { v -> String.format(Locale.ROOT, "%.2f ms", v) },
                onChange = { draftFrameBudgetMs = it }
            )
        }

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

        private fun formatOutlineQualityLabel(q: TextOutlineQuality): Component {
            val color = when (q) {
                TextOutlineQuality.HIGH -> ChatFormatting.AQUA
                TextOutlineQuality.BALANCED -> ChatFormatting.GREEN
                TextOutlineQuality.PERFORMANCE -> ChatFormatting.YELLOW
                TextOutlineQuality.OFF -> ChatFormatting.GRAY
            }
            return BusMessages.ui(q.translationKey).withStyle(color)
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
        GuiInterceptionHooks.registerForgeEvents(forgeBus)
        Surface2DClientEngine.initClient(forgeBus)
        forgeBus.addListener(::onClientLoggingOut)
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onRenderTick)

        EpiphyConfigSectionRegistry.register(Surface2DConfigContributor)
        EpiphyRenderPerfReporter.registerSubsystem(Surface2DPerfProvider)

        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent -> EpiphyConfigScreen(parent, focusSectionId = "surface2d") }
        }

        Surface2DConfig.addSyncListener(::applyConfigNow)
        applyConfigNow()

        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO, sharedFboPool)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_FBO_COMPOSITOR, sharedFboCompositor)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_GUI_HOOKS, GuiInterceptionHooks.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL, NativeSurface2DAccelerator.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_WORLD_RAYCAST, WorldPlaneInteraction)
    }

    private fun applyConfigNow() {
        if (!Surface2DConfig.fboCacheEnabled && fboPoolLazy.isInitialized()) {
            val mc = runCatching { net.minecraft.client.Minecraft.getInstance() }.getOrNull()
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
                "[EpiphySurface2D] Initialized standalone 2D surface module v{} (compat={}).",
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
        fboPurgeTickCounter++
        if (fboPurgeTickCounter >= 200) {
            fboPurgeTickCounter = 0
            if (fboPoolLazy.isInitialized() && RenderSystem.isOnRenderThread()) {
                sharedFboPool.purgeIdle()
            }
        }
    }

    private fun onClientLoggingOut(event: ClientPlayerNetworkEvent.LoggingOut) {
        Surface2DClientEngine.clearAll()
        GuiInterceptionHooks.clearAllTextureRemaps()
        NativeSurface2DAccelerator.INSTANCE.clearResourceCache()
        if (fboPoolLazy.isInitialized() && RenderSystem.isOnRenderThread()) {
            sharedFboPool.destroyAll()
        }
    }
}
