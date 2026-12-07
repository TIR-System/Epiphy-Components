// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.common

import dev.epiphy.api.spec.EpiphyProtocolSpec
import dev.epiphy.api.v7.PureDataGuard
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.audio.server.AudioServerScheduler
import java.util.UUID
import kotlin.math.roundToInt

/**
 * `epiphy-audio` 唯一纯数据边界入口解析器（遵循宪章 §6.3 单点归一化与内部零弱类型字典原则）。
 *
 * 工作机制：
 * - 所有来自 KubeJS 脚本或 V7 声明清单的外部 `Map<*, *>` 必须经本类先执行 [PureDataGuard.assertPureDataTree] 纯数据校验，
 *   再一次性解析为强类型 [AudioServerScheduler.AudioPlayRequest]、[AudioServerScheduler.BlockAudioBinding] 或 [AudioUpdatePatch]；
 * - [AudioServerScheduler] 内部管线严禁接收任何弱类型 `Map` 业务参数。
 *
 * 已知边界：
 * - 嵌套深度或活体对象违反纯数据契约时直接抛出 `IllegalArgumentException`；
 * - 未带单位后缀的时长字段默认按 `TICK`（`1 tick = 50 ms`）解算。
 */
object AudioSpecParser {
    private val TICK_CTX = V7UnitContext(durationUnit = V7UnitContext.DurationUnit.TICK)

    internal fun text(raw: Any?): String? = (raw as? V7TypedValue.Text)?.value ?: raw?.toString()

    internal fun scalar(raw: Any?): Number? = (raw as? V7TypedValue.Scalar)?.value ?: (raw as? Number)

    private fun flag(raw: Any?): Boolean? = (raw as? V7TypedValue.Flag)?.value ?: (raw as? Boolean)

    private fun priority(raw: Any?): Int =
        EpiphyProtocolSpec.resolvePriorityLevel(scalar(raw) ?: (raw as? V7TypedValue.Text)?.value ?: raw, 2)
            .coerceIn(0, 10)

    data class AudioUpdatePatch(
        val volume: Float? = null,
        val pitch: Float? = null,
        val range: Float? = null,
        val x: Double? = null,
        val y: Double? = null,
        val z: Double? = null
    )

    fun parsePlayRequest(
        soundId: String,
        anchor: AudioAnchor,
        audience: AudioServerScheduler.AudienceMode,
        ownerProgramId: String = "",
        targetPlayers: Set<UUID> = emptySet(),
        rawOpts: Map<*, *>? = null,
        isPlayerTier: Boolean = false
    ): AudioServerScheduler.AudioPlayRequest {
        if (rawOpts != null) {
            PureDataGuard.assertPureDataTree(rawOpts, "audio.play")
        }
        val m = rawOpts ?: emptyMap<Any?, Any?>()
        val rawFalloff = text(m["falloff"])
        val falloff = AudioFalloff.parse(rawFalloff)
        val customSpec = text(m["curvePoints"])?.trim().orEmpty()
            .ifEmpty { AudioFalloff.extractCustomCurveSpec(rawFalloff) }
        val range = PureDataGuard.readWorldBlocks(m["range"] ?: m["radius"], AudioConstants.DEFAULT_RANGE)
            .coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
        val fadeInMs = PureDataGuard.readDurationMillis(m["fadeIn"], TICK_CTX, 0.0).roundToInt().coerceIn(0, 60_000)
        val fadeOutMs = PureDataGuard.readDurationMillis(m["fadeOut"], TICK_CTX, 600.0).roundToInt().coerceIn(0, 60_000)
        val durationMs = PureDataGuard.readDurationMillis(m["duration"], TICK_CTX, 0.0)
        return AudioServerScheduler.AudioPlayRequest(
            soundId = soundId.trim(),
            key = text(m["key"])?.trim().orEmpty(),
            tag = text(m["tag"])?.trim().orEmpty(),
            group = text(m["group"])?.trim().orEmpty(),
            ownerProgramId = ownerProgramId,
            category = AudioCategory.parse(text(m["category"])),
            falloff = falloff,
            anchor = anchor,
            audience = audience,
            targetPlayerUuids = targetPlayers,
            volume = (scalar(m["volume"])?.toFloat() ?: 1.0f).coerceIn(0f, 2f),
            pitch = (scalar(m["pitch"])?.toFloat() ?: 1.0f).coerceIn(0.5f, 2f),
            range = range,
            loop = flag(m["loop"]) ?: false,
            durationTicks = (durationMs / 50.0).roundToInt().toLong().coerceAtLeast(0L),
            fadeInMs = fadeInMs,
            fadeOutMs = fadeOutMs,
            duckVanillaMusic = flag(m["duckMusic"]) ?: flag(m["duckVanillaMusic"]) ?: false,
            priority = priority(m["priority"]),
            isPlayerTier = isPlayerTier,
            customCurveSpec = if (falloff == AudioFalloff.CUSTOM) customSpec else ""
        )
    }

