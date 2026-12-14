// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.CompiledObjectGraph;
import dev.epiphy.objectmodel.api.CompiledObjectNode;
import dev.epiphy.objectmodel.api.EomMissingDepPolicy;
import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomRejectionRecord;
import dev.epiphy.objectmodel.api.EomRelationOp;
import dev.epiphy.objectmodel.api.EomRelationPatch;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomSovereigntyTier;
import dev.epiphy.objectmodel.api.EomStateSlotLayout;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 纯 Java 17 实现的 Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）正交双阶段编译器
 * （「阶段 A 准入仲裁」与「阶段 B DAG 执行拓扑」严格分离）。
 *
 * <p>已知边界：
 * <ul>
 *   <li>编译复杂度与同一 {@code targetPoint} 上的候选单元数及边数呈线性至平方级关系，仅限在加载、重载、权限变更或异常熔断摘除等冷路径调用；</li>
 *   <li>阶段 A 主权由真实宿主归属（{@code isEffectiveHost}）及协同等级（{@code HOST_BASELINE > OPT_IN > TARGETED > PEER > GLOBAL}）决定，
 *       非宿主模块默认 {@code COMPOSABLE} 不会越权升格为宿主，亦无法靠注册顺序抢注覆盖宿主或更高主权的槽位；</li>
 *   <li>冷路径字段多继承（支持跨 {@code targetPoint} 查找 {@code globalCatalog}）、类关系改写（{@code relationPatches}）与预设重定向在本类冷路径求值编译；
 *       {@code mergeGroup} 分组、末尾触发点预编译与非线性 DAG 汇合归约由编译产物 {@link CompiledDispatchPlan}（构造期预编译 + {@code executeTopology}/{@code executeBoundTopology}）承担；
 *       引用缺失父节点且 {@code onMissingDep != FAIL} 时显式记录 {@code [EOM][WARN]}。</li>
 * </ul>
 */
public final class EomPlanCompiler {

    private EomPlanCompiler() {}

    private record QualifiedNode(EomUnitSpec spec, EomSovereigntyTier sovereignty) {}
    private record ResolvedNodeResult(List<String> ancestors, Map<String, Object> fields) {}
    private record ColdGraphResult(CompiledObjectGraph graph, Map<String, Map<String, Object>> flattenedFields) {}

    public static CompiledDispatchPlan compile(String targetPoint, List<EomUnitSpec> candidates) {
        return compile(
                targetPoint,
                candidates,
                1,
                Collections.emptySet(),
                Collections.emptySet(),
                EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
                Collections.emptyMap()
        );
    }

    public static CompiledDispatchPlan compile(
            String targetPoint,
            List<EomUnitSpec> candidates,
            int epoch,
            Set<String> revokedOwners,
            Set<String> revokedUnitIds,
            EomTieBreakPolicy tieBreakPolicy,
            Map<String, EomUnitSpec> globalCatalog
    ) {
        return compile(targetPoint, candidates, epoch, revokedOwners, revokedUnitIds, tieBreakPolicy, globalCatalog, Set.of());
    }

