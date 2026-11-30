// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomTieBreakPolicy
import dev.epiphy.api.objectmodel.EomUnitSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EomPlanCompilerTest {

    @Test
    fun `EOM Stage A arbitration priority never reorders independent nodes in Stage B DAG`() {
        val trace = ArrayList<String>()

        val unitA = EomUnitSpec(
            unitId = "mod_a:first_registered",
            owner = "mod_a",
            targetPoint = "surface2d.panel.compose",
            scope = EomScope.COMPOSABLE,
            intrusiveness = EomIntrusiveness.APPEND,
            arbitrationPriority = 1,
            handler = { _, proceed ->
                trace.add("A")
                proceed()
            }
        )
        val unitB = EomUnitSpec(
            unitId = "mod_b:second_registered_high_prio",
            owner = "mod_b",
            targetPoint = "surface2d.panel.compose",
            scope = EomScope.GLOBAL,
            intrusiveness = EomIntrusiveness.APPEND,
            arbitrationPriority = 999,
            handler = { _, proceed ->
                trace.add("B")
                proceed()
            }
        )

        val plan1 = EomPlanCompiler.compile("surface2d.panel.compose", listOf(unitA, unitB))
        assertEquals(listOf("mod_a:first_registered", "mod_b:second_registered_high_prio"), plan1.orderedUnits.map { it.unitId })
        assertTrue(plan1.warnings.any { it.contains("GLOBAL") })

        val stateArr = plan1.stateLayout.allocateStateArray()
        plan1.execute(stateArr) { trace.add("BASE"); "done" }
        assertEquals(listOf("A", "B", "BASE"), trace)

        val unitBWithDag = unitB.copy(before = setOf("mod_a:first_registered"))
        val plan2 = EomPlanCompiler.compile("surface2d.panel.compose", listOf(unitA, unitBWithDag))
        assertEquals(listOf("mod_b:second_registered_high_prio", "mod_a:first_registered"), plan2.orderedUnits.map { it.unitId })
    }

    @Test
    fun `EOM enforces ISOLATED and sealed slot protection, sovereignty tiers, missingDep policies, and cycle detection`() {
        val hostIsolated = EomUnitSpec(
            unitId = "host:core_panel",
            owner = "host",
            targetPoint = "fx3d.item.bake",
            scope = EomScope.ISOLATED,
            isolatedSlots = setOf("geometry.core"),
            optInTags = setOf("addon.trusted_glow"),
            isHostBaseline = true
        )
        val intruder = EomUnitSpec(
            unitId = "ext:intruder",
            owner = "ext",
            targetPoint = "fx3d.item.bake",
            scope = EomScope.GLOBAL,
            arbitrationPriority = 10_000,
            touchedSlots = setOf("geometry.core")
        )
        val optInContender = EomUnitSpec(
            unitId = "addon:optin_post",
            owner = "addon",
            targetPoint = "fx3d.item.bake",
            scope = EomScope.SCOPED,
            exportTag = "addon.trusted_glow",
            arbitrationPriority = 5,
            exclusiveSlot = "shader.post"
        )
        val globalContender = EomUnitSpec(
            unitId = "other:global_post",
            owner = "other",
            targetPoint = "fx3d.item.bake",
            scope = EomScope.GLOBAL,
            arbitrationPriority = 500,
            exclusiveSlot = "shader.post"
        )
        val dependentSkip = EomUnitSpec(
            unitId = "other:follow_up",
            owner = "other",
            targetPoint = "fx3d.item.bake",
            scope = EomScope.GLOBAL,
            after = setOf("other:global_post"),
            onMissingDep = EomMissingDepPolicy.SKIP
        )

        val plan = EomPlanCompiler.compile(
            targetPoint = "fx3d.item.bake",
            candidates = listOf(hostIsolated, intruder, optInContender, globalContender, dependentSkip)
        )
        assertEquals(listOf("host:core_panel", "addon:optin_post"), plan.orderedUnits.map { it.unitId })
        assertTrue(plan.rejectedUnits.any { it.unitId == "ext:intruder" && it.reasonCode == "ISOLATED_SLOT_PROTECTED" })
        assertTrue(plan.rejectedUnits.any { it.unitId == "other:global_post" && it.reasonCode == "LOST_EXCLUSIVE_SLOT" })
        assertTrue(plan.rejectedUnits.any { it.unitId == "other:follow_up" && it.reasonCode == "SKIPPED_ON_MISSING_DEP" })

        val cyc1 = EomUnitSpec("m:c1", "m", "t.cyc", scope = EomScope.COMPOSABLE, before = setOf("m:c2"))
        val cyc2 = EomUnitSpec("m:c2", "m", "t.cyc", scope = EomScope.COMPOSABLE, before = setOf("m:c1"))
        assertThrows(IllegalStateException::class.java) {
            EomPlanCompiler.compile("t.cyc", listOf(cyc1, cyc2), tieBreakPolicy = EomTieBreakPolicy.FAIL_ON_TIE)
        }
    }

    @Test
    fun `EOM cold multiple inheritance flattening, fixed-slot shared state, and runtime fault auto-eviction`() {
        val parentA = EomV7Codec.parseUnitFromMap(
            "lib_a", "base_left",
            mapOf(
                "targetPoint" to "preset.eval",
                "scope" to "COMPOSABLE",
                "coldFields" to mapOf("alpha" to 0.5, "blend" to "translucent", "leftOnly" to true)
            )
        )
        val parentB = EomV7Codec.parseUnitFromMap(
            "lib_b", "base_right",
            mapOf(
                "targetPoint" to "preset.eval",
                "scope" to "COMPOSABLE",
                "coldFields" to mapOf("blend" to "additive", "rightOnly" to 42)
            )
        )
        val child = EomUnitSpec(
            unitId = "app:merged",
            owner = "app",
            targetPoint = "preset.eval",
            scope = EomScope.COMPOSABLE,
            coldParents = listOf("lib_a:base_left", "lib_b:base_right"),
            coldFields = mapOf("alpha" to 0.9),
            sharedStateKeys = setOf("energy_acc"),
            handler = { ctx, proceed ->
                ctx.writeState("energy_acc", 128)
                proceed()
            }
        )

        val engine = DefaultEomEngine()
        engine.registerUnitsBatch(listOf(parentA, parentB, child))
        assertTrue(engine.isUnitActive("preset.eval", "app:merged"))
        val plan = engine.getPlan("preset.eval")!!

        val mergedFields = plan.flattenedColdFields.getValue("app:merged")
        assertEquals(0.9, mergedFields["alpha"])
        assertEquals("additive", mergedFields["blend"])
        assertEquals(true, mergedFields["leftOnly"])
        assertEquals(42, mergedFields["rightOnly"])

        val slots = plan.stateLayout.allocateStateArray()
        val execCtx = plan.execute(slots) { "ok" }
        assertEquals(128, execCtx.readState("energy_acc"))

        assertFalse(engine.recordUnitRuntimeFault("app:merged", tripThreshold = 3))
        assertFalse(engine.recordUnitRuntimeFault("app:merged", tripThreshold = 3))
        assertTrue(engine.recordUnitRuntimeFault("app:merged", tripThreshold = 3))
        assertFalse(engine.isUnitActive("preset.eval", "app:merged"))
    }
}
