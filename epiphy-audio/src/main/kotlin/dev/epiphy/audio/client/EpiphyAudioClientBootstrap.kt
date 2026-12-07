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

        private fun sanitizeBlockId(raw: String?): String {
            val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
            return net.minecraft.resources.ResourceLocation.tryParse(clean)?.toString() ?: "minecraft:jukebox"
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
                net.minecraft.resources.ResourceLocation.tryParse(resolved.lowercase(Locale.ROOT))?.toString()
                    ?: "minecraft:music_disc.otherside"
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
                val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "play", stepParams)
                val flat = """/epiphy audio all $quotedSound $falloff$flatCurveSuffix range=$rStr volume=$vStr pitch=$pStr loop=$loop duck=$duck"""
                val kjs = """EpiphyAudio.toAll($quotedSound, { falloff: "$falloff"$kjsCurveField, range: $rStr, volume: $vStr, pitch: $pStr, loop: $loop, duckVanillaMusic: $duck });"""
                return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
            }

            stepParams["dimension"] = V7TypedValue.Text("minecraft:overworld")
            stepParams["x"] = V7TypedValue.Scalar(0.0)
            stepParams["y"] = V7TypedValue.Scalar(64.0)
            stepParams["z"] = V7TypedValue.Scalar(0.0)
            val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "play", stepParams)
            val flat = """/epiphy audio at ~ ~ ~ $quotedSound $falloff$flatCurveSuffix range=$rStr volume=$vStr pitch=$pStr loop=$loop duck=$duck"""
            val kjs = """EpiphyAudio.at(pos.x, pos.y, pos.z, level, $quotedSound, { falloff: "$falloff"$kjsCurveField, range: $rStr, volume: $vStr, pitch: $pStr, loop: $loop, duckVanillaMusic: $duck });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = flat, kubeJsSnippet = kjs, definePresetJson = "")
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

        override fun importFromText(rawText: String): Map<String, Any>? {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return null
            val out = LinkedHashMap<String, Any>()
            val obj = runCatching {
                if (trimmed.startsWith("{")) com.google.gson.JsonParser.parseString(trimmed).asJsonObject else null
            }.getOrNull()
            if (obj != null) {
                val on = obj.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                if (on == v7OnTarget) {
                    val op = obj.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT) ?: "play"
                    out["op"] = if (op in setOf("play", "bind", "unbind", "stop")) op else "play"
                    obj.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["bindBlock"] = sanitizeBlockId(it) }
                    val p = obj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
                    if (p != null) {
                        out["anchorMode"] = if (p.has("x") || p.has("y") || p.has("z")) "pos" else "global_2d"
                        (p.get("sound") ?: p.get("soundId"))?.takeIf { it.isJsonPrimitive }?.asString?.let { out["sound"] = it }
                        p.get("falloff")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["falloff"] = it }
                        p.get("curvePoints")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["curvePoints"] = it }
                        p.get("range")?.takeIf { it.isJsonPrimitive }?.asString?.split(' ')?.firstOrNull()?.toDoubleOrNull()?.let {
                            out["range"] = it.coerceIn(4.0, 128.0)
                        }
                        p.get("volume")?.takeIf { it.isJsonPrimitive }?.let { el ->
                            runCatching { el.asDouble }.getOrNull()?.let { out["volume"] = it.coerceIn(0.1, 2.0) }
                        }
                        p.get("pitch")?.takeIf { it.isJsonPrimitive }?.let { el ->
                            runCatching { el.asDouble }.getOrNull()?.let { out["pitch"] = it.coerceIn(0.5, 2.0) }
                        }
                        p.get("loop")?.takeIf { it.isJsonPrimitive }?.let { el ->
                            runCatching { el.asBoolean }.getOrNull()?.let { out["loop"] = it }
                        }
                        (p.get("duckVanillaMusic") ?: p.get("duck"))?.takeIf { it.isJsonPrimitive }?.let { el ->
                            runCatching { el.asBoolean }.getOrNull()?.let { out["duck"] = it }
                        }
                    }
                    return out
                }
                val presets = obj.get("define")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("presets")?.takeIf { it.isJsonObject }?.asJsonObject
                if (presets != null) {
                    for ((_, el) in presets.entrySet()) {
                        val pObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val cap = pObj.get("capability")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        if (cap != v7OnTarget) continue
                        out["op"] = "play"
                        (pObj.get("sound") ?: pObj.get("soundId"))?.takeIf { it.isJsonPrimitive }?.asString?.let { out["sound"] = it }
                        pObj.get("falloff")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["falloff"] = it }
                        pObj.get("curvePoints")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["curvePoints"] = it }
                        pObj.get("range")?.takeIf { it.isJsonPrimitive }?.let { pel ->
                            runCatching { pel.asDouble }.getOrNull()?.let { out["range"] = it.coerceIn(4.0, 128.0) }
                        }
                        pObj.get("volume")?.takeIf { it.isJsonPrimitive }?.let { pel ->
                            runCatching { pel.asDouble }.getOrNull()?.let { out["volume"] = it.coerceIn(0.1, 2.0) }
                        }
                        pObj.get("pitch")?.takeIf { it.isJsonPrimitive }?.let { pel ->
                            runCatching { pel.asDouble }.getOrNull()?.let { out["pitch"] = it.coerceIn(0.5, 2.0) }
                        }
                        pObj.get("loop")?.takeIf { it.isJsonPrimitive }?.let { pel ->
                            runCatching { pel.asBoolean }.getOrNull()?.let { out["loop"] = it }
                        }
                        (pObj.get("duckVanillaMusic") ?: pObj.get("duck"))?.takeIf { it.isJsonPrimitive }?.let { pel ->
                            runCatching { pel.asBoolean }.getOrNull()?.let { out["duck"] = it }
                        }
                        return out
                    }
                }
                return null
            }

            if (trimmed.startsWith("/epiphy", ignoreCase = true) && trimmed.contains("audio", ignoreCase = true)) {
                val afterAudio = trimmed.replace(Regex("""^/epiphy\s+audio\s+""", RegexOption.IGNORE_CASE), "")
                val verb = afterAudio.substringBefore(' ').lowercase(Locale.ROOT)
                if (verb.startsWith("stop")) {
                    out["op"] = "stop"
                    return out
                }
                out["op"] = "play"
                out["anchorMode"] = if (verb == "all") "global_2d" else "pos"
                val restSpec = when {
                    verb == "at" -> afterAudio.removePrefix(afterAudio.substringBefore(' ')).trim()
                        .replace(Regex("""^\S+\s+\S+\s+\S+\s+"""), "")
                    verb == "pos" -> afterAudio.removePrefix(afterAudio.substringBefore(' ')).trim()
                        .replace(Regex("""^\S+\s+\S+\s+\S+\s+\S+\s+"""), "")
                    verb in setOf("play", "follow", "dim") -> afterAudio.removePrefix(afterAudio.substringBefore(' ')).trim()
                        .replace(Regex("""^\S+\s+"""), "")
                    verb == "all" -> afterAudio.removePrefix(afterAudio.substringBefore(' ')).trim()
                    else -> afterAudio
                }
                val (soundToken, optsTail) = extractLeadingQuotedOrWord(restSpec)
                if (soundToken.isNotEmpty()) out["sound"] = soundToken
                val parsed = V7FlatSpecParser.parse(optsTail, AudioCommands.SPEC_SCHEMA)
                if (parsed.has("falloff")) out["falloff"] = parsed.getString("falloff", "smooth")
                if (parsed.has("curvePoints")) out["curvePoints"] = parsed.getString("curvePoints", "0.0:1.0,0.35:0.85,0.7:0.35,1.0:0.0")
                if (parsed.has("range")) out["range"] = parsed.getDouble("range", 32.0).coerceIn(4.0, 128.0)
                if (parsed.has("volume")) out["volume"] = parsed.getDouble("volume", 1.0).coerceIn(0.1, 2.0)
                if (parsed.has("pitch")) out["pitch"] = parsed.getDouble("pitch", 1.0).coerceIn(0.5, 2.0)
                if (parsed.has("loop")) out["loop"] = parsed.getBoolean("loop", true)
                if (parsed.has("duck")) out["duck"] = parsed.getBoolean("duck", true)
                return out.ifEmpty { null }
            }
            return null
        }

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
