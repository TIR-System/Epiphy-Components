// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.logging.LogUtils
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7Values
import dev.epiphy.api.perf.PerfSubsystemProvider
import dev.epiphy.api.perf.SubsystemLatencySnapshot
import dev.epiphy.client.config.EpiphyConfigScreen
import dev.epiphy.client.config.EpiphyConfigSectionBuilder
import dev.epiphy.client.config.EpiphyConfigSectionContributor
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.fx3d.EpiphyFx3DMod
import dev.epiphy.fx3d.client.world.Fx3DWorldClientEngine
import dev.epiphy.fx3d.config.Fx3DConfig
import dev.epiphy.fx3d.item.Item3DRenderHooks
import dev.epiphy.fx3d.item.NativeItem3DBridge
import dev.epiphy.fx3d.item.NativeItem3DEngine
import dev.epiphy.fx3d.item.ProceduralItemMeshBuilder
import dev.epiphy.fx3d.v7.Fx3DClientBridgeHooks
import dev.epiphy.fx3d.world.NativeWorld3DBatchRenderer
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.server.packs.resources.ResourceManagerReloadListener
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent
import java.util.Locale

/**
 * `epiphy-fx3d` 客户端初始化入口。
 *
 * 负责向 `epiphy-core` 注册 3D 配置分区、五元组遥测提供者与 KubeJS 桥接门面，并在客户端就绪与资源重载阶段绑定待处理物品三维图层。
 *
 * 已知边界：
 * - 本对象仅在物理客户端 `Dist.CLIENT` 经 `runForDist` 隔离加载；
 * - `fx3d` 尚未接入 `StudioTargetDescriptor` 声明式控制面板编排，当前在控制面板中仅注册模块短名与健康检查本地化标签。
 */
object EpiphyFx3DClientBootstrap {
    private val LOGGER = LogUtils.getLogger()

    /**
     * 面向原生调用方与脚本层暴露的世界 3D 批渲染网关实例。
     */
    object World3DBridge {
        fun isEnabled(): Boolean = Fx3DConfig.world3DEnabled

        fun acquireEmissiveBuffer(bs: MultiBufferSource?) =
            NativeWorld3DBatchRenderer.acquireEmissiveBuffer(bs)

        fun acquireWorldBuffer(bs: MultiBufferSource?, texturePath: String?, blendMode: String?, seeThrough: Boolean) =
            NativeWorld3DBatchRenderer.acquireWorldBuffer(bs, texturePath, blendMode, seeThrough)

        fun flushEmissiveBuffer(bs: MultiBufferSource?) =
            NativeWorld3DBatchRenderer.flushEmissiveBuffer(bs)

        fun flushWorldBuffer(bs: MultiBufferSource?, texturePath: String?, blendMode: String?, seeThrough: Boolean) =
            NativeWorld3DBatchRenderer.flushWorldBuffer(bs, texturePath, blendMode, seeThrough)

        fun resolveEntityPos(uuidStr: String?, partialTick: Float): DoubleArray? {
            if (uuidStr.isNullOrBlank()) return null
            val out = DoubleArray(3)
            return if (NativeWorld3DBatchRenderer.resolveEntityInterpolatedPos(uuidStr, partialTick, out)) out else null
        }

        fun emitRing(
            poseStack: PoseStack?, vc: VertexConsumer?,
            ox: Float, oy: Float, oz: Float,
            tiltX: Float, rotY: Float, tiltZ: Float,
            radius: Float, width: Float, segments: Int,
            rgbHex: Int, alpha: Float
        ) = NativeWorld3DBatchRenderer.emitRing(poseStack, vc, ox, oy, oz, tiltX, rotY, tiltZ, radius, width, segments, rgbHex, alpha)

        fun emitBeam(
            poseStack: PoseStack?, vc: VertexConsumer?,
            ox: Float, oy: Float, oz: Float,
            tiltX: Float, rotY: Float, tiltZ: Float,
            height: Float, width: Float,
            rgbHex: Int, alpha: Float
        ) = NativeWorld3DBatchRenderer.emitBeam(poseStack, vc, ox, oy, oz, tiltX, rotY, tiltZ, height, width, rgbHex, alpha)

