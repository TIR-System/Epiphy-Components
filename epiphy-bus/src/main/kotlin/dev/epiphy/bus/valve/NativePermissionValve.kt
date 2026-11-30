// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.valve

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.core.storage.EpiphyDataManager
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.rcon.RconConsoleSource
import net.minecraft.world.level.BaseCommandBlock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 原生化 `/epiphy` 指令权限阀、强类型调用源甄别与不可伪造声明令牌引擎（正式替代已冻结 EOL 的脚本版 `EpiphyPermissionValve v5.4.0`）。
 *
 * 核心安全机制与已知边界：
 * 1. **纯实例类型（`is`）调用源甄别**：
 *    - 优先检查物理源 `BaseCommandBlock`（防止命令方块通过 `/execute as <在线OP>` 借壳伪装成管理员绕过 `strict_op`）；
 *    - 真实玩家检查直接核验 `ServerPlayer` 实例与 `PlayerList.isOp(gameProfile)`，不读取可被 `withPermission(int)` 临时抬高的 `CommandSourceStack.hasPermission`；
 *    - 内部模块或兼容脚本代调必须持有 [declareCaller] 签发的唯一引用令牌 [CallerToken]，严禁仅凭字符串触发代调，且严禁将玩家或命令方块作为 `runner` 代理；
 * 2. **严格管辖边界**：
 *    - [interceptUnauthorizedCommandInput] 仅检查首词严格等于 `"epiphy"` 的命令输入，绝不触碰原版指令、KubeJS 原生指令或其他 Mod 自带的命令；
 * 3. **已知边界**：
 *    - 声明调用栈基于当前执行线程的 `ThreadLocal` 维护；跨线程调度回调须通过 [bindDeclaration] 包装传递令牌帧。
 */
