// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.storage.EpiphyDataManager
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.CRC32

/**
 * Studio 本地外置草稿箱存储管理（固定保存于 `<gameDir>/epiphy-data/studio-drafts/` 下的 `.json` 文件）。
 *
 * 职责与已知边界：
 * - 统一委托 [EpiphyDataManager.isPathInsideWorldSave] 与严格单文件名称白名单校验，强制拒绝任何指向 `saves/<world>/` 的路径或目录穿越；
 * - 区分人类可读的中文/Unicode 显示标题（`displayTitle`）与受限安全的内部磁盘文件名（`fileSlug`）；
 * - 支持同名冲突探测、「另存为」不冲突标题派生以及最近一次删除草稿的内存快照恢复（Undo Delete）；
 * - 采用临时文件 + 原子移动写盘，避免渲染异常或进程中断破坏已有草稿。
 */
object StudioDraftStorage {

    data class DraftSummary(
        val fileSlug: String,
        val displayTitle: String,
        val targetId: String,
        val updatedAtMs: Long
    )

    data class LoadedDraft(
        val fileSlug: String,
        val displayTitle: String,
        val targetId: String,
        val values: Map<String, Any>,
        val updatedAtMs: Long
    ) {
        /** 兼容旧调用方的内部文件名别名。 */
        val name: String
            get() = fileSlug
    }

    private val SAFE_NAME_REGEX = Regex("""^[a-zA-Z0-9_.-]{1,64}$""")
    private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @Volatile
    private var overrideDataManagerForTest: EpiphyDataManager? = null

    @Volatile
    private var lastDeletedDraft: LoadedDraft? = null

    internal fun setDataManagerForTest(mgr: EpiphyDataManager?) {
        overrideDataManagerForTest = mgr
        lastDeletedDraft = null
    }

    private fun dataManager(): EpiphyDataManager {
        overrideDataManagerForTest?.let { return it }
        EpiphyRuntime.ensureInitialized()
        return EpiphyRuntime.dataManager
    }

