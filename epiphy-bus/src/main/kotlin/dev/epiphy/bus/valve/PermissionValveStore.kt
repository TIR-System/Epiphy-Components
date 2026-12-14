// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.valve

import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.core.storage.EpiphyDataManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 原生化权限阀外置持久化、分层作用域、防回滚撤销墓碑与按名授权两步确认令牌存储引擎（对齐 `EpiphyPermissionValve v5.4.0`；运行期由 [NativePermissionValve.AccessDecision] 返回布尔 `allowed` 裁决）。
 *
 * 安全红线与已知边界：
 * - 所有权限授权（`permissions.json`）、撤销墓碑（`revocations.json`）与认证模式（`auth_mode.json`）均强制落盘于
 *   `<gameDir>/epiphy-data/worlds/<folderName>/` 外部目录，调用 [EpiphyDataManager.isPathInsideWorldSave] 拒绝任何存档内部路径；
 * - 撤销操作同步写入独立 `revocations.json` 墓碑（区分单节点撤销 `<parent>` 保留显式子作用域与子树撤销 `<parent>.*` 通杀）；
 *   世界备份回滚后重新加载时，自动对比 `atMs <= revokedAtMs` 裁剪试图复活的旧授权；
 * - 已知边界：默认严格 UUID 模式在未开启正版验证且未安装 UUID 修复或登录密码插件的纯离线服中，仍受原版离线用户名哈希计算机制本身的限制（已在 `auth_mode.json` 与指令提示中明示）。
 */
