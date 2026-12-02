// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.scene

import dev.epiphy.surface2d.client.text.NativeTextBatchEngine
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import net.minecraft.client.gui.Font
import java.util.Locale
import kotlin.math.max

/**
 * 原生 2D 富文本标签解析、折行排版与 [NativeTextBatchEngine] 场景预编译器。
 *
 * 工作机制：
 * 1. 解析文本中的原版 `§` 颜色/加粗/斜体修饰符及内联标签（`<b>`、`<big>`、`<scale=...>`、`<shake>`、`<noshake>`、
 *    `<color=#...>`、`<outline=#...>`、`<glow=#...>`）；
 * 2. 计算字素像素宽度、字间距（绝对像素或按字宽等比 `relative` 模式）及自动折行行高，输出居中局部坐标 `(baseX, baseY)`；
 * 3. 将连续相同样式且不带逐字抖动/独立缩放的字素段合并为快路径节点（保留 `subFrags` 供打字机与逐字淡出切分），并编译为原生 [NativeTextBatchEngine.CompiledPerCharScene]。
 *
 * 已知边界：
 * - 当在无头单元测试环境下传入 `font = null` 时，自动按 ASCII 6px / 非 ASCII 9px 估算字宽以支持纯内存排版验证；
 * - 未闭合的内联标签作用域持续至当前行或文本末尾自动复位。
 */
object RichTextLayoutCompiler {

    data class CompiledRichTextBlock(
        val mainScene: Any?,
        val subScene: Any?,
        val mainVisCount: Int,
        val subVisCount: Int,
        val blockWidthPx: Float,
        val blockHeightPx: Float,
        val subOffsetY: Float
    )

    private data class SpanStyle(
        val colorRgb: Int,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val scale: Float = 1.0f,
        val shakeFlag: Int = 0, // 0=inherit, 1=force_shake, -1=no_shake
        val outlineMode: String = "inherit",
        val outlineColor: Int = -1
    )

    private data class StyledGrapheme(
        val rawChar: String,
        val displayStr: String,
        val isBlank: Boolean,
        val isNewline: Boolean,
        val widthPx: Float,
        val style: SpanStyle
    )

    private val MC_COLOR_CODES: Map<Char, Int> = mapOf(
        '0' to 0x000000, '1' to 0x0000AA, '2' to 0x00AA00, '3' to 0x00AAAA,
        '4' to 0xAA0000, '5' to 0xAA00AA, '6' to 0xFFAA00, '7' to 0xAAAAAA,
        '8' to 0x555555, '9' to 0x5555FF, 'a' to 0x55FF55, 'b' to 0x55FFFF,
        'c' to 0xFF5555, 'd' to 0xFF55FF, 'e' to 0xFFFF55, 'f' to 0xFFFFFF
    )

    fun compileEnvelopeText(
        env: Surface2DFrameEnvelope,
        font: Font?,
        screenWidthPx: Int
    ): CompiledRichTextBlock {
        val defaultWrapPx = if (env.maxWidth > 0) {
            env.maxWidth.toFloat()
        } else if (env.wrap) {
            max(96f, screenWidthPx * 0.84f / env.scale.coerceAtLeast(0.25f))
        } else {
            Float.MAX_VALUE
        }

        val isPerCharShake = env.shakeMode == "per_char"
        val mainRes = buildSingleFieldScene(
            rawText = env.title,
            baseColorRgb = env.colorRgb,
            env = env,
            font = font,
            wrapWidthPx = defaultWrapPx,
            allowMerge = !isPerCharShake && env.fadeStyle != "shatter",
            yOffsetPx = 0f
        )

        val subTopY = if (mainRes.visCount > 0) mainRes.heightPx + 3f else 0f
        val subRes = if (env.sub.isNotBlank()) {
            buildSingleFieldScene(
                rawText = env.sub,
                baseColorRgb = env.subColorRgb,
                env = env,
                font = font,
                wrapWidthPx = defaultWrapPx * 1.15f,
                allowMerge = !isPerCharShake && env.fadeStyle != "shatter",
                yOffsetPx = 0f
            )
        } else {
            FieldSceneResult(null, 0, 0f, 0f)
        }

        val totalW = max(mainRes.widthPx, subRes.widthPx * 0.82f).coerceAtLeast(8f)
        val totalH = (if (subRes.visCount > 0) subTopY + subRes.heightPx * 0.82f else mainRes.heightPx).coerceAtLeast(10f)

        return CompiledRichTextBlock(
            mainScene = mainRes.scene,
            subScene = subRes.scene,
            mainVisCount = mainRes.visCount,
            subVisCount = subRes.visCount,
            blockWidthPx = totalW,
            blockHeightPx = totalH,
            subOffsetY = subTopY - totalH * 0.5f
        )
    }

