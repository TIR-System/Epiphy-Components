// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.EomArbitrationRecord;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 阶段 A 支配图数学完备性行为审计（Red -> Control -> Green）：
 * 1. Condorcet 三角环在全部 3! = 6 种注册排列下产出完全同构的胜出集合（注册顺序无关）；
 * 2. 零败者幽灵（Loser Ghost）：被更强节点淘汰的节点不得提前杀掉无关第三节点；
 * 3. 对称 ISOLATED 护盾不发生同主权双杀全灭，按确定性支配关系选出胜者；
 * 4. 零幽灵护盾：已被更强节点淘汰的 ISOLATED/SEALED 节点不得继续拦截兼容节点；
 * 5. Control 对照：保留 replacesUnits 在 REWIRE 场景下的越级能力，无冲突节点正常共存。
 */
public final class StageAArbitrationAudit {

    private static final String TARGET = "minecraft.audit.stage_a";

    public static void main(String[] args) {
        List<String> failures = new ArrayList<>();
        runCheck("condorcet_cycle_order_independence", StageAArbitrationAudit::verifyCondorcetCycleOrderIndependence, failures);
        runCheck("no_loser_ghost_across_slot_and_conflict", StageAArbitrationAudit::verifyNoLoserGhost, failures);
        runCheck("symmetric_isolated_shields_no_mutual_kill", StageAArbitrationAudit::verifySymmetricIsolatedShieldsNoMutualKill, failures);
        runCheck("evicted_shield_does_not_block_compatible_peer", StageAArbitrationAudit::verifyNoGhostShield, failures);
        runCheck("control_rewire_replace_and_composable_coexistence", StageAArbitrationAudit::verifyControls, failures);

        if (!failures.isEmpty()) {
            throw new AssertionError("StageAArbitrationAudit failed (" + failures.size() + "):\n  - "
                    + String.join("\n  - ", failures));
        }
        System.out.println("StageAArbitrationAudit PASSED (5 checks)");
    }

    private static void runCheck(String name, Runnable check, List<String> failures) {
        try {
            check.run();
        } catch (Throwable t) {
            failures.add(name + ": " + t.getMessage());
        }
    }

