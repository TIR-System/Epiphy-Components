// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.storage.EpiphyDataManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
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
        val updatedAtMs: Long,
        val revisionToken: String
    )

    data class LoadedDraft(
        val fileSlug: String,
        val displayTitle: String,
        val targetId: String,
        val values: Map<String, Any>,
        val updatedAtMs: Long,
        val revisionToken: String = ""
    ) {
        /** 兼容旧调用方的内部文件名别名。 */
        val name: String
            get() = fileSlug
    }

    sealed interface ConditionalSaveResult {
        data class Saved(val revisionToken: String) : ConditionalSaveResult
        data object RevisionConflict : ConditionalSaveResult
        data object Failed : ConditionalSaveResult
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
     * 为「另存为」派生一个当前磁盘上尚不存在的不冲突显示标题；若候选空间耗尽且无法确认不冲突，返回 `null`（Fail-Closed，绝不返回已存在草稿名）。
     */
    fun suggestNonConflictingTitle(rawBaseTitle: String): String? {
        val cleaned = sanitizeDisplayTitle(rawBaseTitle) ?: return null
        val stripped = cleaned
            .replace(Regex("""(?:\s*\(\d+\)|_\d+)$"""), "")
            .trim()
        val base = (stripped.ifEmpty { cleaned }).take(52)
        if (sanitizeDraftName(base) != null && !draftExists(base)) return base
        val isAsciiSafe = SAFE_NAME_REGEX.matches(base)
        for (idx in 2..9999) {
            val candidate = if (isAsciiSafe) "${base}_$idx" else "$base ($idx)"
            if (sanitizeDraftName(candidate) != null && !draftExists(candidate)) {
                return candidate
            }
        }
        var salt = System.nanoTime()
        for (attempt in 0 until 64) {
            salt = salt * 0x9E3779B97F4A7C15uL.toLong() + attempt + 1L
            val hex = java.lang.Long.toUnsignedString(salt and 0xFFFFFFFFL, 16).padStart(8, '0')
            val candidate = if (isAsciiSafe) "${base}_$hex" else "$base ($hex)"
            if (sanitizeDraftName(candidate) != null && !draftExists(candidate)) {
                return candidate
            }
        }
        return null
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
                        val bytes = Files.readAllBytes(p)
                        val root = JsonParser.parseString(String(bytes, StandardCharsets.UTF_8)).asJsonObject
                        val title = root.get("displayTitle")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: slug
                        val targetId = root.get("targetId")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                        val updatedAt = root.get("updatedAtMs")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                        DraftSummary(slug, title, targetId, updatedAt, computeFileBytesRevisionToken(bytes))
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

    enum class ExclusiveCreateStatus {
        CREATED,
        ALREADY_EXISTS,
        INVALID_OR_IO_ERROR
    }

    private fun generateRevisionToken(): String = UUID.randomUUID().toString()

    /**
     * 修订指纹严格由磁盘完整原始字节的 SHA-256 决定，绝不信任 JSON 内可被外部保留或伪造的 `revision` 字段。
     */
    private fun computeFileBytesRevisionToken(rawBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawBytes)
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 进程内互斥 + 操作系统内核级跨进程排他文件锁（`.studio-drafts.lock`），
     * 串行化读取-校验-替换临界区，防止多进程并发修改或覆盖。
     */
    internal fun <T> withCrossProcessDraftLock(dir: Path, action: () -> T): T {
        synchronized(exclusivePublishLock) {
            Files.createDirectories(dir)
            val lockFile = dir.resolve(".studio-drafts.lock")
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                ch.lock().use {
                    return action()
                }
            }
        }
    }

    private fun serializeDraftJson(
        slug: String,
        displayTitle: String,
        targetId: String,
        values: Map<String, Any>,
        updatedAtMs: Long,
        revisionToken: String
    ): String {
        val payload = linkedMapOf<String, Any?>(
            "format" to 2,
            "name" to slug,
            "displayTitle" to displayTitle,
            "targetId" to targetId,
            "updatedAtMs" to updatedAtMs,
            "revision" to revisionToken,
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
        return GSON.toJson(payload)
    }

    /**
     * 允许无条件替换的内部工具入口。交互式保存与确认必须走独占发布或版本校验。
     */
    fun saveDraft(rawNameOrTitle: String, targetId: String, values: Map<String, Any>): Boolean =
        saveDraftReturningRevision(rawNameOrTitle, targetId, values) != null

    fun saveDraftReturningRevision(rawNameOrTitle: String, targetId: String, values: Map<String, Any>): String? {
        val displayTitle = sanitizeDisplayTitle(rawNameOrTitle) ?: return null
        val slug = sanitizeDraftName(displayTitle) ?: return null
        val mgr = dataManager()
        val dir = draftsDir()
        val dest = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return null

        val newRevision = generateRevisionToken()
        val jsonStr = serializeDraftJson(slug, displayTitle, targetId, values, System.currentTimeMillis(), newRevision)
        val rawBytes = jsonStr.toByteArray(StandardCharsets.UTF_8)
        val contentToken = computeFileBytesRevisionToken(rawBytes)
        val tmp = dir.resolve(".$slug.${System.nanoTime()}.${Thread.currentThread().id}.${exclusiveTempSeq.incrementAndGet()}.tmp")
        return runCatching {
            Files.write(tmp, rawBytes)
            withCrossProcessDraftLock(dir) {
                runCatching {
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                }.getOrElse {
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            contentToken
        }.getOrElse {
            runCatching { Files.deleteIfExists(tmp) }
            null
        }
    }

    /**
     * 读取指定草稿当前的完整字节 SHA-256 修订指纹（若不存在返回 `null`）。
     */
    fun readDraftRevisionToken(rawNameOrSlug: String): String? {
        val slug = sanitizeDraftName(rawNameOrSlug) ?: return null
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return null
        val file = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return null
        if (!Files.isRegularFile(file)) return null
        return runCatching {
            computeFileBytesRevisionToken(Files.readAllBytes(file))
        }.getOrNull()
    }

    /**
     * 跨进程乐观锁条件保存：在 OS 排他文件锁内读取磁盘当前原始字节 SHA-256 并与 `expectedRevisionToken` 比对；
     * 若草稿已被外部删除、重建或原位修改（即使保留了原 JSON `revision` 字段），立即返回 [ConditionalSaveResult.RevisionConflict]，对遵循同一锁协议的写入者生效。
     */
    fun saveDraftIfRevisionMatches(
        rawNameOrTitle: String,
        targetId: String,
        values: Map<String, Any>,
        expectedRevisionToken: String?
    ): ConditionalSaveResult {
        if (expectedRevisionToken.isNullOrBlank()) return ConditionalSaveResult.RevisionConflict
        val displayTitle = sanitizeDisplayTitle(rawNameOrTitle) ?: return ConditionalSaveResult.Failed
        val slug = sanitizeDraftName(displayTitle) ?: return ConditionalSaveResult.Failed
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return ConditionalSaveResult.Failed
        val dest = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return ConditionalSaveResult.Failed

        val newRevision = generateRevisionToken()
        val rawBytes = serializeDraftJson(slug, displayTitle, targetId, values, System.currentTimeMillis(), newRevision)
            .toByteArray(StandardCharsets.UTF_8)
        val contentToken = computeFileBytesRevisionToken(rawBytes)
        val tmp = dir.resolve(".$slug.${System.nanoTime()}.${Thread.currentThread().id}.${exclusiveTempSeq.incrementAndGet()}.tmp")
        return try {
            Files.write(tmp, rawBytes)
            withCrossProcessDraftLock(dir) {
                val diskRev = if (Files.isRegularFile(dest)) computeFileBytesRevisionToken(Files.readAllBytes(dest)) else null
                if (diskRev == null || diskRev != expectedRevisionToken) {
                    return@withCrossProcessDraftLock ConditionalSaveResult.RevisionConflict
                }
                runCatching {
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                }.getOrElse {
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING)
                }
                ConditionalSaveResult.Saved(contentToken)
            }
        } catch (_: Exception) {
            ConditionalSaveResult.Failed
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private val exclusiveTempSeq = AtomicLong(0L)
    private val exclusivePublishLock = Any()

    @Volatile
    private var exclusiveChannelOpener: (Path) -> SeekableByteChannel = ::defaultExclusiveChannelOpener

    @Volatile
    private var exclusiveLinkCreator: (Path, Path) -> Unit = { dest, stagedTemp -> Files.createLink(dest, stagedTemp) }

    @Volatile
    private var exclusivePublisher: (Path, Path) -> Unit = ::defaultExclusivePublisher

    @Volatile
    private var exclusiveCleanupDeleter: (Path) -> Unit = { path -> Files.deleteIfExists(path) }

    private fun defaultExclusiveChannelOpener(path: Path): SeekableByteChannel =
        Files.newByteChannel(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

    private fun defaultExclusivePublisher(stagedTemp: Path, dest: Path) {
        try {
            exclusiveLinkCreator(dest, stagedTemp)
        } catch (already: FileAlreadyExistsException) {
            throw already
        } catch (unsupportedOrFsErr: Exception) {
            if (unsupportedOrFsErr !is UnsupportedOperationException && unsupportedOrFsErr !is IOException) {
                throw unsupportedOrFsErr
            }
            // 不支持硬链接的文件系统（如 FAT32/exFAT/SMB/部分 FUSE）可能抛出 UnsupportedOperationException 或 FileSystemException/IOException：
            // 回退至进程内+跨进程 OS 排他文件锁 + 无 REPLACE_EXISTING 的移动，避免误覆盖既有目标文件。
            withCrossProcessDraftLock(dest.parent) {
                if (Files.exists(dest)) {
                    throw FileAlreadyExistsException(dest.toString())
                }
                Files.move(stagedTemp, dest)
            }
        }
    }

    internal fun setExclusiveIoHooksForTest(
        opener: ((Path) -> SeekableByteChannel)? = null,
        linkCreator: ((Path, Path) -> Unit)? = null,
        publisher: ((Path, Path) -> Unit)? = null,
        cleanupDeleter: ((Path) -> Unit)? = null
    ) {
        exclusiveChannelOpener = opener ?: ::defaultExclusiveChannelOpener
        exclusiveLinkCreator = linkCreator ?: { dest, stagedTemp -> Files.createLink(dest, stagedTemp) }
        exclusivePublisher = publisher ?: ::defaultExclusivePublisher
        exclusiveCleanupDeleter = cleanupDeleter ?: { path -> Files.deleteIfExists(path) }
    }

    /**
     * 独占新建契约（严禁覆盖、绝不向目标路径暴露半成品、绝不在错误路径删除目标路径）：
     * 1. 先以调用者私有的唯一临时文件 `tmp` 写入完整字节并关闭；
     * 2. 再以操作系统原子硬链接 `Files.createLink(dest, tmp)`（不支持硬链接时回退至串行化无 `REPLACE_EXISTING` 的 `Files.move`）发布至 `dest`；
     * 3. 若 `dest` 已存在（含并发写入者刚刚提交的同名草稿），内核原子抛出 [FileAlreadyExistsException] 并返回
     *    [ExclusiveCreateStatus.ALREADY_EXISTS]；
     * 4. 无论成功或失败，`finally` 仅清理调用者私有的 `tmp`，绝不对共享目标 `dest` 执行删除操作。
     */
    fun createNewDraftExclusive(
        rawNameOrTitle: String,
        targetId: String,
        values: Map<String, Any>
    ): ExclusiveCreateStatus = publishDraft(rawNameOrTitle, targetId, values).status

    internal data class Publication(val status: ExclusiveCreateStatus, val receipt: LoadedDraft? = null)

    internal fun publishDraft(rawNameOrTitle: String, targetId: String, values: Map<String, Any>): Publication {
        val failed = Publication(ExclusiveCreateStatus.INVALID_OR_IO_ERROR)
        val displayTitle = sanitizeDisplayTitle(rawNameOrTitle) ?: return failed
        val slug = sanitizeDraftName(displayTitle) ?: return failed
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return failed
        val dest = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return failed
        val newRevision = generateRevisionToken()
        val time = System.currentTimeMillis()
        val bytes = serializeDraftJson(slug, displayTitle, targetId, values, time, newRevision)
            .toByteArray(StandardCharsets.UTF_8)
        val tmp = dir.resolve(".$slug.${System.nanoTime()}.${Thread.currentThread().id}.${exclusiveTempSeq.incrementAndGet()}.tmp")

        // Bind the receipt to this writer before publishing, even if another process immediately replaces the file.
        val receipt = LoadedDraft(slug, displayTitle, targetId, values.toMap(), time, computeFileBytesRevisionToken(bytes))
        var createdOwnedTemp = false
        return try {
            val channel = exclusiveChannelOpener(tmp)
            createdOwnedTemp = true
            channel.use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
            }
            exclusivePublisher(tmp, dest)
            Publication(ExclusiveCreateStatus.CREATED, receipt)
        } catch (_: FileAlreadyExistsException) {
            Publication(ExclusiveCreateStatus.ALREADY_EXISTS)
        } catch (_: Exception) {
            failed
        } finally {
            if (createdOwnedTemp) {
                try {
                    exclusiveCleanupDeleter(tmp)
                } catch (_: Exception) {
                    // 临时文件清理失败不掩盖结果，且绝不触碰共享目标路径 dest
                }
            }
        }
    }

    /**
     * 原子独占「另存为副本」：直接在候选标题序列上循环调用 [createNewDraftExclusive]，
     * 仅在遇到并发创建的同名冲突（[ExclusiveCreateStatus.ALREADY_EXISTS]）时推进至下一候选；
     * 遇到非冲突错误（[ExclusiveCreateStatus.INVALID_OR_IO_ERROR]）时立即停止重试并返回 `null`。
     */
    fun saveDraftAsCopyExclusive(
        rawBaseTitle: String,
        targetId: String,
        values: Map<String, Any>
    ): LoadedDraft? {
        val cleaned = sanitizeDisplayTitle(rawBaseTitle) ?: return null
        val stripped = cleaned
            .replace(Regex("""(?:\s*\(\d+\)|_\d+)$"""), "")
            .trim()
        val base = (stripped.ifEmpty { cleaned }).take(52)
        val isAsciiSafe = SAFE_NAME_REGEX.matches(base)

        val candidates = sequence {
            yield(base)
            for (idx in 2..9999) {
                yield(if (isAsciiSafe) "${base}_$idx" else "$base ($idx)")
            }
            var salt = System.nanoTime() xor Thread.currentThread().id
            for (attempt in 0 until 64) {
                salt = salt * 0x9E3779B97F4A7C15uL.toLong() + attempt + 1L
                val hex = java.lang.Long.toUnsignedString(salt and 0xFFFFFFFFL, 16).padStart(8, '0')
                yield(if (isAsciiSafe) "${base}_$hex" else "$base ($hex)")
            }
        }

        for (candidate in candidates) {
            // Advisory only. Publication must still reject a concurrent winner.
            if (sanitizeDraftName(candidate) == null || draftExists(candidate)) continue
            val result = publishDraft(candidate, targetId, values)
            when (result.status) {
                ExclusiveCreateStatus.CREATED -> return result.receipt
                ExclusiveCreateStatus.ALREADY_EXISTS -> continue
                ExclusiveCreateStatus.INVALID_OR_IO_ERROR -> return null
            }
        }
        return null
    }

    fun loadDraft(rawNameOrSlug: String): LoadedDraft? {
        val slug = sanitizeDraftName(rawNameOrSlug) ?: return null
        val mgr = dataManager()
        val dir = runCatching { draftsDir() }.getOrNull() ?: return null
        val file = validateDraftPath(dir.resolve("$slug.json"), mgr) ?: return null
        if (!Files.isRegularFile(file)) return null

        return runCatching {
            val rawBytes = Files.readAllBytes(file)
            val raw = String(rawBytes, StandardCharsets.UTF_8)
            val root = JsonParser.parseString(raw).asJsonObject
            val targetId = root.get("targetId")?.asString?.trim().orEmpty()
            if (targetId.isEmpty()) return@runCatching null
            val displayTitle = root.get("displayTitle")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                ?.takeIf { it.isNotEmpty() } ?: slug
            val updatedAt = root.get("updatedAtMs")?.asLong ?: 0L
            val revisionToken = computeFileBytesRevisionToken(rawBytes)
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
            LoadedDraft(slug, displayTitle, targetId, out, updatedAt, revisionToken)
        }.getOrNull()
    }

    fun deleteDraft(rawNameOrSlug: String): Boolean =
        deleteDraft(rawNameOrSlug, readDraftRevisionToken(rawNameOrSlug))

    internal fun deleteDraft(rawNameOrSlug: String, expected: String?): Boolean {
        if (expected == null) return false
        val slug = sanitizeDraftName(rawNameOrSlug) ?: return false
        val dir = runCatching { draftsDir() }.getOrNull() ?: return false
        val file = validateDraftPath(dir.resolve("$slug.json"), dataManager()) ?: return false
        return try {
            withCrossProcessDraftLock(dir) {
                val saved = loadDraft(slug) ?: return@withCrossProcessDraftLock false
                if (saved.revisionToken != expected || !Files.deleteIfExists(file)) return@withCrossProcessDraftLock false
                lastDeletedDraft = saved
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    fun canRestoreLastDeleted(): Boolean = lastDeletedDraft != null

    fun lastDeletedDisplayTitle(): String? = lastDeletedDraft?.displayTitle

    fun restoreLastDeletedDraft(): LoadedDraft? = synchronized(exclusivePublishLock) {
        val backup = lastDeletedDraft ?: return null
        val publication = publishDraft(backup.displayTitle, backup.targetId, backup.values)
        val restored = when (publication.status) {
            ExclusiveCreateStatus.CREATED -> publication.receipt
            ExclusiveCreateStatus.ALREADY_EXISTS -> saveDraftAsCopyExclusive(backup.displayTitle, backup.targetId, backup.values)
            ExclusiveCreateStatus.INVALID_OR_IO_ERROR -> null
        }
        if (restored != null) {
            lastDeletedDraft = null
        }
        return restored
    }
}
