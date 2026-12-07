// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.network.EpiphyAssetDistributionService
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * 客户端外部音频别名注册与持久化管理器（落盘于 `<gameDir>/epiphy-data/audio-aliases.json`）。
 *
 * 工作机制与已知边界：
 * - 允许玩家与创作者在 Studio 音频浏览器内为 `file:<relPath>` 或 `server:<relPath>` 定义简短可记忆别名（如 `boss_bgm` -> `file:ost/stage1.mp3`）；
 * - 持久化与路径防越界校验统一委托 `epiphy-core` 的 [EpiphyRuntime.dataManager] 与 [AtomicJsonStore]；
 * - 已知边界：别名解析仅在客户端本地试听或从 Studio 引用时展开，确保导出的 V7/指令文本携带确定性的原始音源引用或受控 `file:`/`server:` 路径。
 */
object LocalAudioAliasStore {

    private val ALIAS_ID_REGEX = Regex("""^[a-z0-9_.-]{1,64}$""")
    private val ALLOWED_AUDIO_EXTENSIONS = setOf("wav", "ogg", "mp3", "flac")
    private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @Volatile
    private var overrideFileForTest: Path? = null

    @Volatile
    private var loaded: Boolean = false

    private val aliasMap = LinkedHashMap<String, String>()

    internal fun setStorePathForTest(path: Path?) {
        synchronized(aliasMap) {
            overrideFileForTest = path
            loaded = false
            aliasMap.clear()
        }
    }

    private fun storeFile(): Path {
        overrideFileForTest?.let { return it }
        EpiphyRuntime.ensureInitialized()
        return EpiphyRuntime.dataManager.resolveGlobalConfigFile("audio-aliases.json")
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        aliasMap.clear()
        val file = storeFile()
        if (!Files.isRegularFile(file)) return
        val root = runCatching {
            JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).asJsonObject
        }.getOrNull() ?: return
        val aliasesObj = root.getAsJsonObject("aliases") ?: return
        for ((k, el) in aliasesObj.entrySet()) {
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) continue
            val cleanKey = normalizeAliasId(k) ?: continue
            val cleanRef = sanitizeAudioRef(el.asString) ?: continue
            aliasMap[cleanKey] = cleanRef
        }
    }

    private fun persistLocked() {
        val file = storeFile()
        val parentDir = file.parent
        if (parentDir != null && !Files.isDirectory(parentDir)) {
            Files.createDirectories(parentDir)
        }
        val root = JsonObject()
        root.addProperty("version", 1)
        val aliasesObj = JsonObject()
        for ((k, v) in aliasMap) {
            aliasesObj.addProperty(k, v)
        }
        root.add("aliases", aliasesObj)
        val tmp = Files.createTempFile(parentDir ?: file.toAbsolutePath().parent, "audio-aliases.", ".tmp")
        try {
            Files.writeString(tmp, GSON.toJson(root), StandardCharsets.UTF_8)
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
    }

    fun normalizeAliasId(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.ROOT)?.removePrefix("alias:").orEmpty()
        return if (ALIAS_ID_REGEX.matches(clean)) clean else null
    }

    fun sanitizeAudioRef(rawRef: String?): String? {
        val trimmed = rawRef?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("file:") -> {
                val rel = EpiphyAssetDistributionService.normalizeSafeRelPath(trimmed.substring(5)) ?: return null
                val ext = rel.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in ALLOWED_AUDIO_EXTENSIONS) return null
                "file:$rel"
            }
            lower.startsWith("server:") -> {
                val rel = EpiphyAssetDistributionService.normalizeSafeRelPath(trimmed.substring(7)) ?: return null
                val ext = rel.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in ALLOWED_AUDIO_EXTENSIONS) return null
                "server:$rel"
            }
            else -> null
        }
    }

    fun listAliases(): Map<String, String> = synchronized(aliasMap) {
        ensureLoadedLocked()
        LinkedHashMap(aliasMap)
    }

    fun resolveAudioRef(rawId: String?): String {
        val trimmed = rawId?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("alias:") && (':' in trimmed)) {
            return trimmed
        }
        val key = normalizeAliasId(trimmed) ?: return trimmed
        return synchronized(aliasMap) {
            ensureLoadedLocked()
            aliasMap[key] ?: trimmed
        }
    }

    fun upsertAlias(rawAliasId: String, rawFileRef: String): Boolean {
        val cleanId = normalizeAliasId(rawAliasId) ?: return false
        val cleanRef = sanitizeAudioRef(rawFileRef) ?: return false
        synchronized(aliasMap) {
            ensureLoadedLocked()
            val hadPrevious = aliasMap.containsKey(cleanId)
            val previous = aliasMap[cleanId]
            aliasMap[cleanId] = cleanRef
            return runCatching {
                persistLocked()
                true
            }.getOrElse {
                if (hadPrevious && previous != null) {
                    aliasMap[cleanId] = previous
                } else {
                    aliasMap.remove(cleanId)
                }
                false
            }
        }
    }

    fun deleteAlias(rawAliasId: String): Boolean {
        val cleanId = normalizeAliasId(rawAliasId) ?: return false
        synchronized(aliasMap) {
            ensureLoadedLocked()
            val previous = aliasMap.remove(cleanId) ?: return false
            return runCatching {
                persistLocked()
                true
            }.getOrElse {
                aliasMap[cleanId] = previous
                false
            }
        }
    }
}