    private data class FieldSceneResult(
        val scene: Any?,
        val visCount: Int,
        val widthPx: Float,
        val heightPx: Float
    )

    private fun buildSingleFieldScene(
        rawText: String,
        baseColorRgb: Int,
        env: Surface2DFrameEnvelope,
        font: Font?,
        wrapWidthPx: Float,
        allowMerge: Boolean,
        yOffsetPx: Float
    ): FieldSceneResult {
        if (rawText.isEmpty()) return FieldSceneResult(null, 0, 0f, 0f)
        val graphemes = tokenizeStyledGraphemes(rawText, baseColorRgb, font, env.letterSpacing, env.relativeLetterSpacing)
        if (graphemes.isEmpty()) return FieldSceneResult(null, 0, 0f, 0f)

        // 按换行符与自动折行切分行
        val lines = ArrayList<List<StyledGrapheme>>()
        var curLine = ArrayList<StyledGrapheme>()
        var curW = 0f
        for (g in graphemes) {
            if (g.isNewline) {
                lines.add(curLine)
                curLine = ArrayList()
                curW = 0f
                continue
            }
            if (env.wrap && curLine.isNotEmpty() && curW + g.widthPx > wrapWidthPx) {
                lines.add(curLine)
                curLine = ArrayList()
                curW = 0f
            }
            curLine.add(g)
            curW += g.widthPx
        }
        if (curLine.isNotEmpty()) {
            lines.add(curLine)
        }
        if (lines.isEmpty()) return FieldSceneResult(null, 0, 0f, 0f)

        val lineStepPx = 11f
        val totalBlockH = lines.size * lineStepPx
        val startY = yOffsetPx - totalBlockH * 0.5f + 1.5f
        var maxLineW = 0f
        var visCursor = 0
        val baseSeed = (rawText.hashCode() and 0x7FFFFFFF).toDouble() * 0.137 + 11.0
        val periodVal = env.charShakePeriodMs.toDouble()

        // 第一遍：统计顶层单元数与合并段展开子字素数，一次性分配扁平原始数组（零 Map 装箱）
        var topCount = 0
        var subCount = 0
        for (line in lines) {
            var i = 0
            while (i < line.size) {
                val g = line[i]
                val canMergeThis = allowMerge && !g.isBlank && g.style.shakeFlag == 0 && kotlin.math.abs(g.style.scale - 1.0f) <= 0.01f && env.letterSpacing == 0f
                if (canMergeThis) {
                    var j = i + 1
                    while (j < line.size) {
                        val next = line[j]
                        if (next.isBlank || next.style != g.style) break
                        j++
                    }
                    if (j - i >= 2) {
                        topCount++
                        subCount += (j - i)
                        i = j
                        continue
                    }
                }
                topCount++
                i++
            }
        }
        if (topCount == 0) return FieldSceneResult(null, 0, 0f, 0f)

        val totalNodes = topCount + subCount
        val rawTexts = arrayOfNulls<String>(totalNodes)
        val isMergedArr = BooleanArray(totalNodes)
        val isBlankArr = BooleanArray(totalNodes)
        val subStartArr = IntArray(totalNodes)
        val subEndArr = IntArray(totalNodes)
        val visIndexArr = IntArray(totalNodes)
        val visStartArr = IntArray(totalNodes)
        val visEndArr = IntArray(totalNodes)
        val baseXArr = FloatArray(totalNodes)
        val baseYArr = FloatArray(totalNodes)
        val widthArr = FloatArray(totalNodes)
        val charScaleArr = FloatArray(totalNodes)
        val colorRgbArr = IntArray(totalNodes)
        val shakeFlagArr = ByteArray(totalNodes)
        val outlineCodeArr = ByteArray(totalNodes)
        val outlineColorArr = IntArray(totalNodes)
        val cSeedArr = DoubleArray(totalNodes)
        val periodMsArr = DoubleArray(totalNodes)
        val phaseOffArr = DoubleArray(totalNodes)

        var topCursor = 0
        var subCursor = topCount
        val mergedRawSb = StringBuilder(64)

        for ((lineIdx, line) in lines.withIndex()) {
            var lineW = 0f
            for (item in line) lineW += item.widthPx
            if (lineW > maxLineW) maxLineW = lineW
            var curX = -lineW * 0.5f
            val curY = startY + lineIdx * lineStepPx

            var i = 0
            while (i < line.size) {
                val g = line[i]
                val canMergeThis = allowMerge && !g.isBlank && g.style.shakeFlag == 0 && kotlin.math.abs(g.style.scale - 1.0f) <= 0.01f && env.letterSpacing == 0f
                if (canMergeThis) {
                    var j = i + 1
                    while (j < line.size) {
                        val next = line[j]
                        if (next.isBlank || next.style != g.style) break
                        j++
                    }
                    if (j - i >= 2) {
                        val tIdx = topCursor++
                        val sBegin = subCursor
                        mergedRawSb.setLength(0)
                        mergedRawSb.append(buildLegacyStylePrefix(g.style))
                        val segStartX = curX
                        val segVisStart = visCursor
                        var segW = 0f
                        val gOutlineCode = NativeTextBatchEngine.encodeOutlineModeCode(g.style.outlineMode)

                        for (k in i until j) {
                            val item = line[k]
                            mergedRawSb.append(item.rawChar)
                            val sIdx = subCursor++
                            rawTexts[sIdx] = item.displayStr
                            isMergedArr[sIdx] = false
                            isBlankArr[sIdx] = false
                            visIndexArr[sIdx] = visCursor
                            visStartArr[sIdx] = visCursor
                            visEndArr[sIdx] = visCursor + 1
                            baseXArr[sIdx] = curX
                            baseYArr[sIdx] = curY
                            widthArr[sIdx] = item.widthPx
                            charScaleArr[sIdx] = item.style.scale
                            colorRgbArr[sIdx] = item.style.colorRgb
                            shakeFlagArr[sIdx] = item.style.shakeFlag.toByte()
                            outlineCodeArr[sIdx] = gOutlineCode
                            outlineColorArr[sIdx] = item.style.outlineColor
                            cSeedArr[sIdx] = baseSeed + visCursor * 29.17
                            periodMsArr[sIdx] = periodVal
                            phaseOffArr[sIdx] = 0.0

                            curX += item.widthPx
                            segW += item.widthPx
                            visCursor++
                        }

                        rawTexts[tIdx] = mergedRawSb.toString()
                        isMergedArr[tIdx] = true
                        isBlankArr[tIdx] = false
                        subStartArr[tIdx] = sBegin
                        subEndArr[tIdx] = subCursor
                        visIndexArr[tIdx] = segVisStart
                        visStartArr[tIdx] = segVisStart
                        visEndArr[tIdx] = visCursor
                        baseXArr[tIdx] = segStartX
                        baseYArr[tIdx] = curY
                        widthArr[tIdx] = segW
                        charScaleArr[tIdx] = 1.0f
                        colorRgbArr[tIdx] = g.style.colorRgb
                        shakeFlagArr[tIdx] = 0
                        outlineCodeArr[tIdx] = gOutlineCode
                        outlineColorArr[tIdx] = g.style.outlineColor
                        cSeedArr[tIdx] = baseSeed + segVisStart * 29.17
                        periodMsArr[tIdx] = periodVal
                        phaseOffArr[tIdx] = 0.0

                        i = j
                        continue
                    }
                }

                val tIdx = topCursor++
                rawTexts[tIdx] = g.displayStr
                isMergedArr[tIdx] = false
                isBlankArr[tIdx] = g.isBlank
                visIndexArr[tIdx] = visCursor
                visStartArr[tIdx] = visCursor
                visEndArr[tIdx] = visCursor + 1
                baseXArr[tIdx] = curX
                baseYArr[tIdx] = curY
                widthArr[tIdx] = g.widthPx
                charScaleArr[tIdx] = g.style.scale
                colorRgbArr[tIdx] = g.style.colorRgb
                shakeFlagArr[tIdx] = g.style.shakeFlag.toByte()
                outlineCodeArr[tIdx] = NativeTextBatchEngine.encodeOutlineModeCode(g.style.outlineMode)
                outlineColorArr[tIdx] = g.style.outlineColor
                cSeedArr[tIdx] = baseSeed + visCursor * 29.17
                periodMsArr[tIdx] = periodVal
                phaseOffArr[tIdx] = 0.0

                curX += g.widthPx
                visCursor++
                i++
            }
        }

        val styleCode = when (env.charShakeStyle) {
            "horizontal_step" -> 1
            "smooth" -> 2
            else -> 0
        }
        val compiled = NativeTextBatchEngine.INSTANCE.compileSceneDirect(
            topCount,
            totalNodes,
            rawTexts,
            isMergedArr,
            isBlankArr,
            subStartArr,
            subEndArr,
            visIndexArr,
            visStartArr,
            visEndArr,
            baseXArr,
            baseYArr,
            widthArr,
            charScaleArr,
            colorRgbArr,
            shakeFlagArr,
            outlineCodeArr,
            outlineColorArr,
            cSeedArr,
            periodMsArr,
            phaseOffArr,
            true,
            periodVal,
            styleCode,
            env.charShakeShiftX.toDouble(),
            env.charShakeShiftY.toDouble(),
            env.charShakeSwayX.toDouble(),
            env.charShakeSwayY.toDouble(),
            env.charShakeRotDeg.toDouble(),
            env.charShakeWin.toDouble(),
            env.charShakeSnap,
            env.charShakeTransWin.toDouble(),
            0.35,
            5.0,
            5.5
        )
        return FieldSceneResult(compiled, visCursor, maxLineW, totalBlockH)
    }

