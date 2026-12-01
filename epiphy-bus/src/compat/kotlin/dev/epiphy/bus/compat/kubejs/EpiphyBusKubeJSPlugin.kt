// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.compat.kubejs

import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.logging.LogUtils
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.bus.EpiphyBusBootstrap
import dev.epiphy.bus.GovernedControlBus
import dev.epiphy.bus.valve.NativePermissionValve
import dev.epiphy.bus.valve.PermissionValveStore
import dev.latvian.mods.kubejs.BuiltinKubeJSPlugin
import dev.latvian.mods.kubejs.KubeJSPlugin
import dev.latvian.mods.kubejs.command.CommandRegistryEventJS
import dev.latvian.mods.kubejs.script.BindingsEvent
import dev.latvian.mods.rhino.Callable
import dev.latvian.mods.rhino.Context
import dev.latvian.mods.rhino.Scriptable
import net.minecraft.commands.CommandSourceStack
import java.util.function.Function

/**
 * `epiphy-bus` 面向 KubeJS 暴露的现代受控总线网关插件（遵循工程宪章 §6「破坏性改动当断则断」原则）。
 *
 * 设计契约与已知边界：
 * - 不再伪造已退役旧脚本的 `EpiphyPermissionValve` / `PermissionValve` 全局对象，亦不维护旧式 `EpiphyCommandRegistryQueue` 兼容队列；
 * - 仅绑定单一现代控制门面 `EpiphyControlBus`，供 KubeJS 脚本提交/触发 V7 清单、查询治理诊断及挂载受控 `/epiphy <subcommand>` 节点；
 * - 已知边界：在极简 `core-lite` 底座中不包含本插件，脚本端仅能通过 `EpiphyNative` 访问基础能力。
 */
class EpiphyBusKubeJSPlugin : KubeJSPlugin() {
    private val logger = LogUtils.getLogger()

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
        val parsed = runCatching { V7ProgramParser.parseUntrusted(rawManifest) }.getOrElse { err ->
            return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
        }
        val r = bus.validateV7(listOf(parsed))
        return linkedMapOf("valid" to r.valid, "errors" to r.errors, "stepCount" to r.stepCount)
    }

    fun submitV7(rawManifest: Map<*, *>): Map<String, Any> {
        val parsed = runCatching { V7ProgramParser.parseUntrusted(rawManifest) }.getOrElse { err ->
            return linkedMapOf("valid" to false, "errors" to listOf(err.message ?: err.toString()))
        }
        val r = bus.submitV7Batch(listOf(parsed))
        return linkedMapOf("valid" to r.valid, "errors" to r.errors, "stepCount" to r.stepCount)
    }

    fun revokeV7(programId: String): Boolean = bus.revokeV7Program(programId)

    @JvmOverloads
    fun triggerV7(
        programId: String,
        runtimeContext: Map<String, Any?> = emptyMap(),
        capabilityFilter: String? = null
    ): Int = bus.triggerV7Runtime(programId, runtimeContext, capabilityFilter)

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

    fun isAuthorizedPlayer(player: net.minecraft.server.level.ServerPlayer?, scope: String, exactOnly: Boolean = false): Boolean {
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

    private fun invokeJsCallable(fn: Callable, args: Array<Any?>): Any? {
        val cx = Context.enter()
        val scope = (fn as? Scriptable)?.parentScope ?: cx.initStandardObjects()
        return fn.call(cx, scope, scope, args)
    }
}
