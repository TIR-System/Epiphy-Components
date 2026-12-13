// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.client

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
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
import dev.epiphy.api.panel.StudioPresetOption
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7Values
import dev.epiphy.api.perf.PerfSubsystemProvider
import dev.epiphy.api.perf.SubsystemLatencySnapshot
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.fx3d.EpiphyFx3DMod
import dev.epiphy.fx3d.client.world.Fx3DWorldClientEngine
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.config.Fx3DConfig
import dev.epiphy.fx3d.item.Item3DRenderHooks
import dev.epiphy.fx3d.item.NativeItem3DBridge
import dev.epiphy.fx3d.item.NativeItem3DEngine
import dev.epiphy.fx3d.item.ProceduralItemMeshBuilder
import dev.epiphy.fx3d.server.Fx3DCommands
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
 * - 已向控制面板单一事实源注册 `fx3d` 参数分区、`fx3d.world` / `fx3d.point_instance` 声明式工作台目标、五元组遥测源与 3 处 `@EomNode` 标题。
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

    private const val STUDIO_PREVIEW_NAMESPACE = "studio_preview"
    private val STUDIO_GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    internal object Fx3DWorldStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "fx3d.world"
        override val moduleId: String = "epiphy_fx3d"
        override val sortOrder: Int = 200
        override val titleKey: String = "epiphy_fx3d.studio.world.title"
        override val subtitleKey: String = "epiphy_fx3d.studio.world.sub"
        override val v7OnTarget: String = "fx3d.world"
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(
            StudioPreviewCapability.MINI_3D_VIEWPORT,
            StudioPreviewCapability.WORLD_LIVE_PREVIEW
        )

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_fx3d.studio.world.param.op",
                options = listOf(
                    PanelChoiceOption("emit", "epiphy_fx3d.studio.world.op.emit"),
                    PanelChoiceOption("push", "epiphy_fx3d.studio.world.op.push"),
                    PanelChoiceOption("patch", "epiphy_fx3d.studio.world.op.patch"),
                    PanelChoiceOption("stop", "epiphy_fx3d.studio.world.op.stop")
                ),
                defaultOptionId = "emit"
            ),
            StudioParamSpec.Text("slotId", "epiphy_fx3d.studio.world.param.slotId", "studio_fx", 64),
            StudioParamSpec.Choice(
                paramId = "lifeMode",
                labelKey = "epiphy_fx3d.studio.world.param.lifeMode",
                options = listOf(
                    PanelChoiceOption("timed", "epiphy_fx3d.studio.world.life.timed"),
                    PanelChoiceOption("active", "epiphy_fx3d.studio.world.life.active"),
                    PanelChoiceOption("persistent", "epiphy_fx3d.studio.world.life.persistent")
                ),
                defaultOptionId = "timed"
            ),
            StudioParamSpec.Choice(
                paramId = "previewAnchor",
                labelKey = "epiphy_fx3d.studio.world.param.previewAnchor",
                options = listOf(
                    PanelChoiceOption("crosshair", "epiphy_fx3d.studio.world.anchor.crosshair"),
                    PanelChoiceOption("feet", "epiphy_fx3d.studio.world.anchor.feet"),
                    PanelChoiceOption("ahead", "epiphy_fx3d.studio.world.anchor.ahead")
                ),
                defaultOptionId = "crosshair"
            ),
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
            StudioParamSpec.Color("color", "epiphy_fx3d.studio.param.color", "#4BA8D8"),
            StudioParamSpec.Range("radius", "epiphy_fx3d.studio.param.radius", 0.5, 16.0, 0.5, " block", 2.5),
            StudioParamSpec.Range("height", "epiphy_fx3d.studio.param.height", 0.5, 24.0, 0.5, " block", 4.0),
            StudioParamSpec.Range("stay", "epiphy_fx3d.studio.param.stay", 1.0, 30.0, 1.0, " s", 5.0),
            StudioParamSpec.Range("speed", "epiphy_fx3d.studio.param.speed", -8.0, 8.0, 0.5, "x", 1.0),
            StudioParamSpec.Choice(
                paramId = "blend",
                labelKey = "epiphy_fx3d.studio.param.blend",
                options = listOf(
                    PanelChoiceOption("additive", "epiphy_fx3d.studio.blend.additive"),
                    PanelChoiceOption("translucent", "epiphy_fx3d.studio.blend.translucent")
                ),
                defaultOptionId = "additive"
            ),
            StudioParamSpec.Toggle("seeThrough", "epiphy_fx3d.studio.param.seeThrough", false)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val id = spec.paramId
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "emit"
            return when (op) {
                "stop" -> id == "op" || id == "slotId"
                "patch" -> id in setOf("op", "slotId", "radius", "color")
                else -> true
            }
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "emit"
            return when {
                formatId == "define" && (op == "stop" || op == "patch") ->
                    "epiphy_fx3d.studio.export.noDefineForLifecycle" to listOf(op)
                formatId == "cmd" && op == "patch" ->
                    "epiphy_fx3d.studio.export.noCmdForPatch" to emptyList()
                else -> null
            }
        }

        private fun sanitizeSlotId(raw: String?): String =
            raw.orEmpty().trim().replace(Regex("[^A-Za-z0-9_.:-]"), "").ifEmpty { "studio_fx" }.take(64)

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val rawOp = ((values["op"] as? String) ?: "emit").trim().lowercase(Locale.ROOT)
            val op = if (rawOp in setOf("emit", "push", "patch", "stop")) rawOp else "emit"
            val slotId = sanitizeSlotId(values["slotId"] as? String)
            val qSlot = JsonPrimitive(slotId).toString()

            if (op == "stop") {
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "stop", slotId, emptyMap())
                val flat = "/epiphy fx3d stop $slotId"
                val kjs = """EpiphyFX3D.sendNear(level, pos.x, pos.y, pos.z, 96, { action: "deactivate", slotId: $qSlot });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            val shapeRaw = ((values["shape"] as? String) ?: "ring").trim().lowercase(Locale.ROOT)
            val shape = if (shapeRaw in setOf("ring", "beam", "helix", "sphere", "shockwave", "poly_ring")) shapeRaw else "ring"
            val radius = ((values["radius"] as? Number)?.toDouble() ?: 2.5).coerceIn(0.5, 16.0)
            val height = ((values["height"] as? Number)?.toDouble() ?: 4.0).coerceIn(0.5, 24.0)
            val stay = ((values["stay"] as? Number)?.toDouble() ?: 5.0).coerceIn(1.0, 30.0)
            val speed = ((values["speed"] as? Number)?.toDouble() ?: 1.0).coerceIn(-8.0, 8.0)
            val blend = if ((values["blend"] as? String)?.equals("translucent", ignoreCase = true) == true) "translucent" else "additive"
            val lifeRaw = ((values["lifeMode"] as? String) ?: "timed").trim().lowercase(Locale.ROOT)
            val lifeMode = if (lifeRaw in setOf("timed", "active", "persistent")) lifeRaw else "timed"
            val seeThrough = (values["seeThrough"] as? Boolean) ?: false
            val rStr = String.format(Locale.ROOT, "%.1f", radius)
            val hStr = String.format(Locale.ROOT, "%.1f", height)
            val sStr = String.format(Locale.ROOT, "%.0f", stay)
            val spStr = String.format(Locale.ROOT, "%.1f", speed)
            val color = V7Values.color((values["color"] as? String) ?: "#4BA8D8")
            val hex = color.toHexString()

            if (op == "patch") {
                val v7 = V7CanonicalExporter.exportStepJson(
                    v7OnTarget, "patch", slotId,
                    mapOf(
                        "radius" to V7TypedValue.WorldLength(radius),
                        "color" to color
                    )
                )
                val kjs = """EpiphyFX3D.patchNear(level, pos.x, pos.y, pos.z, 96, "studio", $qSlot, { radius: $rStr, color: "$hex" });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
            }

            val v7Params = linkedMapOf<String, V7TypedValue>(
                "kind" to V7TypedValue.Text(shape),
                "radius" to V7TypedValue.WorldLength(radius),
                "height" to V7TypedValue.WorldLength(height),
                "duration" to V7Values.seconds(stay),
                "speed" to V7TypedValue.Scalar(speed),
                "blend" to V7TypedValue.Text(blend),
                "lifeMode" to V7TypedValue.Text(lifeMode),
                "color" to color,
                "seeThrough" to V7TypedValue.Flag(seeThrough)
            )
            val v7 = if (op == "push") {
                V7CanonicalExporter.exportStepJson(v7OnTarget, "push", slotId, v7Params)
            } else {
                V7CanonicalExporter.exportStepJson(v7OnTarget, "emit", v7Params)
            }
            val flat = "/epiphy fx3d here $shape radius=$rStr height=$hStr stay=${sStr}s speed=$spStr blend=$blend lifeMode=$lifeMode key=$slotId color=$hex seeThrough=$seeThrough"
            val kjs = """EpiphyFX3D.sendNear(level, pos.x, pos.y, pos.z, 96, { kind: "$shape", slotId: $qSlot, lifeMode: "$lifeMode", radius: $rStr, height: $hStr, duration: "$sStr s", speed: $spStr, blend: "$blend", color: "$hex", seeThrough: $seeThrough });"""
            val presetObj = com.google.gson.JsonObject().apply {
                addProperty("capability", v7OnTarget)
                addProperty("kind", shape)
                addProperty("radius", radius)
                addProperty("height", height)
                addProperty("duration", "$sStr s")
                addProperty("speed", speed)
                addProperty("blend", blend)
                addProperty("lifeMode", lifeMode)
                addProperty("color", hex)
                addProperty("seeThrough", seeThrough)
            }
            val defineManifest = com.google.gson.JsonObject().apply {
                addProperty("owner", "studio")
                addProperty("programId", "studio:fx3d/world_preset")
                add("define", com.google.gson.JsonObject().apply {
                    add("presets", com.google.gson.JsonObject().apply { add("studio:world_fx", presetObj) })
                })
            }.toString()
            return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = defineManifest)
        }

        override fun triggerPreview(values: Map<String, Any>): PanelActionFeedback {
            val mc = net.minecraft.client.Minecraft.getInstance()
            val player = mc.player ?: return PanelActionFeedback(false, "epiphy_fx3d.studio.toast.needWorld")
            val level = mc.level ?: return PanelActionFeedback(false, "epiphy_fx3d.studio.toast.needWorld")
            val op = ((values["op"] as? String) ?: "emit").trim().lowercase(Locale.ROOT)
            if (op == "stop") {
                stopPreview()
                return PanelActionFeedback(true, "epiphy_fx3d.studio.toast.previewStopped")
            }
            val anchorMode = ((values["previewAnchor"] as? String) ?: "crosshair").trim().lowercase(Locale.ROOT)
            val look = player.lookAngle
            val (px, py, pz) = when (anchorMode) {
                "feet" -> Triple(player.x, player.y + 0.05, player.z)
                "ahead" -> Triple(player.x + look.x * 3.0, player.y + 0.2, player.z + look.z * 3.0)
                else -> {
                    val hit = mc.hitResult
                    if (hit != null && hit.type != net.minecraft.world.phys.HitResult.Type.MISS) {
                        val loc = hit.location
                        Triple(loc.x, loc.y + 0.05, loc.z)
                    } else {
                        val eye = player.eyePosition
                        Triple(eye.x + look.x * 4.0, eye.y + look.y * 4.0, eye.z + look.z * 4.0)
                    }
                }
            }
            val stay = ((values["stay"] as? Number)?.toDouble() ?: 5.0).coerceIn(1.0, 30.0)
            val envMap = linkedMapOf<String, Any?>(
                "action" to "push",
                "namespace" to STUDIO_PREVIEW_NAMESPACE,
                "group" to "studio_world",
                "slotId" to "studio_world_preview",
                "key" to "studio_world_preview",
                "dimension" to level.dimension().location().toString(),
                "x" to px,
                "y" to py,
                "z" to pz,
                "kind" to ((values["shape"] as? String) ?: "ring"),
                "radius" to ((values["radius"] as? Number)?.toDouble() ?: 2.5),
                "height" to ((values["height"] as? Number)?.toDouble() ?: 4.0),
                "lifeMode" to "persistent",
                "stay" to "${stay.toInt()} s",
                "speed" to ((values["speed"] as? Number)?.toDouble() ?: 1.0),
                "blend" to ((values["blend"] as? String) ?: "additive"),
                "color" to ((values["color"] as? String) ?: "#4BA8D8"),
                "seeThrough" to ((values["seeThrough"] as? Boolean) ?: false)
            )
            Fx3DClientBridgeHooks.enqueueLocalWorldEnvelope?.invoke(
                Fx3DWorldEnvelopeParser.parsePureEnvelope(envMap, Fx3DWorldAction.PUSH)
            )
            return PanelActionFeedback(true, "epiphy_fx3d.studio.toast.previewStarted")
        }

        override fun stopPreview() {
            Fx3DClientBridgeHooks.clearLocalByNamespace?.invoke(STUDIO_PREVIEW_NAMESPACE)
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()
            val obj = parseStudioJsonOrNull(trimmed)
            if (obj != null) {
                val stepNode = resolveStepNodeForCap(obj, "fx3d.world")
                val p = extractStepParamsOrPreset(obj, "fx3d.world") ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
                if (stepNode != null) {
                    val rawOp = stepNode.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    if (rawOp !in setOf("emit", "push", "patch", "stop")) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
                    }
                    out["op"] = rawOp
                    stepNode.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["slotId"] = sanitizeSlotId(it) }
                } else {
                    out["op"] = "emit"
                }
                p["lifeMode"]?.toString()?.trim()?.lowercase(Locale.ROOT)?.let {
                    if (it in setOf("timed", "active", "persistent")) out["lifeMode"] = it
                }
                (p["kind"] ?: p["shape"])?.toString()?.trim()?.lowercase(Locale.ROOT)?.let { sh ->
                    if (sh !in setOf("ring", "beam", "helix", "sphere", "shockwave", "poly_ring")) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.invalidShape", listOf(sh))
                    }
                    out["shape"] = sh
                }
                p["color"]?.toString()?.let { out["color"] = it }
                parseNum(p["radius"])?.let {
                    if (it !in 0.5..16.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("radius", "0.5..16"))
                    out["radius"] = it
                }
                parseNum(p["height"])?.let {
                    if (it !in 0.5..24.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("height", "0.5..24"))
                    out["height"] = it
                }
                parseDurSec(p["duration"] ?: p["stay"])?.let {
                    if (it !in 1.0..30.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("stay", "1..30s"))
                    out["stay"] = it
                }
                parseNum(p["speed"])?.let {
                    if (it !in -8.0..8.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("speed", "-8..8"))
                    out["speed"] = it
                }
                p["blend"]?.toString()?.let { out["blend"] = it }
                (p["seeThrough"] as? Boolean)?.let { out["seeThrough"] = it }
                return if (out.isEmpty()) dev.epiphy.api.panel.StudioImportOutcome.Unmatched else dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }

            val cmdMatch = Regex("""^/?epiphy\s+fx3d(?:\s+(.*))?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (cmdMatch != null) {
                val after = cmdMatch.groupValues[1].trim()
                if (after.isEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf("<empty>"))
                }
                val tokens = after.split(Regex("""\s+""")).toMutableList()
                val verb = tokens.first().lowercase(Locale.ROOT)
                if (verb in setOf("status", "presets", "help")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.queryNotEditable", listOf(verb))
                }
                if (verb in setOf("clear", "preset")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(verb))
                }
                if (verb == "stop") {
                    if (tokens.getOrNull(1) == "*") {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf("stop *"))
                    }
                    out["op"] = "stop"
                    if (tokens.size >= 2) out["slotId"] = sanitizeSlotId(tokens[1])
                    return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                }
                if (verb !in setOf("here", "emit", "pos")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(verb))
                }
                tokens.removeAt(0)
                if (verb == "pos") {
                    if (tokens.size < 6) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf("pos"))
                    repeat(5) { tokens.removeAt(0) }
                }
                val parsed = V7FlatSpecParser.parse(tokens.joinToString(" "), Fx3DCommands.SPEC_SCHEMA)
                if (parsed.unknownKeys().isNotEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(parsed.unknownKeys().first()))
                }
                val freeShape = parsed.freeText().trim().split(Regex("""\s+""")).firstOrNull { it.isNotEmpty() }
                if (freeShape == null || freeShape !in setOf("ring", "beam", "helix", "sphere", "shockwave", "poly_ring")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.invalidShape", listOf(freeShape ?: "<missing>"))
                }
                out["op"] = "emit"
                out["shape"] = freeShape
                if (parsed.has("color")) out["color"] = String.format(Locale.ROOT, "#%06X", parsed.getColorRgb("color", 0x4BA8D8) and 0xFFFFFF)
                if (parsed.has("radius")) out["radius"] = parsed.getRangeOrDouble("radius", 2.5).coerceIn(0.5, 16.0)
                if (parsed.has("height")) out["height"] = parsed.getDouble("height", 4.0).coerceIn(0.5, 24.0)
                if (parsed.has("stay")) out["stay"] = (parsed.getDurationMs("stay", 5000) / 1000.0).coerceIn(1.0, 30.0)
                if (parsed.has("speed")) out["speed"] = parsed.getDouble("speed", 1.0).coerceIn(-8.0, 8.0)
                if (parsed.has("blend")) out["blend"] = parsed.getString("blend", "additive")
                if (parsed.has("lifeMode")) out["lifeMode"] = parsed.getString("lifeMode", "timed")
                if (parsed.has("key")) out["slotId"] = sanitizeSlotId(parsed.getString("key", "studio_fx"))
                if (parsed.has("seeThrough")) out["seeThrough"] = parsed.getBoolean("seeThrough", false)
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }

            if (trimmed.startsWith("EpiphyFX3D.")) {
                val callMatch = Regex("""^EpiphyFX3D\.([A-Za-z0-9_]+)\(([\s\S]*)\)\s*;?$""").matchEntire(trimmed)
                    ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf("EpiphyFX3D"))
                val fn = callMatch.groupValues[1]
                val args = splitTopLevelJsArgs(callMatch.groupValues[2].trim())
                when (fn) {
                    "patchNear" -> {
                        val slot = args.getOrNull(6)?.trim()?.removeSurrounding("\"").orEmpty()
                        val opts = args.getOrNull(7)?.let(::parseStudioJsonOrNull)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(fn))
                        out["op"] = "patch"
                        if (slot.isNotEmpty()) out["slotId"] = sanitizeSlotId(slot)
                        opts.get("radius")?.asDouble?.let { out["radius"] = it.coerceIn(0.5, 16.0) }
                        opts.get("color")?.asString?.let { out["color"] = it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    "sendNear" -> {
                        val opts = args.getOrNull(5)?.let(::parseStudioJsonOrNull)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(fn))
                        val action = opts.get("action")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)
                        if (action == "deactivate") {
                            out["op"] = "stop"
                            opts.get("slotId")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["slotId"] = sanitizeSlotId(it) }
                            return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                        }
                        out["op"] = "emit"
                        opts.get("kind")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["shape"] = it }
                        opts.get("slotId")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["slotId"] = sanitizeSlotId(it) }
                        opts.get("lifeMode")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["lifeMode"] = it }
                        opts.get("radius")?.takeIf { it.isJsonPrimitive }?.asDouble?.let { out["radius"] = it.coerceIn(0.5, 16.0) }
                        opts.get("height")?.takeIf { it.isJsonPrimitive }?.asDouble?.let { out["height"] = it.coerceIn(0.5, 24.0) }
                        opts.get("duration")?.takeIf { it.isJsonPrimitive }?.asString?.let { d -> parseDurSec(d)?.let { out["stay"] = it.coerceIn(1.0, 30.0) } }
                        opts.get("speed")?.takeIf { it.isJsonPrimitive }?.asDouble?.let { out["speed"] = it.coerceIn(-8.0, 8.0) }
                        opts.get("blend")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["blend"] = it }
                        opts.get("color")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["color"] = it }
                        opts.get("seeThrough")?.takeIf { it.isJsonPrimitive }?.asBoolean?.let { out["seeThrough"] = it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    else -> return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(fn))
                }
            }
            return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values
    }

    internal object Fx3DPointPresetStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "fx3d.point_instance"
        override val moduleId = "epiphy_fx3d"
        override val sortOrder = 210
        override val titleKey = "epiphy_fx3d.studio.point.title"
        override val subtitleKey = "epiphy_fx3d.studio.point.sub"
        override val v7OnTarget = targetId
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(StudioPreviewCapability.MINI_3D_VIEWPORT)

        private val params = listOf(
            StudioParamSpec.PresetRef(
                paramId = "pointPreset",
                labelKey = "epiphy_fx3d.studio.point.presetRef",
                domainId = "fx3d.point_instance",
                defaultPresetId = "",
                optionsSupplier = {
                    listOf(StudioPresetOption("", labelKey = "epiphy_surface2d.studio.preset.none")) +
                        PresetRegistry.domain<Map<String, Any?>>("fx3d.point_instance").listIds().map { id ->
                            StudioPresetOption(id, rawLabel = id)
                        }
                }
            ),
            StudioParamSpec.Text("name", "epiphy_fx3d.studio.point.name", "points", 64),
            StudioParamSpec.Choice(
                paramId = "shape",
                labelKey = "epiphy_fx3d.studio.param.shape",
                options = listOf(
                    PanelChoiceOption("cross3", "epiphy_fx3d.studio.point.shape.cross3"),
                    PanelChoiceOption("octa", "epiphy_fx3d.studio.point.shape.octa"),
                    PanelChoiceOption("cross2", "epiphy_fx3d.studio.point.shape.cross2"),
                    PanelChoiceOption("quad", "epiphy_fx3d.studio.point.shape.quad")
                ),
                defaultOptionId = "cross3"
            ),
            StudioParamSpec.Range("count", "epiphy_fx3d.studio.point.count", 1.0, 64.0, 1.0, defaultValue = 8.0),
            StudioParamSpec.Range("radius", "epiphy_fx3d.studio.param.radius", 0.5, 16.0, 0.5, " block", 2.5),
            StudioParamSpec.Color("color", "epiphy_fx3d.studio.param.color", "#4BA8D8")
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            if (formatId == "v7" || formatId == "cmd") {
                return "epiphy_fx3d.studio.export.pointPresetOnlyReason" to emptyList()
            }
            return null
        }

        override fun onParamMutated(paramId: String, newValue: Any, currentValues: Map<String, Any>): Map<String, Any> {
            if (paramId != "pointPreset") return emptyMap()
            val presetId = newValue.toString().trim()
            if (presetId.isEmpty()) return emptyMap()
            val resolved = PresetRegistry.domain<Map<String, Any?>>("fx3d.point_instance").resolve(presetId) ?: return emptyMap()
            val updates = LinkedHashMap<String, Any>()
            resolved["shape"]?.toString()?.trim()?.lowercase(Locale.ROOT)?.let { sh ->
                if (sh in setOf("cross3", "octa", "cross2", "quad")) updates["shape"] = sh
            }
            parseNum(resolved["count"])?.let { cnt -> updates["count"] = cnt.coerceIn(1.0, 64.0) }
            parseNum(resolved["radius"])?.let { rad -> updates["radius"] = rad.coerceIn(0.5, 16.0) }
            resolved["color"]?.toString()?.trim()?.let { col ->
                if (col.startsWith("#")) updates["color"] = col
            }
            return updates
        }

        private fun sanitizePresetName(raw: String?): String =
            raw.orEmpty().trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_./-]"), "").ifEmpty { "points" }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val basePreset = (values["pointPreset"] as? String).orEmpty().trim()
            val name = sanitizePresetName(values["name"] as? String)
            val shapeRaw = ((values["shape"] as? String) ?: "cross3").trim().lowercase(Locale.ROOT)
            val shape = if (shapeRaw in setOf("cross3", "octa", "cross2", "quad")) shapeRaw else "cross3"
            val color = V7Values.color((values["color"] as? String) ?: "#4BA8D8").toHexString()
            val preset = com.google.gson.JsonObject().apply {
                addProperty("capability", v7OnTarget)
                if (basePreset.isNotEmpty()) addProperty("extends", basePreset)
                addProperty("shape", shape)
                addProperty("count", ((values["count"] as? Number)?.toInt() ?: 8).coerceIn(1, 64))
                addProperty("radius", ((values["radius"] as? Number)?.toDouble() ?: 2.5).coerceIn(0.5, 16.0))
                addProperty("color", color)
            }
            val manifest = com.google.gson.JsonObject().apply {
                addProperty("owner", "studio")
                addProperty("programId", "studio:fx3d/$name")
                add("define", com.google.gson.JsonObject().apply {
                    add("presets", com.google.gson.JsonObject().apply { add("studio:$name", preset) })
                })
            }.toString()
            return StudioExportBundle("", "", "EpiphyNative.upsertV7Program($manifest);", manifest)
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val root = parseStudioJsonOrNull(rawText.trim()) ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val presets = root.get("define")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("presets")?.takeIf { it.isJsonObject }?.asJsonObject ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            for ((k, el) in presets.entrySet()) {
                val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val cap = pObj.get("capability")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                if (cap != "fx3d.point_instance") continue
                val out = LinkedHashMap<String, Any>()
                out["name"] = sanitizePresetName(k.substringAfter(':'))
                pObj.get("extends")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["pointPreset"] = it }
                pObj.get("shape")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)?.let { sh ->
                    if (sh !in setOf("cross3", "octa", "cross2", "quad")) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.invalidShape", listOf(sh))
                    }
                    out["shape"] = sh
                }
                pObj.get("count")?.takeIf { it.isJsonPrimitive }?.let { ce ->
                    val c = runCatching { ce.asDouble }.getOrNull()
                    if (c == null || !c.isFinite() || c !in 1.0..64.0) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("count", "1..64"))
                    }
                    out["count"] = c
                }
                pObj.get("radius")?.takeIf { it.isJsonPrimitive }?.let { re ->
                    val r = runCatching { re.asDouble }.getOrNull()
                    if (r == null || !r.isFinite() || r !in 0.5..16.0) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.outOfRange", listOf("radius", "0.5..16"))
                    }
                    out["radius"] = r
                }
                pObj.get("color")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["color"] = it }
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }
            return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values
    }

    internal object Fx3DItemStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "fx3d.item"
        override val moduleId: String = "epiphy_fx3d"
        override val sortOrder: Int = 220
        override val titleKey: String = "epiphy_fx3d.studio.item.title"
        override val subtitleKey: String = "epiphy_fx3d.studio.item.sub"
        override val v7OnTarget: String = "fx3d.item"
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(StudioPreviewCapability.MINI_3D_VIEWPORT)

        private val params = listOf(
            StudioParamSpec.ItemRef("target", "epiphy_fx3d.studio.item.param.target", "minecraft:diamond_sword"),
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_fx3d.studio.item.param.op",
                options = listOf(
                    PanelChoiceOption("bind", "epiphy_fx3d.studio.item.op.bind"),
                    PanelChoiceOption("unbind", "epiphy_fx3d.studio.item.op.unbind")
                ),
                defaultOptionId = "bind"
            ),
            StudioParamSpec.Choice(
                paramId = "style",
                labelKey = "epiphy_fx3d.studio.item.param.style",
                options = listOf(
                    PanelChoiceOption("ribbon_ring", "epiphy_fx3d.studio.item.style.ring"),
                    PanelChoiceOption("ribbon_helix", "epiphy_fx3d.studio.item.style.helix"),
                    PanelChoiceOption("sprite_cluster", "epiphy_fx3d.studio.item.style.sprites"),
                    PanelChoiceOption("surface_overlay", "epiphy_fx3d.studio.item.style.overlay")
                ),
                defaultOptionId = "ribbon_ring"
            ),
            StudioParamSpec.Color("color", "epiphy_fx3d.studio.param.color", "#70E6FF"),
            StudioParamSpec.Range("scale", "epiphy_fx3d.studio.item.param.scale", 0.5, 3.0, 0.1, "x", 1.0),
            StudioParamSpec.Range("speed", "epiphy_fx3d.studio.param.speed", 0.0, 4.0, 0.25, "x", 1.0),
            StudioParamSpec.Range("spreadRadius", "epiphy_fx3d.studio.item.param.spreadRadius", 1.0, 8.0, 0.25, " px@16", 3.0),
            StudioParamSpec.Range("count", "epiphy_fx3d.studio.item.param.count", 2.0, 24.0, 1.0, "", 6.0),
            StudioParamSpec.Range("thicknessOffset", "epiphy_fx3d.studio.item.param.thicknessOffset", 0.01, 0.20, 0.01, "", 0.04),
            StudioParamSpec.Toggle("glow", "epiphy_fx3d.studio.item.param.glow", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val id = spec.paramId
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "bind"
            if (op == "unbind") return id == "op" || id == "target"
            val style = (values["style"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "ribbon_ring"
            return when (id) {
                "spreadRadius", "count" -> style == "sprite_cluster"
                "thicknessOffset" -> style == "surface_overlay"
                else -> true
            }
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            if (formatId == "cmd" || formatId == "define") {
                return "epiphy_fx3d.studio.export.itemBindOnlyReason" to emptyList()
            }
            return null
        }

        private fun sanitizeItemId(raw: String?): String {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return "minecraft:diamond_sword"
            val rl = net.minecraft.resources.ResourceLocation.tryParse(clean) ?: return "minecraft:diamond_sword"
            return if (rl.namespace.isNotEmpty() && rl.path.isNotEmpty()) rl.toString() else "minecraft:diamond_sword"
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val target = sanitizeItemId(values["target"] as? String)
            val op = if ((values["op"] as? String)?.lowercase(Locale.ROOT) == "unbind") "unbind" else "bind"
            val programId = "studio:fx3d_item/${target.replace(':', '/')}"
            val qProg = JsonPrimitive(programId).toString()
            if (op == "unbind") {
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "unbind", target, emptyMap())
                val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
            }

            val styleRaw = ((values["style"] as? String) ?: "ribbon_ring").trim().lowercase(Locale.ROOT)
            val style = if (styleRaw in setOf("ribbon_ring", "ribbon_helix", "sprite_cluster", "surface_overlay")) styleRaw else "ribbon_ring"
            val colorHex = V7Values.color((values["color"] as? String) ?: "#70E6FF").toHexString()
            val scale = ((values["scale"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.5, 3.0)
            val speed = ((values["speed"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.0, 4.0)
            val spreadRadiusPx = ((values["spreadRadius"] as? Number)?.toDouble() ?: 3.0).coerceIn(1.0, 8.0)
            val spriteCount = ((values["count"] as? Number)?.toInt() ?: 6).coerceIn(2, 24)
            val thicknessOffset = ((values["thicknessOffset"] as? Number)?.toDouble() ?: 0.04).coerceIn(0.01, 0.20)
            val glow = (values["glow"] as? Boolean) ?: true
            val radiusPx = 3.0 * scale

            val geomObj = com.google.gson.JsonObject().apply {
                addProperty("color", colorHex)
                when (style) {
                    "sprite_cluster" -> {
                        addProperty("spreadRadius", String.format(Locale.ROOT, "%.2f px@16", spreadRadiusPx * scale))
                        addProperty("spriteSize", String.format(Locale.ROOT, "%.2f px@16", 0.75 * scale))
                        addProperty("count", spriteCount)
                    }
                    "surface_overlay" -> {
                        addProperty("minX", 0.0)
                        addProperty("minY", 0.0)
                        addProperty("maxX", 1.0)
                        addProperty("maxY", 1.0)
                        addProperty("thicknessOffset", thicknessOffset)
                    }
                    "ribbon_helix" -> {
                        addProperty("radius", String.format(Locale.ROOT, "%.2f px@16", radiusPx))
                        addProperty("length", String.format(Locale.ROOT, "%.2f px@16", 10.0 * scale))
                        addProperty("turns", 2.0)
                    }
                    else -> {
                        addProperty("radius", String.format(Locale.ROOT, "%.2f px@16", radiusPx))
                        addProperty("width", String.format(Locale.ROOT, "%.2f px@16", 0.25 * scale))
                    }
                }
            }

            val layerObj = com.google.gson.JsonObject().apply {
                addProperty("id", "studio_primary")
                addProperty("proceduralType", style)
                addProperty("color", colorHex)
                addProperty("spinSpeed", speed)
                addProperty("blend", if (glow) "additive" else "translucent")
                addProperty("styleTag", style)
                add("geometry", geomObj)
            }
            val layersArr = com.google.gson.JsonArray().apply { add(layerObj) }
            val paramsObj = com.google.gson.JsonObject().apply {
                add("model", com.google.gson.JsonObject().apply {
                    addProperty("renderBase", true)
                    addProperty("flushBase", true)
                })
                add("motion", com.google.gson.JsonObject().apply {
                    addProperty("speed", speed)
                })
                add("lod", com.google.gson.JsonObject().apply {
                    addProperty("guiScale", (0.86 * scale).coerceIn(0.4, 2.0))
                })
                add("layers", layersArr)
            }
            val stepObj = com.google.gson.JsonObject().apply {
                addProperty("on", v7OnTarget)
                addProperty("op", "bind")
                addProperty("target", target)
                add("params", paramsObj)
            }
            val v7 = STUDIO_GSON.toJson(stepObj)
            val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val root = parseStudioJsonOrNull(rawText.trim()) ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()
            val stepNode = resolveStepNodeForCap(root, v7OnTarget)
            if (stepNode != null) {
                stepNode.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["target"] = sanitizeItemId(it) }
                val op = stepNode.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (op !in setOf("bind", "unbind")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_fx3d.studio.import.unknownOp", listOf(op.ifEmpty { "<missing>" }))
                }
                out["op"] = op
                val paramsObj = stepNode.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                val layers = paramsObj?.get("layers")?.takeIf { it.isJsonArray }?.asJsonArray
                val firstLayer = if (layers != null && layers.size() > 0 && layers[0].isJsonObject) layers[0].asJsonObject else null
                val geom = firstLayer?.get("geometry")?.takeIf { it.isJsonObject }?.asJsonObject ?: firstLayer
                val style = firstLayer?.get("proceduralType")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)
                if (style != null) out["style"] = style
                (geom?.get("color") ?: firstLayer?.get("color"))?.takeIf { it.isJsonPrimitive }?.asString?.let { out["color"] = it }
                firstLayer?.get("blend")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["glow"] = it.equals("additive", ignoreCase = true) }
                paramsObj?.get("motion")?.takeIf { it.isJsonObject }?.asJsonObject?.get("speed")
                    ?.takeIf { it.isJsonPrimitive }?.let { spEl ->
                        runCatching { spEl.asDouble }.getOrNull()?.let { out["speed"] = it.coerceIn(0.0, 4.0) }
                    }
                val resolvedScale = paramsObj?.get("lod")?.takeIf { it.isJsonObject }?.asJsonObject?.get("guiScale")
                    ?.takeIf { it.isJsonPrimitive }?.let { runCatching { (it.asDouble / 0.86).coerceIn(0.5, 3.0) }.getOrNull() }
                    ?: geom?.get("radius")?.takeIf { it.isJsonPrimitive }?.asString?.let { rawRad ->
                        parseNum(rawRad)?.let { rPx -> (rPx / 3.0).coerceIn(0.5, 3.0) }
                    }
                if (resolvedScale != null) out["scale"] = kotlin.math.round(resolvedScale * 10.0) / 10.0
                geom?.get("spreadRadius")?.takeIf { it.isJsonPrimitive }?.asString?.let { rawSp ->
                    parseNum(rawSp)?.let { sp ->
                        val baseSp = if (resolvedScale != null && resolvedScale > 0.0) sp / resolvedScale else sp
                        out["spreadRadius"] = (kotlin.math.round(baseSp * 4.0) / 4.0).coerceIn(1.0, 8.0)
                    }
                }
                geom?.get("count")?.takeIf { it.isJsonPrimitive }?.let { cntEl ->
                    runCatching { cntEl.asDouble }.getOrNull()?.let { out["count"] = it.coerceIn(2.0, 24.0) }
                }
                geom?.get("thicknessOffset")?.takeIf { it.isJsonPrimitive }?.let { thEl ->
                    runCatching { thEl.asDouble }.getOrNull()?.let { out["thicknessOffset"] = it.coerceIn(0.01, 0.20) }
                }
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }
            val presets = root.get("define")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("presets")?.takeIf { it.isJsonObject }?.asJsonObject ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            for ((_, el) in presets.entrySet()) {
                val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (pObj.get("capability")?.takeIf { it.isJsonPrimitive }?.asString?.trim() != v7OnTarget) continue
                out["op"] = "bind"
                pObj.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["target"] = sanitizeItemId(it) }
                pObj.get("style")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["style"] = it }
                pObj.get("color")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["color"] = it }
                pObj.get("scale")?.takeIf { it.isJsonPrimitive }?.let { se ->
                    runCatching { se.asDouble }.getOrNull()?.let { out["scale"] = it.coerceIn(0.5, 3.0) }
                }
                pObj.get("speed")?.takeIf { it.isJsonPrimitive }?.let { spe ->
                    runCatching { spe.asDouble }.getOrNull()?.let { out["speed"] = it.coerceIn(0.0, 4.0) }
                }
                pObj.get("glow")?.takeIf { it.isJsonPrimitive }?.let { ge ->
                    runCatching { ge.asBoolean }.getOrNull()?.let { out["glow"] = it }
                }
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }
            return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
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

    private fun splitTopLevelJsArgs(argBody: String): List<String> {
        if (argBody.isBlank()) return emptyList()
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var brace = 0
        var paren = 0
        var inQuote = false
        var escaped = false
        for (ch in argBody) {
            if (escaped) {
                cur.append(ch); escaped = false; continue
            }
            if (inQuote) {
                cur.append(ch)
                if (ch == '\\') escaped = true else if (ch == '"') inQuote = false
                continue
            }
            when (ch) {
                '"' -> { inQuote = true; cur.append(ch) }
                '{' -> { brace++; cur.append(ch) }
                '}' -> { brace--; cur.append(ch) }
                '(' -> { paren++; cur.append(ch) }
                ')' -> { paren--; cur.append(ch) }
                ',' -> if (brace == 0 && paren == 0) {
                    out.add(cur.toString().trim()); cur.setLength(0)
                } else cur.append(ch)
                else -> cur.append(ch)
            }
        }
        out.add(cur.toString().trim())
        return out
    }

    private fun extractStepParamsOrPreset(root: com.google.gson.JsonObject, capability: String): Map<String, Any>? {
        val out = LinkedHashMap<String, Any>()
        fun absorb(obj: com.google.gson.JsonObject) {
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
        val stepNode = resolveStepNodeForCap(root, capability)
        if (stepNode != null) {
            stepNode.getAsJsonObject("params")?.let(::absorb)
            return out
        }
        val presets = root.getAsJsonObject("define")?.getAsJsonObject("presets")
        if (presets != null) {
            for ((_, el) in presets.entrySet()) {
                val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (pObj.get("capability")?.asString?.trim() == capability) {
                    absorb(pObj)
                    return out
                }
            }
        }
        return null
    }

    private fun parseNum(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        is String -> raw.trim().split(' ').firstOrNull()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun parseDurSec(raw: Any?): Double? {
        if (raw is Number) return raw.toDouble().takeIf { it.isFinite() }
        val s = raw?.toString()?.trim()?.lowercase(Locale.ROOT) ?: return null
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.div(1000.0)
            s.endsWith("tick") -> s.removeSuffix("tick").trim().toDoubleOrNull()?.div(20.0)
            s.endsWith("t") -> s.removeSuffix("t").trim().toDoubleOrNull()?.div(20.0)
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()
            else -> s.toDoubleOrNull()
        }?.takeIf { it.isFinite() }
    }

    private object Fx3DPerfProvider : PerfSubsystemProvider {
        override val subsystemId: String = "fx3d.item3d"
        override val displayLabel: String = "NativeItem3DEngine (CPU Submit)"
        override val sortOrder: Int = 20

        private val sampler = RollingNanoSampler(512)
        private var prevCalls: Long = 0L
        private var prevTotalNanos: Long = 0L

        override fun resetBaseline() {
            prevCalls = NativeItem3DEngine.renderCallsCount()
            prevTotalNanos = NativeItem3DEngine.totalRenderNanosCount()
        }

        override fun onRenderFrameEnd() {
            val curCalls = NativeItem3DEngine.renderCallsCount()
            val curTotalNanos = NativeItem3DEngine.totalRenderNanosCount()
            if (curCalls > prevCalls) {
                val deltaNanos = (curTotalNanos - prevTotalNanos).coerceAtLeast(0L)
                prevCalls = curCalls
                prevTotalNanos = curTotalNanos
                sampler.recordNanos(deltaNanos)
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

        ControlPanelRegistry.registerSection(Fx3DPanelSectionContributor)
        EpiphyConfigSectionRegistry.register(EpiphyPanelHostBridge.adaptToLegacySection(Fx3DPanelSectionContributor))
        ControlPanelRegistry.registerStudioTarget(Fx3DWorldStudioTarget)
        ControlPanelRegistry.registerStudioTarget(Fx3DPointPresetStudioTarget)
        ControlPanelRegistry.registerStudioTarget(Fx3DItemStudioTarget)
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
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyPanelHostBridge.createBestConfigScreen(parent, focusSectionId = "fx3d")
            }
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