    private fun tokenizeStyledGraphemes(
        input: String,
        baseColorRgb: Int,
        font: Font?,
        letterSpacing: Float,
        relativeSpacing: Boolean
    ): List<StyledGrapheme> {
        val out = ArrayList<StyledGrapheme>(input.length)
        val styleStack = ArrayDeque<SpanStyle>()
        var cur = SpanStyle(colorRgb = baseColorRgb)

        var idx = 0
        val len = input.length
        while (idx < len) {
            val ch = input[idx]
            if (ch == '\r') {
                idx++
                continue
            }
            if (ch == '\n') {
                out.add(StyledGrapheme("\n", "", isBlank = true, isNewline = true, widthPx = 0f, style = cur))
                idx++
                continue
            }
            // 原版 § 格式符
            if (ch == '§' && idx + 1 < len) {
                val code = input[idx + 1].lowercaseChar()
                cur = when {
                    MC_COLOR_CODES.containsKey(code) -> cur.copy(colorRgb = MC_COLOR_CODES[code]!!, bold = false, italic = false)
                    code == 'l' -> cur.copy(bold = true)
                    code == 'o' -> cur.copy(italic = true)
                    code == 'r' -> SpanStyle(colorRgb = baseColorRgb)
                    else -> cur
                }
                idx += 2
                continue
            }
            // 内联富文本标签 <...>
            if (ch == '<') {
                val closeIdx = input.indexOf('>', idx + 1)
                if (closeIdx > idx + 1 && closeIdx - idx <= 36) {
                    val tagContent = input.substring(idx + 1, closeIdx).trim()
                    val matched = tryApplyInlineTag(tagContent, baseColorRgb, cur, styleStack)
                    if (matched != null) {
                        cur = matched
                        idx = closeIdx + 1
                        continue
                    }
                }
            }

            val cp = input.codePointAt(idx)
            val charLen = Character.charCount(cp)
            val rawGlyph = input.substring(idx, idx + charLen)
            val isBlank = rawGlyph.isBlank()
            val disp = if (isBlank) rawGlyph else (buildLegacyStylePrefix(cur) + rawGlyph)
            val baseW = measureGlyphWidth(font, disp, cp, cur.bold) * cur.scale
            val extra = if (letterSpacing != 0f) {
                if (relativeSpacing) letterSpacing * (baseW / 9.0f).coerceIn(0.22f, 2.0f) else letterSpacing
            } else {
                0f
            }
            val finalW = max(1.0f, baseW + extra)
            out.add(StyledGrapheme(rawGlyph, disp, isBlank = isBlank, isNewline = false, widthPx = finalW, style = cur))
            idx += charLen
        }
        return out
    }

