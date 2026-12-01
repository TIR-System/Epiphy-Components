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
 * 1. `Surface2DHudV7Executor` 消费 `open / push / patch / close` 四个标准 V7 操作，合并清单公共默认值、运行期元信息与 `runtimeContext` 覆盖项：
 *    - 当 `runtimeContext` 提供服务端目标（`player`、`players` 或 `level` + 空间坐标半径）时，交由 [Surface2DServerDispatcher] 编码二进制帧下发；
 *    - 当未携带服务端实体且当前处于客户端环境时，直接投递至客户端本地渲染队列；
 * 2. `Surface2DBlockV7Executor` 消费 `bind / unbind` 静态操作，托管世界内匹配方块的渐进扫描与周期广播；
 * 3. 在程序卸载或 `revokeOwner` 时，同步清理关联的方块绑定、服务端持久化世界平面与客户端活跃实例。
 *
 * 已知边界：
 * - 所有输入严格限定为不可变纯数据与原版 `ServerPlayer` / `ServerLevel` 目标引用，拒绝任何外部脚本可执行回调；
 * - 在专用服务端触发 `surface2d.hud` 时必须提供有效的服务端玩家或维度上下文，否则无法确定网络收包目标而返回跳过。
 */
object Surface2DHudV7Executor : V7CapabilityExecutor {
    private val namespacesByProgram = ConcurrentHashMap<String, MutableSet<String>>()

    override fun registerRuntimeTemplate(step: V7ResolvedStep) {
        namespacesByProgram.computeIfAbsent(step.programId) { ConcurrentHashMap.newKeySet() }
            .add(step.common.namespace)
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val forcedAction = when (step.op) {
            "open", "push" -> SurfaceAction.PUSH
            "patch" -> SurfaceAction.PATCH
            "close" -> {
                val closeMode = (runtimeContext["closeMode"] ?: step.params["closeMode"])?.toString()
                if (closeMode.equals("immediate", ignoreCase = true) || closeMode.equals("clear", ignoreCase = true)) {
                    SurfaceAction.CLEAR
                } else {
                    SurfaceAction.DEACTIVATE
                }
            }
            else -> SurfaceAction.PUSH
        }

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

        // 合并 runtimeContext 中的纯数据覆盖字段（排除服务端实体引用键）
        for ((rk, rv) in runtimeContext) {
            if (rk !in SERVER_TARGET_KEYS && rv != null) {
                merged[rk] = rv
            }
        }

        val env = Surface2DEnvelopeParser.parsePureEnvelope(merged, forcedAction)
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
        val namespaces = namespacesByProgram.remove(programId) ?: return
        for (ns in namespaces) {
            Surface2DServerDispatcher.clearByOwnerNamespace(ns)
            Surface2DClientBridgeHooks.clearLocalByNamespace?.invoke(ns)
        }
    }

    private val SERVER_TARGET_KEYS = setOf("player", "players", "level", "x", "y", "z", "radius", "closeMode")
}

object Surface2DBlockV7Executor : V7CapabilityExecutor {
    override fun applyStatic(step: V7ResolvedStep) {
        val targetBlockId = step.target?.trim().orEmpty()
        if (targetBlockId.isEmpty()) return
        when (step.op) {
            "bind" -> Surface2DBlockTracker.bindBlock(
                programId = step.programId,
                owner = step.owner,
                rawBlockId = targetBlockId,
                namespace = step.common.namespace,
                defaultGroup = step.common.group,
                params = step.params
            )
            "unbind" -> Surface2DBlockTracker.unbindBlock(targetBlockId)
        }
    }

    override fun onProgramRevoked(programId: String) {
        Surface2DBlockTracker.revokeProgram(programId)
    }
}

/**
 * 面向原生外部调用或脚本单向提交纯数据的精简门面（`EpiphySurface2D`）。
 *
 * 严格遵循单向数据原则：仅接受纯数据 `Map` 与服务端目标实体，绝不接受或回调任何脚本可执行闭包，亦不伪装旧版退役脚本接口。
 */
object Surface2DFacade {
    fun pushToPlayer(player: ServerPlayer?, rawEnvelope: Map<*, *>): Boolean {
        if (player == null) return false
        return Surface2DServerDispatcher.pushMapToPlayer(player, rawEnvelope)
    }

    fun pushNear(level: ServerLevel?, x: Double, y: Double, z: Double, radius: Double, rawEnvelope: Map<*, *>): Int {
        if (level == null) return 0
        return Surface2DServerDispatcher.pushMapNear(level, x, y, z, radius, rawEnvelope)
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
        return Surface2DServerDispatcher.patchMapNear(level, x, y, z, radius, namespace, slotId, vars, activeHoldTicks)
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
