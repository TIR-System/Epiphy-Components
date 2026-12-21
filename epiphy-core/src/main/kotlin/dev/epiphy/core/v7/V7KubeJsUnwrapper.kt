// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.v7

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.epiphy.core.util.runCatchingNonFatal

/**
 * 跨模块共享的 KubeJS V7 调用片段 JSON 解包与 Studio 脚本分词工具（预编译正则，避免各模块重复实现）。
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

    fun splitTopLevelJsArgs(raw: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var depthParen = 0
        var depthBrace = 0
        var depthBracket = 0
        var inQuote: Char? = null
        var escaped = false
        for (ch in raw) {
            if (escaped) {
                cur.append(ch)
                escaped = false
                continue
            }
            if (inQuote != null) {
                cur.append(ch)
                if (ch == '\\') escaped = true
                else if (ch == inQuote) inQuote = null
                continue
            }
            when (ch) {
                '\'', '"' -> {
                    inQuote = ch
                    cur.append(ch)
                }
                '(' -> { depthParen++; cur.append(ch) }
                ')' -> { if (depthParen > 0) depthParen--; cur.append(ch) }
                '{' -> { depthBrace++; cur.append(ch) }
                '}' -> { if (depthBrace > 0) depthBrace--; cur.append(ch) }
                '[' -> { depthBracket++; cur.append(ch) }
                ']' -> { if (depthBracket > 0) depthBracket--; cur.append(ch) }
                ',' -> if (depthParen == 0 && depthBrace == 0 && depthBracket == 0) {
                    out.add(cur.toString().trim())
                    cur.setLength(0)
                } else {
                    cur.append(ch)
                }
                else -> cur.append(ch)
            }
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    fun extractLeadingQuotedOrWord(input: String): Pair<String, String> {
        val s = input.trimStart()
        if (s.isEmpty()) return "" to ""
        if (s.startsWith("\"")) {
            var i = 1
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    sb.append(s[i + 1])
                    i += 2
                    continue
                }
                if (c == '"') {
                    return sb.toString() to s.substring(i + 1).trimStart()
                }
                sb.append(c)
                i++
            }
            return sb.toString() to ""
        }
        val sp = s.indexOf(' ')
        return if (sp < 0) s to "" else s.substring(0, sp) to s.substring(sp + 1).trimStart()
    }

    fun parseJsLiteralObjectOrNull(raw: String): JsonObject? {
        val t = raw.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) return null
        return runCatchingNonFatal { JsonParser.parseString(t).asJsonObject }.getOrNull()
    }
}