    private fun tryApplyInlineTag(
        rawTag: String,
        baseColorRgb: Int,
        cur: SpanStyle,
        stack: ArrayDeque<SpanStyle>
    ): SpanStyle? {
        val lower = rawTag.lowercase(Locale.ROOT)
        if (lower.startsWith("/")) {
            val closeName = lower.substring(1).trim()
            if (closeName in setOf("b", "i", "big", "scale", "shake", "noshake", "color", "outline", "glow")) {
                return if (stack.isNotEmpty()) stack.removeLast() else SpanStyle(colorRgb = baseColorRgb)
            }
            return null
        }
        val eq = lower.indexOf('=')
        val name = if (eq > 0) lower.substring(0, eq).trim() else lower
        val arg = if (eq > 0) rawTag.substring(eq + 1).trim() else ""

        return when (name) {
            "b" -> { stack.addLast(cur); cur.copy(bold = true) }
            "i" -> { stack.addLast(cur); cur.copy(italic = true) }
            "big" -> { stack.addLast(cur); cur.copy(scale = (cur.scale * 1.32f).coerceAtMost(4f)) }
            "scale" -> {
                val s = arg.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0.25f, 4.0f) ?: return null
                stack.addLast(cur)
                cur.copy(scale = s)
            }
            "shake" -> { stack.addLast(cur); cur.copy(shakeFlag = 1) }
            "noshake" -> { stack.addLast(cur); cur.copy(shakeFlag = -1) }
            "color" -> {
                if (arg.isEmpty()) return null
                stack.addLast(cur)
                cur.copy(colorRgb = Surface2DEnvelopeParser.parseRgbColor(arg, cur.colorRgb))
            }
            "outline" -> {
                stack.addLast(cur)
                val col = if (arg.isNotEmpty()) Surface2DEnvelopeParser.parseRgbColor(arg, 0x050A10) else -1
                cur.copy(outlineMode = "stroke", outlineColor = col)
            }
            "glow" -> {
                stack.addLast(cur)
                val col = if (arg.isNotEmpty()) Surface2DEnvelopeParser.parseRgbColor(arg, cur.colorRgb) else -1
                cur.copy(outlineMode = "glow", outlineColor = col)
            }
            else -> null
        }
    }

    private fun buildLegacyStylePrefix(style: SpanStyle): String {
        if (!style.bold && !style.italic) return ""
        val sb = StringBuilder(4)
        if (style.bold) sb.append("§l")
        if (style.italic) sb.append("§o")
        return sb.toString()
    }

    private fun measureGlyphWidth(font: Font?, formattedGlyph: String, codePoint: Int, bold: Boolean): Float {
        val backendAdv = NativeTextBatchEngine.INSTANCE.optionalBackend?.measureAdvance(font, formattedGlyph) ?: -1f
        if (backendAdv > 0f && backendAdv.isFinite()) {
            return backendAdv
        }
        if (font != null) {
            val w = runCatching { font.width(formattedGlyph) }.getOrDefault(0)
            if (w > 0) return w.toFloat()
        }
        val base = when {
            codePoint == 0x20 -> 4f
            codePoint in 0x21..0x7E -> 6f
            else -> 9f
        }
        return if (bold) base + 1f else base
    }
}
