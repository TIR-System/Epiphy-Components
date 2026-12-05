// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.v7

import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.server.Surface2DBlockTracker
import dev.epiphy.surface2d.server.Surface2DServerDispatcher
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.ConcurrentHashMap

/**
 * 双端安全的客户端本地队列桥接槽（由客户端引导期注入方法引用，使本包在专用服务端保持零客户端类引用）。
 */
object Surface2DClientBridgeHooks {
    @Volatile
    var enqueueLocalEnvelope: ((Surface2DFrameEnvelope) -> Unit)? = null

    @Volatile
    var clearLocalByNamespace: ((String) -> Unit)? = null

    @Volatile
    var clearAllLocal: (() -> Unit)? = null

    @Volatile
    var collectClientStats: (() -> Map<String, Any>)? = null
}

/**
 * 原生 V7 `surface2d.hud` 运行期能力执行器与 `surface2d.block` 静态绑定执行器。
 *
 * 工作机制：
 * 1. `Surface2DHudV7Executor` 在 [registerRuntimeTemplate] 阶段对不含随机采样的静态步骤预编译 [Surface2DFrameEnvelope] 模板；
 *    当触发运行期步骤且无数据字段覆盖时直接复用预编译信封，消除每次触发重新解析 `Map` 的开销；
 * 2. `Surface2DBlockV7Executor` 消费 `bind / unbind` 静态操作，托管世界内匹配方块的渐进扫描与周期广播；
 * 3. 在程序卸载或 `revokeOwner` 时，同步清理预编译缓存、方块绑定、服务端持久化世界平面与客户端活跃实例。
 *
 * 已知边界：
 * - 所有输入严格限定为不可变纯数据与原版 `ServerPlayer` / `ServerLevel` 目标引用，拒绝任何外部脚本可执行回调；
 * - 在专用服务端触发 `surface2d.hud` 时必须提供有效的服务端玩家或维度上下文，否则无法确定网络收包目标而跳过。
 */
object Surface2DHudV7Executor : V7CapabilityExecutor {
    private data class StepKey(val programId: String, val stepIndex: Int)

    private data class PrecompiledHudStep(
        val baseMap: Map<String, Any?>,
        val defaultForcedAction: SurfaceAction,
        val staticEnvelope: Surface2DFrameEnvelope?
    )

    private val namespacesByProgram = ConcurrentHashMap<String, MutableSet<String>>()
    private val precompiledSteps = ConcurrentHashMap<StepKey, PrecompiledHudStep>()