    fun parseBlockBinding(
        normBlockId: String,
        soundId: String,
        ownerProgramId: String,
        rawParams: Map<*, *>?
    ): AudioServerScheduler.BlockAudioBinding {
        if (rawParams != null) {
            PureDataGuard.assertPureDataTree(rawParams, "audio.bindBlock")
        }
        val params = rawParams ?: emptyMap<Any?, Any?>()
        val rawFalloff = text(params["falloff"])
        val falloff = AudioFalloff.parse(rawFalloff)
        val customSpec = text(params["curvePoints"])?.trim().orEmpty()
            .ifEmpty { AudioFalloff.extractCustomCurveSpec(rawFalloff) }
        val range = PureDataGuard.readWorldBlocks(params["range"] ?: params["radius"], AudioConstants.DEFAULT_RANGE)
            .coerceIn(AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE)
        val volume = (scalar(params["volume"])?.toFloat() ?: 1.0f).coerceIn(0f, 2f)
        val pitch = (scalar(params["pitch"])?.toFloat() ?: 1.0f).coerceIn(0.5f, 2f)
        val fadeInMs = PureDataGuard.readDurationMillis(params["fadeIn"], TICK_CTX, 400.0).roundToInt().coerceIn(0, 60_000)
        val fadeOutMs = PureDataGuard.readDurationMillis(params["fadeOut"], TICK_CTX, 600.0).roundToInt().coerceIn(0, 60_000)
        return AudioServerScheduler.BlockAudioBinding(
            blockId = normBlockId,
            ownerProgramId = ownerProgramId,
            soundId = soundId.trim(),
            group = text(params["group"])?.trim().orEmpty().ifEmpty { "block:$normBlockId" },
            category = AudioCategory.parse(text(params["category"])),
            falloff = falloff,
            volume = volume,
            pitch = pitch,
            range = range,
            loop = flag(params["loop"]) ?: true,
            fadeInMs = fadeInMs,
            fadeOutMs = fadeOutMs,
            duckVanillaMusic = flag(params["duckMusic"]) ?: flag(params["duckVanillaMusic"]) ?: false,
            priority = priority(params["priority"]),
            mergeClusters = flag(params["mergeClusters"]) ?: true,
            customCurveSpec = if (falloff == AudioFalloff.CUSTOM) customSpec else ""
        )
    }

    fun parseUpdatePatch(rawPatch: Map<*, *>): AudioUpdatePatch {
        PureDataGuard.assertPureDataTree(rawPatch, "audio.update")
        return AudioUpdatePatch(
            volume = (rawPatch["volume"] as? Number)?.toFloat(),
            pitch = (rawPatch["pitch"] as? Number)?.toFloat(),
            range = (rawPatch["range"] as? Number)?.toFloat(),
            x = (rawPatch["x"] as? Number)?.toDouble(),
            y = (rawPatch["y"] as? Number)?.toDouble(),
            z = (rawPatch["z"] as? Number)?.toDouble()
        )
    }
}
