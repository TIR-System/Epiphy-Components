// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.valve

import dev.epiphy.core.util.runCatchingNonFatal
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import dev.epiphy.core.i18n.BusMessages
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
class NativePermissionValve internal constructor(
    val store: PermissionValveStore,
    internal val inspector: SourceRuntimeInspector
) {
    constructor(store: PermissionValveStore) : this(store, DefaultSourceRuntimeInspector)
    internal interface SourceRuntimeInspector {
        fun rawSourceOf(stack: CommandSourceStack): Any? = stack.source
        fun playerOf(stack: CommandSourceStack): ServerPlayer? = if (stack.isPlayer) stack.player else null
        fun serverOf(stack: CommandSourceStack): MinecraftServer? = stack.server
        fun stackHasPermission(stack: CommandSourceStack, level: Int): Boolean = stack.hasPermission(level)
        fun playerUuidOf(player: ServerPlayer): String = player.stringUUID
        fun playerUuidObjOf(player: ServerPlayer): java.util.UUID = player.uuid
        fun playerNameOf(player: ServerPlayer): String = player.gameProfile.name ?: ""
        fun playerHasPermissions(player: ServerPlayer, level: Int): Boolean = player.hasPermissions(level)
        fun serverOfPlayer(player: ServerPlayer): MinecraftServer? = player.server
        fun isDedicatedServer(server: MinecraftServer): Boolean = server.isDedicatedServer
        fun isAllowCheatsForAllPlayers(server: MinecraftServer): Boolean = server.playerList.isAllowCheatsForAllPlayers
        fun isWorldAllowCommands(server: MinecraftServer): Boolean = server.worldData.allowCommands
        fun isPlayerListOp(server: MinecraftServer, player: ServerPlayer): Boolean = server.playerList.isOp(player.gameProfile)
        fun isSingleplayerOwner(server: MinecraftServer, player: ServerPlayer): Boolean = server.isSingleplayerOwner(player.gameProfile)
    }

    internal object DefaultSourceRuntimeInspector : SourceRuntimeInspector

    companion object {
        const val VERSION: String = "5.4.0"
        const val ROOT_LITERAL: String = "epiphy"

        private val SAFE_DIRECT_SUB_VERBS = setOf("status", "list", "info", "presets", "help", "checks", "scopes", "where")

        internal fun isReadOnlyQuarantineScope(subKey: String, effectiveScope: String): Boolean {
            if (subKey == "help" || effectiveScope == "help") return true
            if (effectiveScope in setOf("debug.status", "debug.checks", "auth.read", "surface2d.panel")) return true
            return effectiveScope.endsWith(".status")
        }

        internal fun isDirectHelpExecutionSafe(item: dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem): Boolean {
            if (!item.runDirectly) return false
            val clean = item.clickCommand.trim().trimStart('/').trim()
            if (clean.isEmpty()) return false
            val tokens = clean.split(Regex("\\s+"))
            if (PermissionValveStore.normalizeKey(tokens[0]) != ROOT_LITERAL) return false
            if (tokens.size == 1) return true
            val module = PermissionValveStore.normalizeKey(tokens[1])
            if (module == "help") return true
            val verb = tokens.getOrNull(2)?.let(PermissionValveStore::normalizeKey)
            return when (module) {
                "auth" -> verb in setOf("list", "scopes", "where", "help") ||
                    (verb == "namegrant" && tokens.getOrNull(3)?.let(PermissionValveStore::normalizeKey) == "status")
                "debug" -> verb == null || verb in setOf("status", "checks", "help")
                else -> verb != null && verb in SAFE_DIRECT_SUB_VERBS
            }
        }

        init {
            BusMessages.registerModuleBundle("epiphy_bus", "epiphy_bus", NativePermissionValve::class.java.classLoader)
        }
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
        @JvmField val labelKey: String,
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
        val label: String
            get() = BusMessages.systemText(labelKey)

        fun localizedLabel(source: CommandSourceStack?): String =
            BusMessages.textForSource(source, labelKey)

        companion object {
            @JvmField val PUBLIC = PermissionPolicy("public", "epiphy_bus.policy.public", false, false, true, 0, true, true, true)
            @JvmField val CHEATS = PermissionPolicy("cheats", "epiphy_bus.policy.cheats", true, false, true, 0, true, true, true)
            @JvmField val AUTHORIZED = PermissionPolicy("authorized", "epiphy_bus.policy.authorized", true, true, true, 2, true, true, true)
            @JvmField val ADMIN = PermissionPolicy("admin", "epiphy_bus.policy.admin", true, true, false, 2, true, true, false)
            @JvmField val STRICT_OP = PermissionPolicy("strict_op", "epiphy_bus.policy.strict_op", true, true, false, 2, false, true, false)

            fun fromPresetName(raw: String?, fallback: PermissionPolicy = ADMIN): PermissionPolicy =
                when (raw?.trim()?.lowercase(Locale.ROOT)) {
                    "public", "all", "everyone" -> PUBLIC
                    "cheats", "cheat" -> CHEATS
                    "authorized", "cheat_or_auth" -> AUTHORIZED
                    "admin", "op", "operator" -> ADMIN
                    "strict_op", "strict-op", "strictop" -> STRICT_OP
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
        @JvmField val reasonKey: String = "",
        @JvmField val reasonArgs: List<Any> = emptyList(),
        @JvmField val callerId: String? = null,
        @JvmField val player: ServerPlayer? = null,
        @JvmField val rawReasonFallback: String = ""
    ) {
        val reason: String
            get() = if (reasonKey.isNotEmpty()) {
                BusMessages.systemText(reasonKey, *reasonArgs.toTypedArray())
            } else {
                rawReasonFallback
            }

        fun localizedReason(source: CommandSourceStack?): String =
            if (reasonKey.isNotEmpty()) {
                BusMessages.textForSource(source, reasonKey, *reasonArgs.toTypedArray())
            } else {
                rawReasonFallback
            }
    }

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
        val helpItems: List<dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem> = emptyList(),
        val aliases: List<String> = emptyList(),
        val paramGuides: List<Pair<String, String>> = emptyList(),
        val nodeFactory: SubcommandNodeFactory? = null
    )

    private val registeredCallers = ConcurrentHashMap<String, Set<String>>()
    private val callerTokens = ConcurrentHashMap<String, CallerToken>()
    internal val registeredSubcommands = ConcurrentHashMap<String, RegisteredSubcommandMeta>()
    internal val subcmdOrder = CopyOnWriteArrayList<String>()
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

    @JvmOverloads
    fun <R> withDeclaration(
        token: CallerToken,
        targetScopes: Collection<String>? = null,
        pinnedRunner: Any? = null,
        maxDispatches: Int = 0,
        block: () -> R
    ): R? {
        val id = verifyCallerToken(token) ?: return null
        if (pinnedRunner != null && isUnsafeDeclarationRunner(pinnedRunner)) return null
        val allowed = registeredCallers[id] ?: return null
        val frameScopes = resolveFrameScopes(allowed, targetScopes) ?: return null
        val stack = declarationStack.get()
        stack.add(
            DeclarationFrame(
                callerId = id,
                effectiveScopes = frameScopes,
                pinnedRunner = pinnedRunner,
                maxDispatches = maxDispatches.coerceAtLeast(0)
            )
        )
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
        return { withDeclaration(token, targetScopes, block = fn) }
    }

    fun isUnsafeDeclarationRunner(runnerObj: Any?): Boolean {
        if (runnerObj == null) return true
        if (runnerObj is ServerPlayer || runnerObj is BaseCommandBlock) return true
        if (runnerObj is CommandSourceStack) {
            val raw = inspector.rawSourceOf(runnerObj)
            if (raw is ServerPlayer || raw is BaseCommandBlock) return true
            if (inspector.playerOf(runnerObj) != null) return true
        }
        return false
    }

    fun runDeclaredCommand(
        server: MinecraftServer,
        token: CallerToken,
        commandStr: String,
        silent: Boolean = true
    ): Int {
        if (dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.mode == dev.epiphy.api.bus.BusOperatingMode.FAULT_QUARANTINED) {
            return 0
        }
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
                is ServerPlayer -> rawSource === playerCandidate || inspector.playerUuidObjOf(rawSource) == inspector.playerUuidObjOf(playerCandidate)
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
        val raw = inspector.rawSourceOf(source)
        val player = inspector.playerOf(source)
        return classifyRawCarrier(raw, player, source)
    }

    fun isWorldCheatsEnabled(server: MinecraftServer?, player: ServerPlayer?): Boolean {
        if (server == null) return player != null && inspector.playerHasPermissions(player, 2)
        if (inspector.isDedicatedServer(server)) return true
        if (inspector.isAllowCheatsForAllPlayers(server)) return true
        if (inspector.isWorldAllowCommands(server)) return true
        return player != null && inspector.playerHasPermissions(player, 2)
    }

    /**
     * 核验真实玩家管理员资格：直接查询 `ServerPlayer.hasPermissions` 与 `PlayerList.isOp(gameProfile)`，
     * 严禁读取可被 `CommandSourceStack.withPermission(int)` 伪造提权的 `source.hasPermission`。
     */
    fun isPlayerRealAdmin(server: MinecraftServer?, player: ServerPlayer?, minOpLevel: Int = 2): Boolean {
        if (player == null) return false
        val reqLv = minOpLevel.coerceAtLeast(1)
        if (inspector.playerHasPermissions(player, reqLv)) return true
        val srv = server ?: inspector.serverOfPlayer(player) ?: return false
        if (inspector.isPlayerListOp(srv, player)) return true
        if (inspector.isSingleplayerOwner(srv, player)) {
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
            val op = isPlayerRealAdmin(inspector.serverOf(source), p, 2)
            return ActorTierInfo(
                tier = if (op) "system" else "player",
                isPlayer = true,
                isOp = op,
                uuid = PermissionValveStore.normalizeKey(inspector.playerUuidOf(p)),
                name = inspector.playerNameOf(p),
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
        if (source == null) {
            return AccessDecision(false, reasonKey = "epiphy_bus.valve.deny.null_source")
        }
        val subKey = PermissionValveStore.normalizeKey(subCommandName)
        val policy = policyOverride ?: registeredSubcommands[subKey]?.policy ?: PermissionPolicy.ADMIN
        val srcInfo = classifyCommandSource(source)
        val effectiveScope = PermissionValveStore.normalizeScope(policy.scope.ifBlank { subKey })
        val isQuarantined = dev.epiphy.api.bus.ControlBusHolder.currentOrNull()?.mode == dev.epiphy.api.bus.BusOperatingMode.FAULT_QUARANTINED
        if (isQuarantined) {
            val isVisibilityProbeWithReadOnlyChild = !consumeDispatch && policy.allowSubScopes &&
                (registeredSubcommands[subKey]?.scopes?.any { isReadOnlyQuarantineScope(subKey, PermissionValveStore.normalizeScope(it.first)) } == true)
            val allowInQuarantine = (srcInfo.kind == SourceKind.CONSOLE || srcInfo.kind == SourceKind.PLAYER) &&
                (isReadOnlyQuarantineScope(subKey, effectiveScope) || isVisibilityProbeWithReadOnlyChild)
            if (!allowInQuarantine) {
                return AccessDecision(
                    allowed = false,
                    sourceKind = srcInfo.kind,
                    reasonKey = "epiphy_bus.valve.deny.fault_quarantined",
                    reasonArgs = listOf(ROOT_LITERAL, subKey.ifEmpty { effectiveScope }),
                    callerId = srcInfo.callerId,
                    player = srcInfo.player
                )
            }
        }

        return when (srcInfo.kind) {
            SourceKind.COMMAND_BLOCK -> {
                if (!policy.allowCommandBlock) {
                    AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.COMMAND_BLOCK,
                        reasonKey = "epiphy_bus.valve.deny.command_block",
                        reasonArgs = listOf(ROOT_LITERAL, subKey)
                    )
                } else {
                    AccessDecision(true, SourceKind.COMMAND_BLOCK)
                }
            }

            SourceKind.DECLARED_FUNCTION -> {
                val effScope = PermissionValveStore.normalizeScope(policy.scope.ifBlank { subKey })
                if (subKey.isEmpty() || PermissionValveStore.isReservedScope(effScope) || !policy.allowDeclaredCallers) {
                    return AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.DECLARED_FUNCTION,
                        reasonKey = "epiphy_bus.valve.deny.declared_forbidden",
                        reasonArgs = listOf(ROOT_LITERAL, subKey)
                    )
                }
                if (srcInfo.isConsoleCarrier && !policy.allowConsole) {
                    return AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.DECLARED_FUNCTION,
                        reasonKey = "epiphy_bus.valve.deny.declared_console",
                        reasonArgs = listOf(ROOT_LITERAL, subKey)
                    )
                }
                val frames = declarationStack.get()
                if (frames.isEmpty()) {
                    return AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.DECLARED_FUNCTION,
                        reasonKey = "epiphy_bus.valve.deny.missing_decl_stack"
                    )
                }
                for (f in frames) {
                    val regSet = registeredCallers[f.callerId]
                    if (regSet == null ||
                        !scopeMatchesSet(regSet, effScope, policy.exactScopeOnly) ||
                        !scopeMatchesSet(f.effectiveScopes, effScope, policy.exactScopeOnly)
                    ) {
                        return AccessDecision(
                            allowed = false,
                            sourceKind = SourceKind.DECLARED_FUNCTION,
                            reasonKey = "epiphy_bus.valve.deny.caller_scope",
                            reasonArgs = listOf(f.callerId, effScope)
                        )
                    }
                    if (policy.allowedCallers != null && f.callerId !in policy.allowedCallers) {
                        return AccessDecision(
                            allowed = false,
                            sourceKind = SourceKind.DECLARED_FUNCTION,
                            reasonKey = "epiphy_bus.valve.deny.caller_not_whitelisted",
                            reasonArgs = listOf(ROOT_LITERAL, subKey, f.callerId)
                        )
                    }
                    if (f.maxDispatches > 0 && f.dispatchesUsed >= f.maxDispatches) {
                        return AccessDecision(
                            allowed = false,
                            sourceKind = SourceKind.DECLARED_FUNCTION,
                            reasonKey = "epiphy_bus.valve.deny.dispatch_quota",
                            reasonArgs = listOf(f.callerId)
                        )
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
                    AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.CONSOLE,
                        reasonKey = "epiphy_bus.valve.deny.console_forbidden",
                        reasonArgs = listOf(ROOT_LITERAL, subKey)
                    )
                } else {
                    val reqLv = if (policy.requireOp && policy.opLevel > 0) policy.opLevel else 0
                    if (reqLv > 0 && !inspector.stackHasPermission(source, reqLv)) {
                        AccessDecision(
                            allowed = false,
                            sourceKind = SourceKind.CONSOLE,
                            reasonKey = "epiphy_bus.valve.deny.console_level",
                            reasonArgs = listOf(reqLv)
                        )
                    } else {
                        AccessDecision(true, SourceKind.CONSOLE)
                    }
                }
            }

            SourceKind.PLAYER -> {
                val player = srcInfo.player
                    ?: return AccessDecision(false, SourceKind.PLAYER, reasonKey = "epiphy_bus.valve.deny.missing_player")
                val srv = inspector.serverOf(source)
                val playerScope = PermissionValveStore.normalizeScope(policy.scope.ifBlank { subKey })
                val custom = policy.customCheck
                if (custom != null) {
                    return runCatchingNonFatal { custom(source, player, srv, subKey, playerScope) }
                        .getOrElse {
                            AccessDecision(
                                allowed = false,
                                sourceKind = SourceKind.PLAYER,
                                reasonKey = "epiphy_bus.valve.deny.check_error",
                                reasonArgs = listOf(it.message ?: "unknown"),
                                player = player
                            )
                        }
                }
                if (policy.requireCheats && !isWorldCheatsEnabled(srv, player)) {
                    return AccessDecision(
                        allowed = false,
                        sourceKind = SourceKind.PLAYER,
                        reasonKey = "epiphy_bus.valve.deny.cheats_disabled",
                        reasonArgs = listOf(ROOT_LITERAL, subKey),
                        player = player
                    )
                }
                val enforceDedicatedServerAuth = policy.requireCheats && !policy.requireOp && srv != null && inspector.isDedicatedServer(srv)
                if (policy.requireOp || enforceDedicatedServerAuth) {
                    val reqOpLevel = if (policy.requireOp) policy.opLevel else 2
                    val isAdmin = isPlayerRealAdmin(srv, player, reqOpLevel)
                    val isAuth = policy.allowAuthorized && store.checkPlayerAuthorized(
                        uuid = inspector.playerUuidOf(player),
                        playerName = inspector.playerNameOf(player),
                        rawScope = playerScope,
                        exactScopeOnly = policy.exactScopeOnly,
                        allowSubScopes = policy.allowSubScopes
                    )
                    if (!isAdmin && !isAuth) {
                        return if (policy.allowAuthorized) {
                            AccessDecision(
                                allowed = false,
                                sourceKind = SourceKind.PLAYER,
                                reasonKey = "epiphy_bus.valve.deny.require_op_or_scope",
                                reasonArgs = listOf(playerScope),
                                player = player
                            )
                        } else {
                            AccessDecision(
                                allowed = false,
                                sourceKind = SourceKind.PLAYER,
                                reasonKey = "epiphy_bus.valve.deny.require_op_only",
                                reasonArgs = emptyList(),
                                player = player
                            )
                        }
                    }
                }
                AccessDecision(true, SourceKind.PLAYER, player = player)
            }

            SourceKind.UNTRUSTED_OTHER -> AccessDecision(
                allowed = false,
                sourceKind = SourceKind.UNTRUSTED_OTHER,
                reasonKey = "epiphy_bus.valve.deny.untrusted_source",
                reasonArgs = listOf(srcInfo.className)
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
            if (source != null) {
                BusMessages.send(source, "epiphy_bus.valve.prefix_denied", dec.localizedReason(source))
            }
            return false
        }
        return true
    }

    fun canSeeSubcommand(
        source: CommandSourceStack?,
        subCommandName: String,
        policyOverride: PermissionPolicy? = null
    ): Boolean = runCatchingNonFatal {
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
            val readOnly = subSub.isEmpty() || subSub in setOf("list", "scopes", "where", "help") ||
                (subSub == "namegrant" && tokens.getOrNull(3)?.let(PermissionValveStore::normalizeKey) == "status")
            val authScope = if (readOnly) "auth.read" else "auth"
            val pol = if (readOnly && subSub != "namegrant") PermissionPolicy.ADMIN else PermissionPolicy.STRICT_OP
            if (!canSeeSubcommand(source, authScope, pol)) {
                checkSourceOrReject(source, authScope, pol)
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

    fun sendAggregatedHelp(source: CommandSourceStack, targetSubName: String?): Int =
        PermissionValveCommandUI.sendAggregatedHelp(this, source, targetSubName)

    fun onPlayerLoggedIn(player: ServerPlayer, dataManager: EpiphyDataManager) {
        val srv = player.server
        val uuid = player.stringUUID
        val name = player.gameProfile.name ?: ""
        store.checkPlayerAuthorized(uuid, name, "__login_probe__")

        if (isPlayerRealAdmin(srv, player, 2)) {
            val bound = dataManager.activeWorldContext
            if (bound != null && bound.forkedOnThisLoad && forkNotifiedWorlds.add(bound.folderName)) {
                player.sendSystemMessage(
                    BusMessages.forPlayer(player, "epiphy_bus.fork.notice", bound.folderName)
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
        PermissionValveCommandUI.registerAuthoritativeRootCommands(this, dispatcher, buildContext, selection)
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