class PermissionValveStore(
    private val dataManager: EpiphyDataManager,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val NAMEGRANT_TOKEN_TTL_MS: Long = 120_000L
        const val NAMEGRANT_TOKEN_LEN: Int = 8

        private val RESERVED_ROOT_SCOPES: Set<String> = setOf("auth", "help")
        private val UUID_DASHED_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
        private val UUID_COMPACT_REGEX = Regex("^[0-9a-f]{32}$", RegexOption.IGNORE_CASE)
        private val TS_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault())

        init {
            BusMessages.registerModuleBundle("epiphy_bus", "epiphy_bus", PermissionValveStore::class.java.classLoader)
        }

        fun normalizeKey(raw: String?): String = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()

        fun isUuidKeyFormat(keyStr: String?): Boolean {
            if (keyStr.isNullOrBlank()) return false
            val s = keyStr.trim()
            return UUID_DASHED_REGEX.matches(s) || UUID_COMPACT_REGEX.matches(s)
        }

        data class ScopeSpec(
            val base: String,
            val isTree: Boolean,
            val rawNorm: String
        )

        fun parseScopeSpec(rawScope: String?): ScopeSpec {
            var s = normalizeKey(rawScope)
            if (s.isEmpty() || s == "all" || s == "*" || s == "*.*") {
                return ScopeSpec("*", isTree = true, rawNorm = "*")
            }
            s = s.replace(Regex("[/:]+"), ".").replace(Regex("\\.+"), ".").trim('.')
            if (s.isEmpty() || s == "all" || s == "*" || s == "*.*") {
                return ScopeSpec("*", isTree = true, rawNorm = "*")
            }
            if (s.length > 2 && s.endsWith(".*")) {
                val base = s.dropLast(2).trimEnd('.')
                if (base.isEmpty() || base == "all" || base == "*") {
                    return ScopeSpec("*", isTree = true, rawNorm = "*")
                }
                return ScopeSpec(base, isTree = true, rawNorm = "$base.*")
            }
            return ScopeSpec(s, isTree = false, rawNorm = s)
        }

        fun normalizeScope(rawScope: String?): String = parseScopeSpec(rawScope).base

        fun isReservedScope(rawScope: String?): Boolean {
            val s = normalizeScope(rawScope)
            return s in RESERVED_ROOT_SCOPES || s.startsWith("auth.") || s.startsWith("help.")
        }

        fun buildScopeHierarchy(rawScope: String?): List<String> {
            val norm = normalizeScope(rawScope)
            if (norm == "*") return listOf("*")
            val out = ArrayList<String>(4)
            var cur = norm
            while (cur.isNotEmpty()) {
                out.add(cur)
                val dot = cur.lastIndexOf('.')
                if (dot <= 0) break
                cur = cur.substring(0, dot)
            }
            out.add("*")
            return out
        }
    }

    @Serializable
    data class ScopeAuditMeta(
        val by: String = "unknown",
        val at: String = "",
        val atMs: Long = 0L
    )

    @Serializable
    data class UserGrantRecord(
        var keyKind: String = "uuid",
        var displayName: String = "",
        val scopes: MutableMap<String, ScopeAuditMeta> = LinkedHashMap()
    )

    @Serializable
    data class PermissionsFilePayload(
        val version: Int = 5,
        val updatedAt: String = "",
        val users: Map<String, UserGrantRecord> = emptyMap()
    )

    @Serializable
    data class RevocationTombstone(
        val revokedAtMs: Long,
        val revokedAt: String = "",
        val by: String = "SYSTEM"
    )

    @Serializable
    data class RevocationsFilePayload(
        val _description: String = BusMessages.systemText("epiphy_bus.store.revocations_desc"),
        val version: Int = 1,
        val updatedAt: String = "",
        val revoked: Map<String, Map<String, RevocationTombstone>> = emptyMap()
    )

    @Serializable
    data class AuthModeFilePayload(
        val _warning: String = BusMessages.systemText("epiphy_bus.store.auth_mode_warning"),
        val allowNameGrant: JsonElement = JsonPrimitive(false),
        val mode: String = "uuid_only",
        val updatedBy: String = "SYSTEM",
        val updatedAt: String = ""
    )

    data class PendingConfirmToken(
        val worldKey: String,
        val actorKey: String,
        val code: String,
        val createdAtMs: Long,
        val expiresAtMs: Long
    )

    data class NameGrantRequestResult(
        val ok: Boolean,
        val code: String? = null,
        val ttlSeconds: Int = 0,
        val alreadyEnabled: Boolean = false,
        val authModePath: String = "",
        val errorKey: String = "",
        val error: String? = null
    )

    data class NameGrantConfirmResult(
        val ok: Boolean,
        val migratedCount: Int = 0,
        val expired: Boolean = false,
        val mismatch: Boolean = false,
        val authModePath: String = "",
        val errorKey: String = "",
        val error: String? = null
    )

    class WorldAuthEntry(
        val worldKey: String,
        val externalDir: Path,
        val grantsStore: AtomicJsonStore<PermissionsFilePayload>?,
        val revocationsStore: AtomicJsonStore<RevocationsFilePayload>?,
        val authModeStore: AtomicJsonStore<AuthModeFilePayload>?,
        val grants: MutableMap<String, UserGrantRecord>,
        val revocations: MutableMap<String, MutableMap<String, RevocationTombstone>>,
        var allowNameGrant: Boolean,
        var authUpdatedBy: String,
        var authUpdatedAt: String
    )

    private val lock = Any()
    private val secureRandom = SecureRandom()
    private val worldEntries = ConcurrentHashMap<String, WorldAuthEntry>()
    private val pendingTokens = ConcurrentHashMap<String, PendingConfirmToken>()

    private fun formatNow(): String = TS_FORMATTER.format(Instant.ofEpochMilli(clockMs()))

    private fun resolveActiveWorldDir(explicitWorldKey: String? = null): Pair<String, Path> {
        val bound = dataManager.activeWorldContext
        if (bound != null && (explicitWorldKey == null || explicitWorldKey == bound.folderName || explicitWorldKey == bound.worldId)) {
            return bound.folderName to bound.externalWorldDir
        }
        val fallbackKey = explicitWorldKey?.trim()?.takeIf { it.isNotEmpty() } ?: "default_world"
        val dir = dataManager.worldsDir.resolve(fallbackKey).normalize()
        return fallbackKey to dir
    }

    fun getOrLoadWorld(explicitWorldKey: String? = null): WorldAuthEntry = synchronized(lock) {
        val (worldKey, extDir) = resolveActiveWorldDir(explicitWorldKey)
        worldEntries[worldKey]?.let { return it }

        val permPath = extDir.resolve("permissions.json")
        val revPath = extDir.resolve("revocations.json")
        val modePath = extDir.resolve("auth_mode.json")

        // 硬性红线：严禁在 saves/<world>/ 存档目录内读写任何权限安全文件
        if (dataManager.isPathInsideWorldSave(permPath) ||
            dataManager.isPathInsideWorldSave(revPath) ||
            dataManager.isPathInsideWorldSave(modePath)
        ) {
            throw SecurityException(
                "Security boundary violation: permission files must never reside inside world save directory ($extDir)"
            )
        }
        dataManager.requireExternalSecurityPath(permPath)
        dataManager.requireExternalSecurityPath(revPath)
        dataManager.requireExternalSecurityPath(modePath)

        val revStore = AtomicJsonStore(revPath, RevocationsFilePayload.serializer(), lockOnCorrupt = true)
        val revocations = LinkedHashMap<String, MutableMap<String, RevocationTombstone>>()
        when (val revOut = revStore.load()) {
            is AtomicJsonStore.LoadOutcome.Loaded -> copyRevocationsInto(revOut.value.revoked, revocations)
            is AtomicJsonStore.LoadOutcome.RecoveredFromBackup -> copyRevocationsInto(revOut.value.revoked, revocations)
            else -> Unit
        }

        val modeStore = AtomicJsonStore(modePath, AuthModeFilePayload.serializer(), lockOnCorrupt = true)
        var allowName = false
        var modeBy = "SYSTEM"
        var modeAt = formatNow()
        when (val modeOut = modeStore.load()) {
            is AtomicJsonStore.LoadOutcome.Loaded -> {
                // Fail-Closed：仅严格布尔 true 开启
                allowName = (modeOut.value.allowNameGrant as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull == true } == true
                modeBy = modeOut.value.updatedBy.ifBlank { "SYSTEM" }
                modeAt = modeOut.value.updatedAt.ifBlank { modeAt }
            }
            is AtomicJsonStore.LoadOutcome.RecoveredFromBackup -> {
                allowName = (modeOut.value.allowNameGrant as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull == true } == true
                modeBy = modeOut.value.updatedBy.ifBlank { "SYSTEM" }
                modeAt = modeOut.value.updatedAt.ifBlank { modeAt }
            }
            is AtomicJsonStore.LoadOutcome.Missing -> {
                modeStore.save(
                    AuthModeFilePayload(
                        allowNameGrant = JsonPrimitive(false),
                        mode = "uuid_only",
                        updatedBy = modeBy,
                        updatedAt = modeAt
                    )
                )
            }
            is AtomicJsonStore.LoadOutcome.CorruptLocked -> {
                allowName = false
            }
        }

        val permStore = AtomicJsonStore(permPath, PermissionsFilePayload.serializer(), lockOnCorrupt = true)
        val grants = LinkedHashMap<String, UserGrantRecord>()
        when (val permOut = permStore.load()) {
            is AtomicJsonStore.LoadOutcome.Loaded -> copyGrantsInto(permOut.value.users, grants)
            is AtomicJsonStore.LoadOutcome.RecoveredFromBackup -> copyGrantsInto(permOut.value.users, grants)
            else -> Unit
        }

        // 用外置撤销墓碑裁剪因备份回滚试图复活的旧授权
        val pruned = pruneGrantsByRevocations(grants, revocations)
        if (pruned > 0 && !permStore.isCorruptLocked) {
            permStore.save(PermissionsFilePayload(version = 5, updatedAt = formatNow(), users = grants))
        }

        val entry = WorldAuthEntry(
            worldKey = worldKey,
            externalDir = extDir,
            grantsStore = permStore,
            revocationsStore = revStore,
            authModeStore = modeStore,
            grants = grants,
            revocations = revocations,
            allowNameGrant = allowName,
            authUpdatedBy = modeBy,
            authUpdatedAt = modeAt
        )
        worldEntries[worldKey] = entry
        entry
    }

    fun reloadWorld(explicitWorldKey: String? = null): WorldAuthEntry = synchronized(lock) {
        val (worldKey, _) = resolveActiveWorldDir(explicitWorldKey)
        worldEntries.remove(worldKey)
        getOrLoadWorld(worldKey)
    }

    fun isNameGrantEnabled(explicitWorldKey: String? = null): Boolean =
        getOrLoadWorld(explicitWorldKey).allowNameGrant

    fun checkPlayerAuthorized(
        uuid: String?,
        playerName: String?,
        rawScope: String,
        exactScopeOnly: Boolean = false,
        allowSubScopes: Boolean = false,
        explicitWorldKey: String? = null
    ): Boolean = synchronized(lock) {
        val scope = normalizeScope(rawScope)
        if (isReservedScope(scope)) return false
        val entry = getOrLoadWorld(explicitWorldKey)
        val uuidKey = normalizeKey(uuid)
        val nameKey = normalizeKey(playerName)

        if (entry.allowNameGrant && uuidKey.isNotEmpty() && nameKey.isNotEmpty()) {
            val nameRec = entry.grants[nameKey]
            if (nameRec != null && nameRec.keyKind != "uuid" && !isUuidKeyFormat(nameKey)) {
                if (migrateNameGrantToUuidLocked(entry, nameKey, uuidKey, playerName ?: uuidKey)) {
                    persistGrantsLocked(entry)
                }
            }
        }

        if (uuidKey.isNotEmpty() && checkScopeInRecord(entry.grants[uuidKey], scope, entry.revocations, uuidKey, exactScopeOnly, allowSubScopes)) {
            return true
        }
        if (entry.allowNameGrant && nameKey.isNotEmpty() &&
            checkScopeInRecord(entry.grants[nameKey], scope, entry.revocations, nameKey, exactScopeOnly, allowSubScopes)
        ) {
            return true
        }
        false
    }

    fun grant(
        targetUuid: String?,
        targetName: String?,
        rawScope: String = "*",
        grantedBy: String = "SYSTEM",
        explicitWorldKey: String? = null
    ): Boolean = synchronized(lock) {
        val spec = parseScopeSpec(rawScope)
        val scope = spec.base
        if (isReservedScope(scope)) return false

        val entry = getOrLoadWorld(explicitWorldKey)
        val uuidKey = normalizeKey(targetUuid)
        val nameKey = normalizeKey(targetName)
        val nowMs = clockMs()
        val nowStr = formatNow()

        val key: String
        val kind: String
        val disp: String
        when {
            uuidKey.isNotEmpty() && isUuidKeyFormat(uuidKey) -> {
                if (entry.allowNameGrant && nameKey.isNotEmpty() && entry.grants[nameKey]?.keyKind == "name") {
                    migrateNameGrantToUuidLocked(entry, nameKey, uuidKey, targetName ?: uuidKey)
                }
                key = uuidKey
                kind = "uuid"
                disp = targetName?.trim()?.takeIf { it.isNotEmpty() } ?: uuidKey
            }
            nameKey.isNotEmpty() && isUuidKeyFormat(nameKey) -> {
                key = nameKey
                kind = "uuid"
                disp = targetName!!.trim()
            }
            nameKey.isNotEmpty() -> {
                if (!entry.allowNameGrant) return false
                key = nameKey
                kind = "name"
                disp = targetName!!.trim()
            }
            else -> return false
        }

        val rec = entry.grants.getOrPut(key) { UserGrantRecord(keyKind = kind, displayName = disp) }
        if (kind == "uuid") rec.keyKind = "uuid"
        if (disp.isNotEmpty()) rec.displayName = disp

        val maxDescRevTs = getMaxDescendantRevocationMs(entry.revocations, key, scope)
        val finalAtMs = if (maxDescRevTs > 0L && nowMs <= maxDescRevTs) maxDescRevTs + 1L else nowMs
        rec.scopes[scope] = ScopeAuditMeta(by = grantedBy.ifBlank { "SYSTEM" }, at = nowStr, atMs = finalAtMs)
        persistGrantsLocked(entry)
    }

    fun revoke(
        targetUuid: String?,
        targetName: String?,
        rawScope: String = "*",
        revokedBy: String = "SYSTEM",
        explicitWorldKey: String? = null
    ): Boolean = synchronized(lock) {
        val spec = parseScopeSpec(rawScope)
        if (isReservedScope(spec.base)) return false
        val entry = getOrLoadWorld(explicitWorldKey)
        val uuidKey = normalizeKey(targetUuid)
        val nameKey = normalizeKey(targetName)
        if (uuidKey.isEmpty() && nameKey.isEmpty()) return false

        val nowMs = clockMs()
        val nowStr = formatNow()
        val actor = revokedBy.ifBlank { "SYSTEM" }

        val keysToRevoke = LinkedHashSet<String>()
        if (uuidKey.isNotEmpty()) keysToRevoke.add(uuidKey)
        if (nameKey.isNotEmpty()) {
            keysToRevoke.add(nameKey)
            for ((gk, grec) in entry.grants) {
                if (normalizeKey(grec.displayName) == nameKey) {
                    keysToRevoke.add(gk)
                }
            }
        }

        for (k in keysToRevoke) {
            recordTombstoneLocked(entry.revocations, k, spec, actor, nowMs, nowStr)
            removeGrantFromRecordLocked(entry.grants, k, spec)
        }

        val revSaved = persistRevocationsLocked(entry)
        val grantSaved = persistGrantsLocked(entry)
        revSaved && grantSaved
    }

    fun requestNameGrantEnable(actorKey: String, explicitWorldKey: String? = null): NameGrantRequestResult = synchronized(lock) {
        val entry = getOrLoadWorld(explicitWorldKey)
        val modePath = entry.externalDir.resolve("auth_mode.json").toString()
        if (entry.allowNameGrant) {
            val errKey = "epiphy_bus.store.namegrant.already_enabled"
            return NameGrantRequestResult(
                ok = false,
                alreadyEnabled = true,
                authModePath = modePath,
                errorKey = errKey,
                error = BusMessages.systemText(errKey)
            )
        }
        val cleanActor = actorKey.trim().ifEmpty { "console" }
        val code = generateConfirmCode()
        val now = clockMs()
        val tokenKey = "${entry.worldKey}|$cleanActor"
        pendingTokens[tokenKey] = PendingConfirmToken(
            worldKey = entry.worldKey,
            actorKey = cleanActor,
            code = code,
            createdAtMs = now,
            expiresAtMs = now + NAMEGRANT_TOKEN_TTL_MS
        )
        NameGrantRequestResult(
            ok = true,
            code = code,
            ttlSeconds = (NAMEGRANT_TOKEN_TTL_MS / 1000L).toInt(),
            authModePath = modePath
        )
    }

    fun confirmNameGrantEnable(
        actorKey: String,
        actorLabel: String,
        inputCode: String?,
        explicitWorldKey: String? = null
    ): NameGrantConfirmResult = synchronized(lock) {
        val entry = getOrLoadWorld(explicitWorldKey)
        val modePath = entry.externalDir.resolve("auth_mode.json").toString()
        val cleanActor = actorKey.trim().ifEmpty { "console" }
        val tokenKey = "${entry.worldKey}|$cleanActor"
        val pending = pendingTokens[tokenKey]
            ?: run {
                val errKey = "epiphy_bus.store.namegrant.no_pending"
                return NameGrantConfirmResult(
                    ok = false,
                    authModePath = modePath,
                    errorKey = errKey,
                    error = BusMessages.systemText(errKey)
                )
            }

        val now = clockMs()
        if (now > pending.expiresAtMs) {
            pendingTokens.remove(tokenKey)
            val errKey = "epiphy_bus.store.namegrant.expired"
            return NameGrantConfirmResult(
                ok = false,
                expired = true,
                authModePath = modePath,
                errorKey = errKey,
                error = BusMessages.systemText(errKey)
            )
        }
        if (inputCode?.trim() != pending.code) {
            val errKey = "epiphy_bus.store.namegrant.mismatch"
            return NameGrantConfirmResult(
                ok = false,
                mismatch = true,
                authModePath = modePath,
                errorKey = errKey,
                error = BusMessages.systemText(errKey)
            )
        }

        pendingTokens.remove(tokenKey)
        entry.allowNameGrant = true
        entry.authUpdatedBy = actorLabel.ifBlank { "SYSTEM" }
        entry.authUpdatedAt = formatNow()
        persistAuthModeLocked(entry)
        NameGrantConfirmResult(ok = true, migratedCount = 0, authModePath = modePath)
    }

    fun disableNameGrantMode(actorKey: String, actorLabel: String, explicitWorldKey: String? = null): Int = synchronized(lock) {
        val entry = getOrLoadWorld(explicitWorldKey)
        val cleanActor = actorKey.trim().ifEmpty { "console" }
        pendingTokens.remove("${entry.worldKey}|$cleanActor")
        val pausedCount = entry.grants.count { (k, rec) -> rec.keyKind != "uuid" && !isUuidKeyFormat(k) }
        entry.allowNameGrant = false
        entry.authUpdatedBy = actorLabel.ifBlank { "SYSTEM" }
        entry.authUpdatedAt = formatNow()
        persistAuthModeLocked(entry)
        pausedCount
    }

    @JvmOverloads
    fun listGrantedSummaries(explicitWorldKey: String? = null, locale: String? = null): List<String> = synchronized(lock) {
        val entry = getOrLoadWorld(explicitWorldKey)
        val out = ArrayList<String>()
        val pausedText = BusMessages.text(locale, "epiphy_bus.store.badge.name_paused")
        for ((k, rec) in entry.grants) {
            val isUuid = rec.keyKind == "uuid" || isUuidKeyFormat(k)
            val activeItems = rec.scopes.entries
                .filter { (sc, meta) -> !isGrantSupersededByRevocation(entry.revocations, k, sc, meta.atMs) }
                .map { (sc, meta) -> "$sc (by ${meta.by} @ ${meta.at})" }
            if (activeItems.isNotEmpty()) {
                val label = if (rec.displayName.isNotBlank() && normalizeKey(rec.displayName) != k) "${rec.displayName}/$k" else k
                val pausedBadge = if (!isUuid && !entry.allowNameGrant) pausedText else ""
                out.add("$label$pausedBadge -> [${activeItems.joinToString(", ")}]")
            }
        }
        out
    }

    fun statsSnapshot(): Map<String, Any> = synchronized(lock) {
        val totalPlayers = worldEntries.values.sumOf { it.grants.size }
        linkedMapOf(
            "loadedWorldsCount" to worldEntries.size,
            "totalGrantedPlayers" to totalPlayers,
            "pendingConfirmTokens" to pendingTokens.size
        )
    }

    private fun generateConfirmCode(): String {
        val digits = "0123456789"
        val upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val lower = "abcdefghijklmnopqrstuvwxyz"
        val all = digits + upper + lower
        val chars = ArrayList<Char>(NAMEGRANT_TOKEN_LEN)
        chars.add(digits[secureRandom.nextInt(digits.length)])
        chars.add(upper[secureRandom.nextInt(upper.length)])
        chars.add(lower[secureRandom.nextInt(lower.length)])
        while (chars.size < NAMEGRANT_TOKEN_LEN) {
            chars.add(all[secureRandom.nextInt(all.length)])
        }
        for (i in chars.lastIndex downTo 1) {
            val j = secureRandom.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return chars.joinToString("")
    }

    private fun copyRevocationsInto(
        src: Map<String, Map<String, RevocationTombstone>>,
        dst: MutableMap<String, MutableMap<String, RevocationTombstone>>
    ) {
        for ((uk, scopes) in src) {
            val normU = normalizeKey(uk)
            if (normU.isEmpty()) continue
            val map = LinkedHashMap<String, RevocationTombstone>()
            for ((sc, tomb) in scopes) {
                if (tomb.revokedAtMs > 0L) {
                    map[parseScopeSpec(sc).rawNorm] = tomb
                }
            }
            if (map.isNotEmpty()) dst[normU] = map
        }
    }

    private fun copyGrantsInto(
        src: Map<String, UserGrantRecord>,
        dst: MutableMap<String, UserGrantRecord>
    ) {
        for ((uk, rec) in src) {
            val normU = normalizeKey(uk)
            if (normU.isEmpty()) continue
            val cleanScopes = LinkedHashMap<String, ScopeAuditMeta>()
            for ((sc, meta) in rec.scopes) {
                cleanScopes[normalizeScope(sc)] = meta
            }
            if (cleanScopes.isNotEmpty()) {
                dst[normU] = UserGrantRecord(
                    keyKind = if (rec.keyKind == "name" && !isUuidKeyFormat(normU)) "name" else "uuid",
                    displayName = rec.displayName.ifBlank { normU },
                    scopes = cleanScopes
                )
            }
        }
    }

    private fun getRevocationMs(
        revocations: Map<String, Map<String, RevocationTombstone>>,
        userKey: String,
        scope: String
    ): Long {
        val rec = revocations[userKey] ?: return 0L
        var maxTs = rec["*"]?.revokedAtMs ?: 0L
        val normSc = normalizeScope(scope)
        if (normSc.isNotEmpty() && normSc != "*") {
            val direct = rec[normSc]?.revokedAtMs ?: 0L
            if (direct > maxTs) maxTs = direct
            for (anc in buildScopeHierarchy(normSc)) {
                if (anc == "*") continue
                val treeTs = rec["$anc.*"]?.revokedAtMs ?: 0L
                if (treeTs > maxTs) maxTs = treeTs
            }
        }
        return maxTs
    }

    private fun getMaxDescendantRevocationMs(
        revocations: Map<String, Map<String, RevocationTombstone>>,
        userKey: String,
        parentScope: String
    ): Long {
        val rec = revocations[userKey] ?: return 0L
        val normParent = normalizeScope(parentScope)
        var maxTs = getRevocationMs(revocations, userKey, normParent)
        val prefix = if (normParent == "*") "" else "$normParent."
        for ((rk, item) in rec) {
            if (normParent == "*" || rk == normParent || rk == "$normParent.*" || rk.startsWith(prefix)) {
                if (item.revokedAtMs > maxTs) maxTs = item.revokedAtMs
            }
        }
        return maxTs
    }

    private fun isGrantSupersededByRevocation(
        revocations: Map<String, Map<String, RevocationTombstone>>,
        userKey: String,
        scope: String,
        grantAtMs: Long
    ): Boolean {
        val revTs = getRevocationMs(revocations, userKey, scope)
        return revTs > 0L && grantAtMs <= revTs
    }

    private fun pruneGrantsByRevocations(
        grants: MutableMap<String, UserGrantRecord>,
        revocations: Map<String, Map<String, RevocationTombstone>>
    ): Int {
        var pruned = 0
        val uIter = grants.entries.iterator()
        while (uIter.hasNext()) {
            val (uk, rec) = uIter.next()
            val sIter = rec.scopes.entries.iterator()
            while (sIter.hasNext()) {
                val (sc, meta) = sIter.next()
                if (isGrantSupersededByRevocation(revocations, uk, sc, meta.atMs)) {
                    sIter.remove()
                    pruned++
                }
            }
            if (rec.scopes.isEmpty()) {
                uIter.remove()
            }
        }
        return pruned
    }

    private fun checkScopeInRecord(
        rec: UserGrantRecord?,
        normTarget: String,
        revocations: Map<String, Map<String, RevocationTombstone>>,
        userKey: String,
        exactScopeOnly: Boolean,
        allowSubScopes: Boolean
    ): Boolean {
        if (rec == null || rec.scopes.isEmpty()) return false
        val chain = buildScopeHierarchy(normTarget)
        if (!exactScopeOnly) {
            for (i in chain.lastIndex downTo 1) {
                val anc = chain[i]
                val meta = rec.scopes[anc]
                if (meta != null && !isGrantSupersededByRevocation(revocations, userKey, anc, meta.atMs)) {
                    return true
                }
            }
        }
        val candidates = if (exactScopeOnly) {
            if (chain[0] == "*") listOf("*") else listOf(chain[0], "*")
        } else {
            listOf(chain[0])
        }
        for (cand in candidates) {
            val meta = rec.scopes[cand]
            if (meta != null && !isGrantSupersededByRevocation(revocations, userKey, cand, meta.atMs)) {
                return true
            }
        }
        if (allowSubScopes && normTarget.isNotEmpty() && normTarget != "*") {
            val prefix = "$normTarget."
            for ((sc, meta) in rec.scopes) {
                val sNorm = normalizeScope(sc)
                if (sNorm.startsWith(prefix) && !isGrantSupersededByRevocation(revocations, userKey, sNorm, meta.atMs)) {
                    return true
                }
            }
        }
        return false
    }

    private fun migrateNameGrantToUuidLocked(
        entry: WorldAuthEntry,
        nameKey: String,
        uuidKey: String,
        displayName: String
    ): Boolean {
        val oldRec = entry.grants[nameKey] ?: return false
        val targetRec = entry.grants.getOrPut(uuidKey) {
            UserGrantRecord(keyKind = "uuid", displayName = displayName.ifBlank { oldRec.displayName.ifBlank { uuidKey } })
        }
        targetRec.keyKind = "uuid"
        if (displayName.isNotBlank()) targetRec.displayName = displayName
        for ((sc, meta) in oldRec.scopes) {
            if (isGrantSupersededByRevocation(entry.revocations, uuidKey, sc, meta.atMs)) continue
            if (isGrantSupersededByRevocation(entry.revocations, nameKey, sc, meta.atMs)) continue
            targetRec.scopes.putIfAbsent(sc, meta)
        }
        entry.grants.remove(nameKey)
        return true
    }

    private fun recordTombstoneLocked(
        revocations: MutableMap<String, MutableMap<String, RevocationTombstone>>,
        userKey: String,
        spec: ScopeSpec,
        byLabel: String,
        nowMs: Long,
        nowStr: String
    ) {
        val bucket = revocations.getOrPut(userKey) { LinkedHashMap() }
        val tomb = RevocationTombstone(revokedAtMs = nowMs, revokedAt = nowStr, by = byLabel)
        bucket[spec.base] = tomb
        if (spec.isTree && spec.base != "*") {
            bucket["${spec.base}.*"] = tomb
        }
    }

    private fun removeGrantFromRecordLocked(
        grants: MutableMap<String, UserGrantRecord>,
        userKey: String,
        spec: ScopeSpec
    ) {
        if (spec.base == "*") {
            grants.remove(userKey)
            return
        }
        val rec = grants[userKey] ?: return
        rec.scopes.remove(spec.base)
        if (spec.isTree) {
            val prefix = "${spec.base}."
            rec.scopes.keys.removeIf { it.startsWith(prefix) }
        }
        if (rec.scopes.isEmpty()) {
            grants.remove(userKey)
        }
    }

    private fun isSavedOutcome(outcome: AtomicJsonStore.SaveOutcome): Boolean =
        outcome == AtomicJsonStore.SaveOutcome.Written || outcome == AtomicJsonStore.SaveOutcome.SkippedUnchanged

    private fun persistGrantsLocked(entry: WorldAuthEntry): Boolean {
        val store = entry.grantsStore ?: return true
        return isSavedOutcome(
            store.save(
                PermissionsFilePayload(version = 5, updatedAt = formatNow(), users = LinkedHashMap(entry.grants)),
                forceWrite = entry.grants.isNotEmpty()
            )
        )
    }

    private fun persistRevocationsLocked(entry: WorldAuthEntry): Boolean {
        val store = entry.revocationsStore ?: return true
        val copy = entry.revocations.mapValues { (_, v) -> LinkedHashMap(v) }
        return isSavedOutcome(
            store.save(
                RevocationsFilePayload(version = 1, updatedAt = formatNow(), revoked = copy),
                forceWrite = copy.isNotEmpty()
            )
        )
    }

    private fun persistAuthModeLocked(entry: WorldAuthEntry): Boolean {
        val store = entry.authModeStore ?: return true
        return isSavedOutcome(
            store.save(
                AuthModeFilePayload(
                    allowNameGrant = JsonPrimitive(entry.allowNameGrant),
                    mode = if (entry.allowNameGrant) "uuid_with_name_fallback" else "uuid_only",
                    updatedBy = entry.authUpdatedBy,
                    updatedAt = entry.authUpdatedAt
                ),
                forceWrite = true
            )
        )
    }
}
