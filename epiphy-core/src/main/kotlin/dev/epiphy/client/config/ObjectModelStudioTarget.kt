// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.epiphy.api.panel.PanelChoiceOption
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7Capability
import java.util.Locale

/**
 * `object_model` Studio 创作台能力描述器（从 [CoreEomPanelContributors] 抽离，复用缓存 [GSON] 并严格消毒导出与导入文本）。
 *
 * 已知边界：
 * - 非法目标 ID（非 `[a-z0-9_.:/-]`）将被清洗回退至 `studio:custom_unit`，并在 KubeJS 导出中使用 JSON 转义防脚本注入；
 * - 剪贴板导入对任何非基本类型 JSON 字段均容错跳过而不抛异常。
 */
internal object ObjectModelStudioTarget : StudioTargetDescriptor {
    override val targetId: String = "object_model"
    override val moduleId: String = "epiphy"
    override val sortOrder: Int = 300
    override val titleKey: String = "epiphy.studio.eom.title"
    override val subtitleKey: String = "epiphy.studio.eom.sub"
    override val v7OnTarget: String = V7Capability.OBJECT_MODEL.id

    private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val VALID_UNIT_CHARS = Regex("""[^a-z0-9_.:/-]""")

    private val params = listOf(
        StudioParamSpec.Choice(
            paramId = "op",
            labelKey = "epiphy.studio.eom.param.op",
            options = listOf(
                PanelChoiceOption("register", "epiphy.studio.eom.op.register"),
                PanelChoiceOption("revoke", "epiphy.studio.eom.op.revoke")
            ),
            defaultOptionId = "register"
        ),
        StudioParamSpec.Text("target", "epiphy.studio.eom.param.target", "studio:custom_unit", 96),
        StudioParamSpec.Text("targetPoint", "epiphy.studio.eom.param.targetPoint", "minecraft.level_chunk.set_block_state", 128),
        StudioParamSpec.Choice(
            paramId = "scope",
            labelKey = "epiphy.studio.eom.param.scope",
            options = listOf(
                PanelChoiceOption("ISOLATED", "epiphy.studio.eom.scope.isolated"),
                PanelChoiceOption("COMPOSABLE", "epiphy.studio.eom.scope.composable"),
                PanelChoiceOption("SCOPED", "epiphy.studio.eom.scope.scoped"),
                PanelChoiceOption("GLOBAL", "epiphy.studio.eom.scope.global")
            ),
            defaultOptionId = "SCOPED"
        ),
        StudioParamSpec.Choice(
            paramId = "intrusiveness",
            labelKey = "epiphy.studio.eom.param.intrusiveness",
            options = listOf(
                PanelChoiceOption("OBSERVE", "epiphy.studio.eom.intrusiveness.observe"),
                PanelChoiceOption("APPEND", "epiphy.studio.eom.intrusiveness.append"),
                PanelChoiceOption("WRAP", "epiphy.studio.eom.intrusiveness.wrap"),
                PanelChoiceOption("REPLACE", "epiphy.studio.eom.intrusiveness.replace"),
                PanelChoiceOption("REWIRE", "epiphy.studio.eom.intrusiveness.rewire")
            ),
            defaultOptionId = "APPEND"
        ),
        StudioParamSpec.Range("arbitrationPriority", "epiphy.studio.eom.param.priority", 0.0, 1000.0, 10.0, "", 100.0),
        StudioParamSpec.Text(
            paramId = "presetRedirects",
            labelKey = "epiphy.studio.eom.param.presetRedirects",
            defaultValue = "",
            maxLength = 256,
            tooltipKey = "epiphy.studio.eom.param.presetRedirects.tooltip"
        )
    )

    override fun buildParams(): List<StudioParamSpec> = params

