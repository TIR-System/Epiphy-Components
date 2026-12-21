// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.compat.kubejs

import com.mojang.brigadier.arguments.BoolArgumentType
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.logging.LogUtils
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.bus.EpiphyBusBootstrap
import dev.epiphy.bus.GovernedControlBus
import dev.epiphy.bus.valve.NativePermissionValve
import dev.epiphy.bus.valve.PermissionValveStore
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.i18n.BusMessages
import dev.latvian.mods.kubejs.BuiltinKubeJSPlugin
import dev.latvian.mods.kubejs.KubeJSPlugin
import dev.latvian.mods.kubejs.command.CommandRegistryEventJS
import dev.latvian.mods.kubejs.script.BindingsEvent
import dev.latvian.mods.rhino.Callable
import dev.latvian.mods.rhino.Context
import dev.latvian.mods.rhino.Scriptable
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.DimensionArgument
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.ResourceLocationArgument
import net.minecraft.commands.arguments.coordinates.Vec3Argument
import net.minecraft.commands.synchronization.SuggestionProviders
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import java.util.Locale
import java.util.function.Function

/**
 * `epiphy-bus` 面向 KubeJS 暴露的现代受控总线网关插件（遵循工程宪章 §6「破坏性改动当断则断」原则）。
 *
 * 设计契约与已知边界：
 * - 不再伪造已退役旧脚本的全局兼容对象，仅绑定单一现代控制门面 `EpiphyControlBus`；
 * - 提供原生 Brigadier 命令树构建器 [GovernedCommandTreeBuilder]，自动挂载权限阀可见性过滤与执行前鉴权；
 * - 已知边界：在极简 `core-lite` 底座中不包含本插件，脚本端仅能通过 `EpiphyNative` 访问基础能力。
 */
class EpiphyBusKubeJSPlugin : KubeJSPlugin() {
    private val logger = LogUtils.getLogger()

    override fun init() {
        val bus = EpiphyBusBootstrap.activeGovernedBus ?: return
        BuiltinKubeJSPlugin.GLOBAL["EpiphyControlBus"] = KubeJsControlBusGateway(bus)
    }

    override fun registerBindings(event: BindingsEvent) {
        val bus = EpiphyBusBootstrap.activeGovernedBus ?: return
        val facade = KubeJsControlBusGateway(bus)
        event.add("EpiphyControlBus", facade)
        BuiltinKubeJSPlugin.GLOBAL["EpiphyControlBus"] = facade
        logger.debug("[EpiphyBusCompat] Bound governed EpiphyControlBus gateway to KubeJS scope.")
    }
}

/**
 * 纯粹面向 V7 与原生控制总线契约的 KubeJS 网关门面。
 */
