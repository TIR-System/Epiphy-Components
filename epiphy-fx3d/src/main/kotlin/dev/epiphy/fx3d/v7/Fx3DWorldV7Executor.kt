// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.v7

import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.fx3d.common.Fx3DWorldAction
import dev.epiphy.fx3d.common.Fx3DWorldEnvelope
import dev.epiphy.fx3d.common.Fx3DWorldEnvelopeParser
import dev.epiphy.fx3d.server.Fx3DWorldServerDispatcher
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.ConcurrentHashMap

/**
 * 双端安全的客户端世界 3D 队列桥接槽（由客户端引导期注入方法引用，保证本包在专用服务端零客户端类引用）。
 */
object Fx3DClientBridgeHooks {
    @Volatile
    var enqueueLocalWorldEnvelope: ((Fx3DWorldEnvelope) -> Unit)? = null

    @Volatile
    var clearLocalByNamespace: ((String) -> Unit)? = null

    @Volatile
    var clearAllLocal: (() -> Unit)? = null

    @Volatile
    var collectClientWorldStats: (() -> Map<String, Any?>)? = null
}

/**
 * 原生 V7 `fx3d.world@1` 运行期能力执行器与单向纯数据门面（`EpiphyFX3D`）。
 *
 * 原生化改进：
 * - 在 [registerRuntimeTemplate] 加载阶段即将静态 `V7ResolvedStep` 预编译为不可变的 [PrecompiledWorldTemplate]，
 *   当 `triggerRuntime` 仅携带服务端分发目标（`player / players / level / radius`）而无动态字段覆写时直接零分配复用预编译信封。
 *
 * 已知边界：
 * - 所有输入严格限定为不可变纯数据与原版 `ServerPlayer / ServerLevel` 引用，拒绝任何外部脚本闭包；
 * - 在专用服务端触发运行期步骤时需提供有效服务端玩家或维度上下文，否则无法确定收包目标而跳过。
 */
object Fx3DWorldV7Executor : V7CapabilityExecutor {
    private data class TemplateKey(val programId: String, val stepIndex: Int)

    private data class PrecompiledWorldTemplate(
        val baseMap: Map<String, Any?>,
        val defaultAction: Fx3DWorldAction,
        val staticEnvelope: Fx3DWorldEnvelope
    )

    private val namespacesByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val precompiledTemplates = ConcurrentHashMap<TemplateKey, PrecompiledWorldTemplate>()

    override fun registerRuntimeTemplate(step: V7ResolvedStep) {
        namespacesByProgram.computeIfAbsent(step.programId) { ConcurrentHashMap.newKeySet() }
            .add(step.common.namespace)
        val defaultAction = resolveDefaultAction(step)
        val baseMap = buildBaseMap(step)
        val compiled = Fx3DWorldEnvelopeParser.parsePureEnvelope(baseMap, defaultAction)
        precompiledTemplates[TemplateKey(step.programId, step.stepIndex)] =
            PrecompiledWorldTemplate(baseMap, defaultAction, compiled)
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val tpl = precompiledTemplates[TemplateKey(step.programId, step.stepIndex)]
        val closeModeOverride = runtimeContext["closeMode"]?.toString()
        val hasFieldOverrides = runtimeContext.keys.any { it !in DISPATCH_ROUTING_KEYS && runtimeContext[it] != null }

        val env: Fx3DWorldEnvelope = if (tpl != null && !hasFieldOverrides && closeModeOverride == null) {
            tpl.staticEnvelope
        } else {
            val forcedAction = if (step.op == "stop" && closeModeOverride != null) {
                if (closeModeOverride.equals("immediate", ignoreCase = true) || closeModeOverride.equals("clear", ignoreCase = true)) {
                    Fx3DWorldAction.CLEAR
                } else {
                    Fx3DWorldAction.DEACTIVATE
                }
            } else {
                tpl?.defaultAction ?: resolveDefaultAction(step)
            }
            val merged = LinkedHashMap<String, Any?>(tpl?.baseMap ?: buildBaseMap(step))
            for ((rk, rv) in runtimeContext) {
                if (rk !in DISPATCH_ROUTING_KEYS && rv != null) {
                    merged[rk] = rv
                }
            }
            Fx3DWorldEnvelopeParser.parsePureEnvelope(merged, forcedAction)
        }

        namespacesByProgram.computeIfAbsent(step.programId) { ConcurrentHashMap.newKeySet() }.add(env.namespace)

        val singlePlayer = runtimeContext["player"] as? ServerPlayer
        if (singlePlayer != null) {
            Fx3DWorldServerDispatcher.sendToPlayer(singlePlayer, env)
            return
        }

        val multiPlayers = (runtimeContext["players"] as? Iterable<*>)?.filterIsInstance<ServerPlayer>()
        if (!multiPlayers.isNullOrEmpty()) {
            Fx3DWorldServerDispatcher.sendToPlayers(multiPlayers, env)
            return
        }

        val level = runtimeContext["level"] as? ServerLevel
        if (level != null) {
            val radius = (runtimeContext["radius"] as? Number)?.toDouble()
                ?: (step.params["radius"] as? V7TypedValue.WorldLength)?.blocks
                ?: 64.0
            val x = (runtimeContext["x"] as? Number)?.toDouble() ?: (if (env.hasWorldPos) env.worldX else null)
            val y = (runtimeContext["y"] as? Number)?.toDouble() ?: (if (env.hasWorldPos) env.worldY else null)
            val z = (runtimeContext["z"] as? Number)?.toDouble() ?: (if (env.hasWorldPos) env.worldZ else null)
            if (radius > 0.0 && x != null && y != null && z != null) {
                Fx3DWorldServerDispatcher.sendNear(level, x, y, z, radius, env)
            } else {
                Fx3DWorldServerDispatcher.sendInDimension(level, env)
            }
            return
        }

        if (EpiphyBridgeRegistry.isClientDist()) {
            Fx3DClientBridgeHooks.enqueueLocalWorldEnvelope?.invoke(env)
        }
    }