        fun emitHelix(
            poseStack: PoseStack?, vc: VertexConsumer?,
            ox: Float, oy: Float, oz: Float,
            tiltX: Float, rotY: Float, tiltZ: Float,
            radius: Float, height: Float, width: Float, segments: Int, turns: Float,
            rgbHex: Int, alpha: Float
        ) = NativeWorld3DBatchRenderer.emitHelix(poseStack, vc, ox, oy, oz, tiltX, rotY, tiltZ, radius, height, width, segments, turns, rgbHex, alpha)

        fun emitSphere(
            poseStack: PoseStack?, vc: VertexConsumer?,
            ox: Float, oy: Float, oz: Float,
            tiltX: Float, rotY: Float, tiltZ: Float,
            radius: Float, segments: Int,
            rgbHex: Int, alpha: Float
        ) = NativeWorld3DBatchRenderer.emitSphere(poseStack, vc, ox, oy, oz, tiltX, rotY, tiltZ, radius, segments, rgbHex, alpha)
    }

    private object Fx3DConfigContributor : EpiphyConfigSectionContributor {
        override val sectionId: String = "fx3d"
        override val sortOrder: Int = 200
        override val categoryTitleKey: String = "epiphy_fx3d.config.category"

        private var draftItem3D: Boolean = true
        private var draftItem3DOverlays: Boolean = true
        private var draftItem3DGeometry: Boolean = true
        private var draftItem3DGuiScale: Double = 1.0
        private var draftWorld3D: Boolean = true

        override fun loadDrafts() {
            draftItem3D = Fx3DConfig.item3DEnabled
            draftItem3DOverlays = Fx3DConfig.item3DOverlaysEnabled
            draftItem3DGeometry = Fx3DConfig.item3DGeometryEnabled
            draftItem3DGuiScale = Fx3DConfig.item3DGuiScale.toDouble()
            draftWorld3D = Fx3DConfig.world3DEnabled
        }

        override fun resetDraftsToDefault() {
            draftItem3D = true
            draftItem3DOverlays = true
            draftItem3DGeometry = true
            draftItem3DGuiScale = 1.0
            draftWorld3D = true
        }

        override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
            builder.addBoolean("epiphy_fx3d.config.enableItem3D", { draftItem3D }) { draftItem3D = it }
            builder.addBoolean("epiphy_fx3d.config.enableItem3DOverlays", { draftItem3DOverlays }) { draftItem3DOverlays = it }
            builder.addBoolean("epiphy_fx3d.config.enableItem3DGeometry", { draftItem3DGeometry }) { draftItem3DGeometry = it }
            builder.addRangeSlider(
                translationKey = "epiphy_fx3d.config.item3DGuiScale",
                minVal = 0.25,
                maxVal = 2.0,
                step = 0.05,
                initial = draftItem3DGuiScale,
                formatter = { v -> String.format(Locale.ROOT, "%.2fx", v) },
                onChange = { draftItem3DGuiScale = it }
            )
            builder.addBoolean("epiphy_fx3d.config.enableWorld3D", { draftWorld3D }) { draftWorld3D = it }
        }

