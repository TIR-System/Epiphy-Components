// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelDomainStatus
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioMediaAssetEntry
import dev.epiphy.api.panel.StudioMediaHostSpi
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.audio.server.AudioCommands
import java.nio.file.Files
import java.util.Locale
import dev.epiphy.audio.config.EpiphyAudioConfig
import dev.epiphy.client.config.EpiphyConfigSectionRegistry
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.network.EpiphyAssetDistributionService
import dev.epiphy.core.network.EpiphyNetwork
import net.minecraftforge.client.ConfigScreenHandler
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.sound.SoundEngineLoadEvent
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

    private object AudioPanelSectionContributor : PanelSectionContributor {
        override val sectionId: String = "epiphy_audio"
        override val moduleId: String = "epiphy_audio"
        override val indexBadge: String = "AUD-01"
        override val sortOrder: Int = 250
        override val titleKey: String = "epiphy_audio.config.category"
        override val subtitleKey: String = "epiphy_audio.panel.sectionSub"

        private var dSpatial: Boolean = true
        private var dDucking: Boolean = true

        override fun loadDrafts() {
            dSpatial = EpiphyAudioConfig.spatialAudioEnabled
            dDucking = EpiphyAudioConfig.vanillaMusicDuckingEnabled
        }

        override fun resetDraftsToDefault() {
            dSpatial = true
            dDucking = true
        }

        override fun buildControls(): List<PanelControlItem> = listOf(
            PanelControlItem.Toggle(
                id = "audio.enableSpatialAudio",
                labelKey = "epiphy_audio.config.enableSpatialAudio",
                tooltipKey = "epiphy_audio.config.enableSpatialAudio.tooltip",
                defaultValue = true,
                getter = { dSpatial },
                setter = { dSpatial = it }
            ),
            PanelControlItem.Toggle(
                id = "audio.enableVanillaMusicDucking",
                labelKey = "epiphy_audio.config.enableVanillaMusicDucking",
                tooltipKey = "epiphy_audio.config.enableVanillaMusicDucking.tooltip",
                defaultValue = true,
                getter = { dDucking },
                setter = { dDucking = it }
            )
        )

        override fun commitAndSave() {
            applyAudioSettings(dSpatial, dDucking)
        }
    }

    private fun applyAudioSettings(spatial: Boolean, duckMusic: Boolean) {
        if (EpiphyAudioConfig.CLIENT_SPEC.isLoaded) {
            EpiphyAudioConfig.CLIENT.enableSpatialAudio.set(spatial)
            EpiphyAudioConfig.CLIENT.enableVanillaMusicDucking.set(duckMusic)
            EpiphyAudioConfig.saveAndSync()
        } else {
            EpiphyAudioConfig.spatialAudioEnabled = spatial
            EpiphyAudioConfig.vanillaMusicDuckingEnabled = duckMusic
        }
    }

    internal object AudioFieldStudioTarget : StudioTargetDescriptor {
        override val targetId: String = "audio.field"
        override val moduleId: String = "epiphy_audio"
        override val sortOrder: Int = 250
        override val titleKey: String = "epiphy_audio.studio.field.title"
        override val subtitleKey: String = "epiphy_audio.studio.field.sub"
        override val v7OnTarget: String = "audio.field"
        override val previewCapabilities: Set<StudioPreviewCapability> = setOf(
            StudioPreviewCapability.AUDIO_AUDITION,
            StudioPreviewCapability.CURVE_PLOT
        )

        private val SUPPORTED_OPS = setOf("play", "bind", "unbind", "stop")
        private val SUPPORTED_FALLOFFS = setOf("smooth", "linear", "cutoff", "flat", "custom")
        private val READ_ONLY_QUERY_VERBS = setOf("status", "list", "info", "help")

        private val params = listOf(
            StudioParamSpec.Choice(
                paramId = "op",
                labelKey = "epiphy_audio.studio.param.op",
                options = listOf(
                    PanelChoiceOption("play", "epiphy_audio.studio.op.play"),
                    PanelChoiceOption("bind", "epiphy_audio.studio.op.bind"),
                    PanelChoiceOption("unbind", "epiphy_audio.studio.op.unbind"),
                    PanelChoiceOption("stop", "epiphy_audio.studio.op.stop")
                ),
                defaultOptionId = "play"
            ),
            StudioParamSpec.Choice(
                paramId = "anchorMode",
                labelKey = "epiphy_audio.studio.param.anchorMode",
                options = listOf(
                    PanelChoiceOption("pos", "epiphy_audio.studio.anchor.pos"),
                    PanelChoiceOption("global_2d", "epiphy_audio.studio.anchor.global2d")
                ),
                defaultOptionId = "pos"
            ),
            StudioParamSpec.Choice(
                paramId = "coordMode",
                labelKey = "epiphy_audio.studio.param.coordMode",
                options = listOf(
                    PanelChoiceOption("absolute", "epiphy_audio.studio.coord.absolute"),
                    PanelChoiceOption("relative", "epiphy_audio.studio.coord.relative")
                ),
                defaultOptionId = "absolute"
            ),
            StudioParamSpec.Text("dimension", "epiphy_audio.studio.param.dimension", "minecraft:overworld", 96),
            StudioParamSpec.Text("x", "epiphy_audio.studio.param.x", "0.0", 24),
            StudioParamSpec.Text("y", "epiphy_audio.studio.param.y", "64.0", 24),
            StudioParamSpec.Text("z", "epiphy_audio.studio.param.z", "0.0", 24),
            StudioParamSpec.SoundRef("sound", "epiphy_audio.studio.param.sound", "minecraft:music_disc.otherside"),
            StudioParamSpec.BlockRef("bindBlock", "epiphy_audio.studio.param.bindBlock", "minecraft:jukebox"),
            StudioParamSpec.Choice(
                paramId = "falloff",
                labelKey = "epiphy_audio.studio.param.falloff",
                options = listOf(
                    PanelChoiceOption("smooth", "epiphy_audio.studio.falloff.smooth"),
                    PanelChoiceOption("linear", "epiphy_audio.studio.falloff.linear"),
                    PanelChoiceOption("cutoff", "epiphy_audio.studio.falloff.cutoff"),
                    PanelChoiceOption("flat", "epiphy_audio.studio.falloff.flat"),
                    PanelChoiceOption("custom", "epiphy_audio.studio.falloff.custom")
                ),
                defaultOptionId = "smooth"
            ),
            StudioParamSpec.Text(
                paramId = "curvePoints",
                labelKey = "epiphy_audio.studio.param.curvePoints",
                defaultValue = "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0",
                maxLength = 160
            ),
            StudioParamSpec.Range("range", "epiphy_audio.studio.param.range", 4.0, 128.0, 4.0, " block", 32.0),
            StudioParamSpec.Range("volume", "epiphy_audio.studio.param.volume", 0.1, 2.0, 0.1, "x", 1.0),
            StudioParamSpec.Range("pitch", "epiphy_audio.studio.param.pitch", 0.5, 2.0, 0.05, "x", 1.0),
            StudioParamSpec.Toggle("loop", "epiphy_audio.studio.param.loop", true),
            StudioParamSpec.Toggle("duck", "epiphy_audio.studio.param.duck", true)
        )

        override fun buildParams(): List<StudioParamSpec> = params

        override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
            val id = spec.paramId
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "play"
            val isCustomCurve = (values["falloff"] as? String)?.equals("custom", ignoreCase = true) == true
            return when (op) {
                "stop" -> id == "op"
                "unbind" -> id == "op" || id == "bindBlock"
                "bind" -> id !in setOf("anchorMode", "coordMode", "dimension", "x", "y", "z") &&
                    (id != "curvePoints" || isCustomCurve)
                else -> {
                    if (id == "bindBlock") return false
                    if (id == "curvePoints" && !isCustomCurve) return false
                    val anchorMode = (values["anchorMode"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "pos"
                    if (anchorMode == "global_2d") {
                        id !in setOf("coordMode", "dimension", "x", "y", "z")
                    } else {
                        val coordMode = (values["coordMode"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "absolute"
                        if (coordMode == "relative") id !in setOf("dimension", "x", "y", "z") else true
                    }
                }
            }
        }

        override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
            if (formatId == "define") {
                return "epiphy_audio.studio.export.noDefineReason" to emptyList()
            }
            val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "play"
            if (formatId == "cmd" && (op == "bind" || op == "unbind")) {
                return "epiphy_audio.studio.export.noCmdForBindReason" to listOf(op)
            }
            val anchorMode = (values["anchorMode"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "pos"
            val coordMode = (values["coordMode"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "absolute"
            if (formatId == "v7" && op == "play" && anchorMode == "pos" && coordMode == "relative") {
                return "epiphy_audio.studio.export.noV7ForRelativeReason" to emptyList()
            }
            return null
        }

        private fun parseNonEmptyResourceId(raw: String?): String? {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return null
            val rl = net.minecraft.resources.ResourceLocation.tryParse(clean) ?: return null
            if (rl.namespace.isEmpty() || rl.path.isEmpty()) return null
            return rl.toString()
        }

        private fun parseExplicitNamespacedId(raw: String?): String? {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            if (':' !in clean) return null
            return parseNonEmptyResourceId(clean)
        }

        private fun sanitizeBlockId(raw: String?): String =
            parseNonEmptyResourceId(raw) ?: "minecraft:jukebox"

        private fun sanitizeDimensionId(raw: String?): String =
            parseNonEmptyResourceId(raw) ?: "minecraft:overworld"

        private fun parseFiniteCoord(raw: Any?, fallback: Double): Double {
            val v = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }
            return if (v != null && v.isFinite()) v else fallback
        }

        private fun formatCoord(v: Double): String {
            val rounded = kotlin.math.round(v)
            return if (kotlin.math.abs(v - rounded) < 1e-6) {
                rounded.toLong().toString()
            } else {
                java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
            }
        }

        private fun normalizeSoundId(rawSoundInput: String): String {
            val trimmed = rawSoundInput.trim()
            if (trimmed.isEmpty()) return "minecraft:music_disc.otherside"
            val resolved = LocalAudioAliasStore.resolveAudioRef(trimmed).trim()
            if (resolved.isEmpty()) return "minecraft:music_disc.otherside"
            val source = resolved.substringBefore(':').lowercase(Locale.ROOT)
            return if (source == "file" || source == "server") {
                val path = EpiphyAssetDistributionService.normalizeSafeRelPath(resolved.substringAfter(':'))
                val ext = path?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
                if (path != null && ext in setOf("wav", "ogg", "mp3", "flac")) "$source:$path"
                else "minecraft:music_disc.otherside"
            } else {
                parseNonEmptyResourceId(resolved) ?: "minecraft:music_disc.otherside"
            }
        }

        override fun exportAll(values: Map<String, Any>): StudioExportBundle {
            val op = ((values["op"] as? String) ?: "play").trim().lowercase(Locale.ROOT)
            if (op == "stop") {
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "stop", emptyMap())
                return StudioExportBundle(
                    v7StepJson = v7,
                    flatCommand = "/epiphy audio stopall",
                    kubeJsSnippet = "EpiphyAudio.stopAll();",
                    definePresetJson = ""
                )
            }

            if (op == "unbind") {
                val bindTarget = sanitizeBlockId(values["bindBlock"] as? String)
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "unbind", bindTarget, emptyMap())
                val programId = "studio:audio/${bindTarget.replace(':', '/')}"
                val qProg = com.google.gson.JsonPrimitive(programId).toString()
                return StudioExportBundle(
                    v7StepJson = v7,
                    flatCommand = "",
                    kubeJsSnippet = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });""",
                    definePresetJson = ""
                )
            }

            val anchorMode = if ((values["anchorMode"] as? String)?.trim()?.lowercase(Locale.ROOT) == "global_2d") "global_2d" else "pos"
            val falloffRaw = ((values["falloff"] as? String) ?: "smooth").trim().lowercase(Locale.ROOT)
            val falloff = if (falloffRaw in setOf("smooth", "linear", "cutoff", "flat", "custom")) falloffRaw else "smooth"
            val curvePoints = ((values["curvePoints"] as? String) ?: "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0").trim()
                .ifBlank { "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0" }
            val range = ((values["range"] as? Number)?.toDouble() ?: 32.0).coerceIn(4.0, 128.0)
            val volume = ((values["volume"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.1, 2.0)
            val pitch = ((values["pitch"] as? Number)?.toDouble() ?: 1.0).coerceIn(0.5, 2.0)
            val loop = (values["loop"] as? Boolean) ?: true
            val duck = (values["duck"] as? Boolean) ?: true
            val rStr = String.format(Locale.ROOT, "%.0f", range)
            val vStr = String.format(Locale.ROOT, "%.1f", volume)
            val pStr = String.format(Locale.ROOT, "%.2f", pitch)
            val soundId = normalizeSoundId((values["sound"] as? String).orEmpty())
            val quotedSound = com.google.gson.JsonPrimitive(soundId).toString()

            val stepParams = linkedMapOf<String, V7TypedValue>(
                "sound" to V7TypedValue.Text(soundId),
                "falloff" to V7TypedValue.Text(falloff),
                "range" to V7TypedValue.WorldLength(range),
                "volume" to V7TypedValue.Scalar(volume),
                "pitch" to V7TypedValue.Scalar(pitch),
                "loop" to V7TypedValue.Flag(loop),
                "duckVanillaMusic" to V7TypedValue.Flag(duck)
            )
            if (falloff == "custom") {
                stepParams["curvePoints"] = V7TypedValue.Text(curvePoints)
            }

            if (op == "bind") {
                val bindTarget = sanitizeBlockId(values["bindBlock"] as? String)
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "bind", bindTarget, stepParams)
                val programId = "studio:audio/${bindTarget.replace(':', '/')}"
                val qProg = com.google.gson.JsonPrimitive(programId).toString()
                val kjs = """EpiphyNative.upsertV7Program({ owner: "studio", programId: $qProg, run: [$v7] });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
            }

            val flatCurveSuffix = if (falloff == "custom") " curvePoints=$curvePoints" else ""
            val kjsCurveField = if (falloff == "custom") """, curvePoints: ${com.google.gson.JsonPrimitive(curvePoints)}""" else ""

            if (anchorMode == "global_2d") {
                stepParams["anchorMode"] = V7TypedValue.Text("global_2d")
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "play", stepParams)
                val flat = """/epiphy audio all $quotedSound $falloff$flatCurveSuffix range=$rStr volume=$vStr pitch=$pStr loop=$loop duck=$duck"""
                val kjs = """EpiphyAudio.toAll($quotedSound, { falloff: "$falloff"$kjsCurveField, range: $rStr, volume: $vStr, pitch: $pStr, loop: $loop, duckVanillaMusic: $duck });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            val coordMode = if ((values["coordMode"] as? String)?.trim()?.lowercase(Locale.ROOT) == "relative") "relative" else "absolute"
            if (coordMode == "absolute") {
                val dim = sanitizeDimensionId(values["dimension"] as? String)
                val xVal = parseFiniteCoord(values["x"], 0.0)
                val yVal = parseFiniteCoord(values["y"], 64.0)
                val zVal = parseFiniteCoord(values["z"], 0.0)
                val xStr = formatCoord(xVal)
                val yStr = formatCoord(yVal)
                val zStr = formatCoord(zVal)
                val qDim = com.google.gson.JsonPrimitive(dim).toString()
                stepParams["anchorMode"] = V7TypedValue.Text("pos")
                stepParams["coordMode"] = V7TypedValue.Text("absolute")
                stepParams["dimension"] = V7TypedValue.Text(dim)
                stepParams["x"] = V7TypedValue.Scalar(xVal)
                stepParams["y"] = V7TypedValue.Scalar(yVal)
                stepParams["z"] = V7TypedValue.Scalar(zVal)
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "play", stepParams)
                val flat = """/epiphy audio pos $dim $xStr $yStr $zStr $quotedSound $falloff$flatCurveSuffix range=$rStr volume=$vStr pitch=$pStr loop=$loop duck=$duck"""
                val kjs = """EpiphyAudio.at($xStr, $yStr, $zStr, $qDim, $quotedSound, { falloff: "$falloff"$kjsCurveField, range: $rStr, volume: $vStr, pitch: $pStr, loop: $loop, duckVanillaMusic: $duck });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            val flat = """/epiphy audio at ~ ~ ~ $quotedSound $falloff$flatCurveSuffix range=$rStr volume=$vStr pitch=$pStr loop=$loop duck=$duck"""
            val kjs = """EpiphyAudio.at(pos.x, pos.y, pos.z, level, $quotedSound, { falloff: "$falloff"$kjsCurveField, range: $rStr, volume: $vStr, pitch: $pStr, loop: $loop, duckVanillaMusic: $duck });"""
            return StudioExportBundle(v7StepJson = "", flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
        }

        override fun triggerPreview(values: Map<String, Any>): PanelActionFeedback {
            val sound = normalizeSoundId((values["sound"] as? String).orEmpty())
            val anchorMode = ((values["anchorMode"] as? String) ?: "pos").trim().lowercase(Locale.ROOT)
            val falloff = ((values["falloff"] as? String) ?: "smooth").trim().lowercase(Locale.ROOT)
            val curvePoints = ((values["curvePoints"] as? String) ?: "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0").trim()
            val wireFalloff = if (falloff == "custom") "custom:$curvePoints" else falloff
            val range = ((values["range"] as? Number)?.toFloat() ?: 32.0f).coerceIn(4f, 128f)
            val volume = ((values["volume"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.1f, 2.0f)
            val pitch = ((values["pitch"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.5f, 2.0f)
            val ok = AudioStudioHostImpl.auditionSound(
                sound, volume, pitch, range, wireFalloff,
                spatial3D = (anchorMode != "global_2d" && falloff != "flat")
            )
            return PanelActionFeedback(
                ok,
                if (ok) "epiphy_audio.studio.toast.auditionStarted" else "epiphy_surface2d.panel.toast.actionFailed"
            )
        }

        override fun stopPreview() {
            AudioStudioHostImpl.stopAudition()
        }

        private fun unwrapJsonCandidate(trimmed: String): com.google.gson.JsonObject? {
            if (trimmed.startsWith("{")) {
                return runCatching { com.google.gson.JsonParser.parseString(trimmed).asJsonObject }.getOrNull()
            }
            val match = Regex("""^Epiphy(?:Native|ControlBus)\.(?:upsertV7Program|submitV7Program|loadV7Program|upsertV7|submitV7)\(\s*(\{[\s\S]*\})\s*\)\s*;?$""")
                .matchEntire(trimmed)
            if (match != null) {
                return runCatching { com.google.gson.JsonParser.parseString(match.groupValues[1]).asJsonObject }.getOrNull()
            }
            return null
        }

        private fun absorbAudioCommonOptions(p: com.google.gson.JsonObject, out: MutableMap<String, Any>): dev.epiphy.api.panel.StudioImportOutcome? {
            (p.get("sound") ?: p.get("soundId"))?.takeIf { it.isJsonPrimitive }?.asString?.let { out["sound"] = it }
            if (p.has("falloff")) {
                val fo = p.get("falloff")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (fo !in SUPPORTED_FALLOFFS) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("falloff=$fo"))
                }
                out["falloff"] = fo
            }
            p.get("curvePoints")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["curvePoints"] = it }
            if (p.has("range")) {
                val rEl = p.get("range")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
                val rNum = when {
                    rEl == null -> null
                    rEl.isNumber -> rEl.asDouble
                    else -> rEl.asString.trim().split(' ').firstOrNull()?.toDoubleOrNull()
                }
                if (rNum == null || !rNum.isFinite() || rNum !in 4.0..128.0) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("range", "4..128"))
                }
                out["range"] = rNum
            }
            if (p.has("volume")) {
                val vNum = runCatching { p.get("volume").asDouble }.getOrNull()
                if (vNum == null || !vNum.isFinite() || vNum !in 0.1..2.0) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("volume", "0.1..2.0"))
                }
                out["volume"] = vNum
            }
            if (p.has("pitch")) {
                val pNum = runCatching { p.get("pitch").asDouble }.getOrNull()
                if (pNum == null || !pNum.isFinite() || pNum !in 0.5..2.0) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("pitch", "0.5..2.0"))
                }
                out["pitch"] = pNum
            }
            if (p.has("loop")) {
                val b = runCatching { p.get("loop").asJsonPrimitive.asBoolean }.getOrNull()
                    ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("loop"))
                out["loop"] = b
            }
            val duckEl = p.get("duckVanillaMusic") ?: p.get("duck")
            if (duckEl != null) {
                val b = runCatching { duckEl.asJsonPrimitive.asBoolean }.getOrNull()
                    ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("duck"))
                out["duck"] = b
            }
            return null
        }

        override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            val out = LinkedHashMap<String, Any>()

            val obj = unwrapJsonCandidate(trimmed)
            if (obj != null) {
                val stepObj = when {
                    obj.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget -> obj
                    obj.get("run")?.takeIf { it.isJsonArray && it.asJsonArray.size() > 0 } != null -> {
                        val first = obj.getAsJsonArray("run")[0]?.takeIf { it.isJsonObject }?.asJsonObject
                        if (first?.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget) first else null
                    }
                    else -> null
                }
                if (stepObj != null) {
                    val rawOp = stepObj.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    if (rawOp !in SUPPORTED_OPS) {
                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
                    }
                    out["op"] = rawOp
                    if (rawOp == "bind" || rawOp == "unbind") {
                        val rawBlk = stepObj.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val validBlk = parseNonEmptyResourceId(rawBlk)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("target"))
                        out["bindBlock"] = validBlk
                    }
                    val p = stepObj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                    if (p != null) {
                        val hasCoords = p.has("x") || p.has("y") || p.has("z")
                        val rawAnchor = p.get("anchorMode")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)
                        val rawCoordMode = p.get("coordMode")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)
                        if (rawOp == "play") {
                            when {
                                rawAnchor == "global_2d" -> {
                                    out["anchorMode"] = "global_2d"
                                }
                                hasCoords || rawCoordMode == "absolute" -> {
                                    if (!(p.has("x") && p.has("y") && p.has("z"))) {
                                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                                    }
                                    val xNum = runCatching { p.get("x").asDouble }.getOrNull()?.takeIf { it.isFinite() }
                                    val yNum = runCatching { p.get("y").asDouble }.getOrNull()?.takeIf { it.isFinite() }
                                    val zNum = runCatching { p.get("z").asDouble }.getOrNull()?.takeIf { it.isFinite() }
                                    if (xNum == null || yNum == null || zNum == null) {
                                        return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                                    }
                                    val dimRaw = (p.get("dimension") ?: p.get("dim"))?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT)
                                        ?: "minecraft:overworld"
                                    val validDim = parseExplicitNamespacedId(dimRaw)
                                        ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidDimension", listOf(dimRaw))
                                    out["anchorMode"] = "pos"
                                    out["coordMode"] = "absolute"
                                    out["dimension"] = validDim
                                    out["x"] = formatCoord(xNum)
                                    out["y"] = formatCoord(yNum)
                                    out["z"] = formatCoord(zNum)
                                }
                                rawCoordMode == "relative" || rawAnchor == "pos" -> {
                                    out["anchorMode"] = "pos"
                                    out["coordMode"] = "relative"
                                }
                                else -> {
                                    out["anchorMode"] = "global_2d"
                                }
                            }
                        }
                        absorbAudioCommonOptions(p, out)?.let { return it }
                    }
                    return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                }

                val presets = obj.get("define")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("presets")?.takeIf { it.isJsonObject }?.asJsonObject
                if (presets != null) {
                    for ((_, el) in presets.entrySet()) {
                        val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val cap = pObj.get("capability")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        if (cap != v7OnTarget) continue
                        out["op"] = "play"
                        absorbAudioCommonOptions(pObj, out)?.let { return it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                }
                return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
            }

            val cmdMatch = Regex("""^/?epiphy\s+audio(?:\s+(.*))?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (cmdMatch != null) {
                val afterAudio = cmdMatch.groupValues[1].trim()
                if (afterAudio.isEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unknownOp", listOf("<empty>"))
                }
                val verb = afterAudio.substringBefore(' ').lowercase(Locale.ROOT)
                if (verb in READ_ONLY_QUERY_VERBS) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.queryNotEditable", listOf(verb))
                }
                if (verb == "stopall" || (verb == "stop" && afterAudio.trim().equals("stop", ignoreCase = true))) {
                    out["op"] = "stop"
                    return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                }
                if (verb in setOf("stop", "stoptag", "stopsound", "stopfor", "update", "follow", "play", "dim")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unsupportedAnchorExpr", listOf(verb))
                }
                if (verb !in setOf("all", "at", "pos")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unknownOp", listOf(verb))
                }
                out["op"] = "play"
                var restSpec = afterAudio.removePrefix(afterAudio.substringBefore(' ')).trimStart()
                when (verb) {
                    "all" -> {
                        out["anchorMode"] = "global_2d"
                    }
                    "at" -> {
                        val parts = restSpec.split(Regex("""\s+"""), limit = 4)
                        if (parts.size < 4) {
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                        }
                        val c0 = parts[0]; val c1 = parts[1]; val c2 = parts[2]
                        restSpec = parts[3]
                        if (c0 == "~" && c1 == "~" && c2 == "~") {
                            out["anchorMode"] = "pos"
                            out["coordMode"] = "relative"
                        } else if (c0.startsWith("~") || c1.startsWith("~") || c2.startsWith("~") ||
                            c0.startsWith("^") || c1.startsWith("^") || c2.startsWith("^")
                        ) {
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unsupportedAnchorExpr", listOf("$c0 $c1 $c2"))
                        } else {
                            // `/epiphy audio at <x> <y> <z>` 隐含执行者当前维度，表单需显式维度，提示改用 pos <dim> <x> <y> <z> 或明确无法确定维度
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.atMissingExplicitDim")
                        }
                    }
                    "pos" -> {
                        val parts = restSpec.split(Regex("""\s+"""), limit = 5)
                        if (parts.size < 5) {
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                        }
                        val rawDim = parts[0].trim().lowercase(Locale.ROOT)
                        val validDim = parseExplicitNamespacedId(rawDim)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidDimension", listOf(parts[0]))
                        val c0 = parts[1]; val c1 = parts[2]; val c2 = parts[3]
                        restSpec = parts[4]
                        if (c0.startsWith("~") || c1.startsWith("~") || c2.startsWith("~") ||
                            c0.startsWith("^") || c1.startsWith("^") || c2.startsWith("^")
                        ) {
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unsupportedAnchorExpr", listOf("$rawDim $c0 $c1 $c2"))
                        }
                        val xNum = c0.toDoubleOrNull()?.takeIf { it.isFinite() }
                        val yNum = c1.toDoubleOrNull()?.takeIf { it.isFinite() }
                        val zNum = c2.toDoubleOrNull()?.takeIf { it.isFinite() }
                        if (xNum == null || yNum == null || zNum == null) {
                            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                        }
                        out["anchorMode"] = "pos"
                        out["coordMode"] = "absolute"
                        out["dimension"] = validDim
                        out["x"] = formatCoord(xNum)
                        out["y"] = formatCoord(yNum)
                        out["z"] = formatCoord(zNum)
                    }
                }
                val (soundToken, optsTail) = extractLeadingQuotedOrWord(restSpec)
                if (soundToken.isEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("sound"))
                }
                out["sound"] = soundToken
                val parsed = V7FlatSpecParser.parse(optsTail, AudioCommands.SPEC_SCHEMA)
                if (parsed.unknownKeys().isNotEmpty()) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf(parsed.unknownKeys().first()))
                }
                if (parsed.has("falloff")) {
                    val fo = parsed.getString("falloff", "smooth").trim().lowercase(Locale.ROOT)
                    if (fo !in SUPPORTED_FALLOFFS) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("falloff=$fo"))
                    out["falloff"] = fo
                }
                if (parsed.has("curvePoints")) out["curvePoints"] = parsed.getString("curvePoints", "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0")
                if (parsed.has("range")) {
                    val r = parsed.getDouble("range", Double.NaN)
                    if (!r.isFinite() || r !in 4.0..128.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("range", "4..128"))
                    out["range"] = r
                }
                if (parsed.has("volume")) {
                    val v = parsed.getDouble("volume", Double.NaN)
                    if (!v.isFinite() || v !in 0.1..2.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("volume", "0.1..2.0"))
                    out["volume"] = v
                }
                if (parsed.has("pitch")) {
                    val p = parsed.getDouble("pitch", Double.NaN)
                    if (!p.isFinite() || p !in 0.5..2.0) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.outOfRange", listOf("pitch", "0.5..2.0"))
                    out["pitch"] = p
                }
                if (parsed.has("loop")) out["loop"] = parsed.getBoolean("loop", true)
                if (parsed.has("duck")) out["duck"] = parsed.getBoolean("duck", true)
                return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
            }

            if (trimmed.startsWith("EpiphyAudio.")) {
                val callMatch = Regex("""^EpiphyAudio\.([A-Za-z0-9_]+)\(([\s\S]*)\)\s*;?$""").matchEntire(trimmed)
                    ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("KubeJS"))
                val fn = callMatch.groupValues[1]
                val args = splitTopLevelJsArgs(callMatch.groupValues[2].trim())
                when (fn) {
                    "stopAll" -> {
                        out["op"] = "stop"
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    "toAll" -> {
                        out["op"] = "play"
                        out["anchorMode"] = "global_2d"
                        val snd = args.getOrNull(0)?.trim()?.removeSurrounding("\"") ?: ""
                        if (snd.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("sound"))
                        out["sound"] = snd
                        val optsObj = args.getOrNull(1)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) absorbAudioCommonOptions(optsObj, out)?.let { return it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    "at" -> {
                        if (args.size < 5) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidCoords")
                        out["op"] = "play"
                        out["anchorMode"] = "pos"
                        val a0 = args[0].trim(); val a1 = args[1].trim(); val a2 = args[2].trim(); val a3 = args[3].trim()
                        val snd = args[4].trim().removeSurrounding("\"")
                        if (snd.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("sound"))
                        out["sound"] = snd
                        if (a0 == "pos.x" && a1 == "pos.y" && a2 == "pos.z" && a3 == "level") {
                            out["coordMode"] = "relative"
                        } else {
                            val xNum = a0.toDoubleOrNull()?.takeIf { it.isFinite() }
                            val yNum = a1.toDoubleOrNull()?.takeIf { it.isFinite() }
                            val zNum = a2.toDoubleOrNull()?.takeIf { it.isFinite() }
                            if (xNum == null || yNum == null || zNum == null) {
                                return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unsupportedAnchorExpr", listOf("$a0, $a1, $a2, $a3"))
                            }
                            if (!a3.startsWith("\"") || !a3.endsWith("\"")) {
                                return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unsupportedAnchorExpr", listOf(a3))
                            }
                            val rawDim = a3.removeSurrounding("\"").trim().lowercase(Locale.ROOT)
                            val validDim = parseExplicitNamespacedId(rawDim)
                                ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidDimension", listOf(rawDim))
                            out["coordMode"] = "absolute"
                            out["dimension"] = validDim
                            out["x"] = formatCoord(xNum)
                            out["y"] = formatCoord(yNum)
                            out["z"] = formatCoord(zNum)
                        }
                        val optsObj = args.getOrNull(5)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) absorbAudioCommonOptions(optsObj, out)?.let { return it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    "bindBlock" -> {
                        val rawBlk = args.getOrNull(0)?.trim()?.removeSurrounding("\"")?.lowercase(Locale.ROOT).orEmpty()
                        val validBlk = parseNonEmptyResourceId(rawBlk)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("bindBlock"))
                        out["op"] = "bind"
                        out["bindBlock"] = validBlk
                        val optsObj = args.getOrNull(1)?.let(::parseJsLiteralObjectOrNull)
                        if (optsObj != null) absorbAudioCommonOptions(optsObj, out)?.let { return it }
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    "unbindBlock" -> {
                        val rawBlk = args.getOrNull(0)?.trim()?.removeSurrounding("\"")?.lowercase(Locale.ROOT).orEmpty()
                        val validBlk = parseNonEmptyResourceId(rawBlk)
                            ?: return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.invalidParam", listOf("bindBlock"))
                        out["op"] = "unbind"
                        out["bindBlock"] = validBlk
                        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
                    }
                    else -> return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy_audio.studio.import.unknownOp", listOf(fn))
                }
            }

            return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        }

        override fun importFromText(rawText: String): Map<String, Any>? =
            (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values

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

        private fun parseJsLiteralObjectOrNull(raw: String): com.google.gson.JsonObject? = runCatching {
            val t = raw.trim()
            if (!t.startsWith("{") || !t.endsWith("}")) return null
            com.google.gson.JsonParser.parseString(t).asJsonObject
        }.getOrNull()

        private fun extractLeadingQuotedOrWord(input: String): Pair<String, String> {
            val s = input.trimStart()
            if (s.isEmpty()) return "" to ""
            if (s.startsWith("\"")) {
                var i = 1
                val sb = StringBuilder()
                while (i < s.length) {
                    val c = s[i]
                    if (c == '\\' && i + 1 < s.length) {
                        sb.append(s[i + 1])
                        i += 2
                        continue
                    }
                    if (c == '"') {
                        return sb.toString() to s.substring(i + 1).trimStart()
                    }
                    sb.append(c)
                    i++
                }
                return sb.toString() to ""
            }
            val sp = s.indexOf(' ')
            return if (sp < 0) s to "" else s.substring(0, sp) to s.substring(sp + 1).trimStart()
        }
    }

    fun init(modBus: IEventBus, forgeBus: IEventBus) {
        ControlPanelRegistry.registerSection(AudioPanelSectionContributor)
        EpiphyConfigSectionRegistry.register(EpiphyPanelHostBridge.adaptToLegacySection(AudioPanelSectionContributor))
        ControlPanelRegistry.registerStudioTarget(AudioFieldStudioTarget)
        ControlPanelRegistry.registerStudioMediaHost(AudioStudioHostImpl)
        ControlPanelRegistry.registerDomainStatus(
            PanelDomainStatus(
                domainId = "audio.runtime",
                moduleId = "epiphy_audio",
                sortOrder = 40,
                titleKey = "epiphy_audio.panel.domainTitle",
                statusSupplier = {
                    val active = EpiphyAudioConfig.spatialAudioEnabled
                    PanelActionFeedback(
                        ok = active,
                        messageKey = if (active) "epiphy_audio.panel.domainActive" else "epiphy_audio.panel.domainPaused"
                    )
                }
            )
        )
        ControlPanelRegistry.registerModuleShortLabelKey("epiphy_audio", "epiphy_audio.panel.moduleShort")
        ControlPanelRegistry.registerHealthGroupLabelKey("audio", "epiphy_audio.panel.health.group.audio")
        ControlPanelRegistry.registerHealthCheckLabelKey("audio", "audio_handle_headroom", "epiphy_audio.panel.health.check.audioHandleHeadroom")
        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory::class.java) {
            ConfigScreenHandler.ConfigScreenFactory { _, parent ->
                EpiphyPanelHostBridge.createBestConfigScreen(parent, focusSectionId = "epiphy_audio")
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
        modBus.addListener(::onSoundEngineLoad)
        forgeBus.addListener(::onClientTick)
        forgeBus.addListener(::onClientLoggingOut)
    }

    private object AudioStudioHostImpl : StudioMediaHostSpi {
        private val SUPPORTED_EXTS = setOf("wav", "ogg", "mp3", "flac")

        private fun localAudioRoot(): java.nio.file.Path {
            EpiphyRuntime.ensureInitialized()
            val dir = EpiphyRuntime.dataManager.dataRoot.resolve("local-audio")
            runCatching { Files.createDirectories(dir) }
            return dir
        }

        override fun listLocalAudioFiles(): List<StudioMediaAssetEntry> {
            val root = localAudioRoot()
            if (!Files.isDirectory(root)) return emptyList()
            val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return emptyList()
            val out = ArrayList<StudioMediaAssetEntry>()
            runCatching {
                Files.walk(realRoot, 4).use { stream ->
                    stream.filter { !Files.isSymbolicLink(it) && Files.isRegularFile(it) }.forEach { f ->
                        val realFile = runCatching { f.toRealPath() }.getOrNull()
                        if (realFile == null || !realFile.startsWith(realRoot)) return@forEach
                        val ext = f.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (ext in SUPPORTED_EXTS) {
                            val rel = realRoot.relativize(realFile).toString().replace('\\', '/')
                            val sz = runCatching { Files.size(realFile) }.getOrDefault(0L)
                            val durText = AudioDurationProbe.formatDuration(realFile)
                            val detailStr = if (durText.isNotEmpty()) {
                                "${ext.uppercase(Locale.ROOT)} · $durText"
                            } else {
                                ext.uppercase(Locale.ROOT)
                            }
                            out.add(
                                StudioMediaAssetEntry(
                                    id = "file:$rel",
                                    sourceKind = "file",
                                    displayName = rel,
                                    detail = detailStr,
                                    sizeBytes = sz,
                                    cachedLocally = true
                                )
                            )
                        }
                    }
                }
            }
            return out.sortedBy { it.displayName }.take(256)
        }

        override fun listLocalAudioAliases(): Map<String, String> =
            LocalAudioAliasStore.listAliases()

        override fun upsertLocalAudioAlias(aliasId: String, fileRef: String): Boolean =
            LocalAudioAliasStore.upsertAlias(aliasId, fileRef)

        override fun deleteLocalAudioAlias(aliasId: String): Boolean =
            LocalAudioAliasStore.deleteAlias(aliasId)

        override fun openLocalAudioDirectory(): Boolean {
            val dir = localAudioRoot()
            return runCatching {
                net.minecraft.Util.getPlatform().openFile(dir.toFile())
                true
            }.getOrDefault(false)
        }

        override fun listServerSharedAudio(): List<StudioMediaAssetEntry> {
            return EpiphyAssetDistributionService.listClientKnownSharedAssets(SUPPORTED_EXTS).map { item ->
                val ext = item.relPath.substringAfterLast('.', "").uppercase(Locale.ROOT)
                StudioMediaAssetEntry(
                    id = "server:${item.relPath}",
                    sourceKind = "server",
                    displayName = item.relPath,
                    detail = ext,
                    sizeBytes = item.sizeBytes,
                    cachedLocally = item.cachedLocally
                )
            }
        }

        override fun requestRefreshServerSharedAudio() {
            EpiphyAssetDistributionService.requestClientSharedCatalog()
        }

        override fun serverSharedCatalogVersion(): Long =
            EpiphyAssetDistributionService.clientCatalogVersion.get()

        override fun auditionSound(
            soundId: String,
            volume: Float,
            pitch: Float,
            range: Float,
            falloff: String,
            spatial3D: Boolean
        ): Boolean = AudioClientPlayerEngine.INSTANCE.playLocalAudition(
            soundId,
            volume,
            pitch,
            range,
            AudioFalloff.parse(falloff),
            spatial3D,
            AudioFalloff.extractCustomCurveSpec(falloff)
        )

        override fun modulateAudition(
            volume: Float,
            pitch: Float,
            range: Float,
            falloff: String,
            spatial3D: Boolean
        ): Boolean = AudioClientPlayerEngine.INSTANCE.modulateLocalAudition(
            volume,
            pitch,
            range,
            AudioFalloff.parse(falloff),
            spatial3D,
            AudioFalloff.extractCustomCurveSpec(falloff)
        )

        override fun stopAudition() {
            AudioClientPlayerEngine.INSTANCE.stopLocalAudition()
        }

        override fun activeAuditionSoundId(): String? =
            AudioClientPlayerEngine.INSTANCE.getActiveAuditionSoundId()
    }

    private fun onSoundEngineLoad(@Suppress("UNUSED_PARAMETER") event: SoundEngineLoadEvent) {
        AudioClientPlayerEngine.INSTANCE.onSoundEngineReloaded()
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
