// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel

import dev.epiphy.api.objectmodel.EomIntrusiveness
import dev.epiphy.api.objectmodel.EomMergeCombinator
import dev.epiphy.api.objectmodel.EomMissingDepPolicy
import dev.epiphy.api.objectmodel.EomPresetRedirect
import dev.epiphy.api.objectmodel.EomRelationOp
import dev.epiphy.api.objectmodel.EomRelationPatch
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomSovereigntyTier
import dev.epiphy.api.objectmodel.EomTieBreakPolicy
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.objectmodel.runtime.EomFastGate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EomPlanCompilerTest {

    @AfterEach
    fun tearDown() {
        EomFastGate.resetForTestOnly()
    }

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

    @Test
    fun `C2 regression - sovereignty depends on host ownership rather than scope and blocks external slot squatting`() {
        // 外部模块抢先声明 ISOLATED 与 COMPOSABLE-sealed 并触碰宿主槽位，绝不能阻挡真实宿主，也无法压过 OPT_IN
        val squatter = EomUnitSpec(
            unitId = "rogue_addon:squat",
            owner = "rogue_addon",
            targetPoint = "host_mod.render",
            scope = EomScope.ISOLATED,
            isolatedSlots = setOf("render.core"),
            touchedSlots = setOf("render.core"),
            exclusiveSlot = "post.fx",
            arbitrationPriority = 9999
        )
        val realHost = EomUnitSpec(
            unitId = "host_mod:core",
            owner = "host_mod",
            targetPoint = "host_mod.render",
            scope = EomScope.COMPOSABLE,
            sealedSlots = setOf("render.core"),
            touchedSlots = setOf("render.core"),
            optInTags = setOf("trusted.fx"),
            isHostBaseline = true
        )
        val optInAddon = EomUnitSpec(
            unitId = "good_addon:fx",
            owner = "good_addon",
            targetPoint = "host_mod.render",
            scope = EomScope.SCOPED,
            exportTag = "trusted.fx",
            exclusiveSlot = "post.fx",
            arbitrationPriority = 1
        )
        val globalUnit = EomUnitSpec(
            unitId = "global_addon:pass",
            owner = "global_addon",
            targetPoint = "host_mod.render",
            scope = EomScope.GLOBAL,
            exclusiveSlot = "post.fx",
            arbitrationPriority = 5000
        )

        assertTrue(realHost.isEffectiveHost())
        assertFalse(squatter.isEffectiveHost())
        assertTrue(EomSovereigntyTier.HOST_BASELINE.weight > EomSovereigntyTier.OPT_IN.weight)
        assertTrue(EomSovereigntyTier.OPT_IN.weight > EomSovereigntyTier.TARGETED.weight)
        assertTrue(EomSovereigntyTier.TARGETED.weight > EomSovereigntyTier.PEER.weight)
        assertTrue(EomSovereigntyTier.PEER.weight > EomSovereigntyTier.GLOBAL.weight)

        val plan = EomPlanCompiler.compile(
            targetPoint = "host_mod.render",
            candidates = listOf(squatter, realHost, optInAddon, globalUnit)
        )
        assertEquals(listOf("host_mod:core", "good_addon:fx"), plan.orderedUnits.map { it.unitId })
        assertTrue(plan.rejectedUnits.any { it.unitId == "rogue_addon:squat" && it.reasonCode == "SEALED_SLOT_PROTECTED" })
        assertTrue(plan.rejectedUnits.any { it.unitId == "global_addon:pass" && it.reasonCode == "LOST_EXCLUSIVE_SLOT" })
    }

    @Test
    fun `H4 and H5 - cross-target cold MI, relation patches, preset or injection redirects, and nonlinear DAG mergeGroup`() {
        val engine = DefaultEomEngine(bindFastGateOnInit = false)
        EomFastGate.setPrimaryEngine(engine)

        val presetDomain = PresetRegistry.domain<String>("fx3d.material_test")
        presetDomain.register("upstream_preset", "ORIGINAL_MAT")
        presetDomain.register("redirected_v2", "OVERRIDDEN_MAT_V2")

        try {
            // 不同 targetPoint 的父单元
            val crossTargetParent = EomUnitSpec(
                unitId = "base_lib:cross_parent",
                owner = "base_lib",
                targetPoint = "other.tp",
                coldFields = mapOf("color" to "#112233", "sharedFlag" to "from_cross_parent")
            )
            val altParent = EomUnitSpec(
                unitId = "base_lib:alt_parent",
                owner = "base_lib",
                targetPoint = "other.tp",
                coldFields = mapOf("color" to "#E89B24", "altPower" to 99)
            )
            val missingRefChild = EomUnitSpec(
                unitId = "ext_mod:warn_child",
                owner = "ext_mod",
                targetPoint = "pipe.merge",
                coldParents = listOf("nonexistent:ghost_parent")
            )

            // 非线性菱形 DAG：root -> (branchA, branchB in mergeGroup="sum_group") -> sink
            val trace = ArrayList<String>()
            val rootNode = EomUnitSpec(
                unitId = "app:root",
                owner = "app",
                targetPoint = "pipe.merge",
                before = setOf("app:branch_a", "app:branch_b"),
                handler = { ctx, _ ->
                    trace.add("root")
                    10
                }
            )
            val branchA = EomUnitSpec(
                unitId = "app:branch_a",
                owner = "app",
                targetPoint = "pipe.merge",
                mergeGroup = "sum_group",
                before = setOf("app:sink"),
                coldParents = listOf("base_lib:cross_parent"),
                handler = { ctx, _ ->
                    trace.add("branchA")
                    (ctx.readBranchResult("app:root") as Int) + 5
                }
            )
            val branchB = EomUnitSpec(
                unitId = "app:branch_b",
                owner = "app",
                targetPoint = "pipe.merge",
                mergeGroup = "sum_group",
                before = setOf("app:sink"),
                presetRedirects = listOf(EomPresetRedirect("fx3d.material_test", "upstream_preset", "redirected_v2")),
                injectionRedirects = mapOf("vanilla.item.render" to "custom.item.render"),
                relationPatches = listOf(
                    EomRelationPatch(EomRelationOp.REPLACE_PARENT, "app:branch_a", "base_lib:cross_parent", "base_lib:alt_parent"),
                    EomRelationPatch(EomRelationOp.LINK_EDGE, "app:branch_a", "app:sink", relationType = "feeds")
                ),
                handler = { ctx, _ ->
                    trace.add("branchB")
                    (ctx.readBranchResult("app:root") as Int) * 2
                }
            )
            val sinkNode = EomUnitSpec(
                unitId = "app:sink",
                owner = "app",
                targetPoint = "pipe.merge",
                handler = { ctx, proceed ->
                    trace.add("sink")
                    val groupSum = ctx.readGroupResult("sum_group") as Int
                    val base = proceed() as Int
                    groupSum + base
                }
            )

            val plans = engine.registerUnitsBatch(
                listOf(crossTargetParent, altParent, missingRefChild, rootNode, branchA, branchB, sinkNode)
            )
            val mergePlan = plans.getValue("pipe.merge")

            // H5: 缺失父节点明确产出 WARN 告警，绝不静默
            assertTrue(mergePlan.warnings.any { it.contains("nonexistent:ghost_parent") })

            // H5: onMissingDep=FAIL 时缺失冷父节点直接抛异常
            assertThrows(IllegalStateException::class.java) {
                EomPlanCompiler.compile(
                    targetPoint = "pipe.fail",
                    candidates = listOf(
                        EomUnitSpec(
                            unitId = "app:strict_child",
                            owner = "app",
                            targetPoint = "pipe.fail",
                            onMissingDep = EomMissingDepPolicy.FAIL,
                            coldParents = listOf("missing:parent")
                        )
                    )
                )
            }

            // 跨目标冷多继承 + REPLACE_PARENT + LINK_EDGE
            val graph = engine.getObjectGraph()
            assertEquals(listOf("base_lib:alt_parent"), graph.parentsOf("app:branch_a"))
            assertEquals("#E89B24", graph.fieldsOf("app:branch_a")["color"])
            assertEquals(99, graph.fieldsOf("app:branch_a")["altPower"])
            assertTrue("app:sink" in graph.linksOf("app:branch_a", "feeds"))

            // 预设重定向与注入点重定义生效，撤销后恢复
            assertEquals("OVERRIDDEN_MAT_V2", presetDomain.resolve("upstream_preset"))
            assertEquals("custom.item.render", engine.resolveInjectionRedirect("vanilla.item.render"))

            // 非线性 DAG 拓扑执行 + mergeGroup 归约
            val ctx = mergePlan.executeTopology(
                stateArray = mergePlan.stateLayout.allocateStateArray(),
                mergeCombinators = mapOf(
                    "sum_group" to EomMergeCombinator { _, branches ->
                        branches.values.sumOf { (it as? Int) ?: 0 }
                    }
                ),
                baselineCall = { 100 }
            )
            assertEquals(15 + 20, ctx.readGroupResult("sum_group"))
            assertEquals(135, ctx.result)
            assertEquals("root", trace.first())
            assertEquals("sink", trace.last())

            // 撤销声明重定向的节点后，PresetRegistry 恢复解析原预设
            assertTrue(engine.revokeUnit("app:branch_b"))
            assertEquals("ORIGINAL_MAT", presetDomain.resolve("upstream_preset"))
        } finally {
            PresetRegistry.globalRedirectResolver = null
            presetDomain.clear()
        }
    }
}