        override fun commitAndSave() {
            applyFxSettings(draftItem3D, draftItem3DOverlays, draftItem3DGeometry, draftItem3DGuiScale, draftWorld3D)
        }
    }

    private object Fx3DPanelSectionContributor : PanelSectionContributor {
        override val sectionId: String = "fx3d"
        override val moduleId: String = "epiphy_fx3d"
        override val indexBadge: String = "FX3D-01"
        override val sortOrder: Int = 200
        override val titleKey: String = "epiphy_fx3d.config.category"
        override val subtitleKey: String = "epiphy_fx3d.panel.sectionSub"

        private var dItem3D: Boolean = true
        private var dOverlays: Boolean = true
        private var dGeometry: Boolean = true
        private var dGuiScale: Double = 1.0
        private var dWorld3D: Boolean = true

        override fun loadDrafts() {
            dItem3D = Fx3DConfig.item3DEnabled
            dOverlays = Fx3DConfig.item3DOverlaysEnabled
            dGeometry = Fx3DConfig.item3DGeometryEnabled
            dGuiScale = Fx3DConfig.item3DGuiScale.toDouble()
            dWorld3D = Fx3DConfig.world3DEnabled
        }

        override fun resetDraftsToDefault() {
            dItem3D = true
            dOverlays = true
            dGeometry = true
            dGuiScale = 1.0
            dWorld3D = true
        }

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.Toggle(
                id = "fx3d.enableItem3D",
                labelKey = "epiphy_fx3d.config.enableItem3D",
                tooltipKey = "epiphy_fx3d.config.enableItem3D.tooltip",
                defaultValue = true,
                getter = { dItem3D },
                setter = { dItem3D = it }
            ),
            PanelControlItem.Toggle(
                id = "fx3d.enableItem3DOverlays",
                labelKey = "epiphy_fx3d.config.enableItem3DOverlays",
                tooltipKey = "epiphy_fx3d.config.enableItem3DOverlays.tooltip",
                defaultValue = true,
                getter = { dOverlays },
                setter = { dOverlays = it }
            ),
            PanelControlItem.Toggle(
                id = "fx3d.enableItem3DGeometry",
                labelKey = "epiphy_fx3d.config.enableItem3DGeometry",
                tooltipKey = "epiphy_fx3d.config.enableItem3DGeometry.tooltip",
                defaultValue = true,
                getter = { dGeometry },
                setter = { dGeometry = it }
            ),
            PanelControlItem.RangeNumber(
                id = "fx3d.item3DGuiScale",
                labelKey = "epiphy_fx3d.config.item3DGuiScale",
                tooltipKey = "epiphy_fx3d.config.item3DGuiScale.tooltip",
                min = 0.25,
                max = 2.0,
                step = 0.05,
                unitSuffix = "x",
                defaultValue = 1.0,
                getter = { dGuiScale },
                setter = { dGuiScale = it.coerceIn(0.25, 2.0) }
            ),
            PanelControlItem.Toggle(
                id = "fx3d.enableWorld3D",
                labelKey = "epiphy_fx3d.config.enableWorld3D",
                tooltipKey = "epiphy_fx3d.config.enableWorld3D.tooltip",
                defaultValue = true,
                getter = { dWorld3D },
                setter = { dWorld3D = it }
            )
        )

        override fun commitAndSave() {
            applyFxSettings(dItem3D, dOverlays, dGeometry, dGuiScale, dWorld3D)
        }
    }

    private fun applyFxSettings(item: Boolean, overlays: Boolean, geometry: Boolean, guiScale: Double, world: Boolean) {
        val scale = guiScale.coerceIn(0.25, 2.0)
        if (Fx3DConfig.CLIENT_SPEC.isLoaded) {
            Fx3DConfig.CLIENT.enableItem3D.set(item)
            Fx3DConfig.CLIENT.enableItem3DOverlays.set(overlays)
            Fx3DConfig.CLIENT.enableItem3DGeometry.set(geometry)
            Fx3DConfig.CLIENT.item3DGuiScale.set(scale)
            Fx3DConfig.CLIENT.enableWorld3D.set(world)
            Fx3DConfig.saveAndSync()
        } else {
            Fx3DConfig.item3DEnabled = item
            Fx3DConfig.item3DOverlaysEnabled = overlays
            Fx3DConfig.item3DGeometryEnabled = geometry
            Fx3DConfig.item3DGuiScale = scale.toFloat()
            Fx3DConfig.world3DEnabled = world
        }
    }

    private object Fx3DWorldStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "fx3d.world"
        override val moduleId: String = "epiphy_fx3d"
        override val sortOrder: Int = 200
        override val titleKey: String = "epiphy_fx3d.studio.world.title"
        override val subtitleKey: String = "epiphy_fx3d.studio.world.sub"
        override val v7OnTarget: String = "fx3d.world"

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "shape",
                labelKey = "epiphy_fx3d.studio.param.shape",
                options = listOf(
                    PanelChoiceOption("ring", "epiphy_fx3d.studio.shape.ring"),
                    PanelChoiceOption("beam", "epiphy_fx3d.studio.shape.beam"),
                    PanelChoiceOption("helix", "epiphy_fx3d.studio.shape.helix"),
                    PanelChoiceOption("sphere", "epiphy_fx3d.studio.shape.sphere"),
                    PanelChoiceOption("shockwave", "epiphy_fx3d.studio.shape.shockwave"),
                    PanelChoiceOption("poly_ring", "epiphy_fx3d.studio.shape.polyRing")
                ),
                defaultOptionId = "ring"
            ),
            StudioParamSpec.Text("color", "epiphy_fx3d.studio.param.color", "#4BA8D8", 7),
            StudioParamSpec.Range("radius", "epiphy_fx3d.studio.param.radius", 0.5, 16.0, 0.5, " block", 2.5),
            StudioParamSpec.Range("height", "epiphy_fx3d.studio.param.height", 0.5, 24.0, 0.5, " block", 4.0),
            StudioParamSpec.Range("stay", "epiphy_fx3d.studio.param.stay", 1.0, 30.0, 1.0, " s", 5.0),
            StudioParamSpec.Toggle("seeThrough", "epiphy_fx3d.studio.param.seeThrough", false)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val shape = (values["shape"] as? String) ?: "ring"
            val radius = (values["radius"] as? Number)?.toDouble() ?: 2.5
            val height = (values["height"] as? Number)?.toDouble() ?: 4.0
            val stay = (values["stay"] as? Number)?.toDouble() ?: 5.0
            val seeThrough = (values["seeThrough"] as? Boolean) ?: false
            val rStr = String.format(Locale.ROOT, "%.1f", radius)
            val hStr = String.format(Locale.ROOT, "%.1f", height)
            val sStr = String.format(Locale.ROOT, "%.0f", stay)
            val color = V7Values.color((values["color"] as? String) ?: "#4BA8D8")
            val v7 = V7CanonicalExporter.exportStepJson(
                v7OnTarget, "emit",
                mapOf(
                    "kind" to V7TypedValue.Text(shape),
                    "radius" to V7TypedValue.WorldLength(radius),
                    "height" to V7TypedValue.WorldLength(height),
                    "duration" to V7Values.seconds(stay),
                    "color" to color,
                    "seeThrough" to V7TypedValue.Flag(seeThrough)
                )
            )
            val hex = color.toHexString()
            val flat = "/epiphy fx3d here $shape radius=$rStr height=$hStr stay=${sStr}s color=$hex seeThrough=$seeThrough"
            val kjs = """EpiphyFX3D.sendNear(level, pos.x, pos.y, pos.z, 96, { kind: "$shape", radius: $rStr, height: $hStr, duration: "${sStr}s", color: "$hex", seeThrough: $seeThrough });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs)
        }
    }

    private object Fx3DPointPresetStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "fx3d.point_instance"
        override val moduleId = "epiphy_fx3d"
        override val sortOrder = 210
        override val titleKey = "epiphy_fx3d.studio.point.title"
        override val subtitleKey = "epiphy_fx3d.studio.point.sub"
        override val v7OnTarget = targetId

        private val params = listOf(
            StudioParamSpec.Text("name", "epiphy_fx3d.studio.point.name", "points", 64),
            StudioParamSpec.Range("count", "epiphy_fx3d.studio.point.count", 1.0, 64.0, 1.0, defaultValue = 8.0),
            StudioParamSpec.Range("radius", "epiphy_fx3d.studio.param.radius", 0.5, 16.0, 0.5, " block", 2.5),
            StudioParamSpec.Text("color", "epiphy_fx3d.studio.param.color", "#4BA8D8", 7)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val name = (values["name"] as? String).orEmpty().trim()
            require(name.isNotEmpty() && !name.contains(":") && net.minecraft.resources.ResourceLocation.tryParse("studio:$name") != null)
            val color = V7Values.color((values["color"] as? String) ?: "#4BA8D8").toHexString()
            val preset = com.google.gson.JsonObject().apply {
                addProperty("capability", v7OnTarget)
                addProperty("shape", "cross3")
                addProperty("count", (values["count"] as? Number)?.toInt()?.coerceIn(1, 64) ?: 8)
                addProperty("radius", (values["radius"] as? Number)?.toDouble() ?: 2.5)
                addProperty("color", color)
            }
            val manifest = com.google.gson.JsonObject().apply {
                addProperty("owner", "studio")
                addProperty("programId", "studio:fx3d/$name")
                add("define", com.google.gson.JsonObject().apply {
                    add("presets", com.google.gson.JsonObject().apply { add("studio:$name", preset) })
                })
            }.toString()
            return StudioExportBundle("", "", "EpiphyNative.submitV7Program($manifest);", manifest)
        }
    }

    private object Fx3DPerfProvider : PerfSubsystemProvider {
        override val subsystemId: String = "fx3d.item3d"
        override val displayLabel: String = "NativeItem3DEngine (CPU Submit)"
        override val sortOrder: Int = 20

        private val sampler = RollingNanoSampler(512)
        private var prevCalls: Long = 0L

        override fun resetBaseline() {
            prevCalls = NativeItem3DEngine.renderCallsCount()
        }

        override fun onRenderFrameEnd() {
            val curCalls = NativeItem3DEngine.renderCallsCount()
            if (curCalls > prevCalls) {
                val deltaCalls = curCalls - prevCalls
                prevCalls = curCalls
                sampler.recordNanos((NativeItem3DEngine.lastRenderMicros() * 1_000L * deltaCalls).coerceAtLeast(0L))
            }
        }

        override fun captureSnapshot(): SubsystemLatencySnapshot {
            val snap = sampler.snapshot()
            val rt = NativeItem3DEngine.collectStats()["runtime"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val counters = linkedMapOf<String, Any?>(
                "renderCalls" to rt["renderCalls"],
                "handCalls" to rt["handCalls"],
                "guiCalls" to rt["guiCalls"],
                "isolatedFlushes" to rt["isolatedFlushes"]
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

    private object Fx3DWorldPerfProvider : PerfSubsystemProvider {
        override val subsystemId: String = "fx3d.world3d"
        override val displayLabel: String = "Fx3DWorldClientEngine (CPU Submit)"
        override val sortOrder: Int = 22

        private val sampler = RollingNanoSampler(512)
        private var prevFrames: Long = 0L

        override fun resetBaseline() {
            prevFrames = Fx3DWorldClientEngine.framesRendered.get()
        }

        override fun onRenderFrameEnd() {
            val cur = Fx3DWorldClientEngine.framesRendered.get()
            if (cur > prevFrames) {
                prevFrames = cur
                sampler.recordNanos((Fx3DWorldClientEngine.lastRenderUs * 1_000L).coerceAtLeast(0L))
            }
        }

        override fun captureSnapshot(): SubsystemLatencySnapshot {
            val snap = sampler.snapshot()
            val counters = linkedMapOf<String, Any?>(
                "activeWorldEffects" to Fx3DWorldClientEngine.activeCount(),
                "framesRendered" to Fx3DWorldClientEngine.framesRendered.get(),
                "shapesSubmitted" to Fx3DWorldClientEngine.shapesSubmitted.get(),
                "culledByFrustum" to Fx3DWorldClientEngine.culledByFrustum.get()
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
        Fx3DClientBridgeHooks.enqueueLocalWorldEnvelope = Fx3DWorldClientEngine::enqueueEnvelope
        Fx3DClientBridgeHooks.clearLocalByNamespace = Fx3DWorldClientEngine::clearByOwnerNamespace
        Fx3DClientBridgeHooks.clearAllLocal = Fx3DWorldClientEngine::clearAll
        Fx3DClientBridgeHooks.collectClientWorldStats = Fx3DWorldClientEngine::collectStats

        modBus.addListener(::onClientSetup)
        modBus.addListener(::onRegisterReloadListeners)
        Fx3DWorldClientEngine.initClient(forgeBus)
        forgeBus.addListener(::onRenderTick)

        EpiphyConfigSectionRegistry.register(Fx3DConfigContributor)
        ControlPanelRegistry.registerSection(Fx3DPanelSectionContributor)
        ControlPanelRegistry.registerStudioTarget(Fx3DWorldStudioTarget)
        ControlPanelRegistry.registerStudioTarget(Fx3DPointPresetStudioTarget)
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "fx3d.runtime",
                moduleId = "epiphy_fx3d",
                sortOrder = 35,
                titleKey = "epiphy_fx3d.panel.domainTitle",
                statusSupplier = {
                    val active = Fx3DConfig.item3DEnabled || Fx3DConfig.world3DEnabled
                    PanelActionFeedback(
                        ok = active,
                        messageKey = if (active) "epiphy_fx3d.panel.domainActive" else "epiphy_fx3d.panel.domainPaused"
                    )
                }
            )
        )
        EpiphyRenderPerfReporter.registerSubsystem(Fx3DPerfProvider)
        EpiphyRenderPerfReporter.registerSubsystem(Fx3DWorldPerfProvider)

        // 向 :epiphy-api 控制面板注册表自解释本模块名称与本模块已暴露的 3 个 @EomNode 注入点标题（可选自注册，零耦合 GUI 宿主）
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy_fx3d", "epiphy_fx3d.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("fx3d", "epiphy_fx3d.panel.health.group.fx3d")
        ControlPanelRegistry.registerHealthCheckLabelKey("fx3d", "v7_world_executor_registered", "epiphy_fx3d.panel.health.check.v7WorldExecutorRegistered")
        ControlPanelRegistry.registerHealthCheckLabelKey("fx3d", "world_compositor_circuit_breaker", "epiphy_fx3d.panel.health.check.worldCircuitBreaker")
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.item_renderer.render_buffer", "epiphy_fx3d.eom.hook.render_buffer")
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.item_renderer.base_model", "epiphy_fx3d.eom.hook.base_model")
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.item_renderer.tail_overlay", "epiphy_fx3d.eom.hook.tail_overlay")

        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent -> EpiphyConfigScreen(parent, focusSectionId = "fx3d") }
        }

        Fx3DConfig.addSyncListener(::applyConfigNow)
        applyConfigNow()

        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_WORLD_BATCH, World3DBridge)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_HOOKS, Item3DRenderHooks.INSTANCE)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_ITEM_BRIDGE, NativeItem3DBridge)
        EpiphyBridgeRegistry.registerAccelerator(dev.epiphy.api.bridge.AcceleratorDomain.FX3D_MESH_BUILDER, ProceduralItemMeshBuilder.INSTANCE)

        dev.epiphy.core.EpiphyRuntime.v7Runtime.registerExecutor(
            dev.epiphy.api.v7.V7Capability.FX3D_ITEM,
            dev.epiphy.fx3d.item.Fx3DItemV7Executor
        )
    }

    private fun applyConfigNow() {
        NativeItem3DEngine.enabled = Fx3DConfig.item3DEnabled
        NativeItem3DEngine.overlaysEnabled = Fx3DConfig.item3DOverlaysEnabled
        NativeItem3DEngine.geometryEnabled = Fx3DConfig.item3DGeometryEnabled
        NativeItem3DEngine.guiGlobalScale = Fx3DConfig.item3DGuiScale
    }

    private fun onClientSetup(event: FMLClientSetupEvent) {
        event.enqueueWork {
            Fx3DConfig.syncFromSpec()
            Fx3DWorldClientEngine.bindControlBusWindows()
            val bound = NativeItem3DEngine.rebindAllPending()
            val unresolved = NativeItem3DEngine.auditUnresolvedPendingItems()
            LOGGER.info(
                "[EpiphyFx3D] Initialized standalone 3DFX module v{} (bound3dItems={}, unresolved3dItems={}).",
                EpiphyFx3DMod.VERSION,
                bound,
                unresolved.size
            )
        }
    }

    private fun onRegisterReloadListeners(event: RegisterClientReloadListenersEvent) {
        event.registerReloadListener(ResourceManagerReloadListener {
            NativeItem3DEngine.clearRenderTypeCache()
            Item3DRenderHooks.resetCircuitBreaker()
            Fx3DWorldClientEngine.circuitBreaker.reset()
            NativeItem3DEngine.rebindAllPending()
        })
    }

    private fun onRenderTick(event: TickEvent.RenderTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            NativeItem3DEngine.onRenderFrameEnd()
        }
    }
}