    static CompiledDispatchPlan compile(
            String targetPoint,
            List<EomUnitSpec> candidates,
            int epoch,
            Set<String> revokedOwners,
            Set<String> revokedUnitIds,
            EomTieBreakPolicy tieBreakPolicy,
            Map<String, EomUnitSpec> globalCatalog,
            Set<String> faultedUnits
    ) {
        Set<String> normRevokedOwners = normalizeLowerSet(revokedOwners);
        Set<String> normRevokedUnits = normalizeLowerSet(revokedUnitIds);
        EomTieBreakPolicy effectiveTieBreak = tieBreakPolicy != null
                ? tieBreakPolicy
                : EomTieBreakPolicy.DETERMINISTIC_LEXICAL;

        List<EomRejectionRecord> rejections = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        Map<String, Integer> registrationIndex = new HashMap<>(candidates.size());
        List<EomUnitSpec> dedupCandidates = new ArrayList<>(candidates.size());
        for (EomUnitSpec c : candidates) {
            if (!c.targetPoint().equals(targetPoint)) {
                continue;
            }
            String uid = c.unitId().toLowerCase(Locale.ROOT);
            if (registrationIndex.containsKey(uid)) {
                throw new IllegalArgumentException(
                        "Duplicate EOM unitId '" + uid + "' registered on targetPoint '" + targetPoint + "'"
                );
            }
            registrationIndex.put(uid, dedupCandidates.size());
            dedupCandidates.add(c);
        }

        // ==================== Stage A: Admission & Conflict Arbitration ====================
        Set<String> hostDeniedUnits = new HashSet<>();
        Set<String> hostDeniedOwners = new HashSet<>();
        Set<String> allOptInTags = new HashSet<>();
        Set<String> presentOwners = new HashSet<>();
        for (EomUnitSpec u : dedupCandidates) {
            presentOwners.add(u.owner().toLowerCase(Locale.ROOT));
        }

        for (EomUnitSpec u : dedupCandidates) {
            String uid = u.unitId().toLowerCase(Locale.ROOT);
            String own = u.owner().toLowerCase(Locale.ROOT);
            if (normRevokedOwners.contains(own) || normRevokedUnits.contains(uid)) {
                continue;
            }
            allOptInTags.addAll(u.optInTags());
            if (u.isEffectiveHost()) {
                hostDeniedUnits.addAll(u.deniedUnits());
                hostDeniedOwners.addAll(u.deniedOwners());
            }
        }

        List<QualifiedNode> provisionalNodes = new ArrayList<>();
        Map<String, List<QualifiedNode>> isolatedGuardsBySlot = new HashMap<>();
        Map<String, List<QualifiedNode>> sealedGuardsBySlot = new HashMap<>();

        for (EomUnitSpec u : dedupCandidates) {
            String uid = u.unitId().toLowerCase(Locale.ROOT);
            String own = u.owner().toLowerCase(Locale.ROOT);

            if (normRevokedOwners.contains(own) || normRevokedUnits.contains(uid)) {
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_DENY", "REVOKED_BY_BUS",
                        "Revoked by control bus tombstone or owner denylist"
                ));
                continue;
            }
            if (faultedUnits.contains(uid)) {
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_DENY", "FAULT_TRIPPED",
                        "Runtime fault threshold reached"
                ));
                continue;
            }
            if (!u.isEffectiveHost() && (hostDeniedUnits.contains(uid) || hostDeniedOwners.contains(own))) {
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_DENY", "DENIED_BY_TARGET",
                        "Explicitly denied by target module policy"
                ));
                continue;
            }
            EomSovereigntyTier sovereignty = resolveSovereignty(
                    u, targetPoint, allOptInTags, presentOwners, rejections, warnings
            );
            if (sovereignty == null) {
                continue;
            }
            QualifiedNode qNode = new QualifiedNode(u, sovereignty);
            provisionalNodes.add(qNode);

            if (u.scope() == EomScope.ISOLATED) {
                for (String slot : u.isolatedSlots()) {
                    isolatedGuardsBySlot.computeIfAbsent(slot, k -> new ArrayList<>()).add(qNode);
                }
            }
            if (u.scope() == EomScope.COMPOSABLE) {
                for (String slot : u.sealedSlots()) {
                    sealedGuardsBySlot.computeIfAbsent(slot, k -> new ArrayList<>()).add(qNode);
                }
            }
        }

        List<QualifiedNode> stageAPassedGates = new ArrayList<>();
        for (QualifiedNode node : provisionalNodes) {
            EomUnitSpec u = node.spec();
            String own = u.owner().toLowerCase(Locale.ROOT);

            QualifiedNode isolatedGuard = null;
            String blockedIsoSlot = null;
            for (String slot : u.touchedSlots()) {
                List<QualifiedNode> guards = isolatedGuardsBySlot.get(slot);
                if (guards == null) {
                    continue;
                }
                for (QualifiedNode guard : guards) {
                    if (!guard.spec().owner().toLowerCase(Locale.ROOT).equals(own)
                            && guard.sovereignty().weight() >= node.sovereignty().weight()) {
                        isolatedGuard = guard;
                        blockedIsoSlot = slot;
                        break;
                    }
                }
                if (isolatedGuard != null) {
                    break;
                }
            }
            if (isolatedGuard != null) {
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_DENY", "ISOLATED_SLOT_PROTECTED",
                        "Touched slot '" + blockedIsoSlot + "' is isolated by '" + isolatedGuard.spec().unitId()
                                + "' (sovereignty=" + isolatedGuard.sovereignty() + ")"
                ));
                continue;
            }

            QualifiedNode sealedGuard = null;
            String blockedSealedSlot = null;
            for (String slot : u.touchedSlots()) {
                List<QualifiedNode> guards = sealedGuardsBySlot.get(slot);
                if (guards == null) {
                    continue;
                }
                for (QualifiedNode guard : guards) {
                    if (!guard.spec().owner().toLowerCase(Locale.ROOT).equals(own)
                            && guard.sovereignty().weight() >= node.sovereignty().weight()) {
                        sealedGuard = guard;
                        blockedSealedSlot = slot;
                        break;
                    }
                }
                if (sealedGuard != null) {
                    break;
                }
            }
            if (sealedGuard != null) {
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_DENY", "SEALED_SLOT_PROTECTED",
                        "Touched slot '" + blockedSealedSlot + "' is sealed by '" + sealedGuard.spec().unitId()
                                + "' (sovereignty=" + sealedGuard.sovereignty() + ")"
                ));
                continue;
            }

            stageAPassedGates.add(node);
        }

        Set<String> evictedInContest = new HashSet<>();
        Map<String, List<QualifiedNode>> bySlot = new LinkedHashMap<>();
        for (QualifiedNode node : stageAPassedGates) {
            if (node.spec().exclusiveSlot() != null) {
                bySlot.computeIfAbsent(node.spec().exclusiveSlot(), k -> new ArrayList<>()).add(node);
            }
        }

        for (Map.Entry<String, List<QualifiedNode>> entry : bySlot.entrySet()) {
            String slotName = entry.getKey();
            List<QualifiedNode> group = entry.getValue();
            if (group.size() <= 1) {
                continue;
            }
            QualifiedNode winner = group.get(0);
            for (int i = 1; i < group.size(); i++) {
                if (compareContenders(group.get(i), winner, targetPoint, effectiveTieBreak, warnings) > 0) {
                    winner = group.get(i);
                }
            }
            for (QualifiedNode cand : group) {
                String cid = cand.spec().unitId().toLowerCase(Locale.ROOT);
                if (cand != winner && evictedInContest.add(cid)) {
                    rejections.add(new EomRejectionRecord(
                            cand.spec().unitId(), cand.spec().owner(), "STAGE_A_ARBITRATION", "LOST_EXCLUSIVE_SLOT",
                            "Lost exclusiveSlot '" + slotName + "' arbitration to '" + winner.spec().unitId() + "'"
                    ));
                }
            }
        }

        List<QualifiedNode> undecided = new ArrayList<>();
        for (QualifiedNode node : stageAPassedGates) {
            if (!evictedInContest.contains(node.spec().unitId().toLowerCase(Locale.ROOT))) {
                undecided.add(node);
            }
        }
        // 按确定性基线排序，避免注册顺序影响互斥冲突子图的准入结果
        undecided.sort(
                Comparator.comparingInt((QualifiedNode q) -> q.sovereignty().weight()).reversed()
                        .thenComparingInt(q -> q.spec().intrusiveness().rank())
                        .thenComparing(Comparator.comparingInt((QualifiedNode q) -> q.spec().arbitrationPriority()).reversed())
                        .thenComparing(q -> q.spec().unitId().toLowerCase(Locale.ROOT))
        );

        while (!undecided.isEmpty()) {
            List<QualifiedNode> undefeated = new ArrayList<>();
            for (QualifiedNode cand : undecided) {
                String cid = cand.spec().unitId().toLowerCase(Locale.ROOT);
                boolean beaten = false;
                for (QualifiedNode rival : undecided) {
                    if (rival == cand) {
                        continue;
                    }
                    String rid = rival.spec().unitId().toLowerCase(Locale.ROOT);
                    if (!areMutuallyExclusive(cand.spec(), cid, rival.spec(), rid)) {
                        continue;
                    }
                    if (compareContenders(cand, rival, targetPoint, effectiveTieBreak, warnings) < 0) {
                        beaten = true;
                        break;
                    }
                }
                if (!beaten) {
                    undefeated.add(cand);
                }
            }

            // 若因非常规环形 replacesUnits 导致全员互克，取确定性排序首位打破循环
            if (undefeated.isEmpty()) {
                undefeated.add(undecided.get(0));
            }

            Set<String> roundWinners = new HashSet<>(undefeated.size());
            for (QualifiedNode w : undefeated) {
                roundWinners.add(w.spec().unitId().toLowerCase(Locale.ROOT));
            }

            List<QualifiedNode> nextUndecided = new ArrayList<>();
            for (QualifiedNode node : undecided) {
                String nid = node.spec().unitId().toLowerCase(Locale.ROOT);
                if (roundWinners.contains(nid)) {
                    continue;
                }
                QualifiedNode blockingWinner = null;
                for (QualifiedNode w : undefeated) {
                    String wid = w.spec().unitId().toLowerCase(Locale.ROOT);
                    if (areMutuallyExclusive(node.spec(), nid, w.spec(), wid)) {
                        blockingWinner = w;
                        break;
                    }
                }
                if (blockingWinner != null) {
                    evictedInContest.add(nid);
                    rejections.add(new EomRejectionRecord(
                            node.spec().unitId(), node.spec().owner(), "STAGE_A_ARBITRATION", "LOST_CONFLICT_ARBITRATION",
                            "Evicted in conflict/replacement arbitration against '" + blockingWinner.spec().unitId() + "'"
                    ));
                } else {
                    nextUndecided.add(node);
                }
            }
            undecided = nextUndecided;
        }

        // ==================== Stage B: Orthogonal DAG Execution Topology ====================
        Map<String, EomUnitSpec> survivingMap = new LinkedHashMap<>();
        for (QualifiedNode q : stageAPassedGates) {
            String uid = q.spec().unitId().toLowerCase(Locale.ROOT);
            if (!evictedInContest.contains(uid)) {
                survivingMap.put(uid, q.spec());
            }
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            Iterator<Map.Entry<String, EomUnitSpec>> iter = survivingMap.entrySet().iterator();
            while (iter.hasNext()) {
                EomUnitSpec spec = iter.next().getValue();
                List<String> missing = collectMissingDagDeps(spec, survivingMap);
                if (missing.isEmpty()) {
                    continue;
                }
                switch (spec.onMissingDep()) {
                    case FAIL -> throw new IllegalStateException(
                            "EOM Stage B missing required dependency " + missing + " for unit '"
                                    + spec.unitId() + "' on '" + targetPoint + "' (onMissingDep=FAIL)"
                    );
                    case SKIP -> {
                        iter.remove();
                        rejections.add(new EomRejectionRecord(
                                spec.unitId(), spec.owner(), "STAGE_B_MISSING_DEP", "SKIPPED_ON_MISSING_DEP",
                                "Skipped because DAG dependency " + missing + " is absent after Stage A"
                        ));
                        changed = true;
                    }
                    case DEGRADE -> {
                        // keep node and emit degrade warning after stabilization
                    }
                }
            }
        }

        for (EomUnitSpec spec : survivingMap.values()) {
            if (spec.onMissingDep() == EomMissingDepPolicy.DEGRADE) {
                List<String> missing = collectMissingDagDeps(spec, survivingMap);
                if (!missing.isEmpty()) {
                    warnings.add(
                            "[EOM][DEGRADE] Unit '" + spec.unitId() + "' dropped missing DAG edges "
                                    + missing + " on '" + targetPoint + "'"
                    );
                }
            }
        }

        Map<String, LinkedHashSet<String>> adjacency = new HashMap<>(survivingMap.size());
        Map<String, Integer> inDegree = new HashMap<>(survivingMap.size());
        for (String uid : survivingMap.keySet()) {
            adjacency.put(uid, new LinkedHashSet<>());
            inDegree.put(uid, 0);
        }

        for (Map.Entry<String, EomUnitSpec> entry : survivingMap.entrySet()) {
            String uid = entry.getKey();
            EomUnitSpec spec = entry.getValue();
            for (String b : spec.before()) {
                if (survivingMap.containsKey(b)) {
                    addDirectedEdge(uid, b, targetPoint, adjacency, inDegree);
                }
            }
            for (String a : spec.after()) {
                if (survivingMap.containsKey(a)) {
                    addDirectedEdge(a, uid, targetPoint, adjacency, inDegree);
                }
            }
            for (String ar : spec.around()) {
                if (survivingMap.containsKey(ar)) {
                    addDirectedEdge(uid, ar, targetPoint, adjacency, inDegree);
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>(
                Comparator.comparingInt(id -> registrationIndex.getOrDefault(id, Integer.MAX_VALUE))
        );
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.add(entry.getKey());
            }
        }

        List<String> orderedIds = new ArrayList<>(survivingMap.size());
        while (!ready.isEmpty()) {
            String cur = ready.poll();
            orderedIds.add(cur);
            for (String next : adjacency.get(cur)) {
                int newDeg = inDegree.get(next) - 1;
                inDegree.put(next, newDeg);
                if (newDeg == 0) {
                    ready.add(next);
                }
            }
        }

        if (orderedIds.size() != survivingMap.size()) {
            Set<String> orderedSet = new HashSet<>(orderedIds);
            List<String> cycleNodes = new ArrayList<>();
            for (String k : survivingMap.keySet()) {
                if (!orderedSet.contains(k)) {
                    cycleNodes.add(k);
                }
            }
            throw new IllegalStateException(
                    "Cyclic EOM DAG topology detected on '" + targetPoint + "' involving units: " + cycleNodes
            );
        }

        List<EomUnitSpec> finalUnits = new ArrayList<>(orderedIds.size());
        for (String id : orderedIds) {
            finalUnits.add(survivingMap.get(id));
        }

        Map<String, Set<String>> dagPredecessors = new LinkedHashMap<>(finalUnits.size());
        Map<String, Set<String>> dagSuccessors = new LinkedHashMap<>(finalUnits.size());
        for (EomUnitSpec u : finalUnits) {
            String uid = u.unitId().toLowerCase(Locale.ROOT);
            dagPredecessors.put(uid, new LinkedHashSet<>());
            dagSuccessors.put(uid, new LinkedHashSet<>());
        }
        for (Map.Entry<String, LinkedHashSet<String>> e : adjacency.entrySet()) {
            String fromUid = e.getKey();
            for (String toUid : e.getValue()) {
                Set<String> succ = dagSuccessors.get(fromUid);
                if (succ != null) {
                    succ.add(toUid);
                }
                Set<String> pred = dagPredecessors.get(toUid);
                if (pred != null) {
                    pred.add(fromUid);
                }
            }
        }

        // ==================== Cold Object Model: Cross-target MI, Class Relation Graph & Redirects ====================
        Map<String, EomUnitSpec> safeGlobal = globalCatalog != null ? globalCatalog : Collections.emptyMap();
        Map<String, EomUnitSpec> mergedCatalog = new LinkedHashMap<>(safeGlobal.size() + survivingMap.size());
        for (Map.Entry<String, EomUnitSpec> e : safeGlobal.entrySet()) {
            String normKey = e.getKey().toLowerCase(Locale.ROOT);
            String normOwn = e.getValue().owner().toLowerCase(Locale.ROOT);
            if (normRevokedOwners.contains(normOwn) || normRevokedUnits.contains(normKey)) {
                continue;
            }
            mergedCatalog.put(normKey, e.getValue());
        }
        mergedCatalog.putAll(survivingMap);

        ColdGraphResult coldResult = compileColdObjectGraph(finalUnits, mergedCatalog, warnings);
        Map<String, Map<String, String>> compiledPresetRedirects = compilePresetRedirects(finalUnits, targetPoint);
        Map<String, String> compiledInjectionRedirects = compileInjectionRedirects(finalUnits, targetPoint);

        Map<String, Integer> globalSlotKeys = new LinkedHashMap<>();
        Map<String, int[]> ownerIndices = new LinkedHashMap<>();
        for (EomUnitSpec u : finalUnits) {
            if (u.sharedStateKeys().isEmpty()) {
                continue;
            }
            int[] unitSlots = new int[u.sharedStateKeys().size()];
            int i = 0;
            for (String key : u.sharedStateKeys()) {
                int idx = globalSlotKeys.computeIfAbsent(key, k -> globalSlotKeys.size());
                unitSlots[i++] = idx;
            }
            ownerIndices.put(u.unitId(), unitSlots);
        }

        return new CompiledDispatchPlan(
                targetPoint,
                epoch,
                finalUnits,
                rejections,
                warnings,
                coldResult.flattenedFields(),
                new EomStateSlotLayout(globalSlotKeys, ownerIndices),
                dagPredecessors,
                dagSuccessors,
                coldResult.graph(),
                compiledPresetRedirects,
                compiledInjectionRedirects
        );
    }

    private static EomSovereigntyTier resolveSovereignty(
            EomUnitSpec u,
            String targetPoint,
            Set<String> allOptInTags,
            Set<String> presentOwners,
            List<EomRejectionRecord> rejections,
            List<String> warnings
    ) {
        if (u.isEffectiveHost()) {
            return EomSovereigntyTier.HOST_BASELINE;
        }
        boolean optedIn = u.exportTag() != null && allOptInTags.contains(u.exportTag());
        boolean targetedPresent = false;
        for (String tm : u.targetModules()) {
            if (presentOwners.contains(tm)) {
                targetedPresent = true;
                break;
            }
        }

        return switch (u.scope()) {
            case SCOPED -> {
                if (optedIn) {
                    yield EomSovereigntyTier.OPT_IN;
                }
                if (targetedPresent) {
                    yield EomSovereigntyTier.TARGETED;
                }
                rejections.add(new EomRejectionRecord(
                        u.unitId(), u.owner(), "STAGE_A_SCOPE", "SCOPED_NOT_MATCHED",
                        "SCOPED unit neither opted-in (tag='" + u.exportTag()
                                + "') nor matched any active targetModules (" + u.targetModules() + ")"
                ));
                yield null;
            }
            case GLOBAL -> {
                warnings.add(
                        "[EOM][WARN] Unit '" + u.unitId() + "' (owner='" + u.owner() + "') uses GLOBAL scope on '"
                                + targetPoint + "'; SCOPED or COMPOSABLE is recommended for standard cross-module composition."
                );
                yield EomSovereigntyTier.GLOBAL;
            }
            case ISOLATED, COMPOSABLE -> {
                if (optedIn) {
                    yield EomSovereigntyTier.OPT_IN;
                }
                if (targetedPresent) {
                    yield EomSovereigntyTier.TARGETED;
                }
                yield EomSovereigntyTier.PEER;
            }
        };
    }

    private static boolean areMutuallyExclusive(EomUnitSpec a, String aLowerId, EomUnitSpec b, String bLowerId) {
        return a.conflictsWith().contains(bLowerId)
                || b.conflictsWith().contains(aLowerId)
                || a.replacesUnits().contains(bLowerId)
                || b.replacesUnits().contains(aLowerId);
    }

    private static int compareContenders(
            QualifiedNode a,
            QualifiedNode b,
            String targetPoint,
            EomTieBreakPolicy tieBreakPolicy,
            List<String> warnings
    ) {
        if (a.sovereignty().weight() != b.sovereignty().weight()) {
            return Integer.compare(a.sovereignty().weight(), b.sovereignty().weight());
        }
        if (a.spec().intrusiveness().rank() != b.spec().intrusiveness().rank()) {
            String aId = a.spec().unitId().toLowerCase(Locale.ROOT);
            String bId = b.spec().unitId().toLowerCase(Locale.ROOT);
            boolean explicitReplace = a.spec().replacesUnits().contains(bId) || b.spec().replacesUnits().contains(aId);
            if (!explicitReplace) {
                return Integer.compare(b.spec().intrusiveness().rank(), a.spec().intrusiveness().rank());
            }
        }
        if (a.spec().arbitrationPriority() != b.spec().arbitrationPriority()) {
            return Integer.compare(a.spec().arbitrationPriority(), b.spec().arbitrationPriority());
        }
        if (tieBreakPolicy == EomTieBreakPolicy.FAIL_ON_TIE) {
            throw new IllegalStateException(
                    "Unresolved EOM arbitration tie on '" + targetPoint + "' between '"
                            + a.spec().unitId() + "' and '" + b.spec().unitId() + "'"
            );
        }
        warnings.add(
                "[EOM][TIE-BREAK] Deterministic lexical tie-break on '" + targetPoint + "' between '"
                        + a.spec().unitId() + "' and '" + b.spec().unitId() + "'"
        );
        return b.spec().unitId().compareTo(a.spec().unitId());
    }

    private static List<String> collectMissingDagDeps(EomUnitSpec spec, Map<String, EomUnitSpec> survivingMap) {
        Set<String> allDeps = new LinkedHashSet<>();
        allDeps.addAll(spec.before());
        allDeps.addAll(spec.after());
        allDeps.addAll(spec.around());
        if (allDeps.isEmpty()) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (String d : allDeps) {
            if (!survivingMap.containsKey(d)) {
                missing.add(d);
            }
        }
        return missing;
    }

    private static void addDirectedEdge(
            String fromUid,
            String toUid,
            String targetPoint,
            Map<String, LinkedHashSet<String>> adjacency,
            Map<String, Integer> inDegree
    ) {
        if (fromUid.equals(toUid)) {
            throw new IllegalStateException(
                    "Self-dependency cycle on EOM unit '" + fromUid + "' at '" + targetPoint + "'"
            );
        }
        LinkedHashSet<String> targets = adjacency.get(fromUid);
        if (targets.add(toUid)) {
            inDegree.put(toUid, inDegree.get(toUid) + 1);
        }
    }

    private static ColdGraphResult compileColdObjectGraph(
            List<EomUnitSpec> finalUnits,
            Map<String, EomUnitSpec> catalog,
            List<String> warnings
    ) {
        Map<String, List<String>> parentsMap = new LinkedHashMap<>();
        Map<String, Map<String, Set<String>>> linksMap = new LinkedHashMap<>();

        for (Map.Entry<String, EomUnitSpec> e : catalog.entrySet()) {
            List<String> pList = new ArrayList<>(e.getValue().coldParents().size());
            for (String p : e.getValue().coldParents()) {
                pList.add(p.trim().toLowerCase(Locale.ROOT));
            }
            parentsMap.put(e.getKey(), pList);
            linksMap.put(e.getKey(), new LinkedHashMap<>());
        }

        for (EomUnitSpec u : finalUnits) {
            for (EomRelationPatch patch : u.relationPatches()) {
                String objId = patch.targetObjectId().trim().toLowerCase(Locale.ROOT);
                List<String> parents = parentsMap.computeIfAbsent(objId, k -> new ArrayList<>());
                Map<String, Set<String>> links = linksMap.computeIfAbsent(objId, k -> new LinkedHashMap<>());
                String primary = patch.primaryRef().trim().toLowerCase(Locale.ROOT);

                switch (patch.op()) {
                    case ADD_PARENT -> {
                        Integer insertIdx = parseOptionalInt(patch.secondaryRef());
                        if (!parents.contains(primary)) {
                            if (insertIdx != null && insertIdx >= 0 && insertIdx <= parents.size()) {
                                parents.add(insertIdx, primary);
                            } else {
                                parents.add(primary);
                            }
                        }
                    }
                    case REMOVE_PARENT -> parents.remove(primary);
                    case REPLACE_PARENT -> {
                        String replacement = patch.secondaryRef().trim().toLowerCase(Locale.ROOT);
                        int idx = parents.indexOf(primary);
                        if (idx >= 0) {
                            parents.set(idx, replacement);
                        } else if (!parents.contains(replacement)) {
                            parents.add(replacement);
                        }
                    }
                    case LINK_EDGE -> {
                        String relRaw = patch.relationType().trim().toLowerCase(Locale.ROOT);
                        String relType = relRaw.isEmpty() ? "link" : relRaw;
                        links.computeIfAbsent(relType, k -> new LinkedHashSet<>()).add(primary);
                    }
                    case UNLINK_EDGE -> {
                        String relRaw = patch.relationType().trim().toLowerCase(Locale.ROOT);
                        String relType = relRaw.isEmpty() ? "link" : relRaw;
                        Set<String> targetSet = links.get(relType);
                        if (targetSet != null) {
                            targetSet.remove(primary);
                        }
                    }
                }
            }
        }

        Map<String, ResolvedNodeResult> resolvedCache = new HashMap<>();
        Map<String, CompiledObjectNode> compiledNodes = new LinkedHashMap<>();
        Set<String> targetObjectIds = new LinkedHashSet<>();

        for (EomUnitSpec u : finalUnits) {
            targetObjectIds.add(u.unitId().toLowerCase(Locale.ROOT));
            for (EomRelationPatch patch : u.relationPatches()) {
                targetObjectIds.add(patch.targetObjectId().trim().toLowerCase(Locale.ROOT));
            }
        }

        for (String uid : parentsMap.keySet()) {
            boolean hasLinks = false;
            Map<String, Set<String>> objLinks = linksMap.get(uid);
            if (objLinks != null) {
                for (Set<String> s : objLinks.values()) {
                    if (!s.isEmpty()) {
                        hasLinks = true;
                        break;
                    }
                }
            }
            if (targetObjectIds.contains(uid) || hasLinks) {
                EomUnitSpec spec = catalog.get(uid);
                EomMissingDepPolicy policy = spec != null ? spec.onMissingDep() : EomMissingDepPolicy.DEGRADE;
                ResolvedNodeResult res = resolveColdNode(
                        uid, policy, new LinkedHashSet<>(), catalog, parentsMap, resolvedCache, warnings
                );
                compiledNodes.put(uid, new CompiledObjectNode(
                        uid,
                        parentsMap.getOrDefault(uid, List.of()),
                        res.ancestors(),
                        res.fields(),
                        objLinks != null ? objLinks : Collections.emptyMap()
                ));
            }
        }

        Map<String, Map<String, Object>> flattenedFields = new LinkedHashMap<>(finalUnits.size());
        for (EomUnitSpec u : finalUnits) {
            String uid = u.unitId().toLowerCase(Locale.ROOT);
            CompiledObjectNode cn = compiledNodes.get(uid);
            flattenedFields.put(u.unitId(), cn != null ? cn.flattenedFields() : Collections.emptyMap());
        }

        return new ColdGraphResult(new CompiledObjectGraph(compiledNodes), flattenedFields);
    }

    private static ResolvedNodeResult resolveColdNode(
            String uid,
            EomMissingDepPolicy childMissingPolicy,
            Set<String> visiting,
            Map<String, EomUnitSpec> catalog,
            Map<String, List<String>> parentsMap,
            Map<String, ResolvedNodeResult> resolvedCache,
            List<String> warnings
    ) {
        ResolvedNodeResult cached = resolvedCache.get(uid);
        if (cached != null) {
            return cached;
        }
        if (!visiting.add(uid)) {
            throw new IllegalStateException("Cyclic cold multiple-inheritance chain detected involving '" + uid + "'");
        }
        try {
            EomUnitSpec spec = catalog.get(uid);
            List<String> declaredParents = parentsMap.getOrDefault(uid, List.of());
            List<String> ancestors = new ArrayList<>();
            Map<String, Object> mergedFields = new LinkedHashMap<>();

            for (String pId : declaredParents) {
                if (!catalog.containsKey(pId) && !parentsMap.containsKey(pId)) {
                    String msg = "Cold MI unit '" + uid + "' references missing/unadmitted parent '" + pId + "'";
                    if (childMissingPolicy == EomMissingDepPolicy.FAIL) {
                        throw new IllegalStateException(msg + " (onMissingDep=FAIL)");
                    }
                    warnings.add("[EOM][WARN] " + msg);
                    continue;
                }
                ResolvedNodeResult pRes = resolveColdNode(
                        pId, childMissingPolicy, visiting, catalog, parentsMap, resolvedCache, warnings
                );
                for (String a : pRes.ancestors()) {
                    if (!ancestors.contains(a)) {
                        ancestors.add(a);
                    }
                }
                if (!ancestors.contains(pId)) {
                    ancestors.add(pId);
                }
                mergedFields.putAll(pRes.fields());
            }

            if (spec != null) {
                mergedFields.putAll(spec.coldFields());
            }
            ResolvedNodeResult result = new ResolvedNodeResult(ancestors, mergedFields);
            resolvedCache.put(uid, result);
            return result;
        } finally {
            visiting.remove(uid);
        }
    }

    private static Map<String, Map<String, String>> compilePresetRedirects(
            List<EomUnitSpec> finalUnits,
            String targetPoint
    ) {
        Map<String, Map<String, String>> rawByDomain = new LinkedHashMap<>();
        for (EomUnitSpec u : finalUnits) {
            for (EomPresetRedirect r : u.presetRedirects()) {
                rawByDomain.computeIfAbsent(r.normalizedDomain(), k -> new LinkedHashMap<>())
                        .put(r.cleanFrom(), r.cleanTo());
            }
        }
        Map<String, Map<String, String>> resolvedByDomain = new LinkedHashMap<>(rawByDomain.size());
        for (Map.Entry<String, Map<String, String>> e : rawByDomain.entrySet()) {
            String domain = e.getKey();
            Map<String, String> rawMap = e.getValue();
            Map<String, String> flattened = new LinkedHashMap<>(rawMap.size());
            for (String fromKey : rawMap.keySet()) {
                String cur = fromKey;
                Set<String> visited = new LinkedHashSet<>();
                while (rawMap.containsKey(cur)) {
                    if (!visited.add(cur)) {
                        throw new IllegalStateException(
                                "Cyclic EOM preset redirect in domain '" + domain + "' on '" + targetPoint + "': " + visited
                        );
                    }
                    cur = rawMap.get(cur);
                }
                flattened.put(fromKey, cur);
            }
            resolvedByDomain.put(domain, flattened);
        }
        return resolvedByDomain;
    }

    private static Map<String, String> compileInjectionRedirects(
            List<EomUnitSpec> finalUnits,
            String targetPoint
    ) {
        Map<String, String> rawMap = new LinkedHashMap<>();
        for (EomUnitSpec u : finalUnits) {
            for (Map.Entry<String, String> e : u.injectionRedirects().entrySet()) {
                rawMap.put(e.getKey().trim(), e.getValue().trim());
            }
        }
        Map<String, String> flattened = new LinkedHashMap<>(rawMap.size());
        for (String fromKey : rawMap.keySet()) {
            String cur = fromKey;
            Set<String> visited = new LinkedHashSet<>();
            while (rawMap.containsKey(cur)) {
                if (!visited.add(cur)) {
                    throw new IllegalStateException(
                            "Cyclic EOM injection redirect on '" + targetPoint + "': " + visited
                    );
                }
                cur = rawMap.get(cur);
            }
            flattened.put(fromKey, cur);
        }
        return flattened;
    }

    private static Set<String> normalizeLowerSet(Set<String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new HashSet<>(src.size());
        for (String s : src) {
            if (s != null) {
                out.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static Integer parseOptionalInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
