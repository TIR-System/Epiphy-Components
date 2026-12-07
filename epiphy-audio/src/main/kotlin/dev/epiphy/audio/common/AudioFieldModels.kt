// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.common

import java.util.Locale

/**
 * `epiphy-audio` 双端共享强类型声场模型与协议常量。
 *
 * 已知边界：
 * - 所有枚举在入口单点归一化（1 主标准名 + 至多 2 个显式官方别名），内部状态机与二进制帧仅传输单字节枚举码；
 * - 本文件零客户端类引用，可安全加载于 Dedicated Server 与纯 JVM 单元测试。
 */
object AudioConstants {
    const val SUBCHANNEL_S2C_FRAME: String = "audio/s2c_frame"
    const val BINARY_MAGIC: Int = 0x45504155 // "EPAU"
    const val BINARY_VERSION: Int = 1

    const val MAX_HANDLES_SERVER: Int = 512
    const val MAX_PLAYER_HANDLES_SERVER: Int = 64
    const val MAX_CLIENT_ENTRIES: Int = 128
    const val DEFAULT_RANGE: Float = 32f
    const val MIN_RANGE: Float = 1f
    const val MAX_RANGE: Float = 512f
}

enum class AudioAction(val code: Byte) {
    START(0),
    UPDATE(1),
    STOP(2),
    STOP_ALL(3),
    RESET(4);

    companion object {
        @JvmStatic
        fun fromCode(code: Byte): AudioAction = entries.firstOrNull { it.code == code } ?: STOP
    }
}

enum class AudioFalloff(val code: Int, val wireName: String) {
    LINEAR(AudioAttenuationMath.FALLOFF_LINEAR, "linear"),
    SMOOTH(AudioAttenuationMath.FALLOFF_SMOOTH, "smooth"),
    CUTOFF(AudioAttenuationMath.FALLOFF_CUTOFF, "cutoff"),
    FLAT(AudioAttenuationMath.FALLOFF_FLAT, "flat"),
    CUSTOM(AudioAttenuationMath.FALLOFF_CUSTOM, "custom");

    companion object {
        @JvmStatic
        fun fromCode(code: Int): AudioFalloff = entries.firstOrNull { it.code == code } ?: LINEAR

        @JvmStatic
        fun parse(raw: String?): AudioFalloff {
            if (raw.isNullOrBlank()) return LINEAR
            val normalized = raw.trim().lowercase(Locale.ROOT)
            if (normalized.startsWith("custom:")) return CUSTOM
            return when (normalized) {
                "linear" -> LINEAR
                "smooth" -> SMOOTH
                "cutoff", "step" -> CUTOFF
                "flat", "2d" -> FLAT
                "custom" -> CUSTOM
                else -> LINEAR
            }
        }

        fun extractCustomCurveSpec(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val trimmed = raw.trim()
            return if (trimmed.lowercase(Locale.ROOT).startsWith("custom:")) {
                trimmed.substring("custom:".length).trim()
            } else {
                ""
            }
        }
    }
}

enum class AudioAnchorKind(val code: Byte) {
    NONE(0),
    POS(1),
    ENTITY(2);

    companion object {
        @JvmStatic
        fun fromCode(code: Byte): AudioAnchorKind = entries.firstOrNull { it.code == code } ?: NONE
    }
}

enum class AudioCategory(val code: Byte, val vanillaName: String) {
    MASTER(0, "MASTER"),
    MUSIC(1, "MUSIC"),
    RECORDS(2, "RECORDS"),
    WEATHER(3, "WEATHER"),
    BLOCKS(4, "BLOCKS"),
    HOSTILE(5, "HOSTILE"),
    NEUTRAL(6, "NEUTRAL"),
    PLAYERS(7, "PLAYERS"),
    AMBIENT(8, "AMBIENT"),
    VOICE(9, "VOICE");

    companion object {
        @JvmStatic
        fun fromCode(code: Byte): AudioCategory = entries.firstOrNull { it.code == code } ?: RECORDS

        @JvmStatic
        fun parse(raw: String?): AudioCategory {
            if (raw.isNullOrBlank()) return RECORDS
            return when (raw.trim().lowercase(Locale.ROOT)) {
                "master" -> MASTER
                "music" -> MUSIC
                "record", "records" -> RECORDS
                "weather" -> WEATHER
                "block", "blocks" -> BLOCKS
                "hostile" -> HOSTILE
                "neutral" -> NEUTRAL
                "player", "players" -> PLAYERS
                "ambient" -> AMBIENT
                "voice" -> VOICE
                else -> RECORDS
            }
        }
    }
}

/**
 * 强类型声场空间锚点（代数数据类型）。
 */
sealed interface AudioAnchor {
    data object Global2D : AudioAnchor
    data class FixedPos(val dimension: String, val x: Double, val y: Double, val z: Double) : AudioAnchor
    data class EntityFollow(val dimension: String, val entityUuid: String, val entityNumericId: Int) : AudioAnchor
}

/**
 * 经由 `epiphy:main` 子通道 `audio/s2c_frame` 下发的紧凑音频指令帧。
 */
data class AudioWireFrame(
    val action: AudioAction,
    val sessionId: Long = 0L,
    val handleId: Int = 0,
    val soundId: String = "",
    val category: AudioCategory = AudioCategory.RECORDS,
    val falloff: AudioFalloff = AudioFalloff.LINEAR,
    val anchorKind: AudioAnchorKind = AudioAnchorKind.POS,
    val dimension: String = "",
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    val followEntityId: Int = -1,
    val volume: Float = 1.0f,
    val pitch: Float = 1.0f,
    val range: Float = AudioConstants.DEFAULT_RANGE,
    val loop: Boolean = false,
    val fadeInMs: Int = 0,
    val fadeOutMs: Int = 600,
    val duckVanillaMusic: Boolean = false,
    val priority: Int = 2,
    val isPlayerTier: Boolean = false,
    val customCurveSpec: String = ""
)