    override fun registerRuntimeTemplate(step: V7ResolvedStep) {
        namespacesByProgram.computeIfAbsent(step.programId) { ConcurrentHashMap.newKeySet() }
            .add(step.common.namespace)
        val defaultAction = resolveForcedAction(step.op, step.params["closeMode"]?.toString())
        val baseMap = buildBaseStepMap(step)
        val staticEnv = if (!hasDynamicSampling(baseMap)) {
            Surface2DEnvelopeParser.parsePureEnvelope(baseMap, defaultAction)
        } else {
            null
        }
        precompiledSteps[StepKey(step.programId, step.stepIndex)] = PrecompiledHudStep(baseMap, defaultAction, staticEnv)
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val cached = precompiledSteps[StepKey(step.programId, step.stepIndex)]
        val closeModeOverride = runtimeContext["closeMode"]?.toString()
        val forcedAction = if (step.op == "close" && closeModeOverride != null) {
            resolveForcedAction(step.op, closeModeOverride)
        } else {
            cached?.defaultForcedAction ?: resolveForcedAction(step.op, step.params["closeMode"]?.toString())
        }

        var hasDataOverride = false
        for ((rk, rv) in runtimeContext) {
            if (rk !in SERVER_TARGET_KEYS && rv != null) {
                hasDataOverride = true
                break
            }
        }

        val env: Surface2DFrameEnvelope = if (!hasDataOverride && cached?.staticEnvelope != null && forcedAction == cached.defaultForcedAction) {
            cached.staticEnvelope
        } else {
            val merged = LinkedHashMap<String, Any?>(cached?.baseMap ?: buildBaseStepMap(step))
            if (hasDataOverride) {
                for ((rk, rv) in runtimeContext) {
                    if (rk !in SERVER_TARGET_KEYS && rv != null) {
                        merged[rk] = rv
                    }
                }
            }
            Surface2DEnvelopeParser.parsePureEnvelope(merged, forcedAction)
        }

        namespacesByProgram.computeIfAbsent(step.programId) { ConcurrentHashMap.newKeySet() }.add(env.namespace)

        val singlePlayer = runtimeContext["player"] as? ServerPlayer
        if (singlePlayer != null) {
            Surface2DServerDispatcher.sendToPlayer(singlePlayer, env)
            return
        }

        val multiPlayers = (runtimeContext["players"] as? Iterable<*>)?.filterIsInstance<ServerPlayer>()
        if (!multiPlayers.isNullOrEmpty()) {
            Surface2DServerDispatcher.sendToPlayers(multiPlayers, env)
            return
        }

        val level = runtimeContext["level"] as? ServerLevel
        if (level != null) {
            val radius = (runtimeContext["radius"] as? Number)?.toDouble() ?: -1.0
            val x = (runtimeContext["x"] as? Number)?.toDouble()
            val y = (runtimeContext["y"] as? Number)?.toDouble()
            val z = (runtimeContext["z"] as? Number)?.toDouble()
            if (radius > 0.0 && x != null && y != null && z != null) {
                Surface2DServerDispatcher.sendNear(level, x, y, z, radius, env)
            } else {
                Surface2DServerDispatcher.sendInDimension(level, env)
            }
            return
        }

        if (EpiphyBridgeRegistry.isClientDist()) {
            Surface2DClientBridgeHooks.enqueueLocalEnvelope?.invoke(env)
        }
    }

    override fun onProgramRevoked(programId: String) {
        precompiledSteps.keys.removeIf { it.programId == programId }
        val namespaces = namespacesByProgram.remove(programId) ?: return
        for (ns in namespaces) {
            Surface2DServerDispatcher.clearByOwnerNamespace(ns)
            Surface2DClientBridgeHooks.clearLocalByNamespace?.invoke(ns)
        }
    }

    private fun resolveForcedAction(op: String, closeMode: String?): SurfaceAction = when (op) {
        "open", "push" -> SurfaceAction.PUSH
        "patch" -> SurfaceAction.PATCH
        "close" -> {
            if (closeMode.equals("immediate", ignoreCase = true) || closeMode.equals("clear", ignoreCase = true)) {
                SurfaceAction.CLEAR
            } else {
                SurfaceAction.DEACTIVATE
            }
        }
        else -> SurfaceAction.PUSH
    }

    private fun buildBaseStepMap(step: V7ResolvedStep): Map<String, Any?> {
        val merged = LinkedHashMap<String, Any?>()
        merged["namespace"] = step.common.namespace
        merged["group"] = step.common.group
        merged["tier"] = step.runtimeMeta["tier"] ?: "system"
        merged["lifeMode"] = step.runtimeMeta["lifeMode"] ?: "timed"
        step.runtimeMeta["priority"]?.let { merged["priority"] = it }
        step.runtimeMeta["renderPriority"]?.let { merged["renderPriority"] = it }
        step.runtimeMeta["restart"]?.let { merged["restart"] = it }
        if (!step.target.isNullOrBlank()) {
            merged["slotId"] = step.target
        }
        merged.putAll(step.params)
        return merged
    }

