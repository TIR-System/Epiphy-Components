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

/**
 * Studio 本地外置草稿箱存储管理（固定保存于 `<gameDir>/epiphy-data/studio-drafts/` 下的 `.json` 文件）。
 *
 * 职责与已知边界：
 * - 统一委托 [EpiphyDataManager.isPathInsideWorldSave] 与严格单文件名称白名单校验，强制拒绝任何指向 `saves/<world>/` 的路径或目录穿越；
 * - 采用临时文件 + 原子移动写盘，避免渲染异常或进程中断破坏已有草稿；
 * - 已知边界：草稿仅记录纯数据参数值快照，不包含运行期瞬时预览句柄。
 */
object StudioDraftStorage {

    data class LoadedDraft(
        val name: String,
        val targetId: String,
        val values: Map<String, Any>,
        val updatedAtMs: Long
    )

    private val SAFE_NAME_REGEX = Regex("""^[a-zA-Z0-9_.-]{1,64}$""")
    private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @Volatile
    private var overrideDataManagerForTest: EpiphyDataManager? = null

    internal fun setDataManagerForTest(mgr: EpiphyDataManager?) {
        overrideDataManagerForTest = mgr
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

    fun sanitizeDraftName(rawName: String?): String? {
        val trimmed = rawName?.trim().orEmpty()
        val clean = if (trimmed.lowercase(Locale.ROOT).endsWith(".json")) {
            trimmed.dropLast(5)
        } else {
            trimmed
        }
        if (!SAFE_NAME_REGEX.matches(clean)) return null
        if (clean == "." || clean == ".." || clean.contains("..")) return null
        if (clean.equals("saves", ignoreCase = true)) return null
        return clean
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

    fun listDraftNames(): List<String> {
        val dir = runCatching { draftsDir() }.getOrNull() ?: return emptyList()
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) return emptyList()
        val realDir = runCatching { dir.toRealPath() }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        runCatching {
            Files.list(realDir).use { stream ->
                stream.filter { p ->
                    !Files.isSymbolicLink(p) &&
                        Files.isRegularFile(p) &&
                        p.fileName.toString().lowercase(Locale.ROOT).endsWith(".json") &&
                        runCatching { p.toRealPath().startsWith(realDir) }.getOrDefault(false)
                }
                    .forEach { p ->
                        val fn = p.fileName.toString()
                        val base = fn.dropLast(5)
                        if (SAFE_NAME_REGEX.matches(base)) {
                            out.add(base)
                        }
                    }
            }
        }
        return out.sorted()
    }

    fun saveDraft(rawName: String, targetId: String, values: Map<String, Any>): Boolean {
        val clean = sanitizeDraftName(rawName) ?: return false
        val mgr = dataManager()
        val dir = draftsDir()
        val dest = validateDraftPath(dir.resolve("$clean.json"), mgr) ?: return false

        val payload = linkedMapOf<String, Any?>(
            "format" to 1,
            "name" to clean,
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
        val tmp = dir.resolve("$clean.json.${System.nanoTime()}.tmp")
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

    fun loadDraft(rawName: String): LoadedDraft? {
        val clean = sanitizeDraftName(rawName) ?: return null
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return null
        val file = validateDraftPath(dir.resolve("$clean.json"), mgr) ?: return null
        if (!Files.isRegularFile(file)) return null

        return runCatching {
            val root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).asJsonObject
            val targetId = root.get("targetId")?.asString?.trim().orEmpty()
            if (targetId.isEmpty()) return@runCatching null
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
            LoadedDraft(clean, targetId, out, updatedAt)
        }.getOrNull()
    }

    fun deleteDraft(rawName: String): Boolean {
        val clean = sanitizeDraftName(rawName) ?: return false
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return false
        val file = validateDraftPath(dir.resolve("$clean.json"), mgr) ?: return false
        return runCatching { Files.deleteIfExists(file) }.getOrDefault(false)
    }
}