    override fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean {
        val op = (values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: "register"
        return if (op == "revoke") spec.paramId == "op" || spec.paramId == "target" else true
    }

    override fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? {
        if (formatId == "define" || formatId == "cmd") {
            return "epiphy.studio.eom.export.noCmdOrDefineReason" to emptyList()
        }
        return null
    }

    private fun sanitizeUnitId(raw: String?): String {
        val cleaned = raw.orEmpty()
            .trim()
            .lowercase(Locale.ROOT)
            .replace(VALID_UNIT_CHARS, "")
            .ifEmpty { "studio:custom_unit" }
        val normalized = if (':' in cleaned) cleaned else "studio:$cleaned"
        val ns = normalized.substringBefore(':').ifBlank { "studio" }
        val path = normalized.substringAfter(':').ifBlank { "custom_unit" }
        return "$ns:$path"
    }

    override fun exportAll(values: Map<String, Any>): StudioExportBundle {
        val op = if ((values["op"] as? String)?.trim()?.lowercase(Locale.ROOT) == "revoke") "revoke" else "register"
        val unitId = sanitizeUnitId(values["target"] as? String)
        val owner = unitId.substringBefore(':').ifBlank { "studio" }
        val programId = "studio:eom/${unitId.replace(':', '/')}"
        val qOwner = JsonPrimitive(owner).toString()
        val qProgId = JsonPrimitive(programId).toString()

        if (op == "revoke") {
            val v7 = V7CanonicalExporter.exportStepJson(v7OnTarget, "revoke", unitId, emptyMap())
            val kjs = """EpiphyNative.upsertV7Program({ owner: $qOwner, programId: $qProgId, run: [$v7] });"""
            return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
        }

        val targetPoint = (values["targetPoint"] as? String).orEmpty().trim()
            .replace(VALID_UNIT_CHARS, "")
            .ifEmpty { "minecraft.level_chunk.set_block_state" }
        val scopeRaw = (values["scope"] as? String).orEmpty().trim().uppercase(Locale.ROOT)
        val scope = if (scopeRaw in setOf("ISOLATED", "COMPOSABLE", "SCOPED", "GLOBAL")) scopeRaw else "SCOPED"
        val intruRaw = (values["intrusiveness"] as? String).orEmpty().trim().uppercase(Locale.ROOT)
        val intrusiveness = if (intruRaw in setOf("OBSERVE", "APPEND", "WRAP", "REPLACE", "REWIRE")) intruRaw else "APPEND"
        val prio = ((values["arbitrationPriority"] as? Number)?.toInt() ?: 100).coerceIn(0, 1000)
        val redirectsRaw = (values["presetRedirects"] as? String).orEmpty().trim()
        val redirects = redirectsRaw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }

        val paramsObj = JsonObject().apply {
            addProperty("targetPoint", targetPoint)
            addProperty("scope", scope)
            addProperty("intrusiveness", intrusiveness)
            addProperty("arbitrationPriority", prio)
            if (redirects.isNotEmpty()) {
                val arr = JsonArray()
                redirects.forEach { arr.add(it) }
                add("presetRedirects", arr)
            }
        }
        val stepObj = JsonObject().apply {
            addProperty("on", v7OnTarget)
            addProperty("op", "register")
            addProperty("target", unitId)
            add("params", paramsObj)
        }
        val v7 = GSON.toJson(stepObj)
        val kjs = """EpiphyNative.upsertV7Program({ owner: $qOwner, programId: $qProgId, run: [$v7] });"""
        return StudioExportBundle(v7StepJson = v7, flatCommand = "", kubeJsSnippet = kjs, definePresetJson = "")
    }

    private fun unwrapJsonCandidate(trimmed: String): JsonObject? {
        if (trimmed.startsWith("{")) {
            return runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull()
        }
        val match = Regex("""^Epiphy(?:Native|ControlBus)\.(?:upsertV7Program|submitV7Program|loadV7Program|upsertV7|submitV7)\(\s*(\{[\s\S]*\})\s*\)\s*;?$""")
            .matchEntire(trimmed)
        if (match != null) {
            return runCatching { JsonParser.parseString(match.groupValues[1]).asJsonObject }.getOrNull()
        }
        return null
    }

    override fun parseImport(rawText: String): dev.epiphy.api.panel.StudioImportOutcome {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        val root = unwrapJsonCandidate(trimmed) ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched
        val stepObj = when {
            root.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget -> root
            root.get("run")?.takeIf { it.isJsonArray && root.getAsJsonArray("run").size() > 0 } != null -> {
                val first = root.getAsJsonArray("run")[0]?.takeIf { it.isJsonObject }?.asJsonObject
                if (first?.get("on")?.takeIf { it.isJsonPrimitive }?.asString?.trim() == v7OnTarget) first else null
            }
            else -> null
        } ?: return dev.epiphy.api.panel.StudioImportOutcome.Unmatched

        val rawOp = stepObj.get("op")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (rawOp !in setOf("register", "revoke")) {
            return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy.studio.eom.import.unknownOp", listOf(rawOp.ifEmpty { "<missing>" }))
        }
        val out = LinkedHashMap<String, Any>()
        out["op"] = rawOp
        stepObj.get("target")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["target"] = sanitizeUnitId(it) }
        val p = stepObj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
        if (p != null) {
            p.get("targetPoint")?.takeIf { it.isJsonPrimitive }?.asString?.let { out["targetPoint"] = it }
            if (p.has("scope")) {
                val sc = p.get("scope")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.uppercase(Locale.ROOT).orEmpty()
                if (sc !in setOf("ISOLATED", "COMPOSABLE", "SCOPED", "GLOBAL")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy.studio.eom.import.invalidParam", listOf("scope=$sc"))
                }
                out["scope"] = sc
            }
            if (p.has("intrusiveness")) {
                val intru = p.get("intrusiveness")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.uppercase(Locale.ROOT).orEmpty()
                if (intru !in setOf("OBSERVE", "APPEND", "WRAP", "REPLACE", "REWIRE")) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy.studio.eom.import.invalidParam", listOf("intrusiveness=$intru"))
                }
                out["intrusiveness"] = intru
            }
            if (p.has("arbitrationPriority")) {
                val prio = runCatching { p.get("arbitrationPriority").asDouble }.getOrNull()
                if (prio == null || !prio.isFinite() || prio !in 0.0..1000.0) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy.studio.eom.import.invalidParam", listOf("arbitrationPriority"))
                }
                out["arbitrationPriority"] = prio
            }
            val redirectsEl = p.get("presetRedirects")
            if (redirectsEl != null) {
                if (!redirectsEl.isJsonArray) {
                    return dev.epiphy.api.panel.StudioImportOutcome.Rejected("epiphy.studio.eom.import.invalidParam", listOf("presetRedirects"))
                }
                val joined = redirectsEl.asJsonArray.mapNotNull { e ->
                    if (e.isJsonPrimitive) e.asString else null
                }.joinToString(", ")
                out["presetRedirects"] = joined
            }
        }
        return dev.epiphy.api.panel.StudioImportOutcome.Accepted(out)
    }

    override fun importFromText(rawText: String): Map<String, Any>? =
        (parseImport(rawText) as? dev.epiphy.api.panel.StudioImportOutcome.Accepted)?.values
}
