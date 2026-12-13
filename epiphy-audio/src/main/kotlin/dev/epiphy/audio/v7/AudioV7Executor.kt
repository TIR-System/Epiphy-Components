// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.v7

import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioSpecParser
import dev.epiphy.audio.common.AudioSpecParser.scalar
import dev.epiphy.audio.common.AudioSpecParser.text
import dev.epiphy.audio.server.AudioServerScheduler
import dev.epiphy.core.world.LevelLookup
import java.util.Locale
import kotlin.math.roundToInt

/**
 * V7 `audio.field@1` 原生能力执行器（归属 `epiphy-audio`）。
 *
 * 工作机制：
 * - 静态步骤：支持 `bind` 与 `unbind`（对齐 `V7OperationMatrix`，经 [AudioSpecParser] 一次性转为强类型 `BlockAudioBinding` 后提交给 [AudioServerScheduler]）；
 * - 运行期触发步骤：支持 `play`、`stop`（运行期参数覆盖静态默认参数；无过滤键 `stop` 仅停止运行期播放句柄，不解除静态方块绑定），并在 `onProgramRevoked` 时按 `ownerProgramId` 原子撤销全部句柄与方块绑定。
 *
 * 已知边界：
 * - `play` 运行期步骤若未在 `params` 或 `runtimeContext` 提供有效坐标/维度，将自动降级为 2D 全局声场播放。
 */
object AudioV7Executor : V7CapabilityExecutor {
    private val TICK_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)

    private fun mergeStepMetadata(step: V7ResolvedStep, base: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val merged = LinkedHashMap<String, Any?>(base)
        val commonGroup = step.common.group?.trim().orEmpty()
        if (commonGroup.isNotEmpty() && merged["group"] == null) {
            merged["group"] = commonGroup
        }
        val metaTier = step.runtimeMeta["tier"]
        if (metaTier != null && merged["tier"] == null) {
            merged["tier"] = metaTier
        }
        val metaPriority = step.runtimeMeta["priority"]
        if (metaPriority != null && merged["priority"] == null) {
            merged["priority"] = metaPriority
        }
        return merged
    }

    override fun applyStatic(step: V7ResolvedStep) {
        when (step.op.trim().lowercase(Locale.ROOT)) {
            "bind", "bind_block" -> {
                val merged = mergeStepMetadata(step, step.params)
                val blockId = (step.target ?: text(merged["blockId"]))?.trim().orEmpty()
                val soundId = text(merged["sound"] ?: merged["soundId"])?.trim().orEmpty()
                val normBlockId = LevelLookup.parseResourceLocationCached(blockId)?.toString().orEmpty()
                if (normBlockId.isEmpty()) {
                    throw IllegalArgumentException(
                        "Program '${step.programId}': invalid block ResourceLocation '$blockId' for audio.field bind"
                    )
                }
                if (soundId.isEmpty()) {
                    throw IllegalArgumentException(
                        "Program '${step.programId}': audio.field bind for '$normBlockId' requires non-empty 'sound' or 'soundId'"
                    )
                }
                val binding = AudioSpecParser.parseBlockBinding(normBlockId, soundId, step.programId, merged)
                AudioServerScheduler.bindBlock(binding)
            }
            "unbind" -> {
                val blockId = (step.target ?: text(step.params["blockId"]))?.trim().orEmpty()
                if (blockId.isEmpty()) {
                    throw IllegalArgumentException("Program '${step.programId}': audio.field unbind requires a non-empty block id")
                }
                AudioServerScheduler.unbindBlock(blockId)
            }
        }
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val merged = mergeStepMetadata(step, step.params)
        for ((k, v) in runtimeContext) {
            if (v != null) {
                merged[k] = v
            }
        }
        when (step.op.trim().lowercase(Locale.ROOT)) {
            "play", "push" -> {
                val soundId = text(merged["sound"] ?: merged["soundId"])?.trim().orEmpty()
                if (soundId.isEmpty()) return
                val explicitAnchorMode = text(merged["anchorMode"])?.trim()?.lowercase(Locale.ROOT)
                val dim = text(merged["dimension"] ?: merged["dim"])?.trim().orEmpty()
                val x = scalar(merged["x"])?.toDouble()
                val y = scalar(merged["y"])?.toDouble()
                val z = scalar(merged["z"])?.toDouble()
                val anchor = if (x != null && y != null && z != null) {
                    AudioAnchor.FixedPos(dim, x, y, z)
                } else if (explicitAnchorMode == "pos") {
                    return
                } else {
                    AudioAnchor.Global2D
                }
                val audience = if (anchor is AudioAnchor.Global2D) {
                    AudioServerScheduler.AudienceMode.ALL
                } else {
                    AudioServerScheduler.AudienceMode.NEAR
                }
                val req = AudioSpecParser.parsePlayRequest(
                    soundId = soundId,
                    anchor = anchor,
                    audience = audience,
                    ownerProgramId = step.programId,
                    rawOpts = merged
                )
                AudioServerScheduler.play(req)
            }
            "stop", "deactivate", "clear" -> {
                val fadeOutMs = PureDataGuard.readDurationMillis(merged["fadeOut"], TICK_CTX, 600.0).roundToInt()
                val key = text(merged["key"])?.trim().orEmpty()
                val group = text(merged["group"])?.trim().orEmpty()
                val tag = text(merged["tag"])?.trim().orEmpty()
                when {
                    key.isNotEmpty() -> AudioServerScheduler.stopByKey(key, fadeOutMs)
                    group.isNotEmpty() -> AudioServerScheduler.stopByGroup(group, fadeOutMs)
                    tag.isNotEmpty() -> AudioServerScheduler.stopByTag(tag, fadeOutMs)
                    else -> AudioServerScheduler.stopHandlesByOwnerProgram(step.programId, fadeOutMs)
                }
            }
        }
    }

    override fun onProgramRevoked(programId: String) {
        AudioServerScheduler.stopByOwnerProgram(programId, fadeOutMs = 200)
    }
}
