// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelModeRequirement
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.api.v7.V7CanonicalExporter
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7UnitContext
import dev.epiphy.api.v7.V7Values
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI

class PanelAndV7ExporterTest {

    @AfterEach
    fun tearDown() {
        ControlPanelRegistry.clearAllForTest()
    }

    @Test
    fun targetedStepKeepsTargetOutsideParameters() {
        val json = V7CanonicalExporter.exportStepJson(
            "surface2d.block", "bind", "minecraft:stone",
            mapOf("radius" to V7TypedValue.WorldLength(32.0))
        )
        assertTrue(json.contains("\"target\": \"minecraft:stone\""))
        assertTrue(json.contains("\"params\": {"))
        assertTrue(json.contains("\"radius\": \"32 block\""))
        assertTrue(json.indexOf("\"target\"") < json.indexOf("\"params\""))
    }

    @Test
    fun `ControlPanelRegistry filters governed sections in core-lite and enforces quarantine write lock`() {
        val anySection = object : PanelSectionContributor {
            override val sectionId: String = "s2d_local"
            override val moduleId: String = "epiphy_surface2d"
            override val indexBadge: String = "S2D-01"
            override val sortOrder: Int = 20
            override val titleKey: String = "epiphy_surface2d.panel.sec.title"
            override val subtitleKey: String = "epiphy_surface2d.panel.sec.sub"
            override val modeRequirement: PanelModeRequirement = PanelModeRequirement.ANY
            override fun loadDrafts() {}
            override fun resetDraftsToDefault() {}
            override fun buildControls(): List<PanelControlItem> = emptyList()
            override fun commitAndSave() {}
        }
        val govSection = object : PanelSectionContributor {
            override val sectionId: String = "bus_valve"
            override val moduleId: String = "epiphy_bus"
            override val indexBadge: String = "BUS-01"
            override val sortOrder: Int = 10
            override val titleKey: String = "epiphy_bus.panel.sec.title"
            override val subtitleKey: String = "epiphy_bus.panel.sec.sub"
            override val modeRequirement: PanelModeRequirement = PanelModeRequirement.REQUIRE_GOVERNED_BUS
            override fun loadDrafts() {}
            override fun resetDraftsToDefault() {}
            override fun buildControls(): List<PanelControlItem> = emptyList()
            override fun commitAndSave() {}
        }

        ControlPanelRegistry.registerSection(anySection)
        ControlPanelRegistry.registerSection(govSection)

        val governedList = ControlPanelRegistry.snapshotSectionsForMode(BusOperatingMode.GOVERNED_CORE_BUS)
        assertEquals(listOf("bus_valve", "s2d_local"), governedList.map { it.sectionId })
        assertFalse(ControlPanelRegistry.isWriteLocked(BusOperatingMode.GOVERNED_CORE_BUS))

        val liteList = ControlPanelRegistry.snapshotSectionsForMode(BusOperatingMode.PASSTHROUGH_CORE_LITE)
        assertEquals(listOf("s2d_local"), liteList.map { it.sectionId })
        assertFalse(ControlPanelRegistry.isWriteLocked(BusOperatingMode.PASSTHROUGH_CORE_LITE))

        assertTrue(ControlPanelRegistry.isWriteLocked(BusOperatingMode.FAULT_QUARANTINED))
    }

    @Test
    fun `V7CanonicalExporter extracts delta and preserves round-trip equivalence across units`() {
        val unitCtx = V7UnitContext(
            angleUnit = V7UnitContext.AngleUnit.DEG,
            durationUnit = V7UnitContext.DurationUnit.TICK
        )
        val defaults = mapOf(
            "scale" to V7TypedValue.Scalar(1.0),
            "stay" to V7TypedValue.Duration(4000.0),
            "angle" to V7TypedValue.Angle(0.0),
            "color" to V7TypedValue.Color(0xFF4CE0E6.toInt()),
            "typewriter" to V7TypedValue.Flag(false)
        )
        val current = mapOf(
            "scale" to V7TypedValue.Scalar(1.0), // 与默认值一致，应被剔除
            "stay" to V7TypedValue.Duration(2500.0), // 50 tick
            "angle" to V7TypedValue.Angle(-15.0 * PI / 180.0), // -15 deg
            "color" to V7TypedValue.Color(0xFFF08C5A.toInt()),
            "typewriter" to V7TypedValue.Flag(true)
        )

        val delta = V7CanonicalExporter.extractDelta(current, defaults, includeDefaults = false)
        assertFalse(delta.containsKey("scale"))
        assertEquals(4, delta.size)

        // 正向再解析验证量纲等价
        val reparsedStay = V7Values.parseUntrustedVar(V7CanonicalExporter.formatCanonicalLiteral(delta.getValue("stay"), unitCtx), "stay")
        val reparsedAngle = V7Values.parseUntrustedVar(V7CanonicalExporter.formatCanonicalLiteral(delta.getValue("angle"), unitCtx), "angle")
        val reparsedColor = V7Values.color(V7CanonicalExporter.formatCanonicalLiteral(delta.getValue("color"), unitCtx))

        assertTrue(V7CanonicalExporter.areEquivalent(current.getValue("stay"), reparsedStay))
        assertTrue(V7CanonicalExporter.areEquivalent(current.getValue("angle"), reparsedAngle))
        assertTrue(V7CanonicalExporter.areEquivalent(current.getValue("color"), reparsedColor))

        val json = V7CanonicalExporter.exportStepJson("surface2d.hud", "push", current, defaults, unitCtx)
        assertTrue(json.contains("\"50 tick\""))
        assertTrue(json.contains("\"-15 deg\""))
        assertTrue(json.contains("\"#F08C5A\""))
        assertFalse(json.contains("\"scale\""))

        // 验证导出的扁平命令能被 V7FlatSpecParser 无损解析
        val schema = V7FlatSpecParser.Schema.builder(true)
            .field("stay", V7FlatSpecParser.FieldType.DURATION_MS, "")
            .field("angle", V7FlatSpecParser.FieldType.DOUBLE, "")
            .field("color", V7FlatSpecParser.FieldType.COLOR_RGB, "")
            .field("typewriter", V7FlatSpecParser.FieldType.BOOLEAN, "")
            .build()
        val flatCmd = V7CanonicalExporter.exportFlatCommand("", "&bSignal|&7Sub", current, defaults, unitCtx)
        val parsed = V7FlatSpecParser.parse(flatCmd, schema)
        assertEquals("&bSignal|&7Sub", parsed.freeText())
        assertEquals(2500, parsed.getDurationMs("stay", 0))
        assertEquals(-15.0, parsed.getDouble("angle", 0.0), 1e-4)
        assertEquals(0xF08C5A, parsed.getColorRgb("color", 0))
        assertTrue(parsed.getBoolean("typewriter", false))
    }
}