class NativePermissionValve(
    val store: PermissionValveStore
) {
    companion object {
        const val VERSION: String = "5.4.0"
        const val ROOT_LITERAL: String = "epiphy"
    }

    enum class SourceKind(val wireName: String) {
        COMMAND_BLOCK("command_block"),
        PLAYER("player"),
        DECLARED_FUNCTION("declared_function"),
        CONSOLE("console"),
        UNTRUSTED_OTHER("untrusted_other")
    }

    data class PermissionPolicy(
        @JvmField val mode: String,
        @JvmField val label: String,
        @JvmField val requireCheats: Boolean,
        @JvmField val requireOp: Boolean,
        @JvmField val allowAuthorized: Boolean,
        @JvmField val opLevel: Int,
        @JvmField val allowCommandBlock: Boolean,
        @JvmField val allowConsole: Boolean,
        @JvmField val allowDeclaredCallers: Boolean,
        @JvmField val allowedCallers: Set<String>? = null,
        @JvmField val scope: String = "",
        @JvmField val exactScopeOnly: Boolean = false,
        @JvmField val allowSubScopes: Boolean = false,
        val customCheck: ((CommandSourceStack, ServerPlayer, MinecraftServer?, String, String) -> AccessDecision)? = null
    ) {
        companion object {
            @JvmField val PUBLIC = PermissionPolicy("public", "公开", false, false, true, 0, true, true, true)
            @JvmField val CHEATS = PermissionPolicy("cheats", "需开启作弊", true, false, true, 0, true, true, true)
            @JvmField val AUTHORIZED = PermissionPolicy("authorized", "可作弊 + 管理员/已授权对象", true, true, true, 2, true, true, true)
            @JvmField val ADMIN = PermissionPolicy("admin", "可作弊 + 仅管理员(OP)", true, true, false, 2, true, true, false)
            @JvmField val STRICT_OP = PermissionPolicy("strict_op", "仅真实 OP 或控制台（禁止命令方块与脚本代调）", true, true, false, 2, false, true, false)

            fun fromPresetName(raw: String?, fallback: PermissionPolicy = ADMIN): PermissionPolicy =
                when (raw?.trim()?.lowercase(Locale.ROOT)) {
                    "public", "all", "none", "everyone", "公开" -> PUBLIC
                    "cheats", "cheat", "仅作弊" -> CHEATS
                    "authorized", "cheat_or_auth", "授权" -> AUTHORIZED
                    "admin", "op", "operator", "管理员" -> ADMIN
                    "strict_op", "strict-op", "strictop", "严格管理员" -> STRICT_OP
                    else -> fallback
                }
        }
    }

    /**
     * 不可伪造的声明调用能力令牌（仅能由当前 [NativePermissionValve.declareCaller] 实例签发并按对象引用比对）。
     */
    class CallerToken internal constructor(
        @JvmField val callerId: String,
        internal val ownerValve: NativePermissionValve
    ) {
        @JvmField val __isEpiphyDeclToken: Boolean = true
    }

    private class DeclarationFrame(
        val callerId: String,
        val effectiveScopes: Set<String>,
        val pinnedRunner: Any?,
        val maxDispatches: Int,
        var dispatchesUsed: Int = 0
    )

    data class SourceClassification(
        @JvmField val kind: SourceKind,
        @JvmField val player: ServerPlayer? = null,
        @JvmField val rawSource: Any? = null,
        @JvmField val callerId: String? = null,
        @JvmField val isConsoleCarrier: Boolean = false,
        @JvmField val className: String = "null"
    )

    data class AccessDecision(
        @JvmField val allowed: Boolean,
        @JvmField val sourceKind: SourceKind = SourceKind.UNTRUSTED_OTHER,
        @JvmField val reason: String = "",
        @JvmField val callerId: String? = null,
        @JvmField val player: ServerPlayer? = null
    )

    data class ActorTierInfo(
        @JvmField val tier: String,
        @JvmField val isPlayer: Boolean,
        @JvmField val isOp: Boolean,
        @JvmField val uuid: String,
        @JvmField val name: String,
        @JvmField val player: ServerPlayer?
    )

    fun interface SubcommandNodeFactory {
        fun build(
            dispatcher: CommandDispatcher<CommandSourceStack>,
            buildContext: CommandBuildContext,
            selection: Commands.CommandSelection
        ): LiteralArgumentBuilder<CommandSourceStack>?
    }

    data class RegisteredSubcommandMeta(
        val name: String,
        val summary: String,
        val policy: PermissionPolicy,
        val scopes: List<Pair<String, String>> = emptyList(),
        val helpLinesProvider: () -> List<String> = { emptyList() },
        val nodeFactory: SubcommandNodeFactory? = null
    )

    private val registeredCallers = ConcurrentHashMap<String, Set<String>>()
    private val callerTokens = ConcurrentHashMap<String, CallerToken>()
    private val registeredSubcommands = ConcurrentHashMap<String, RegisteredSubcommandMeta>()
    private val subcmdOrder = CopyOnWriteArrayList<String>()
    private val declarationStack = ThreadLocal.withInitial { ArrayList<DeclarationFrame>() }
    private val forkNotifiedWorlds = ConcurrentHashMap.newKeySet<String>()

    /**
     * 显式注册内部/脚本调用方白名单（write-once，禁止空列表、`*` 或保留域 `auth/help`）。
     */
    fun declareCaller(callerId: String, allowedScopes: Collection<String>): CallerToken? {
        val id = PermissionValveStore.normalizeKey(callerId)
        if (id.isEmpty() || registeredCallers.containsKey(id)) return null
        val validScopes = allowedScopes
            .map { PermissionValveStore.normalizeScope(it) }
            .filter { it.isNotEmpty() && it != "*" && it != "all" && !PermissionValveStore.isReservedScope(it) }
            .toSet()
        if (validScopes.isEmpty()) return null

        val token = CallerToken(id, this)
        if (registeredCallers.putIfAbsent(id, validScopes) != null) return null
        callerTokens[id] = token
        return token
    }

    fun verifyCallerToken(token: Any?): String? {
        val ct = token as? CallerToken ?: return null
        if (ct.ownerValve !== this) return null
        val id = ct.callerId
        if (callerTokens[id] !== ct) return null
        return id
    }

    fun <R> withDeclaration(
        token: CallerToken,
        targetScopes: Collection<String>? = null,
        block: () -> R
    ): R? {
        val id = verifyCallerToken(token) ?: return null
        val allowed = registeredCallers[id] ?: return null
        val frameScopes = resolveFrameScopes(allowed, targetScopes) ?: return null
        val stack = declarationStack.get()
        stack.add(DeclarationFrame(callerId = id, effectiveScopes = frameScopes, pinnedRunner = null, maxDispatches = 0))
        return try {
            block()
        } finally {
            stack.removeAt(stack.lastIndex)
            if (stack.isEmpty()) declarationStack.remove()
        }
    }

    fun <R> bindDeclaration(
        token: CallerToken,
        targetScopes: Collection<String>? = null,
        fn: () -> R
    ): () -> R? {
        if (verifyCallerToken(token) == null) return { null }
        return { withDeclaration(token, targetScopes, fn) }
    }

    fun isUnsafeDeclarationRunner(runnerObj: Any?): Boolean {
        if (runnerObj == null) return true
        if (runnerObj is ServerPlayer || runnerObj is BaseCommandBlock) return true
        if (runnerObj is CommandSourceStack) {
            val raw = extractRawSource(runnerObj)
            if (raw is ServerPlayer || raw is BaseCommandBlock) return true
            if (runnerObj.isPlayer) return true
        }
        return false
    }

    fun runDeclaredCommand(
        server: MinecraftServer,
        token: CallerToken,
        commandStr: String,
        silent: Boolean = true
    ): Int {
        val id = verifyCallerToken(token) ?: return 0
        if (commandStr.any { it == '\r' || it == '\n' || it == '\u0000' }) return 0
        val cleanCmd = commandStr.trim().trimStart('/')
        val match = Regex("^$ROOT_LITERAL\\s+([A-Za-z0-9_:-]+)(?:\\s|$)").find(cleanCmd) ?: return 0
        val subcmd = PermissionValveStore.normalizeKey(match.groupValues[1])
        if (subcmd.isEmpty() || PermissionValveStore.isReservedScope(subcmd)) return 0

        val allowedSet = registeredCallers[id] ?: return 0
        if (!scopeMatchesSet(allowedSet, subcmd, exactOnly = false)) return 0

        val stack = declarationStack.get()
        for (outer in stack) {
            if (!scopeMatchesSet(outer.effectiveScopes, subcmd, exactOnly = false)) return 0
            if (outer.maxDispatches > 0 && outer.dispatchesUsed >= outer.maxDispatches) return 0
        }

        val cmdStack = if (silent) server.createCommandSourceStack().withSuppressedOutput() else server.createCommandSourceStack()
        stack.add(
            DeclarationFrame(
                callerId = id,
                effectiveScopes = setOf(subcmd),
                pinnedRunner = server,
                maxDispatches = 1
            )
        )
        return try {
            server.commands.performPrefixedCommand(cmdStack, cleanCmd)
        } finally {
            stack.removeAt(stack.lastIndex)
            if (stack.isEmpty()) declarationStack.remove()
        }
    }

    fun registerSubcommandMeta(meta: RegisteredSubcommandMeta): Boolean {
        val clean = PermissionValveStore.normalizeKey(meta.name)
        if (clean.isEmpty() || PermissionValveStore.isReservedScope(clean)) return false
        val normalized = meta.copy(name = clean)
        registeredSubcommands[clean] = normalized
        if (!subcmdOrder.contains(clean)) {
            subcmdOrder.add(clean)
        }
        return true
    }

    @JvmOverloads
    fun registerSubcommandSummary(name: String, summary: String, policyMode: String = "admin"): Boolean =
        registerSubcommandMeta(
            RegisteredSubcommandMeta(
                name = name,
                summary = summary,
                policy = PermissionPolicy.fromPresetName(policyMode, PermissionPolicy.ADMIN)
            )
        )

    fun getRegisteredSubcommand(name: String): RegisteredSubcommandMeta? =
        registeredSubcommands[PermissionValveStore.normalizeKey(name)]

    /**
     * 纯实例类型甄别 `CommandSourceStack` 的底层发令源（可对任意物理源对象执行无头单测）。
     */
    fun classifyRawCarrier(rawSource: Any?, playerCandidate: ServerPlayer?, stackSelf: Any? = null): SourceClassification {
        val clsName = rawSource?.javaClass?.name ?: "null"

        // 0. 命令方块最高优先（防止 /execute as <OP> 绕过 allowCommandBlock=false）
        if (rawSource is BaseCommandBlock) {
            return SourceClassification(SourceKind.COMMAND_BLOCK, rawSource = rawSource, className = clsName)
        }

        // 1. 真实玩家校验（确认底层 rawSource 与 player 同一实体或 UUID 一致）
        if (playerCandidate != null) {
            val samePlayer = when (rawSource) {
                null -> true
                is ServerPlayer -> rawSource === playerCandidate || rawSource.uuid == playerCandidate.uuid
                else -> false
            }
            if (samePlayer) {
                return SourceClassification(
                    kind = SourceKind.PLAYER,
                    player = playerCandidate,
                    rawSource = rawSource ?: playerCandidate,
                    className = clsName
                )
            }
        }

        // 2. 排除玩家与命令方块后，检查 ThreadLocal 声明调用栈
        val isConsole = rawSource is MinecraftServer || rawSource is RconConsoleSource
        val frames = declarationStack.get()
        if (frames.isNotEmpty()) {
            val top = frames.last()
            if (registeredCallers.containsKey(top.callerId)) {
                var hasPinned = false
                var pinnedOk = true
                for (f in frames) {
                    val pinned = f.pinnedRunner
                    if (pinned != null) {
                        hasPinned = true
                        if (rawSource !== pinned && stackSelf !== pinned && !isConsole) {
                            pinnedOk = false
                            break
                        }
                    }
                }
                val allowCarrier = if (hasPinned) pinnedOk else isConsole
                if (allowCarrier) {
                    return SourceClassification(
                        kind = SourceKind.DECLARED_FUNCTION,
                        rawSource = rawSource,
                        callerId = top.callerId,
                        isConsoleCarrier = isConsole,
                        className = "Declared:${top.callerId}"
                    )
                }
            }
        }

        // 3. 服务器控制台 / RCON
        if (isConsole) {
            return SourceClassification(SourceKind.CONSOLE, rawSource = rawSource, className = clsName)
        }

        // 4. 其他未声明源（如数据包 CommandSource.NULL 等）一律拦截
        return SourceClassification(SourceKind.UNTRUSTED_OTHER, rawSource = rawSource, className = clsName)
    }

    fun classifyCommandSource(source: CommandSourceStack?): SourceClassification {
        if (source == null) return SourceClassification(SourceKind.UNTRUSTED_OTHER)
        val raw = extractRawSource(source)
        val player = if (source.isPlayer) source.player else null
        return classifyRawCarrier(raw, player, source)
    }

    fun isWorldCheatsEnabled(server: MinecraftServer?, player: ServerPlayer?): Boolean {
        if (server == null) return player?.hasPermissions(2) == true
        if (server.isDedicatedServer) return true
        if (server.playerList.isAllowCheatsForAllPlayers) return true
        if (server.worldData.allowCommands) return true
        return player?.hasPermissions(2) == true
    }

    /**
     * 核验真实玩家管理员资格：直接查询 `ServerPlayer.hasPermissions` 与 `PlayerList.isOp(gameProfile)`，
     * 严禁读取可被 `CommandSourceStack.withPermission(int)` 伪造提权的 `source.hasPermission`。
     */
    fun isPlayerRealAdmin(server: MinecraftServer?, player: ServerPlayer?, minOpLevel: Int = 2): Boolean {
        if (player == null) return false
        val reqLv = minOpLevel.coerceAtLeast(1)
        if (player.hasPermissions(reqLv)) return true
        val srv = server ?: player.server
        val profile = player.gameProfile
        if (srv.playerList.isOp(profile)) return true
        if (srv.isSingleplayerOwner(profile)) {
            return isWorldCheatsEnabled(srv, player)
        }
        return false
    }

    fun getCommandActorTier(source: CommandSourceStack?): ActorTierInfo {
        if (source == null) {
            return ActorTierInfo("system", isPlayer = false, isOp = true, uuid = "", name = "", player = null)
        }
        val cls = classifyCommandSource(source)
        val p = cls.player
        if (cls.kind == SourceKind.PLAYER && p != null) {
            val op = isPlayerRealAdmin(source.server, p, 2)
            return ActorTierInfo(
                tier = if (op) "system" else "player",
                isPlayer = true,
                isOp = op,
                uuid = PermissionValveStore.normalizeKey(p.stringUUID),
                name = p.gameProfile.name ?: "",
                player = p
            )
        }
        return ActorTierInfo("system", isPlayer = false, isOp = true, uuid = "", name = "", player = null)
    }

    fun evaluateSourceAccess(
        source: CommandSourceStack?,
        subCommandName: String,
        policyOverride: PermissionPolicy? = null,
        consumeDispatch: Boolean = true
    ): AccessDecision {
        if (source == null) return AccessDecision(false, reason = "无效的指令执行源。")
        val subKey = PermissionValveStore.normalizeKey(subCommandName)
        val policy = policyOverride ?: registeredSubcommands[subKey]?.policy ?: PermissionPolicy.ADMIN
        val srcInfo = classifyCommandSource(source)

        return when (srcInfo.kind) {
            SourceKind.COMMAND_BLOCK -> {
                if (!policy.allowCommandBlock) {
                    AccessDecision(false, SourceKind.COMMAND_BLOCK, "子命令 /$ROOT_LITERAL $subKey 不允许由命令方块调用。")
                } else {
                    AccessDecision(true, SourceKind.COMMAND_BLOCK)
                }
            }

            SourceKind.DECLARED_FUNCTION -> {
                val effScope = PermissionValveStore.normalizeScope(policy.scope.ifBlank { subKey })
                if (subKey.isEmpty() || PermissionValveStore.isReservedScope(effScope) || !policy.allowDeclaredCallers) {
                    return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "子命令 /$ROOT_LITERAL $subKey 禁止通过脚本声明代调。")
                }
                if (srcInfo.isConsoleCarrier && !policy.allowConsole) {
                    return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "子命令 /$ROOT_LITERAL $subKey 不允许由控制台载体调用。")
                }
                val frames = declarationStack.get()
                if (frames.isEmpty()) {
                    return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "缺少有效的声明调用栈上下文。")
                }
                for (f in frames) {
                    val regSet = registeredCallers[f.callerId]
                    if (regSet == null ||
                        !scopeMatchesSet(regSet, effScope, policy.exactScopeOnly) ||
                        !scopeMatchesSet(f.effectiveScopes, effScope, policy.exactScopeOnly)
                    ) {
                        return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "调用方 \"${f.callerId}\" 未获准调用作用域 [$effScope]。")
                    }
                    if (policy.allowedCallers != null && f.callerId !in policy.allowedCallers) {
                        return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "子命令 /$ROOT_LITERAL $subKey 白名单未包含调用方 \"${f.callerId}\"。")
                    }
                    if (f.maxDispatches > 0 && f.dispatchesUsed >= f.maxDispatches) {
                        return AccessDecision(false, SourceKind.DECLARED_FUNCTION, "声明调用 (\"${f.callerId}\") 的单次指令配额已耗尽，禁止二次链式派发。")
                    }
                }
                if (consumeDispatch) {
                    for (f in frames) {
                        if (f.maxDispatches > 0) f.dispatchesUsed++
                    }
                }
                AccessDecision(true, SourceKind.DECLARED_FUNCTION, callerId = srcInfo.callerId)
            }

            SourceKind.CONSOLE -> {
                if (!policy.allowConsole) {
                    AccessDecision(false, SourceKind.CONSOLE, "子命令 /$ROOT_LITERAL $subKey 不允许由控制台直接调用。")
                } else {
                    val reqLv = if (policy.requireOp && policy.opLevel > 0) policy.opLevel else 0
                    if (reqLv > 0 && !source.hasPermission(reqLv)) {
                        AccessDecision(false, SourceKind.CONSOLE, "控制台源未达到子命令要求的权限等级 ($reqLv)。")
                    } else {
                        AccessDecision(true, SourceKind.CONSOLE)
                    }
                }
            }

            SourceKind.PLAYER -> {
                val player = srcInfo.player ?: return AccessDecision(false, SourceKind.PLAYER, "缺少有效玩家实体。")
                val srv = source.server
                val playerScope = PermissionValveStore.normalizeScope(policy.scope.ifBlank { subKey })
                val custom = policy.customCheck
                if (custom != null) {
                    return runCatching { custom(source, player, srv, subKey, playerScope) }
                        .getOrElse { AccessDecision(false, SourceKind.PLAYER, "权限校验异常: ${it.message}", player = player) }
                }
                if (policy.requireCheats && !isWorldCheatsEnabled(srv, player)) {
                    return AccessDecision(false, SourceKind.PLAYER, "当前世界未开启作弊（Allow Cheats），无法执行 /$ROOT_LITERAL $subKey。", player = player)
                }
                if (policy.requireOp) {
                    val isAdmin = isPlayerRealAdmin(srv, player, policy.opLevel)
                    val isAuth = policy.allowAuthorized && store.checkPlayerAuthorized(
                        uuid = player.stringUUID,
                        playerName = player.gameProfile.name,
                        rawScope = playerScope,
                        exactScopeOnly = policy.exactScopeOnly,
                        allowSubScopes = policy.allowSubScopes
                    )
                    if (!isAdmin && !isAuth) {
                        val reqDesc = if (policy.allowAuthorized) "管理员 (OP) 或已被授权作用域 [$playerScope] 的对象" else "管理员 (OP)"
                        return AccessDecision(false, SourceKind.PLAYER, "权限不足：需要【$reqDesc】方可执行。", player = player)
                    }
                }
                AccessDecision(true, SourceKind.PLAYER, player = player)
            }

            SourceKind.UNTRUSTED_OTHER -> AccessDecision(
                allowed = false,
                sourceKind = SourceKind.UNTRUSTED_OTHER,
                reason = "已拦截未声明的非交互式调用源 (${srcInfo.className})。其他模块调用 /epiphy 系列功能时须先通过 declareCaller 与 withDeclaration 声明。"
            )
        }
    }

    fun checkSourceOrReject(
        source: CommandSourceStack?,
        subCommandName: String,
        policyOverride: PermissionPolicy? = null
    ): Boolean {
        val dec = evaluateSourceAccess(source, subCommandName, policyOverride, consumeDispatch = true)
        if (!dec.allowed) {
            source?.sendSuccess({ Component.literal("§c[Epiphy 权限阀] ${dec.reason}") }, false)
            return false
        }
        return true
    }

    fun canSeeSubcommand(
        source: CommandSourceStack?,
        subCommandName: String,
        policyOverride: PermissionPolicy? = null
    ): Boolean = runCatching {
        evaluateSourceAccess(source, subCommandName, policyOverride, consumeDispatch = false).allowed
    }.getOrDefault(false)

    /**
     * 严格管辖边界：仅当输入首词等于 `epiphy` 且目标子命令无权限时拦截并输出中文原因；
     * 对于一切非 `/epiphy` 指令（原版、KubeJS 原生或其他 Mod 指令）一律直接返回 `false` 零干预！
     */
    fun interceptUnauthorizedCommandInput(source: CommandSourceStack?, rawInput: String?): Boolean {
        if (source == null || rawInput.isNullOrBlank()) return false
        val clean = rawInput.trim().trimStart('/').trim()
        if (clean.isEmpty()) return false
        val tokens = clean.split(Regex("\\s+"))
        if (tokens.size < 2) return false
        if (PermissionValveStore.normalizeKey(tokens[0]) != ROOT_LITERAL) return false

        val headWord = PermissionValveStore.normalizeKey(tokens[1])
        if (headWord.isEmpty() || headWord == "help") return false

        if (headWord == "auth") {
            val subSub = if (tokens.size >= 3) PermissionValveStore.normalizeKey(tokens[2]) else ""
            val readOnly = subSub.isEmpty() || subSub in setOf("list", "scopes", "where", "help")
            val pol = if (readOnly) PermissionPolicy.ADMIN else PermissionPolicy.STRICT_OP
            if (!canSeeSubcommand(source, "auth", pol)) {
                checkSourceOrReject(source, "auth", pol)
                return true
            }
            return false
        }

        val targetMeta = registeredSubcommands[headWord] ?: return false
        val rootPolicy = targetMeta.policy.copy(allowSubScopes = true)
        if (!canSeeSubcommand(source, headWord, rootPolicy)) {
            checkSourceOrReject(source, headWord, rootPolicy)
            return true
        }
        return false
    }

    fun sendAggregatedHelp(source: CommandSourceStack, targetSubName: String?): Int {
        fun tell(line: String) {
            source.sendSuccess({ Component.literal(line) }, false)
        }
        if (!targetSubName.isNullOrBlank()) {
            val key = PermissionValveStore.normalizeKey(targetSubName)
            if (key == "auth" || key == "core" || key == "valve") {
                tell("§3§l----------------------------------------------------")
                tell("§b§l  [ Epiphy 控制总线权限阀 // /epiphy auth 帮助手册 ]")
                tell("§3§l----------------------------------------------------")
                tell("§e1. 查看状态与作用域：   §f/epiphy auth list | scopes [模块] | where | reload")
                tell("§e2. 授予玩家全部权限：   §f/epiphy auth grant <玩家> §7(默认按在线 UUID)")
                tell("§e3. 授予模块/子命令权：  §f/epiphy auth grant <玩家> <作用域(如 audio 或 audio.broadcast)>")
                tell("§e4. 撤销玩家全部/细分权： §f/epiphy auth revoke <玩家> [作用域] §7(同步写外置撤销墓碑)")
                tell("§e5. 按名字授权备用模式： §f/epiphy auth namegrant <status|enable|confirm <code>|disable> §7(仅真OP/控制台)")
                tell("§e6. 文本名/离线授权操作： §f/epiphy auth grantname <名> [作用域] | /epiphy auth revokename <名> [作用域]")
                tell("§3§l----------------------------------------------------")
                return 1
            }
            val target = registeredSubcommands[key]
            if (target == null) {
                tell("§c[Epiphy 指令中心] 未找到名为 [$key] 的子模块。输入 §f/epiphy help §c查看已加载模块列表。")
                return 0
            }
            val access = evaluateSourceAccess(source, key, target.policy.copy(allowSubScopes = true), consumeDispatch = false)
            val statusTag = if (access.allowed) "§a[已就绪/可执行]" else "§c[受限: ${access.reason}]"
            tell("§e• 模块 [${target.name}] $statusTag §7(权限策略: §b${target.policy.label}§7)")
            for (line in runCatching { target.helpLinesProvider() }.getOrDefault(emptyList())) {
                tell(line)
            }
            return 1
        }

        val authOk = evaluateSourceAccess(source, "auth", PermissionPolicy.ADMIN, consumeDispatch = false).allowed
        val authStatus = if (authOk) "§a[可执行]" else "§8[仅管理员]"
        tell("§3§l====================================================")
        tell("§b§l  [ Epiphy 控制总线指令中心 // 已挂载模块总览 ]")
        tell("§3§l====================================================")
        tell("§e• 查看指定模块详细语法： §f/epiphy help <模块名>")
        tell("§6【内置核心控制总线模块】：")
        tell("§b  ▸ §f/epiphy auth $authStatus §7- 权限阀与玩家授权管理 §8(详情: /epiphy help auth)")
        tell("§6【已挂载业务模块 (${subcmdOrder.size})】：")
        if (subcmdOrder.isEmpty()) {
            tell("§7  （当前暂无已注册的业务子模块）")
        } else {
            for (sName in subcmdOrder) {
                val entry = registeredSubcommands[sName] ?: continue
                val subOk = evaluateSourceAccess(source, sName, entry.policy.copy(allowSubScopes = true), consumeDispatch = false).allowed
                val badge = if (subOk) "§a[可用]" else "§c[未授权]"
                tell("§a  ▸ §f/epiphy $sName $badge §7- ${entry.summary} §8(详情: /epiphy help $sName)")
            }
        }
        tell("§3§l====================================================")
        return 1
    }

    fun onPlayerLoggedIn(player: ServerPlayer, dataManager: EpiphyDataManager) {
        val srv = player.server
        val uuid = player.stringUUID
        val name = player.gameProfile.name ?: ""
        store.checkPlayerAuthorized(uuid, name, "__login_probe__")

        if (isPlayerRealAdmin(srv, player, 2)) {
            val bound = dataManager.activeWorldContext
            if (bound != null && bound.forkedOnThisLoad && forkNotifiedWorlds.add(bound.folderName)) {
                player.sendSystemMessage(
                    Component.literal("§e[Epiphy 数据分叉提示] 检测到当前存档路径已变更，已自动分叉独立外部目录：§f${bound.folderName}")
                )
            }
        }
    }

    /**
     * 权威注册 `/epiphy` 根指令树（含完整 `help`、`auth` 全部子指令，以及所有原生或兼容脚本挂载的业务子指令）。
     */
    fun registerAuthoritativeRootCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        buildContext: CommandBuildContext,
        selection: Commands.CommandSelection
    ) {
        val authNode = buildFullAuthNode()
        val debugNode = buildNativeDebugNode()
        val helpNode = Commands.literal("help")
            .executes { ctx -> sendAggregatedHelp(ctx.source, null) }
            .then(
                Commands.argument("topic", StringArgumentType.word())
                    .executes { ctx -> sendAggregatedHelp(ctx.source, StringArgumentType.getString(ctx, "topic")) }
            )

        var root = Commands.literal(ROOT_LITERAL)
            .executes { ctx -> sendAggregatedHelp(ctx.source, null) }
            .then(helpNode)
            .then(authNode)
            .then(debugNode)

        for (subName in subcmdOrder) {
            if (subName == "debug") continue
            val meta = registeredSubcommands[subName] ?: continue
            val factory = meta.nodeFactory ?: continue
            val built = runCatching { factory.build(dispatcher, buildContext, selection) }.getOrNull() ?: continue
            val rootVisPolicy = meta.policy.copy(allowSubScopes = true)
            built.requires { src -> canSeeSubcommand(src, subName, rootVisPolicy) }
            root = root.then(built)
        }

        dispatcher.register(root)
    }

    private fun buildNativeDebugNode(): LiteralArgumentBuilder<CommandSourceStack> {
        fun sendStatus(source: CommandSourceStack): Int {
            if (!checkSourceOrReject(source, "debug", PermissionPolicy.ADMIN)) return 0
            val rt = dev.epiphy.core.EpiphyRuntime
            rt.ensureInitialized()
            val busMode = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.mode?.name ?: "UNINITIALIZED"
            val audit = dev.epiphy.bus.audit.ForeignMixinAuditor.latestReport
            source.sendSuccess(
                { Component.literal("§b[Epiphy 诊断中心] §7底座模式: §e$busMode §7| Mixin审计就绪: §f${audit.probeReady} §7(外部命中=${audit.foreignHits.size})") },
                false
            )
            for (hit in audit.foreignHits) {
                val tag = if (hit.allowedByEscapeHatch) "§a[已豁免]" else "§e[WARN]"
                source.sendSuccess({ Component.literal("§7  • 外部Mixin $tag §f${hit.configName} §7-> §8${hit.matchedTargets}") }, false)
            }
            val summaries = rt.debugHub.collectSummaries()
            for ((pid, summary) in summaries) {
                source.sendSuccess({ Component.literal("§6  ▸ §f$pid§7: $summary") }, false)
            }
            return 1
        }

        return Commands.literal("debug")
            .requires { canSeeSubcommand(it, "debug", PermissionPolicy.ADMIN) }
            .executes { ctx -> sendStatus(ctx.source) }
            .then(Commands.literal("status").executes { ctx -> sendStatus(ctx.source) })
            .then(
                Commands.literal("checks")
                    .executes { ctx ->
                        if (!checkSourceOrReject(ctx.source, "debug", PermissionPolicy.ADMIN)) return@executes 0
                        val checks = dev.epiphy.core.EpiphyRuntime.debugHub.collectAllHealthChecks()
                        sendHealthChecks(ctx.source, checks)
                    }
            )
            .then(
                Commands.literal("module")
                    .then(
                        Commands.argument("moduleId", StringArgumentType.word())
                            .executes { ctx ->
                                if (!checkSourceOrReject(ctx.source, "debug", PermissionPolicy.ADMIN)) return@executes 0
                                val modId = StringArgumentType.getString(ctx, "moduleId").trim().lowercase()
                                val p = dev.epiphy.core.EpiphyRuntime.debugHub.getProvider(modId)
                                if (p == null) {
                                    ctx.source.sendSuccess({ Component.literal("§c[Epiphy Debug] 未找到诊断模块 '$modId'，可用: ${dev.epiphy.core.EpiphyRuntime.debugHub.listProviderIds()}") }, false)
                                    return@executes 0
                                }
                                ctx.source.sendSuccess({ Component.literal("§b[Epiphy Debug // ${p.label}] §7${p.summary()}") }, false)
                                for (line in p.detailLines()) {
                                    ctx.source.sendSuccess({ Component.literal("§7  $line") }, false)
                                }
                                1
                            }
                    )
            )
            .then(
                Commands.literal("log")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .then(
                                Commands.argument("state", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!checkSourceOrReject(ctx.source, "debug", PermissionPolicy.ADMIN)) return@executes 0
                                        val target = StringArgumentType.getString(ctx, "target").trim()
                                        val on = StringArgumentType.getString(ctx, "state").equals("on", ignoreCase = true)
                                        dev.epiphy.core.EpiphyRuntime.logEngine.setModuleDebug(target, on)
                                        ctx.source.sendSuccess({ Component.literal("§a[Epiphy Debug] 模块 '$target' 调试日志已设为 ${if (on) "ON" else "OFF"}。") }, false)
                                        1
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("action")
                    .then(
                        Commands.argument("moduleId", StringArgumentType.word())
                            .then(
                                Commands.argument("actionName", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!checkSourceOrReject(ctx.source, "debug", PermissionPolicy.ADMIN)) return@executes 0
                                        val modId = StringArgumentType.getString(ctx, "moduleId").trim().lowercase()
                                        val act = StringArgumentType.getString(ctx, "actionName").trim().lowercase()
                                        val p = dev.epiphy.core.EpiphyRuntime.debugHub.getProvider(modId)
                                            ?: return@executes 0
                                        val reply = p.invokeAction(act) ?: "动作未注册或无输出"
                                        ctx.source.sendSuccess({ Component.literal("§a[Epiphy Debug] $modId/$act -> $reply") }, false)
                                        1
                                    }
                            )
                    )
            )
    }

    private fun sendHealthChecks(source: CommandSourceStack, checks: List<dev.epiphy.core.debug.HealthCheckItem>): Int {
        val failed = checks.count { !it.ok }
        source.sendSuccess(
            { Component.literal("§b[Epiphy 健康自检] §7共 ${checks.size} 项，异常: ${if (failed == 0) "§a0" else "§c$failed"}") },
            false
        )
        for (c in checks) {
            val icon = if (c.ok) "§a✔" else "§c✘"
            source.sendSuccess({ Component.literal("  $icon §f[${c.providerId}/${c.checkName}] §7${c.detail}") }, false)
        }
        return if (failed == 0) 1 else 0
    }

    private fun buildFullAuthNode(): LiteralArgumentBuilder<CommandSourceStack> {
        fun resolveActorKey(source: CommandSourceStack): String {
            val cls = classifyCommandSource(source)
            if (cls.kind == SourceKind.CONSOLE) return "console"
            val p = cls.player
            if (cls.kind == SourceKind.PLAYER && p != null) {
                return "player:${PermissionValveStore.normalizeKey(p.stringUUID)}"
            }
            return "console"
        }

        return Commands.literal("auth")
            .requires { canSeeSubcommand(it, "auth", PermissionPolicy.ADMIN) }
            .then(
                Commands.literal("list")
                    .executes { ctx ->
                        if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.ADMIN)) return@executes 0
                        val entry = store.getOrLoadWorld()
                        val entries = store.listGrantedSummaries()
                        val cheats = isWorldCheatsEnabled(ctx.source.server, ctx.source.player)
                        val modeStr = if (entry.allowNameGrant) "§e按名备用已开启" else "§a严格UUID模式"
                        ctx.source.sendSuccess(
                            { Component.literal("§b[Epiphy 权限阀] §7作弊: ${if (cheats) "§a开" else "§c关"} §7| 模式: $modeStr §7| 授权条目: §e${entries.size}") },
                            false
                        )
                        ctx.source.sendSuccess(
                            { Component.literal("§7权限文件: §8${entry.externalDir.resolve("permissions.json")} §7| 墓碑: §8${entry.externalDir.resolve("revocations.json")}") },
                            false
                        )
                        for (line in entries) {
                            ctx.source.sendSuccess({ Component.literal("§7  • §f$line") }, false)
                        }
                        1
                    }
            )
            .then(
                Commands.literal("scopes")
                    .executes { ctx ->
                        if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.ADMIN)) return@executes 0
                        sendScopesList(ctx.source, null)
                    }
                    .then(
                        Commands.argument("module", StringArgumentType.word())
                            .executes { ctx ->
                                if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.ADMIN)) return@executes 0
                                sendScopesList(ctx.source, StringArgumentType.getString(ctx, "module"))
                            }
                    )
            )
            .then(
                Commands.literal("where")
                    .executes { ctx ->
                        if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.ADMIN)) return@executes 0
                        val entry = store.getOrLoadWorld()
                        ctx.source.sendSuccess({ Component.literal("§b[Epiphy 数据定位] §7worldKey=§f${entry.worldKey}") }, false)
                        ctx.source.sendSuccess({ Component.literal("§7  • 数据目录: §8${entry.externalDir}") }, false)
                        ctx.source.sendSuccess({ Component.literal("§7  • 授权表: §8${entry.externalDir.resolve("permissions.json")}") }, false)
                        ctx.source.sendSuccess({ Component.literal("§7  • 撤销墓碑: §8${entry.externalDir.resolve("revocations.json")}") }, false)
                        ctx.source.sendSuccess({ Component.literal("§7  • 认证开关: §8${entry.externalDir.resolve("auth_mode.json")}") }, false)
                        1
                    }
            )
            .then(
                Commands.literal("reload")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .executes { ctx ->
                        if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.STRICT_OP)) return@executes 0
                        val reloaded = store.reloadWorld()
                        ctx.source.server.playerList.players.forEach { ctx.source.server.playerList.sendPlayerPermissionLevel(it) }
                        ctx.source.sendSuccess(
                            { Component.literal("§a[Epiphy 权限阀] 已从 epiphy-data 重新加载当前世界权限与开关：授权记录 §f${reloaded.grants.size} §a条。") },
                            false
                        )
                        1
                    }
            )
            .then(
                Commands.literal("grant")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { ctx ->
                                handleNativeGrantRevoke(ctx.source, EntityArgument.getPlayers(ctx, "targets"), isGrant = true, rawScope = "*")
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleNativeGrantRevoke(
                                            ctx.source,
                                            EntityArgument.getPlayers(ctx, "targets"),
                                            isGrant = true,
                                            rawScope = StringArgumentType.getString(ctx, "scope")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("revoke")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { ctx ->
                                handleNativeGrantRevoke(ctx.source, EntityArgument.getPlayers(ctx, "targets"), isGrant = false, rawScope = "*")
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleNativeGrantRevoke(
                                            ctx.source,
                                            EntityArgument.getPlayers(ctx, "targets"),
                                            isGrant = false,
                                            rawScope = StringArgumentType.getString(ctx, "scope")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("grantname")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targetName", StringArgumentType.word())
                            .executes { ctx ->
                                handleGrantOrRevokeByName(ctx.source, StringArgumentType.getString(ctx, "targetName"), "*", isGrant = true)
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleGrantOrRevokeByName(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "targetName"),
                                            StringArgumentType.getString(ctx, "scope"),
                                            isGrant = true
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("revokename")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.argument("targetName", StringArgumentType.word())
                            .executes { ctx ->
                                handleGrantOrRevokeByName(ctx.source, StringArgumentType.getString(ctx, "targetName"), "*", isGrant = false)
                            }
                            .then(
                                Commands.argument("scope", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleGrantOrRevokeByName(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "targetName"),
                                            StringArgumentType.getString(ctx, "scope"),
                                            isGrant = false
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("namegrant")
                    .requires { canSeeSubcommand(it, "auth", PermissionPolicy.STRICT_OP) }
                    .then(
                        Commands.literal("status")
                            .executes { ctx ->
                                if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.STRICT_OP)) return@executes 0
                                val entry = store.getOrLoadWorld()
                                val status = if (entry.allowNameGrant) "§e已开启 (uuid_with_name_fallback)" else "§a已关闭 (默认严格 uuid_only)"
                                ctx.source.sendSuccess({ Component.literal("§b[Epiphy 按名授权备用模式] §7当前状态: $status §8(最后修改: ${entry.authUpdatedBy} @ ${entry.authUpdatedAt})") }, false)
                                1
                            }
                    )
                    .then(
                        Commands.literal("enable")
                            .executes { ctx ->
                                if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.STRICT_OP)) return@executes 0
                                val req = store.requestNameGrantEnable(resolveActorKey(ctx.source))
                                if (!req.ok) {
                                    ctx.source.sendSuccess({ Component.literal("§c[Epiphy 按名授权] ${req.error}") }, false)
                                    return@executes 0
                                }
                                ctx.source.sendSuccess({ Component.literal("§e§l[安全确认] 请在 §c${req.ttlSeconds} 秒 §e§l内执行以下命令完成二次确认（区分大小写）：") }, false)
                                ctx.source.sendSuccess({ Component.literal("§a  /epiphy auth namegrant confirm §l§e${req.code}") }, false)
                                1
                            }
                    )
                    .then(
                        Commands.literal("confirm")
                            .then(
                                Commands.argument("code", StringArgumentType.word())
                                    .executes { ctx ->
                                        if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.STRICT_OP)) return@executes 0
                                        val res = store.confirmNameGrantEnable(
                                            actorKey = resolveActorKey(ctx.source),
                                            actorLabel = ctx.source.textName ?: "CONSOLE",
                                            inputCode = StringArgumentType.getString(ctx, "code")
                                        )
                                        if (!res.ok) {
                                            ctx.source.sendSuccess({ Component.literal("§c[Epiphy 按名授权] ${res.error}") }, false)
                                            return@executes 0
                                        }
                                        ctx.source.server.playerList.players.forEach { ctx.source.server.playerList.sendPlayerPermissionLevel(it) }
                                        ctx.source.sendSuccess({ Component.literal("§a[Epiphy 按名授权] 二次确认通过，已开启按名字授权备用模式（配置文件: §8${res.authModePath}§a）。") }, false)
                                        1
                                    }
                            )
                    )
                    .then(
                        Commands.literal("disable")
                            .executes { ctx ->
                                if (!checkSourceOrReject(ctx.source, "auth", PermissionPolicy.STRICT_OP)) return@executes 0
                                val paused = store.disableNameGrantMode(resolveActorKey(ctx.source), ctx.source.textName ?: "CONSOLE")
                                ctx.source.server.playerList.players.forEach { ctx.source.server.playerList.sendPlayerPermissionLevel(it) }
                                ctx.source.sendSuccess({ Component.literal("§a[Epiphy 按名授权] 已关闭备用模式并回退严格 UUID 模式（保留 $paused 条未迁移文本名记录为暂停状态）。") }, false)
                                1
                            }
                    )
            )
    }

    private fun sendScopesList(source: CommandSourceStack, filterMod: String?): Int {
        val filter = filterMod?.let { PermissionValveStore.normalizeKey(it) }.orEmpty()
        source.sendSuccess({ Component.literal("§b[Epiphy 权限阀 // 可授权作用域列表]") }, false)
        for (mName in subcmdOrder) {
            if (filter.isNotEmpty() && mName != filter) continue
            val mSpec = registeredSubcommands[mName] ?: continue
            source.sendSuccess({ Component.literal("§6  ▸ §f$mName §8(${mSpec.policy.label})") }, false)
            for ((sc, desc) in mSpec.scopes) {
                val suffix = if (desc.isNotBlank()) " §8: $desc" else ""
                source.sendSuccess({ Component.literal("§7     - §b$sc$suffix") }, false)
            }
        }
        return 1
    }

    private fun handleGrantOrRevokeByName(
        source: CommandSourceStack,
        targetName: String,
        rawScope: String,
        isGrant: Boolean
    ): Int {
        if (!checkSourceOrReject(source, "auth", PermissionPolicy.STRICT_OP)) return 0
        val spec = PermissionValveStore.parseScopeSpec(rawScope)
        if (PermissionValveStore.isReservedScope(spec.base)) {
            source.sendSuccess({ Component.literal("§c[Epiphy 权限阀] \"${spec.base}\" 为系统保留子命令，禁止修改授权。") }, false)
            return 0
        }
        if (isGrant && !store.isNameGrantEnabled() && !PermissionValveStore.isUuidKeyFormat(targetName)) {
            source.sendSuccess(
                { Component.literal("§c[Epiphy 权限阀] 默认严格 UUID 模式下禁止新建按名字授权；请对在线玩家使用 /epiphy auth grant，或先开启 /epiphy auth namegrant enable。") },
                false
            )
            return 0
        }
        val actor = source.textName ?: "CONSOLE"
        val online = source.server.playerList.getPlayerByName(targetName.trim())
        val ok = if (isGrant) {
            store.grant(online?.stringUUID, targetName, spec.base, actor)
        } else {
            store.revoke(online?.stringUUID, targetName, spec.rawNorm, actor)
        }
        if (ok) {
            if (online != null) source.server.playerList.sendPlayerPermissionLevel(online)
            val msg = if (isGrant) "§a[Epiphy 权限阀] 已写入授权 [$targetName] -> [${spec.base}]。"
            else "§e[Epiphy 权限阀] 已撤销 [$targetName] 的 [${spec.rawNorm}] 授权并写入外部撤销墓碑。"
            source.sendSuccess({ Component.literal(msg) }, false)
            return 1
        }
        source.sendSuccess({ Component.literal("§c[Epiphy 权限阀] 操作未生效，请检查参数或权限模式。") }, false)
        return 0
    }

    private fun handleNativeGrantRevoke(
        source: CommandSourceStack,
        targets: Collection<ServerPlayer>,
        isGrant: Boolean,
        rawScope: String
    ): Int {
        if (!checkSourceOrReject(source, "auth", PermissionPolicy.STRICT_OP)) return 0
        val spec = PermissionValveStore.parseScopeSpec(rawScope)
        if (PermissionValveStore.isReservedScope(spec.base)) {
            source.sendSuccess({ Component.literal("§c[Epiphy 权限阀] \"${spec.base}\" 为系统保留子命令。") }, false)
            return 0
        }
        val actor = source.textName ?: "SYSTEM"
        var count = 0
        for (p in targets) {
            val ok = if (isGrant) {
                store.grant(p.stringUUID, p.gameProfile.name, spec.base, actor)
            } else {
                store.revoke(p.stringUUID, p.gameProfile.name, spec.rawNorm, actor)
            }
            if (ok) {
                count++
                p.server.playerList.sendPlayerPermissionLevel(p)
            }
        }
        val verb = if (isGrant) "授予" else "撤销"
        source.sendSuccess({ Component.literal("§a[Epiphy 权限阀] 已$verb $count 名玩家 [${spec.rawNorm}] 权限。") }, false)
        return count
    }

    fun getStats(): Map<String, Any> {
        val base = store.statsSnapshot()
        val out = LinkedHashMap<String, Any>()
        out["version"] = VERSION
        out["subcommands"] = subcmdOrder.toList()
        out["subcommandCount"] = subcmdOrder.size
        out["declaredCallers"] = registeredCallers.keys.sorted()
        out["declaredCallersCount"] = registeredCallers.size
        out["declarationStackDepth"] = declarationStack.get().size
        out.putAll(base)
        return out
    }

    private fun extractRawSource(stack: CommandSourceStack): CommandSource = stack.source

    private fun resolveFrameScopes(allowed: Set<String>, targetScopes: Collection<String>?): Set<String>? {
        if (targetScopes == null) {
            val copy = allowed.filter { !PermissionValveStore.isReservedScope(it) }.toSet()
            return copy.ifEmpty { null }
        }
        val matched = targetScopes
            .map { PermissionValveStore.normalizeScope(it) }
            .filter { it.isNotEmpty() && !PermissionValveStore.isReservedScope(it) && scopeMatchesSet(allowed, it, exactOnly = false) }
            .toSet()
        return matched.ifEmpty { null }
    }

    private fun scopeMatchesSet(scopeSet: Set<String>, targetScope: String, exactOnly: Boolean): Boolean {
        val chain = PermissionValveStore.buildScopeHierarchy(targetScope)
        if (exactOnly) {
            return chain[0] in scopeSet || "*" in scopeSet
        }
        return chain.any { it in scopeSet }
    }
}