class KubeJsControlBusGateway(
    private val bus: GovernedControlBus
) {
    private val valve: NativePermissionValve get() = bus.permissionValve

    fun getMode(): String = bus.mode.name

    fun getDiagnostics(): Map<String, Any> = bus.diagnosticsSnapshot()

    fun validateV7(rawManifest: Map<*, *>): Map<String, Any> {
        val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawManifest)
        val parsed = runCatching { V7ProgramParser.parseUntrusted(mat) }.getOrElse { err ->
            return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
        }
        val r = bus.validateV7(listOf(parsed))
        return linkedMapOf("valid" to r.valid, "errors" to r.errors, "stepCount" to r.stepCount)
    }

    fun submitV7(rawManifest: Map<*, *>): Map<String, Any> {
        val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawManifest)
        val parsed = runCatching { V7ProgramParser.parseUntrusted(mat) }.getOrElse { err ->
            return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
        }
        val r = bus.submitV7Batch(listOf(parsed))
        return linkedMapOf("valid" to r.valid, "errors" to r.errors, "stepCount" to r.stepCount)
    }

    fun upsertV7(rawManifest: Map<*, *>): Map<String, Any> {
        val mat = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawManifest)
        val parsed = runCatching { V7ProgramParser.parseUntrusted(mat) }.getOrElse { err ->
            return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
        }
        val r = bus.upsertV7Batch(listOf(parsed))
        return linkedMapOf("valid" to r.valid, "errors" to r.errors, "stepCount" to r.stepCount)
    }

    fun revokeV7(programId: String): Boolean = bus.revokeV7Program(programId)

    @JvmOverloads
    fun triggerV7(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int {
        val matCtx = dev.epiphy.core.bridge.ScriptDataNormalizer.materializeStringMap(runtimeContext)
        return bus.triggerV7Runtime(programId, matCtx, capabilityFilter)
    }

    fun parsePolicy(rawPolicy: Any?): NativePermissionValve.PermissionPolicy = when (rawPolicy) {
        null -> NativePermissionValve.PermissionPolicy.ADMIN
        is NativePermissionValve.PermissionPolicy -> rawPolicy
        is String -> NativePermissionValve.PermissionPolicy.fromPresetName(rawPolicy, NativePermissionValve.PermissionPolicy.ADMIN)
        is Map<*, *> -> {
            val preset = (rawPolicy["mode"] ?: rawPolicy["preset"])?.toString()
            val seed = if (!preset.isNullOrBlank()) {
                NativePermissionValve.PermissionPolicy.fromPresetName(preset, NativePermissionValve.PermissionPolicy.ADMIN)
            } else {
                NativePermissionValve.PermissionPolicy.ADMIN
            }
            val scopeStr = rawPolicy["scope"]?.toString()?.trim().orEmpty()
            seed.copy(
                labelKey = (rawPolicy["labelKey"] ?: rawPolicy["label"])?.toString() ?: seed.labelKey,
                scope = if (scopeStr.isNotEmpty()) PermissionValveStore.normalizeScope(scopeStr) else seed.scope,
                exactScopeOnly = (rawPolicy["exactScopeOnly"] as? Boolean) ?: seed.exactScopeOnly,
                allowSubScopes = (rawPolicy["allowSubScopes"] as? Boolean) ?: seed.allowSubScopes,
                allowCommandBlock = (rawPolicy["allowCommandBlock"] as? Boolean) ?: seed.allowCommandBlock
            )
        }
        else -> NativePermissionValve.PermissionPolicy.ADMIN
    }

    fun checkAccess(source: CommandSourceStack?, subName: String, rawPolicy: Any? = null): Boolean =
        valve.checkSourceOrReject(source, subName, parsePolicy(rawPolicy))

    fun canSee(source: CommandSourceStack?, subName: String, rawPolicy: Any? = null): Boolean =
        valve.canSeeSubcommand(source, subName, parsePolicy(rawPolicy))

    @JvmOverloads
    fun isAuthorizedPlayer(player: ServerPlayer?, scope: String, exactOnly: Boolean = false): Boolean {
        if (player == null) return false
        if (valve.isPlayerRealAdmin(player.server, player, 2)) return true
        if (!valve.isWorldCheatsEnabled(player.server, player)) return false
        return valve.store.checkPlayerAuthorized(player.stringUUID, player.gameProfile.name, scope, exactScopeOnly = exactOnly)
    }

    fun getCommandActorTier(source: CommandSourceStack?): Map<String, Any?> {
        val cls = valve.classifyCommandSource(source)
        val pl = cls.player
        if (cls.kind == NativePermissionValve.SourceKind.PLAYER && pl != null) {
            val realOp = valve.isPlayerRealAdmin(pl.server, pl, 2)
            return linkedMapOf(
                "tier" to if (realOp) "system" else "player",
                "isPlayer" to true,
                "isOp" to realOp,
                "uuid" to PermissionValveStore.normalizeKey(pl.stringUUID),
                "name" to (pl.gameProfile.name ?: ""),
                "player" to pl
            )
        }
        val trustedSystem = cls.kind == NativePermissionValve.SourceKind.CONSOLE ||
            cls.kind == NativePermissionValve.SourceKind.COMMAND_BLOCK ||
            cls.kind == NativePermissionValve.SourceKind.DECLARED_FUNCTION
        return linkedMapOf(
            "tier" to if (trustedSystem) "system" else "player",
            "isPlayer" to false,
            "isOp" to trustedSystem,
            "uuid" to "",
            "name" to (source?.textName ?: ""),
            "player" to null
        )
    }

    @JvmOverloads
    fun createCommandBuilder(
        ctxReg: Map<*, *>? = null,
        rawOpts: Map<*, *>? = null
    ): GovernedCommandTreeBuilder {
        val tag = rawOpts?.get("tag")?.toString()?.takeIf { it.isNotBlank() } ?: "EpiphyCmd"
        val basePolicy = parsePolicy(ctxReg?.get("policy") ?: rawOpts?.get("policy"))
        val subName = ctxReg?.get("subName")?.toString()?.takeIf { it.isNotBlank() } ?: tag.lowercase(Locale.ROOT)
        return GovernedCommandTreeBuilder(valve, subName, basePolicy, tag, ::invokeJsCallable)
    }

    fun registerSubcommand(spec: Map<*, *>?): Boolean {
        if (spec == null) return false
        val name = PermissionValveStore.normalizeKey(spec["name"]?.toString())
        if (name.isEmpty() || PermissionValveStore.isReservedScope(name)) return false

        val policy = parsePolicy(spec["policy"] ?: spec["permission"])
        val summary = spec["summary"]?.toString()?.takeIf { it.isNotBlank() } ?: "/epiphy $name"
        val scopesList = ArrayList<Pair<String, String>>()
        (spec["scopes"] as? Iterable<*>)?.forEach { item ->
            when (item) {
                is String -> {
                    val sc = PermissionValveStore.normalizeScope(item)
                    if (sc.isNotEmpty() && sc != "*") scopesList.add(sc to "")
                }
                is Map<*, *> -> {
                    val sc = PermissionValveStore.normalizeScope(item["scope"]?.toString())
                    if (sc.isNotEmpty() && sc != "*") scopesList.add(sc to (item["desc"]?.toString().orEmpty()))
                }
            }
        }
        val rawHelp = spec["helpLines"]
        val helpProvider: () -> List<String> = {
            when (rawHelp) {
                is Iterable<*> -> rawHelp.mapNotNull { it?.toString() }
                is Callable -> (invokeJsCallable(rawHelp, emptyArray()) as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()
                else -> emptyList()
            }
        }
        val buildNodeFn = spec["buildNode"]
        val nodeFactory = if (buildNodeFn is Callable) {
            NativePermissionValve.SubcommandNodeFactory { dispatcher, buildContext, selection ->
                val eventJs = CommandRegistryEventJS(dispatcher, buildContext, selection)
                val ctxMap = linkedMapOf<String, Any?>(
                    "subName" to name,
                    "event" to eventJs,
                    "Commands" to eventJs.commands,
                    "Arguments" to eventJs.arguments,
                    "bus" to this,
                    "policy" to policy,
                    "canSee" to Function<CommandSourceStack, Boolean> { src -> valve.canSeeSubcommand(src, name, policy) },
                    "checkAccess" to Function<CommandSourceStack, Boolean> { src -> valve.checkSourceOrReject(src, name, policy) }
                )
                @Suppress("UNCHECKED_CAST")
                invokeJsCallable(buildNodeFn, arrayOf(ctxMap)) as? LiteralArgumentBuilder<CommandSourceStack>
            }
        } else {
            null
        }
        return valve.registerSubcommandMeta(
            NativePermissionValve.RegisteredSubcommandMeta(
                name = name,
                summary = summary,
                policy = policy,
                scopes = scopesList,
                helpLinesProvider = helpProvider,
                nodeFactory = nodeFactory
            )
        )
    }

    internal fun invokeJsCallable(fn: Callable, args: Array<Any?>): Any? {
        // KubeJS Rhino 分支的 Context.enter() 仅直接构造实例，无 ThreadLocal 绑定，亦无 exit() 方法
        val cx = Context.enter()
        val scope = (fn as? Scriptable)?.parentScope ?: cx.initStandardObjects()
        return fn.call(cx, scope, scope, args)
    }
}

/**
 * 原生 Brigadier 受控子命令节点构建器（自动集成权限阀作用域鉴权与双语异常提示）。
 */
class GovernedCommandTreeBuilder internal constructor(
    private val valve: NativePermissionValve,
    private val rootSubName: String,
    private val basePolicy: NativePermissionValve.PermissionPolicy,
    private val tag: String,
    private val jsInvoker: (Callable, Array<Any?>) -> Any?
) {
    private data class ArgSpec(val name: String, val type: String)

    fun sendText(sourceOrCtx: Any?, text: String?): Int {
        val src = unwrapSource(sourceOrCtx) ?: return 0
        if (!text.isNullOrEmpty()) {
            src.sendSuccess({ Component.literal(text) }, false)
        }
        return 1
    }

    fun replyOk(sourceOrCtx: Any?, msg: String?): Int {
        val src = unwrapSource(sourceOrCtx) ?: return 0
        val line = "§a[$tag] §f${msg.orEmpty()}"
        src.sendSuccess({ Component.literal(line) }, false)
        return 1
    }

    fun replyErr(sourceOrCtx: Any?, msg: String?): Int {
        val src = unwrapSource(sourceOrCtx) ?: return 0
        src.sendFailure(Component.literal("§c[$tag] ${msg.orEmpty()}"))
        return 0
    }

    @JvmOverloads
    fun literal(literalName: String, spec: Map<*, *>? = null): LiteralArgumentBuilder<CommandSourceStack> {
        val node = Commands.literal(literalName.trim())
        if (spec == null) return node

        val branchScope = spec["scope"]?.toString()?.trim().orEmpty()
        val branchPolicy = if (branchScope.isNotEmpty()) {
            basePolicy.copy(scope = PermissionValveStore.normalizeScope(branchScope))
        } else {
            basePolicy
        }
        node.requires { src -> valve.canSeeSubcommand(src, rootSubName, branchPolicy) }

        val rawHelp = spec["helpLines"]
        if (rawHelp != null && spec["exec"] == null && spec["chain"] == null) {
            node.executes { ctx ->
                if (!valve.checkSourceOrReject(ctx.source, rootSubName, branchPolicy)) return@executes 0
                emitHelpLines(ctx.source, rawHelp)
            }
        }

        val execFn = spec["exec"] as? Callable
        if (execFn != null) {
            node.executes { ctx ->
                if (!valve.checkSourceOrReject(ctx.source, rootSubName, branchPolicy)) return@executes 0
                invokeHandlerSafely(ctx, branchPolicy) {
                    val res = jsInvoker(execFn, arrayOf(ctx))
                    (res as? Number)?.toInt() ?: 1
                }
            }
        }

        val rawChain = spec["chain"] as? List<*>
        if (rawChain != null && rawChain.size >= 2) {
            val argSpecs = parseArgSpecs(rawChain[0] as? Iterable<*>)
            val handler = rawChain[1] as? Callable
            val chainOpts = rawChain.getOrNull(2) as? Map<*, *>
            val minArgs = ((chainOpts?.get("minArgs") as? Number)?.toInt() ?: argSpecs.size).coerceIn(0, argSpecs.size)
            if (handler != null) {
                attachArgumentChain(node, argSpecs, minArgs, branchPolicy, handler)
            }
        }

        (spec["children"] as? Iterable<*>)?.forEach { child ->
            if (child is ArgumentBuilder<*, *>) {
                @Suppress("UNCHECKED_CAST")
                node.then(child as ArgumentBuilder<CommandSourceStack, *>)
            }
        }

        if (rawHelp != null && (spec["children"] != null) && execFn == null && rawChain == null) {
            node.executes { ctx ->
                if (!valve.checkSourceOrReject(ctx.source, rootSubName, branchPolicy)) return@executes 0
                emitHelpLines(ctx.source, rawHelp)
            }
        }

        return node
    }

    private fun attachArgumentChain(
        rootLiteral: LiteralArgumentBuilder<CommandSourceStack>,
        specs: List<ArgSpec>,
        minArgs: Int,
        branchPolicy: NativePermissionValve.PermissionPolicy,
        handler: Callable
    ) {
        if (minArgs == 0) {
            rootLiteral.executes { ctx ->
                if (!valve.checkSourceOrReject(ctx.source, rootSubName, branchPolicy)) return@executes 0
                invokeHandlerSafely(ctx, branchPolicy) {
                    val values = extractArgMap(ctx, specs, 0)
                    val res = jsInvoker(handler, arrayOf(ctx, values))
                    (res as? Number)?.toInt() ?: 1
                }
            }
        }
        if (specs.isEmpty()) return

        val builders = specs.map { createRequiredArgument(it) }
        for (idx in specs.indices) {
            val argCount = idx + 1
            if (argCount >= minArgs) {
                builders[idx].executes { ctx ->
                    if (!valve.checkSourceOrReject(ctx.source, rootSubName, branchPolicy)) return@executes 0
                    invokeHandlerSafely(ctx, branchPolicy) {
                        val values = extractArgMap(ctx, specs, argCount)
                        val res = jsInvoker(handler, arrayOf(ctx, values))
                        (res as? Number)?.toInt() ?: 1
                    }
                }
            }
        }
        for (idx in specs.lastIndex downTo 1) {
            builders[idx - 1].then(builders[idx])
        }
        rootLiteral.then(builders[0])
    }

    private fun createRequiredArgument(spec: ArgSpec): com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, *> =
        when (spec.type) {
            "players" -> Commands.argument(spec.name, EntityArgument.players())
            "player" -> Commands.argument(spec.name, EntityArgument.player())
            "entity" -> Commands.argument(spec.name, EntityArgument.entity())
            "vec3" -> Commands.argument(spec.name, Vec3Argument.vec3())
            "dim", "dimension" -> Commands.argument(spec.name, DimensionArgument.dimension())
            "sound" -> Commands.argument(spec.name, ResourceLocationArgument.id()).suggests(SuggestionProviders.AVAILABLE_SOUNDS)
            "id" -> Commands.argument(spec.name, ResourceLocationArgument.id())
            "greedy" -> Commands.argument(spec.name, StringArgumentType.greedyString())
            "word" -> Commands.argument(spec.name, StringArgumentType.word())
            "int" -> Commands.argument(spec.name, IntegerArgumentType.integer())
            "double", "float" -> Commands.argument(spec.name, DoubleArgumentType.doubleArg())
            "bool" -> Commands.argument(spec.name, BoolArgumentType.bool())
            else -> Commands.argument(spec.name, StringArgumentType.string())
        }

    private fun extractArgMap(ctx: CommandContext<CommandSourceStack>, specs: List<ArgSpec>, count: Int): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(count + 1)
        out["_count"] = count
        for (i in 0 until count) {
            val spec = specs[i]
            val value: Any? = when (spec.type) {
                "players" -> ArrayList(EntityArgument.getPlayers(ctx, spec.name))
                "player" -> EntityArgument.getPlayer(ctx, spec.name)
                "entity" -> EntityArgument.getEntity(ctx, spec.name)
                "vec3" -> Vec3Argument.getVec3(ctx, spec.name)
                "dim", "dimension" -> DimensionArgument.getDimension(ctx, spec.name).dimension().location().toString()
                "sound", "id" -> ResourceLocationArgument.getId(ctx, spec.name).toString()
                "int" -> IntegerArgumentType.getInteger(ctx, spec.name)
                "double", "float" -> DoubleArgumentType.getDouble(ctx, spec.name)
                "bool" -> BoolArgumentType.getBool(ctx, spec.name)
                else -> StringArgumentType.getString(ctx, spec.name)
            }
            out[spec.name] = value
        }
        return out
    }

    private fun parseArgSpecs(raw: Iterable<*>?): List<ArgSpec> {
        if (raw == null) return emptyList()
        val out = ArrayList<ArgSpec>()
        for (item in raw) {
            val m = item as? Map<*, *> ?: continue
            val n = m["name"]?.toString()?.trim().orEmpty()
            val t = m["type"]?.toString()?.trim()?.lowercase(Locale.ROOT) ?: "string"
            if (n.isNotEmpty()) {
                out.add(ArgSpec(n, t))
            }
        }
        return out
    }

    private fun emitHelpLines(source: CommandSourceStack, rawHelp: Any?): Int {
        val lines = when (rawHelp) {
            is Iterable<*> -> rawHelp.mapNotNull { it?.toString() }
            is Callable -> (jsInvoker(rawHelp, emptyArray()) as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            else -> emptyList()
        }
        for (line in lines) {
            source.sendSuccess({ Component.literal(line) }, false)
        }
        return 1
    }

    private inline fun invokeHandlerSafely(
        ctx: CommandContext<CommandSourceStack>,
        branchPolicy: NativePermissionValve.PermissionPolicy,
        block: () -> Int
    ): Int {
        return try {
            block()
        } catch (ex: com.mojang.brigadier.exceptions.CommandSyntaxException) {
            throw ex
        } catch (err: Throwable) {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.logEngine.catchWarn(tag, "CommandDispatch", err)
            val errSummary = err.message ?: err.javaClass.simpleName
            ctx.source.sendFailure(BusMessages.forSource(ctx.source, "epiphy_bus.cmd.exec_failed", tag, errSummary))
            0
        }
    }

    private fun unwrapSource(sourceOrCtx: Any?): CommandSourceStack? = when (sourceOrCtx) {
        is CommandSourceStack -> sourceOrCtx
        is CommandContext<*> -> sourceOrCtx.source as? CommandSourceStack
        else -> null
    }
}
