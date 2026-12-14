// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.CompiledObjectGraph;
import dev.epiphy.objectmodel.api.EomExecutionContext;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMergeCombinator;
import dev.epiphy.objectmodel.api.EomMissingDepPolicy;
import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomRelationOp;
import dev.epiphy.objectmodel.api.EomRelationPatch;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomSovereigntyTier;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class EomPlanCompilerTest {

    @AfterEach
    void tearDown() {
        EomFastGate.setPresetRedirectBridge(null);
        EomFastGate.resetForTestOnly();
    }

    @Test
    void minimalIsolatedSlotsValidationAndDefaultsWorkStandalone() {
        assertEquals(EomScope.COMPOSABLE, EomScope.parse(null));
        assertEquals(EomScope.COMPOSABLE, new EomUnitSpec("demo:default_scope", "demo", "tp.default").scope());

        assertThrows(IllegalArgumentException.class, () ->
                EomUnitSpec.builder("epiphy_fx3d:empty_isolated", "epiphy_fx3d", "fx3d.item.render")
                        .scope(EomScope.ISOLATED)
                        .isolatedSlots(Set.of())
                        .build()
        );

        EomUnitSpec valid = EomUnitSpec.builder("epiphy_fx3d:item_hook", "epiphy_fx3d", "fx3d.item.render")
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("item_renderer.render"))
                .build();
        assertEquals(EomScope.ISOLATED, valid.scope());
    }

    @Test
    void stageAArbitrationPriorityNeverReordersIndependentNodesInStageBDag() {
        List<String> trace = new ArrayList<>();

        EomUnitSpec unitA = EomUnitSpec.builder("mod_a:first_registered", "mod_a", "surface2d.panel.compose")
                .scope(EomScope.COMPOSABLE)
                .intrusiveness(EomIntrusiveness.APPEND)
                .arbitrationPriority(1)
                .handler((ctx, proceed) -> {
                    trace.add("A");
                    return proceed.get();
                })
                .build();

        EomUnitSpec unitB = EomUnitSpec.builder("mod_b:second_registered_high_prio", "mod_b", "surface2d.panel.compose")
                .scope(EomScope.GLOBAL)
                .intrusiveness(EomIntrusiveness.APPEND)
                .arbitrationPriority(999)
                .handler((ctx, proceed) -> {
                    trace.add("B");
                    return proceed.get();
                })
                .build();

        CompiledDispatchPlan plan1 = EomPlanCompiler.compile("surface2d.panel.compose", List.of(unitA, unitB));
        assertEquals(
                List.of("mod_a:first_registered", "mod_b:second_registered_high_prio"),
                plan1.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
        assertTrue(plan1.warnings().stream().anyMatch(w -> w.contains("GLOBAL")));

        Object[] stateArr = plan1.stateLayout().allocateStateArray();
        plan1.execute(stateArr, () -> {
            trace.add("BASE");
            return "done";
        });
        assertEquals(List.of("A", "B", "BASE"), trace);

        EomUnitSpec unitBWithDag = unitB.toBuilder()
                .before(Set.of("mod_a:first_registered"))
                .build();
        CompiledDispatchPlan plan2 = EomPlanCompiler.compile("surface2d.panel.compose", List.of(unitA, unitBWithDag));
        assertEquals(
                List.of("mod_b:second_registered_high_prio", "mod_a:first_registered"),
                plan2.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
    }

    @Test
    void enforcesIsolatedAndSealedSlotProtectionSovereigntyTiersMissingDepPoliciesAndCycleDetection() {
        EomUnitSpec hostIsolated = EomUnitSpec.builder("host:core_panel", "host", "fx3d.item.bake")
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("geometry.core"))
                .optInTags(Set.of("addon.trusted_glow"))
                .hostBaseline(true)
                .build();

        EomUnitSpec intruder = EomUnitSpec.builder("ext:intruder", "ext", "fx3d.item.bake")
                .scope(EomScope.GLOBAL)
                .arbitrationPriority(10_000)
                .touchedSlots(Set.of("geometry.core"))
                .build();

        EomUnitSpec optInContender = EomUnitSpec.builder("addon:optin_post", "addon", "fx3d.item.bake")
                .scope(EomScope.SCOPED)
                .exportTag("addon.trusted_glow")
                .arbitrationPriority(5)
                .exclusiveSlot("shader.post")
                .build();

        EomUnitSpec globalContender = EomUnitSpec.builder("other:global_post", "other", "fx3d.item.bake")
                .scope(EomScope.GLOBAL)
                .arbitrationPriority(500)
                .exclusiveSlot("shader.post")
                .build();

        EomUnitSpec dependentSkip = EomUnitSpec.builder("other:follow_up", "other", "fx3d.item.bake")
                .scope(EomScope.GLOBAL)
                .after(Set.of("other:global_post"))
                .onMissingDep(EomMissingDepPolicy.SKIP)
                .build();

        CompiledDispatchPlan plan = EomPlanCompiler.compile(
                "fx3d.item.bake",
                List.of(hostIsolated, intruder, optInContender, globalContender, dependentSkip)
        );
        assertEquals(
                List.of("host:core_panel", "addon:optin_post"),
                plan.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
        assertTrue(plan.rejectedUnits().stream()
                .anyMatch(r -> "ext:intruder".equals(r.unitId()) && "ISOLATED_SLOT_PROTECTED".equals(r.reasonCode())));
        assertTrue(plan.rejectedUnits().stream()
                .anyMatch(r -> "other:global_post".equals(r.unitId()) && "LOST_EXCLUSIVE_SLOT".equals(r.reasonCode())));
        assertTrue(plan.rejectedUnits().stream()
                .anyMatch(r -> "other:follow_up".equals(r.unitId()) && "SKIPPED_ON_MISSING_DEP".equals(r.reasonCode())));

        EomUnitSpec cyc1 = EomUnitSpec.builder("m:c1", "m", "t.cyc").before(Set.of("m:c2")).build();
        EomUnitSpec cyc2 = EomUnitSpec.builder("m:c2", "m", "t.cyc").before(Set.of("m:c1")).build();
        assertThrows(IllegalStateException.class, () ->
                EomPlanCompiler.compile(
                        "t.cyc",
                        List.of(cyc1, cyc2),
                        1,
                        Set.of(),
                        Set.of(),
                        EomTieBreakPolicy.FAIL_ON_TIE,
                        Map.of()
                )
        );
    }

    @Test
    void coldMultipleInheritanceFlatteningFixedSlotSharedStateAndRuntimeFaultAutoEviction() {
        EomUnitSpec parentA = EomV7Codec.parseUnitFromMap(
                "lib_a",
                "base_left",
                Map.of(
                        "targetPoint", "preset.eval",
                        "scope", "COMPOSABLE",
                        "coldFields", Map.of("alpha", 0.5, "blend", "translucent", "leftOnly", true)
                )
        );
        EomUnitSpec parentB = EomV7Codec.parseUnitFromMap(
                "lib_b",
                "base_right",
                Map.of(
                        "targetPoint", "preset.eval",
                        "scope", "COMPOSABLE",
                        "coldFields", Map.of("blend", "additive", "rightOnly", 42)
                )
        );
        EomUnitSpec child = EomUnitSpec.builder("app:merged", "app", "preset.eval")
                .scope(EomScope.COMPOSABLE)
                .coldParents(List.of("lib_a:base_left", "lib_b:base_right"))
                .coldFields(Map.of("alpha", 0.9))
                .sharedStateKeys(Set.of("energy_acc"))
                .handler((ctx, proceed) -> {
                    ctx.writeState("energy_acc", 128);
                    return proceed.get();
                })
                .build();

        DefaultEomEngine engine = new DefaultEomEngine();
        engine.registerUnitsBatch(List.of(parentA, parentB, child));
        assertTrue(engine.isUnitActive("preset.eval", "app:merged"));
        CompiledDispatchPlan plan = engine.getPlan("preset.eval");

        Map<String, Object> mergedFields = plan.flattenedColdFields().get("app:merged");
        assertEquals(0.9, mergedFields.get("alpha"));
        assertEquals("additive", mergedFields.get("blend"));
        assertEquals(true, mergedFields.get("leftOnly"));
        assertEquals(42, mergedFields.get("rightOnly"));

        Object[] slots = plan.stateLayout().allocateStateArray();
        EomExecutionContext execCtx = plan.execute(slots, () -> "ok");
        assertEquals(128, execCtx.readState("energy_acc"));

        assertFalse(engine.recordUnitRuntimeFault("app:merged", 3));
        assertFalse(engine.recordUnitRuntimeFault("app:merged", 3));
        assertTrue(engine.recordUnitRuntimeFault("app:merged", 3));
        assertFalse(engine.isUnitActive("preset.eval", "app:merged"));
    }

    @Test
    void sovereigntyDependsOnHostOwnershipRatherThanScopeAndBlocksExternalSlotSquatting() {
        EomUnitSpec squatter = EomUnitSpec.builder("rogue_addon:squat", "rogue_addon", "host_mod.render")
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("render.core"))
                .touchedSlots(Set.of("render.core"))
                .exclusiveSlot("post.fx")
                .arbitrationPriority(9999)
                .build();

        EomUnitSpec realHost = EomUnitSpec.builder("host_mod:core", "host_mod", "host_mod.render")
                .scope(EomScope.COMPOSABLE)
                .sealedSlots(Set.of("render.core"))
                .touchedSlots(Set.of("render.core"))
                .optInTags(Set.of("trusted.fx"))
                .hostBaseline(true)
                .build();

        EomUnitSpec optInAddon = EomUnitSpec.builder("good_addon:fx", "good_addon", "host_mod.render")
                .scope(EomScope.SCOPED)
                .exportTag("trusted.fx")
                .exclusiveSlot("post.fx")
                .arbitrationPriority(1)
                .build();

        EomUnitSpec globalUnit = EomUnitSpec.builder("global_addon:pass", "global_addon", "host_mod.render")
                .scope(EomScope.GLOBAL)
                .exclusiveSlot("post.fx")
                .arbitrationPriority(5000)
                .build();

        assertTrue(realHost.isEffectiveHost());
        assertFalse(squatter.isEffectiveHost());
        assertTrue(EomSovereigntyTier.HOST_BASELINE.weight() > EomSovereigntyTier.OPT_IN.weight());
        assertTrue(EomSovereigntyTier.OPT_IN.weight() > EomSovereigntyTier.TARGETED.weight());
        assertTrue(EomSovereigntyTier.TARGETED.weight() > EomSovereigntyTier.PEER.weight());
        assertTrue(EomSovereigntyTier.PEER.weight() > EomSovereigntyTier.GLOBAL.weight());

        CompiledDispatchPlan plan = EomPlanCompiler.compile(
                "host_mod.render",
                List.of(squatter, realHost, optInAddon, globalUnit)
        );
        assertEquals(
                List.of("host_mod:core", "good_addon:fx"),
                plan.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
        assertTrue(plan.rejectedUnits().stream()
                .anyMatch(r -> "rogue_addon:squat".equals(r.unitId()) && "SEALED_SLOT_PROTECTED".equals(r.reasonCode())));
        assertTrue(plan.rejectedUnits().stream()
                .anyMatch(r -> "global_addon:pass".equals(r.unitId()) && "LOST_EXCLUSIVE_SLOT".equals(r.reasonCode())));
    }

    @Test
    void crossTargetColdMiRelationPatchesOptionalPresetBridgeAndNonlinearDagMergeGroup() {
        AtomicReference<BiFunction<String, String, String>> observedBridgeResolver = new AtomicReference<>();
        EomFastGate.setPresetRedirectBridge(observedBridgeResolver::set);

        DefaultEomEngine engine = new DefaultEomEngine(false);
        EomFastGate.setPrimaryEngine(engine);

        EomUnitSpec crossTargetParent = EomUnitSpec.builder("base_lib:cross_parent", "base_lib", "other.tp")
                .coldFields(Map.of("color", "#112233", "sharedFlag", "from_cross_parent"))
                .build();

        EomUnitSpec altParent = EomUnitSpec.builder("base_lib:alt_parent", "base_lib", "other.tp")
                .coldFields(Map.of("color", "#E89B24", "altPower", 99))
                .build();

        EomUnitSpec missingRefChild = EomUnitSpec.builder("ext_mod:warn_child", "ext_mod", "pipe.merge")
                .coldParents(List.of("nonexistent:ghost_parent"))
                .build();

        List<String> trace = new ArrayList<>();
        EomUnitSpec rootNode = EomUnitSpec.builder("app:root", "app", "pipe.merge")
                .before(Set.of("app:branch_a", "app:branch_b"))
                .handler((ctx, proceed) -> {
                    trace.add("root");
                    return 10;
                })
                .build();

        EomUnitSpec branchA = EomUnitSpec.builder("app:branch_a", "app", "pipe.merge")
                .mergeGroup("sum_group")
                .before(Set.of("app:sink"))
                .coldParents(List.of("base_lib:cross_parent"))
                .handler((ctx, proceed) -> {
                    trace.add("branchA");
                    return ((Integer) ctx.readBranchResult("app:root")) + 5;
                })
                .build();

        EomUnitSpec branchB = EomUnitSpec.builder("app:branch_b", "app", "pipe.merge")
                .mergeGroup("sum_group")
                .before(Set.of("app:sink"))
                .presetRedirects(List.of(new EomPresetRedirect("fx3d.material_test", "upstream_preset", "redirected_v2")))
                .injectionRedirects(Map.of("vanilla.item.render", "custom.item.render"))
                .relationPatches(List.of(
                        new EomRelationPatch(EomRelationOp.REPLACE_PARENT, "app:branch_a", "base_lib:cross_parent", "base_lib:alt_parent"),
                        new EomRelationPatch(EomRelationOp.LINK_EDGE, "app:branch_a", "app:sink", null, "feeds")
                ))
                .handler((ctx, proceed) -> {
                    trace.add("branchB");
                    return ((Integer) ctx.readBranchResult("app:root")) * 2;
                })
                .build();

        EomUnitSpec sinkNode = EomUnitSpec.builder("app:sink", "app", "pipe.merge")
                .handler((ctx, proceed) -> {
                    trace.add("sink");
                    int groupSum = (Integer) ctx.readGroupResult("sum_group");
                    int base = (Integer) proceed.get();
                    return groupSum + base;
                })
                .build();

        Map<String, CompiledDispatchPlan> plans = engine.registerUnitsBatch(
                List.of(crossTargetParent, altParent, missingRefChild, rootNode, branchA, branchB, sinkNode)
        );
        CompiledDispatchPlan mergePlan = plans.get("pipe.merge");

        assertTrue(mergePlan.warnings().stream().anyMatch(w -> w.contains("nonexistent:ghost_parent")));

        assertThrows(IllegalStateException.class, () ->
                EomPlanCompiler.compile(
                        "pipe.fail",
                        List.of(
                                EomUnitSpec.builder("app:strict_child", "app", "pipe.fail")
                                        .onMissingDep(EomMissingDepPolicy.FAIL)
                                        .coldParents(List.of("missing:parent"))
                                        .build()
                        )
                )
        );

        CompiledObjectGraph graph = engine.getObjectGraph();
        assertEquals(List.of("base_lib:alt_parent"), graph.parentsOf("app:branch_a"));
        assertEquals("#E89B24", graph.fieldsOf("app:branch_a").get("color"));
        assertEquals(99, graph.fieldsOf("app:branch_a").get("altPower"));
        assertTrue(graph.linksOf("app:branch_a", "feeds").contains("app:sink"));

        assertEquals("redirected_v2", EomFastGate.resolveActivePresetRedirect("fx3d.material_test", "upstream_preset"));
        assertEquals("redirected_v2", observedBridgeResolver.get().apply("fx3d.material_test", "upstream_preset"));
        assertEquals("custom.item.render", engine.resolveInjectionRedirect("vanilla.item.render"));

        EomMergeCombinator sumCombinator = (group, branches) -> {
            int sum = 0;
            for (Object v : branches.values()) {
                if (v instanceof Integer n) {
                    sum += n;
                }
            }
            return sum;
        };
        EomExecutionContext ctx = mergePlan.executeTopology(
                mergePlan.stateLayout().allocateStateArray(),
                Collections.emptyMap(),
                Map.of("sum_group", sumCombinator),
                () -> 100
        );
        assertEquals(15 + 20, ctx.readGroupResult("sum_group"));
        assertEquals(135, ctx.result());
        assertEquals("root", trace.get(0));
        assertEquals("sink", trace.get(trace.size() - 1));

        assertTrue(engine.revokeUnit("app:branch_b"));
        assertEquals("upstream_preset", EomFastGate.resolveActivePresetRedirect("fx3d.material_test", "upstream_preset"));
    }

    @Test
    void conflictArbitrationIsIndependentOfRegistrationOrderAndNormalizesBuilderCase() {
        EomUnitSpec unitA = EomUnitSpec.builder("mod_a:node_a", "mod_a", "tp.order")
                .arbitrationPriority(10)
                .conflictsWith(Set.of("MOD_B:NODE_B"))
                .build();
        EomUnitSpec unitB = EomUnitSpec.builder("mod_b:node_b", "mod_b", "tp.order")
                .arbitrationPriority(20)
                .conflictsWith(Set.of("MOD_C:NODE_C"))
                .build();
        EomUnitSpec unitC = EomUnitSpec.builder("mod_c:node_c", "mod_c", "tp.order")
                .arbitrationPriority(30)
                .before(Set.of("MOD_A:NODE_A"))
                .build();

        CompiledDispatchPlan planAsc = EomPlanCompiler.compile("tp.order", List.of(unitA, unitB, unitC));
        CompiledDispatchPlan planDesc = EomPlanCompiler.compile("tp.order", List.of(unitC, unitB, unitA));

        assertEquals(
                List.of("mod_c:node_c", "mod_a:node_a"),
                planAsc.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
        assertEquals(
                List.of("mod_c:node_c", "mod_a:node_a"),
                planDesc.orderedUnits().stream().map(EomUnitSpec::unitId).toList()
        );
        assertTrue(planAsc.rejectedUnits().stream()
                .anyMatch(r -> "mod_b:node_b".equals(r.unitId()) && "LOST_CONFLICT_ARBITRATION".equals(r.reasonCode())));
    }

    @Test
    void resettingAFaultMustPreserveTheOwnersGovernanceDenial() {
        String owner = "gate_denied_owner";
        String unit = owner + ":hook";
        String target = "gate.denied.target";
        int slot = EomFastGate.allocateOrGetSlot(unit, unit, 1, true);
        DefaultEomEngine engine = new DefaultEomEngine(false);
        EomFastGate.bindEngine(engine);
        try {
            engine.registerUnit(EomUnitSpec.builder(unit, owner, target).build());
            assertTrue(EomFastGate.isSlotActive(slot));
            engine.revokeOwner(owner);
            EomFastGate.resetSlotFaultAndSetActive(slot, true);
            assertFalse(engine.isUnitActive(target, unit));
            assertFalse(EomFastGate.isSlotActive(slot), "A denied node must remain bypassed");
        } finally {
            EomFastGate.unbindEngine(engine);
        }
    }

    @Test
    void fastGatePreservesPositiveThresholdOverZeroAndAvoidsPrematureSlotAllocation() {
        // 先同步非活跃态，再按真实 faultGroup 与自定义阈值 5 建槽，不应抢先分配孤儿槽
        EomFastGate.syncUnitActiveState("mod_x:prog/head", false);
        assertEquals(null, EomFastGate.slotIdForUnit("mod_x:prog/head"));

        int headSlot = EomFastGate.allocateOrGetSlot("mod_x:prog/head", "mod_x:prog#group:pair", 5, true);
        int tailSlot = EomFastGate.allocateOrGetSlot("mod_x:prog/tail", "mod_x:prog#group:pair", 0, true);
        assertEquals(headSlot, tailSlot);
        // 保留此前同步的 false 状态，不因 initialActive=true 被覆盖
        assertFalse(EomFastGate.isSlotActive(headSlot));

        // 恢复激活后，同组节点传入 0 阈值不得将正阈值 5 覆盖为 0（前 4 次保持开启，第 5 次熔断）
        EomFastGate.syncUnitActiveState("mod_x:prog/head", true);
        assertTrue(EomFastGate.isSlotActive(headSlot));
        for (int i = 0; i < 4; i++) {
            EomFastGate.onMethodFault(headSlot, new RuntimeException("fault " + i));
            assertTrue(EomFastGate.isSlotActive(headSlot));
        }
        EomFastGate.onMethodFault(headSlot, new RuntimeException("fault 5"));
        assertFalse(EomFastGate.isSlotActive(headSlot));
    }

    @Test
    void resetSlotFaultRestoresRevokedUnitInBoundEngineAndPersistsAcrossRecompile() {
        String unitId = "mod_reset_test:prog/hook_a";
        String target = "test.reset.target_point";
        int slot = EomFastGate.allocateOrGetSlot(unitId, "mod_reset_test:slot_a", 2, true);

        DefaultEomEngine engine = new DefaultEomEngine(false);
        EomFastGate.bindEngine(engine);
        try {
            EomUnitSpec spec = EomUnitSpec.builder(unitId, "mod_reset_test", target)
                    .scope(EomScope.COMPOSABLE)
                    .build();
            engine.registerUnit(spec);
            assertTrue(engine.isUnitActive(target, unitId));

            // 连续 2 次异常触发熔断并撤销节点
            EomFastGate.onMethodFault(slot, new RuntimeException("boom 1"));
            EomFastGate.onMethodFault(slot, new RuntimeException("boom 2"));
            assertFalse(EomFastGate.isSlotActive(slot));
            assertFalse(engine.isUnitActive(target, unitId));
            assertTrue(engine.getPlan(target).rejectedUnits().stream()
                    .anyMatch(r -> unitId.equalsIgnoreCase(r.unitId())));

            // 复位槽位必须清零计数、恢复槽位并解除底层撤销记录
            assertTrue(EomFastGate.resetSlotFaultAndSetActive(slot, true));
            assertTrue(EomFastGate.isSlotActive(slot));
            assertEquals(0, EomFastGate.faultCountForSlot(slot));
            assertTrue(engine.isUnitActive(target, unitId));

            // 触发另一次目标重编译后，已复位节点不得再次被旧撤销记录拒绝
            EomUnitSpec peer = EomUnitSpec.builder("mod_reset_test:prog/hook_b", "mod_reset_test", target)
                    .scope(EomScope.COMPOSABLE)
                    .build();
            engine.registerUnit(peer);
            assertTrue(engine.isUnitActive(target, unitId));
            assertTrue(engine.isUnitActive(target, "mod_reset_test:prog/hook_b"));
        } finally {
            EomFastGate.unbindEngine(engine);
        }
    }

    @Test
    void rejectsCrossTargetUnitIdHijackUntrustedHostSpoofAndNonPureColdFieldsAndSyncsStageBFastGate() {
        // 1. 外部 V7 Map 严禁伪造 hostBaseline 且严禁混入非纯数据对象到 coldFields
        EomUnitSpec parsed = EomV7Codec.parseUnitFromMap(
                "ext_pack",
                "spoof_unit",
                Map.of(
                        "targetPoint", "tp.stage_b",
                        "isHostBaseline", true,
                        "hostBaseline", true,
                        "coldFields", Map.of("nested", Map.of("k", "v"), "nums", List.of(1, 2, 3))
                )
        );
        assertFalse(parsed.isEffectiveHost(), "Untrusted map must never obtain hostBaseline authority");
        assertThrows(IllegalArgumentException.class, () ->
                EomV7Codec.parseUnitFromMap(
                        "ext_pack",
                        "bad_cold",
                        Map.of(
                                "targetPoint", "tp.stage_b",
                                "coldFields", Map.of("poison", new Object())
                        )
                )
        );

        // 2. 同 unitId 严禁跨 targetPoint 抢注以复活已熔断槽位；同时 Stage B 顺序秩、注入重定向与线程共享态同步到 FastGate
        DefaultEomEngine engine = new DefaultEomEngine(false);
        EomFastGate.setPrimaryEngine(engine);
        EomUnitSpec first = EomUnitSpec.builder("pack_b:u1", "pack_b", "tp.stage_b")
                .before(Set.of("pack_b:u2"))
                .injectionRedirects(Map.of("vanilla.old.hook", "pack_b.new.hook"))
                .build();
        EomUnitSpec second = EomUnitSpec.builder("pack_b:u2", "pack_b", "tp.stage_b")
                .build();
        engine.registerUnitsBatch(List.of(second, first));

        assertEquals(0, EomFastGate.getUnitOrderRank("pack_b:u1"));
        assertEquals(1, EomFastGate.getUnitOrderRank("pack_b:u2"));
        assertEquals("pack_b.new.hook", EomFastGate.resolveActiveInjectionRedirect("vanilla.old.hook"));

        EomFastGate.putSharedState("pack_b.key", 77);
        assertEquals(77, EomFastGate.getSharedState("pack_b.key"));
        EomFastGate.clearSharedState();
        assertEquals(null, EomFastGate.getSharedState("pack_b.key"));

        assertThrows(IllegalArgumentException.class, () ->
                engine.registerUnit(EomUnitSpec.builder("pack_b:u1", "pack_b", "tp.other_target").build())
        );
    }

    @Test
    void mergeCombinatorReceivesReadOnlyBranchSnapshotAndSupportsBoundExecution() {
        EomUnitSpec branchA = EomUnitSpec.builder("mig:branch_a", "mig", "tp.ro_merge")
                .mergeGroup("g1")
                .handler((ctx, proceed) -> 100)
                .build();
        EomUnitSpec branchB = EomUnitSpec.builder("mig:branch_b", "mig", "tp.ro_merge")
                .mergeGroup("g1")
                .handler((ctx, proceed) -> 122)
                .build();
        CompiledDispatchPlan plan = EomPlanCompiler.compile("tp.ro_merge", List.of(branchA, branchB));

        // 1. 显式锁定 MIG-EOM-003 只读契约：直接修改 branchResults 必须抛出 UnsupportedOperationException
        Map<String, EomMergeCombinator> mutatingCombinators = Map.of(
                "g1", (group, branches) -> {
                    branches.put("extra", 1);
                    return 222;
                }
        );
        assertThrows(
                UnsupportedOperationException.class,
                () -> plan.executeTopology(new Object[plan.stateLayout().slotCount()], Map.of(), mutatingCombinators, () -> 0),
                "branchResults passed to EomMergeCombinator must be unmodifiable (MIG-EOM-003)"
        );

        // 2. 迁移对照：通过复制到局部 LinkedHashMap 再修改，应正常返回且不污染 ctx.branchResults()
        CompiledDispatchPlan.BoundCombinators bound = plan.bindCombinators(Map.of(
                "g1", (group, branches) -> {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>(branches);
                    copy.put("extra", 1);
                    return ((Integer) copy.get("mig:branch_a")) + ((Integer) copy.get("mig:branch_b")) + ((Integer) copy.get("extra"));
                }
        ));
        EomExecutionContext boundCtx = plan.executeBoundTopology(
                new Object[plan.stateLayout().slotCount()],
                Map.of(),
                bound,
                () -> 0
        );
        assertEquals(223, boundCtx.readGroupResult("g1"));
        assertFalse(boundCtx.branchResults().containsKey("extra"), "Mutating local copy must not leak into execution branchResults");

        // 3. 保留 executeTopology(..., null, ...) 源码兼容，返回只读组映射
        EomExecutionContext nullCombinatorCtx = plan.executeTopology(
                new Object[plan.stateLayout().slotCount()],
                Map.of(),
                null,
                () -> 0
        );
        @SuppressWarnings("unchecked")
        Map<String, Object> defaultGroupMap = (Map<String, Object>) nullCombinatorCtx.readGroupResult("g1");
        assertEquals(100, defaultGroupMap.get("mig:branch_a"));
        assertEquals(122, defaultGroupMap.get("mig:branch_b"));
        assertThrows(UnsupportedOperationException.class, () -> defaultGroupMap.put("extra", 9));
    }
}