    private static void verifyCondorcetCycleOrderIndependence() {
        // 同主权 PEER：A(OBSERVE, prio=10) > B(APPEND, prio=20) > C(REPLACE, prio=30, replaces=[A]) > A
        EomUnitSpec a = EomUnitSpec.builder("mod_a:unit_a", "mod_a", TARGET)
                .intrusiveness(EomIntrusiveness.OBSERVE)
                .arbitrationPriority(10)
                .exclusiveSlot("slot.ring")
                .build();
        EomUnitSpec b = EomUnitSpec.builder("mod_b:unit_b", "mod_b", TARGET)
                .intrusiveness(EomIntrusiveness.APPEND)
                .arbitrationPriority(20)
                .exclusiveSlot("slot.ring")
                .build();
        EomUnitSpec c = EomUnitSpec.builder("mod_c:unit_c", "mod_c", TARGET)
                .intrusiveness(EomIntrusiveness.REPLACE)
                .arbitrationPriority(30)
                .exclusiveSlot("slot.ring")
                .replacesUnits(Set.of("mod_a:unit_a"))
                .build();

        List<List<EomUnitSpec>> perms = List.of(
                List.of(a, b, c),
                List.of(a, c, b),
                List.of(b, a, c),
                List.of(b, c, a),
                List.of(c, a, b),
                List.of(c, b, a)
        );
        Set<Set<String>> distinctWinners = new LinkedHashSet<>();
        for (List<EomUnitSpec> perm : perms) {
            CompiledDispatchPlan plan = compile(perm);
            Set<String> winners = plan.orderedUnits().stream()
                    .map(EomUnitSpec::unitId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (winners.size() != 1) {
                throw new AssertionError("Expected exactly 1 winner in exclusiveSlot Condorcet cycle, got " + winners);
            }
            boolean hasCycleBreakRecord = plan.arbitrationTrace().stream().anyMatch(EomArbitrationRecord::cycleBroken);
            if (!hasCycleBreakRecord) {
                throw new AssertionError("Expected white-box arbitrationTrace to record SCC cycleBroken=true");
            }
            if (plan.arbitrationTrace().size() != 3) {
                throw new AssertionError("Expected arbitrationTrace to cover all 3 contenders, got " + plan.arbitrationTrace().size());
            }
            distinctWinners.add(winners);
        }
        if (distinctWinners.size() != 1) {
            throw new AssertionError("Order-dependent arbitration across 6 permutations of Condorcet cycle: " + distinctWinners);
        }
    }

    private static void verifyNoLoserGhost() {
        // A 与 B 共用 exclusiveSlot("slot.x") 且 A 支配 B；
        // C 与 A 冲突且 C 支配 A，但 C 与 B 毫无冲突。
        // 正确核解：{C, B}（A 既然被 C 淘汰，不得留下败者幽灵把 B 也带走）。
        EomUnitSpec a = EomUnitSpec.builder("mod_a:a", "mod_a", TARGET)
                .intrusiveness(EomIntrusiveness.OBSERVE)
                .arbitrationPriority(50)
                .exclusiveSlot("slot.x")
                .build();
        EomUnitSpec b = EomUnitSpec.builder("mod_b:b", "mod_b", TARGET)
                .intrusiveness(EomIntrusiveness.APPEND)
                .arbitrationPriority(10)
                .exclusiveSlot("slot.x")
                .build();
        EomUnitSpec c = EomUnitSpec.builder("mod_c:c", "mod_c", TARGET)
                .hostBaseline(true)
                .intrusiveness(EomIntrusiveness.OBSERVE)
                .arbitrationPriority(100)
                .conflictsWith(Set.of("mod_a:a"))
                .build();

        CompiledDispatchPlan plan = compile(List.of(a, b, c));
        Set<String> winners = plan.orderedUnits().stream()
                .map(EomUnitSpec::unitId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> expected = Set.of("mod_c:c", "mod_b:b");
        if (!winners.equals(expected)) {
            throw new AssertionError("Loser ghost detected! Expected " + expected + " but got " + winners);
        }
        EomArbitrationRecord aTrace = plan.arbitrationTrace().stream()
                .filter(r -> r.unitId().equals("mod_a:a"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing arbitrationTrace for mod_a:a"));
        if (!"REJECTED".equals(aTrace.outcome()) || !"mod_c:c".equals(aTrace.dominatedByUnitId())) {
            throw new AssertionError("Expected mod_a:a rejected by mod_c:c in arbitrationTrace, got " + aTrace);
        }
    }

    private static void verifySymmetricIsolatedShieldsNoMutualKill() {
        // 同主权不同 owner 的两个 ISOLATED 节点争用同一 isolatedSlot，必须确定性决出胜者，不得双杀全灭
        EomUnitSpec i1 = EomUnitSpec.builder("mod_1:iso_high", "mod_1", TARGET)
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("slot.iso"))
                .touchedSlots(Set.of("slot.iso"))
                .arbitrationPriority(80)
                .build();
        EomUnitSpec i2 = EomUnitSpec.builder("mod_2:iso_low", "mod_2", TARGET)
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("slot.iso"))
                .touchedSlots(Set.of("slot.iso"))
                .arbitrationPriority(20)
                .build();

        CompiledDispatchPlan plan = compile(List.of(i1, i2));
        Set<String> winners = plan.orderedUnits().stream()
                .map(EomUnitSpec::unitId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!winners.equals(Set.of("mod_1:iso_high"))) {
            throw new AssertionError("Symmetric ISOLATED shields must yield deterministic winner [mod_1:iso_high], got " + winners);
        }
    }

    private static void verifyNoGhostShield() {
        // S 声明 ISOLATED 护盾保护 slot.shield，但 S 被宿主 T 淘汰；
        // P 访问 slot.shield 且与 T 兼容，S 被淘汰后不得遗留幽灵护盾阻挡 P。
        EomUnitSpec s = EomUnitSpec.builder("mod_s:shield", "mod_s", TARGET)
                .scope(EomScope.ISOLATED)
                .isolatedSlots(Set.of("slot.shield"))
                .touchedSlots(Set.of("slot.shield"))
                .arbitrationPriority(10)
                .build();
        EomUnitSpec t = EomUnitSpec.builder("mod_t:host", "mod_t", TARGET)
                .hostBaseline(true)
                .conflictsWith(Set.of("mod_s:shield"))
                .build();
        EomUnitSpec p = EomUnitSpec.builder("mod_p:peer", "mod_p", TARGET)
                .scope(EomScope.COMPOSABLE)
                .touchedSlots(Set.of("slot.shield"))
                .build();

        CompiledDispatchPlan plan = compile(List.of(s, t, p));
        Set<String> winners = plan.orderedUnits().stream()
                .map(EomUnitSpec::unitId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> expected = Set.of("mod_t:host", "mod_p:peer");
        if (!winners.equals(expected)) {
            throw new AssertionError("Ghost shield detected! Expected " + expected + " but got " + winners);
        }
    }

    private static void verifyControls() {
        // Control 1: REWIRE + replacesUnits 越级替换温和 OBSERVE（同主权高权重）
        EomUnitSpec observer = EomUnitSpec.builder("mod_obs:obs", "mod_obs", TARGET)
                .intrusiveness(EomIntrusiveness.OBSERVE)
                .arbitrationPriority(10)
                .build();
        EomUnitSpec rewire = EomUnitSpec.builder("mod_rw:rw", "mod_rw", TARGET)
                .intrusiveness(EomIntrusiveness.REWIRE)
                .arbitrationPriority(50)
                .replacesUnits(Set.of("mod_obs:obs"))
                .build();
        CompiledDispatchPlan rewirePlan = compile(List.of(observer, rewire));
        Set<String> rewireWinners = rewirePlan.orderedUnits().stream()
                .map(EomUnitSpec::unitId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!rewireWinners.equals(Set.of("mod_rw:rw"))) {
            throw new AssertionError("Control failed: REWIRE with replacesUnits must beat lower-priority OBSERVE, got " + rewireWinners);
        }

        // Control 2: 无冲突 COMPOSABLE 节点正常共存
        EomUnitSpec p1 = EomUnitSpec.builder("mod_x:p1", "mod_x", TARGET).build();
        EomUnitSpec p2 = EomUnitSpec.builder("mod_y:p2", "mod_y", TARGET).build();
        CompiledDispatchPlan coPlan = compile(List.of(p1, p2));
        if (coPlan.orderedUnits().size() != 2) {
            throw new AssertionError("Control failed: compatible COMPOSABLE units must coexist, got " + coPlan.orderedUnits().size());
        }
    }

    private static CompiledDispatchPlan compile(List<EomUnitSpec> specs) {
        return EomPlanCompiler.compile(TARGET, specs);
    }
}