    fun draftsDir(): Path {
        val mgr = dataManager()
        val dir = mgr.dataRoot.resolve("studio-drafts").normalize()
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir)
        }
        return dir
    }

    /**
     * 校验并清洗用户输入的显示标题；拒绝空串、路径分隔符、`..` 或 `saves` 保留名。
     */
    fun sanitizeDisplayTitle(rawInput: String?): String? {
        val trimmed = rawInput?.trim()?.replace('\r', ' ')?.replace('\n', ' ').orEmpty()
        val withoutJson = if (trimmed.lowercase(Locale.ROOT).endsWith(".json")) {
            trimmed.dropLast(5).trim()
        } else {
            trimmed
        }
        if (withoutJson.isEmpty() || withoutJson.length > 64) return null
        if (withoutJson == "." || withoutJson == ".." || withoutJson.contains("..")) return null
        if (withoutJson.contains('/') || withoutJson.contains('\\') || withoutJson.contains('\u0000')) return null
        if (withoutJson.equals("saves", ignoreCase = true)) return null
        if (withoutJson.any { it.isISOControl() }) return null
        return withoutJson
    }

    /**
     * 将合法的显示标题或内部文件名映射为受沙盒白名单保护的 ASCII 内部文件名（不含 `.json`）：
     * - 纯 ASCII 安全名称原样保留（向后兼容旧草稿）；
     * - 含中文、空格或其他 Unicode 字符的显示标题自动提取 ASCII 前缀并附加确定性 CRC32 十六进制摘要。
     */
    fun sanitizeDraftName(rawName: String?): String? {
        val cleanTitle = sanitizeDisplayTitle(rawName) ?: return null
        if (SAFE_NAME_REGEX.matches(cleanTitle)) {
            return cleanTitle
        }
        val asciiPrefix = cleanTitle
            .map { ch -> if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') ch.lowercaseChar() else '_' }
            .joinToString("")
            .replace(Regex("_+"), "_")
            .trim('_')
            .take(24)
            .ifEmpty { "draft" }
        val crc = CRC32().apply { update(cleanTitle.toByteArray(StandardCharsets.UTF_8)) }.value
        val hashHex = java.lang.Long.toHexString(crc).padStart(8, '0')
        return "${asciiPrefix}_$hashHex"
    }

    /**
     * 解析并严格校验草稿文件路径；若任意路径片段试图落入世界存档、包含符号链接或真实路径越出 `studio-drafts` 沙盒则拒绝并返回 `null`。
     */
    fun validateDraftPath(rawTargetPath: Path, mgr: EpiphyDataManager = dataManager()): Path? {
        val normalized = EpiphyDataManager.normalizeCleanPath(rawTargetPath)
        if (mgr.isPathInsideWorldSave(normalized)) {
            return null
        }
        for (seg in normalized) {
            if (seg.toString().equals("saves", ignoreCase = true)) {
                return null
            }
        }
        val rawDir = mgr.dataRoot.resolve("studio-drafts")
        val expectedRoot = EpiphyDataManager.normalizeCleanPath(rawDir)
        if (!normalized.startsWith(expectedRoot) || normalized.parent != expectedRoot) {
            return null
        }
        val fileName = normalized.fileName?.toString().orEmpty()
        if (!fileName.lowercase(Locale.ROOT).endsWith(".json")) {
            return null
        }
        if (Files.isSymbolicLink(rawDir) || Files.isSymbolicLink(normalized)) {
            return null
        }
        if (Files.exists(rawDir)) {
            val realRoot = runCatching { rawDir.toRealPath() }.getOrNull() ?: return null
            if (Files.exists(normalized)) {
                val realFile = runCatching { normalized.toRealPath() }.getOrNull() ?: return null
                if (!realFile.startsWith(realRoot) || realFile.parent != realRoot) {
                    return null
                }
            } else {
                val realParent = runCatching { normalized.parent.toRealPath() }.getOrNull() ?: return null
                if (realParent != realRoot) {
                    return null
                }
            }
        }
        return normalized
    }

    fun draftExists(rawNameOrTitle: String): Boolean {
        val slug = sanitizeDraftName(rawNameOrTitle) ?: return false
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return false
        val file = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return false
        return Files.isRegularFile(file)
    }

    /**
     * 为「另存为」派生一个当前磁盘上尚不存在的不冲突显示标题。
     */
    fun suggestNonConflictingTitle(rawBaseTitle: String): String? {
        val base = sanitizeDisplayTitle(rawBaseTitle)?.replace(Regex("""\s*\(\d+\)$"""), "")?.take(54) ?: return null
        if (!draftExists(base)) return base
        for (idx in 2..999) {
            val candidate = if (SAFE_NAME_REGEX.matches(base)) "${base}_$idx" else "$base ($idx)"
            if (!draftExists(candidate)) return candidate
        }
        return "${base}_${System.currentTimeMillis() % 10000}"
    }

    fun listDraftSummaries(): List<DraftSummary> {
        val dir = runCatching { draftsDir() }.getOrNull() ?: return emptyList()
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) return emptyList()
        val realDir = runCatching { dir.toRealPath() }.getOrNull() ?: return emptyList()
        val out = ArrayList<DraftSummary>()
        runCatching {
            Files.list(realDir).use { stream ->
                stream.filter { p ->
                    !Files.isSymbolicLink(p) &&
                        Files.isRegularFile(p) &&
                        p.fileName.toString().lowercase(Locale.ROOT).endsWith(".json") &&
                        runCatching { p.toRealPath().startsWith(realDir) }.getOrDefault(false)
                }.forEach { p ->
                    val fn = p.fileName.toString()
                    val slug = fn.dropLast(5)
                    if (!SAFE_NAME_REGEX.matches(slug)) return@forEach
                    val parsed = runCatching {
                        val root = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).asJsonObject
                        val title = root.get("displayTitle")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: slug
                        val targetId = root.get("targetId")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                        val updatedAt = root.get("updatedAtMs")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                        DraftSummary(slug, title, targetId, updatedAt)
                    }.getOrNull()
                    if (parsed != null) {
                        out.add(parsed)
                    }
                }
            }
        }
        return out.sortedWith(compareBy<DraftSummary> { it.displayTitle.lowercase(Locale.ROOT) }.thenBy { it.fileSlug })
    }

    fun listDraftNames(): List<String> = listDraftSummaries().map { it.fileSlug }.sorted()

    fun saveDraft(rawNameOrTitle: String, targetId: String, values: Map<String, Any>): Boolean {
        val displayTitle = sanitizeDisplayTitle(rawNameOrTitle) ?: return false
        val slug = sanitizeDraftName(displayTitle) ?: return false
        val mgr = dataManager()
        val dir = draftsDir()
        val dest = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return false

        val payload = linkedMapOf<String, Any?>(
            "format" to 2,
            "name" to slug,
            "displayTitle" to displayTitle,
            "targetId" to targetId,
            "updatedAtMs" to System.currentTimeMillis(),
            "values" to values.mapValues { (_, v) ->
                when (v) {
                    is StudioTransform2D -> mapOf(
                        "_type" to "transform2d",
                        "x" to v.x,
                        "y" to v.y,
                        "anchor" to v.anchor,
                        "scale" to v.scale,
                        "angle" to v.angle
                    )
                    else -> v
                }
            }
        )
        val jsonStr = GSON.toJson(payload)
        val tmp = dir.resolve("$slug.json.${System.nanoTime()}.tmp")
        return runCatching {
            Files.writeString(tmp, jsonStr, StandardCharsets.UTF_8)
            runCatching {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }.getOrElse {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.getOrElse {
            runCatching { Files.deleteIfExists(tmp) }
            false
        }
    }

    fun loadDraft(rawNameOrSlug: String): LoadedDraft? {
        val slug = sanitizeDraftName(rawNameOrSlug) ?: return null
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return null
        val file = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return null
        if (!Files.isRegularFile(file)) return null

        return runCatching {
            val root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).asJsonObject
            val targetId = root.get("targetId")?.asString?.trim().orEmpty()
            if (targetId.isEmpty()) return@runCatching null
            val displayTitle = root.get("displayTitle")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                ?.takeIf { it.isNotEmpty() } ?: slug
            val updatedAt = root.get("updatedAtMs")?.asLong ?: 0L
            val valsObj = root.getAsJsonObject("values") ?: JsonObject()
            val out = LinkedHashMap<String, Any>()
            for ((k, el) in valsObj.entrySet()) {
                when {
                    el.isJsonPrimitive -> {
                        val p = el.asJsonPrimitive
                        when {
                            p.isBoolean -> out[k] = p.asBoolean
                            p.isNumber -> out[k] = p.asDouble
                            p.isString -> out[k] = p.asString
                        }
                    }
                    el.isJsonObject -> {
                        val obj = el.asJsonObject
                        if (obj.get("_type")?.asString == "transform2d") {
                            out[k] = StudioTransform2D(
                                x = obj.get("x")?.asDouble ?: 0.5,
                                y = obj.get("y")?.asDouble ?: 0.5,
                                anchor = obj.get("anchor")?.asString ?: "center",
                                scale = obj.get("scale")?.asDouble ?: 1.0,
                                angle = obj.get("angle")?.asDouble ?: 0.0
                            )
                        }
                    }
                }
            }
            LoadedDraft(slug, displayTitle, targetId, out, updatedAt)
        }.getOrNull()
    }

    fun deleteDraft(rawNameOrSlug: String): Boolean {
        val slug = sanitizeDraftName(rawNameOrSlug) ?: return false
        val snapshotBeforeDelete = loadDraft(slug)
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return false
        val file = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return false
        val deleted = runCatching { Files.deleteIfExists(file) }.getOrDefault(false)
        if (deleted && snapshotBeforeDelete != null) {
            lastDeletedDraft = snapshotBeforeDelete
        }
        return deleted
    }

    fun canRestoreLastDeleted(): Boolean = lastDeletedDraft != null

    fun lastDeletedDisplayTitle(): String? = lastDeletedDraft?.displayTitle

    fun restoreLastDeletedDraft(): LoadedDraft? {
        val backup = lastDeletedDraft ?: return null
        val targetTitle = if (draftExists(backup.displayTitle)) {
            suggestNonConflictingTitle(backup.displayTitle) ?: return null
        } else {
            backup.displayTitle
        }
        if (!saveDraft(targetTitle, backup.targetId, backup.values)) {
            return null
        }
        lastDeletedDraft = null
        return loadDraft(targetTitle)
    }
}