    private fun hasDynamicSampling(map: Map<String, Any?>): Boolean {
        if (map["scale"] is List<*> || map["size"] is List<*> || map["angle"] is List<*> || map["tilt"] is List<*> || map["charShakeFreq"] is List<*>) {
            return true
        }
        if (map["fadeStyle"]?.toString().equals("random", ignoreCase = true) || map["fade"]?.toString().equals("random", ignoreCase = true)) {
            return true
        }
        if (map["shakeMode"]?.toString().equals("random", ignoreCase = true) || map["shake"]?.toString().equals("random", ignoreCase = true)) {
            return true
        }
        if (map["color"]?.toString().equals("random", ignoreCase = true) || map["subColor"]?.toString().equals("random", ignoreCase = true)) {
            return true
        }
        return false
    }

    private val SERVER_TARGET_KEYS = setOf("player", "players", "level", "x", "y", "z", "radius", "closeMode")
}

object Surface2DBlockV7Executor : V7CapabilityExecutor {
    override fun applyStatic(step: V7ResolvedStep) {
        val targetBlockId = step.target?.trim().orEmpty()
        if (targetBlockId.isEmpty()) {
            throw IllegalArgumentException("Program '${step.programId}': surface2d.block '${step.op}' requires a non-empty target block id")
        }
        when (step.op) {
            "bind" -> {
                val bound = Surface2DBlockTracker.bindBlock(
                    programId = step.programId,
                    owner = step.owner,
                    rawBlockId = targetBlockId,
                    namespace = step.common.namespace,
                    defaultGroup = step.common.group,
                    params = step.params
                )
                if (!bound) {
                    throw IllegalArgumentException(
                        "Program '${step.programId}': failed to bind surface2d.block target '$targetBlockId' (invalid block ResourceLocation)"
                    )
                }
            }
            "unbind" -> Surface2DBlockTracker.unbindBlock(targetBlockId)
        }
    }

    override fun onProgramRevoked(programId: String) {
        Surface2DBlockTracker.revokeProgram(programId)
    }
}

/**
 * 面向原生外部调用或脚本单向提交纯数据的精简门面（`EpiphySurface2D`）。
 */
object Surface2DFacade {
    fun pushToPlayer(player: ServerPlayer?, rawEnvelope: Map<*, *>): Boolean {
        if (player == null) return false
        return Surface2DServerDispatcher.pushMapToPlayer(player, dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawEnvelope))
    }

    fun pushNear(level: ServerLevel?, x: Double, y: Double, z: Double, radius: Double, rawEnvelope: Map<*, *>): Int {
        if (level == null) return 0
        return Surface2DServerDispatcher.pushMapNear(level, x, y, z, radius, dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(rawEnvelope))
    }

    @JvmOverloads
    fun patchNear(
        level: ServerLevel?,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        slotId: String,
        vars: Map<*, *>,
        activeHoldTicks: Int = 28
    ): Int {
        if (level == null) return 0
        return Surface2DServerDispatcher.patchMapNear(
            level, x, y, z, radius, namespace, slotId,
            dev.epiphy.core.bridge.ScriptDataNormalizer.materializeMap(vars),
            activeHoldTicks
        )
    }

    @JvmOverloads
    fun deactivateNear(
        level: ServerLevel?,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        group: String = "",
        slotIdOrKey: String = "",
        fadeOutTicks: Int = 10,
        maxPriority: Int = 10
    ): Int {
        if (level == null) return 0
        return Surface2DServerDispatcher.deactivateNear(level, x, y, z, radius, namespace, group, slotIdOrKey, fadeOutTicks, maxPriority)
    }

    @JvmOverloads
    fun clearNear(
        level: ServerLevel?,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        namespace: String,
        group: String = "",
        maxPriority: Int = 10
    ): Int {
        if (level == null) return 0
        return Surface2DServerDispatcher.clearNear(level, x, y, z, radius, namespace, group, maxPriority)
    }

    fun pushLocalClient(rawEnvelope: Map<*, *>): Boolean {
        if (!EpiphyBridgeRegistry.isClientDist()) return false
        val sink = Surface2DClientBridgeHooks.enqueueLocalEnvelope ?: return false
        val env = Surface2DEnvelopeParser.parsePureEnvelope(rawEnvelope)
        sink.invoke(env)
        return true
    }
}