    override fun onProgramRevoked(programId: String) {
        precompiledTemplates.keys.removeIf { it.programId == programId }
        val namespaces = namespacesByProgram.remove(programId) ?: return
        for (ns in namespaces) {
            Fx3DWorldServerDispatcher.clearByOwnerNamespace(ns)
            Fx3DClientBridgeHooks.clearLocalByNamespace?.invoke(ns)
        }
    }

    private fun resolveDefaultAction(step: V7ResolvedStep): Fx3DWorldAction = when (step.op) {
        "emit", "push" -> Fx3DWorldAction.PUSH
        "patch" -> Fx3DWorldAction.PATCH
        "stop" -> {
            val closeMode = step.params["closeMode"]?.toString()
            if (closeMode.equals("immediate", ignoreCase = true) || closeMode.equals("clear", ignoreCase = true)) {
                Fx3DWorldAction.CLEAR
            } else {
                Fx3DWorldAction.DEACTIVATE
            }
        }
        else -> Fx3DWorldAction.PUSH
    }

    private fun buildBaseMap(step: V7ResolvedStep): Map<String, Any?> {
        val merged = LinkedHashMap<String, Any?>()
        merged["namespace"] = step.common.namespace
        merged["group"] = step.common.group
        merged["tier"] = step.runtimeMeta["tier"] ?: "system"
        merged["lifeMode"] = step.runtimeMeta["lifeMode"] ?: "timed"
        step.runtimeMeta["priority"]?.let { merged["priority"] = it }
        step.runtimeMeta["restart"]?.let { merged["restart"] = it }
        step.runtimeMeta["includeOnce"]?.let { merged["includeOnce"] = it }
        if (!step.target.isNullOrBlank()) {
            merged["slotId"] = step.target
        }
        merged.putAll(step.params)
        return merged
    }

    private val DISPATCH_ROUTING_KEYS = setOf("player", "players", "level", "radius", "closeMode")
}

/**
 * 面向原生调用方或外部单向提交纯数据世界 3D 特效的门面（`EpiphyFX3D`）。
 */
object Fx3DFacade {

    fun sendToPlayer(player: ServerPlayer, rawEnvelope: Map<*, *>): Boolean =
        Fx3DWorldServerDispatcher.pushMapToPlayer(player, dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawEnvelope))

    fun sendNear(level: ServerLevel, x: Double, y: Double, z: Double, radius: Double, rawEnvelope: Map<*, *>): Int =
        Fx3DWorldServerDispatcher.pushMapNear(level, x, y, z, radius, dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawEnvelope))

    @JvmOverloads
    fun patchNear(
        level: ServerLevel,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        slotId: String,
        vars: Map<*, *>,
        activeHoldTicks: Int = 40
    ): Int = Fx3DWorldServerDispatcher.patchMapNear(
        level, x, y, z, radius, namespace, slotId,
        dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(vars),
        activeHoldTicks
    )

    fun pushLocalClient(rawEnvelope: Map<*, *>): Boolean {
        if (!EpiphyBridgeRegistry.isClientDist()) return false
        val env = Fx3DWorldEnvelopeParser.parsePureEnvelope(dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawEnvelope))
        val hook = Fx3DClientBridgeHooks.enqueueLocalWorldEnvelope ?: return false
        hook.invoke(env)
        return true
    }

    fun getStats(): Map<String, Any?> = linkedMapOf(
        "server" to Fx3DWorldServerDispatcher.collectStats(),
        "client" to (Fx3DClientBridgeHooks.collectClientWorldStats?.invoke() ?: emptyMap<String, Any?>())
    )
}
