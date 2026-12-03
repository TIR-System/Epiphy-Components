// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class V7FlatSpecParserTest {

    private val schema = V7FlatSpecParser.Schema.builder(true)
        .field("pos", V7FlatSpecParser.FieldType.ENUM, "desc.pos", "center", "edge", "spread")
        .field("scale", V7FlatSpecParser.FieldType.RANGE_OR_DOUBLE, "desc.scale")
        .field("stay", V7FlatSpecParser.FieldType.DURATION_MS, "desc.stay")
        .field("typewriter", V7FlatSpecParser.FieldType.BOOLEAN, "desc.typewriter")
        .field("color", V7FlatSpecParser.FieldType.COLOR_RGB, "desc.color")
        .field("title", V7FlatSpecParser.FieldType.STRING, "desc.title")
        .alias("duration", "stay")
        .bareWord("char", "typewriter", "true")
        .build()

    @Test
    fun `parses unwrapped flat V7 tokens, quotes, units, bare words and free text`() {
        val parsed = V7FlatSpecParser.parse(
            "&c&lAlert|&7Sub pos=edge duration=4s char color=#66EEFF scale=1.5~1.5",
            schema
        )
        assertEquals("&c&lAlert|&7Sub", parsed.freeText())
        assertEquals("edge", parsed.getString("pos", "center"))
        assertEquals(4000, parsed.getDurationMs("stay", 1000))
        assertTrue(parsed.getBoolean("typewriter", false))
        assertEquals(0x66EEFF, parsed.getColorRgb("color", 0))
        assertEquals(1.5, parsed.getRangeOrDouble("scale", 1.0), 1e-6)
    }

    @Test
    fun `preserves spaces inside quoted values and translates color codes`() {
        val parsed = V7FlatSpecParser.parse("title=\"hello world\" pos=spread", schema)
        assertEquals("hello world", parsed.getString("title", ""))
        assertEquals("spread", parsed.getString("pos", "center"))
        assertEquals("\u00A7cHi\nLine2", V7FlatSpecParser.translateColorCodesAndNewlines("&cHi\\nLine2"))
    }

    @Test
    fun `suggests keys, bare words and enum values contextually`() {
        val keySugs = V7FlatSpecParser.suggestCompletions("hello p", schema, null)
        assertTrue(keySugs.contains("hello pos="))
        val enumSugs = V7FlatSpecParser.suggestCompletions("hello pos=e", schema, null)
        assertEquals(listOf("hello pos=edge"), enumSugs)
    }

    @Test
    fun `PureDataGuard accepts non-String lazy CharSequence values such as Rhino ConsString`() {
        val lazySeq: CharSequence = StringBuilder("slot_").append(42)
        val lazyDur: CharSequence = StringBuilder("4").append(" s")
        val lazyColor: CharSequence = StringBuilder("#66").append("EEFF")
        PureDataGuard.assertPureDataTree(mapOf("slotId" to lazySeq, "stay" to lazyDur, "color" to lazyColor), "surface2d.envelope")
        assertEquals(4000.0, PureDataGuard.readDurationMillis(lazyDur, V7UnitContext(), 0.0), 1e-6)
        assertEquals(0x66EEFF, PureDataGuard.readColorRgb(lazyColor, 0))
    }
}
