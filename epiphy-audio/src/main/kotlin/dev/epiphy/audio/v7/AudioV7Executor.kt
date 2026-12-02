// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.v7

import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.audio.common.AudioAnchor
import dev.epiphy.audio.common.AudioCategory
import dev.epiphy.audio.common.AudioConstants
import dev.epiphy.audio.common.AudioFalloff
import dev.epiphy.audio.server.AudioServerScheduler
import java.util.Locale
import kotlin.math.roundToInt

/**
 * V7 `audio.field@1` 原生能力执行器（归属 `epiphy-audio`）。
 *
 * 工作机制：
 * - 静态步骤：支持 `bind_block`（订阅 [dev.epiphy.core.world.NativeBlockTrackerService] 自动播放方块声场）；
 * - 运行期触发步骤：支持 `play`、`patch`、`stop`，并在 `onProgramRevoked` 时按 `ownerProgramId` 原子撤销全部句柄与方块绑定。
 *
 * 已知边界：
 * - `play` 运行期步骤若未在 `params` 或 `runtimeContext` 提供有效坐标/维度，将自动降级为 2D 全局声场播放。
 */
object AudioV7Executor : V7CapabilityExecutor {
    private val TICK_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)

    override fun applyStatic(step: V7ResolvedStep) {
        if (step.op.trim().lowercase(Locale.ROOT) == "bind_block") {
            val blockId = step.target ?: step.params["blockId"]?.toString()?.trim().orEmpty()
            val soundId = step.params["sound"]?.toString()?.trim()
                ?: step.params["soundId"]?.toString()?.trim().orEmpty()
            if (blockId.isNotEmpty() && soundId.isNotEmpty()) {
                AudioServerScheduler.bindBlock(blockId, soundId, step.programId, step.params)
            }
        }
    }

    override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
        val merged = LinkedHashMap<String, Any?>(step.params)
        for ((k, v) in runtimeContext) {
            merged.putIfAbsent(k, v)
        }
        when (step.op.trim().lowercase(Locale.ROOT)) {
            "play", "push" -> {
                val soundId = merged["sound"]?.toString()?.trim()
                    ?: merged["soundId"]?.toString()?.trim().orEmpty()
                if (soundId.isEmpty()) return
                val dim = merged["dimension"]?.toString()?.trim() ?: merged["dim"]?.toString()?.trim().orEmpty()
                val x = (merged["x"] as? Number)?.toDouble()
                val y = (merged["y"] as? Number)?.toDouble()
                val z = (merged["z"] as? Number)?.toDouble()
                val anchor = if (x != null && y != null && z != null) {
                    AudioAnchor.FixedPos(dim, x, y, z)
                } else {
                    AudioAnchor.Global2D
                }
                val range = PureDataGuard.readWorldBlocks(merged["range"] ?: merged["radius"], AudioConstants.DEFAULT_RANGE)
                val fadeInMs = PureDataGuard.readDurationMillis(merged["fadeIn"], TICK_CTX, 0.0).roundToInt()
                val fadeOutMs = PureDataGuard.readDurationMillis(merged["fadeOut"], TICK_CTX, 600.0).roundToInt()
                AudioServerScheduler.play(
                    AudioServerScheduler.AudioPlayRequest(
                        soundId = soundId,
                        key = merged["key"]?.toString()?.trim().orEmpty(),
                        tag = merged["tag"]?.toString()?.trim().orEmpty(),
                        group = merged["group"]?.toString()?.trim().orEmpty(),
                        ownerProgramId = step.programId,
                        category = AudioCategory.parse(merged["category"]?.toString()),
                        falloff = AudioFalloff.parse(merged["falloff"]?.toString()),
                        anchor = anchor,
                        audience = if (anchor is AudioAnchor.Global2D) AudioServerScheduler.AudienceMode.ALL else AudioServerScheduler.AudienceMode.NEAR,
                        volume = ((merged["volume"] as? Number)?.toFloat() ?: 1.0f),
                        pitch = ((merged["pitch"] as? Number)?.toFloat() ?: 1.0f),
                        range = range,
                        loop = (merged["loop"] as? Boolean) ?: false,
                        fadeInMs = fadeInMs,
                        fadeOutMs = fadeOutMs,
                        duckVanillaMusic = (merged["duckMusic"] as? Boolean) ?: (merged["duckVanillaMusic"] as? Boolean) ?: false,
                        priority = ((merged["priority"] as? Number)?.toInt() ?: 2).coerceIn(0, 10)
                    )
                )
            }
            "stop", "deactivate", "clear" -> {
                val fadeOutMs = PureDataGuard.readDurationMillis(merged["fadeOut"], TICK_CTX, 600.0).roundToInt()
                val key = merged["key"]?.toString()?.trim().orEmpty()
                val group = merged["group"]?.toString()?.trim().orEmpty()
                val tag = merged["tag"]?.toString()?.trim().orEmpty()
                when {
                    key.isNotEmpty() -> AudioServerScheduler.stopByKey(key, fadeOutMs)
                    group.isNotEmpty() -> AudioServerScheduler.stopByGroup(group, fadeOutMs)
                    tag.isNotEmpty() -> AudioServerScheduler.stopByTag(tag, fadeOutMs)
                    else -> AudioServerScheduler.stopByOwnerProgram(step.programId, fadeOutMs)
                }
            }
            "patch", "update" -> {
                val handleId = (merged["handleId"] as? Number)?.toInt() ?: return
                AudioServerScheduler.update(
                    handleId = handleId,
                    volume = (merged["volume"] as? Number)?.toFloat(),
                    pitch = (merged["pitch"] as? Number)?.toFloat(),
                    range = (merged["range"] as? Number)?.toFloat(),
                    x = (merged["x"] as? Number)?.toDouble(),
                    y = (merged["y"] as? Number)?.toDouble(),
                    z = (merged["z"] as? Number)?.toDouble()
                )
            }
        }
    }

    override fun onProgramRevoked(programId: String) {
        AudioServerScheduler.stopByOwnerProgram(programId, fadeOutMs = 200)
    }
}
