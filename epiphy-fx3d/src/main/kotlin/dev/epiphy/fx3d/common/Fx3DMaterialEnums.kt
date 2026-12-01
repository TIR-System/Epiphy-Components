// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.fx3d.common

import dev.epiphy.core.EpiphyRuntime
import java.util.Locale

/**
 * `epiphy-fx3d` 双端共享的材质混合模式与空间点实例化几何形态强类型枚举（零客户端渲染类依赖，供服务端编解码与客户端材质池共用）。
 *
 * 已知边界：
 * - [Fx3DBlendMode.parseOrWarn] 遇到未知混合模式字符串时记录一次性限频告警并回退至 `TRANSLUCENT`，避免静默吞错。
 */
enum class Fx3DBlendMode(val code: Byte, val wireName: String) {
    TRANSLUCENT(0, "translucent"),
    ADDITIVE(1, "additive"),
    PREMULTIPLIED(2, "premultiplied"),
    MULTIPLY(3, "multiply"),
    SCREEN(4, "screen"),
    OPAQUE(5, "opaque");

    companion object {
        @JvmStatic
        fun fromCode(code: Byte): Fx3DBlendMode =
            entries.firstOrNull { it.code == code } ?: ADDITIVE

        @JvmStatic
        @JvmOverloads
        fun parseOrWarn(
            raw: String?,
            contextId: String = "fx3d",
            defaultIfBlank: Fx3DBlendMode = ADDITIVE
        ): Fx3DBlendMode {
            if (raw.isNullOrBlank()) return defaultIfBlank
            return when (val norm = raw.trim().lowercase(Locale.ROOT)) {
                "translucent", "alpha", "normal" -> TRANSLUCENT
                "additive", "add", "lightning" -> ADDITIVE
                "premultiplied", "premul" -> PREMULTIPLIED
                "multiply", "mul" -> MULTIPLY
                "screen" -> SCREEN
                "opaque", "none", "solid" -> OPAQUE
                else -> {
                    try {
                        EpiphyRuntime.ensureInitialized()
                        EpiphyRuntime.logEngine.warnOnce(
                            "EpiphyFx3D",
                            "unknown_blend:$norm",
                            "Unknown fx3d blend mode '$raw' in '$contextId'; falling back to 'translucent'."
                        )
                    } catch (_: Throwable) {
                    }
                    TRANSLUCENT
                }
            }
        }
    }
}

enum class PointInstanceShape(val code: Byte, val wireName: String) {
    QUAD(0, "quad"),
    CROSS2(1, "cross2"),
    CROSS3(2, "cross3"),
    OCTA(3, "octa");

    companion object {
        @JvmStatic
        fun fromCode(code: Byte): PointInstanceShape =
            entries.firstOrNull { it.code == code } ?: CROSS3

        @JvmStatic
        fun fromWire(raw: String?): PointInstanceShape = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "quad" -> QUAD
            "cross2" -> CROSS2
            "octa" -> OCTA
            else -> CROSS3
        }
    }
}
