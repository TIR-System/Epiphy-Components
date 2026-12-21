// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.v7

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.epiphy.core.util.runCatchingNonFatal

/**
 * 跨模块共享的 KubeJS V7 调用片段 JSON 解包与解析器（预编译正则，避免各模块 Studio 目标重复实现）。
 */
object V7KubeJsUnwrapper {

    private val KUBEJS_V7_CALL_REGEX = Regex(
        """^Epiphy(?:Native|ControlBus)\.(?:upsertV7Program|submitV7Program|loadV7Program|upsertV7|submitV7)\(\s*(\{[\s\S]*\})\s*\)\s*;?$"""
    )

    fun parseJsonObjectOrNull(rawText: String): JsonObject? {
        val trimmed = rawText.trim()
        val jsonBody = if (trimmed.startsWith("{")) {
            trimmed
        } else {
            KUBEJS_V7_CALL_REGEX.matchEntire(trimmed)?.groupValues?.get(1) ?: return null
        }
        return runCatchingNonFatal { JsonParser.parseString(jsonBody).asJsonObject }.getOrNull()
    }
}
