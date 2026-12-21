// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.CompiledObjectGraph;
import dev.epiphy.objectmodel.api.CompiledObjectNode;
import dev.epiphy.objectmodel.api.EomEngineSpi;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link EomEngineSpi} 的纯 Java 17 默认运行期实现：维护不可变 {@code volatile} 快照，支持无锁激活查询与连续异常单节点热摘除。
 *
 * <p>已知边界：
 * <ul>
 *   <li>{@link #isUnitActive(String, String)} 为无锁读取快照，撤销或异常熔断后在下一次进入跳板时生效，不强行中断正在栈帧中执行的调用；</li>
 *   <li>预设重定向、注入点重定义与冷对象图会在任意目标点重编译后同步刷新全局只读视图；本引擎不依赖任何外部总线或核心模块即可独立运行。</li>
 * </ul>
 */
public final class DefaultEomEngine implements EomEngineSpi {

    private final EomTieBreakPolicy tieBreakPolicy;
    private final Object lock = new Object();
    private final AtomicInteger epochCounter = new AtomicInteger(1);
    private final Map<String, Map<String, EomUnitSpec>> unitsByTarget = new LinkedHashMap<>();
    private final Map<String, String> unitIdToTarget = new LinkedHashMap<>();
    private final Set<String> revokedOwners = new LinkedHashSet<>();
    private final Set<String> revokedUnits = new LinkedHashSet<>();
    private final Set<String> faultedUnits = new LinkedHashSet<>();
    private final ConcurrentHashMap<String, AtomicInteger> faultCounts = new ConcurrentHashMap<>();

    private record EngineRuntimeView(
            Map<String, CompiledDispatchPlan> compiledSnapshots,
            Map<String, Map<String, String>> globalPresetRedirects,
            Map<String, String> globalInjectionRedirects,
            CompiledObjectGraph globalObjectGraph
    ) {
        static final EngineRuntimeView EMPTY = new EngineRuntimeView(
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                CompiledObjectGraph.EMPTY
        );
    }

    private volatile EngineRuntimeView runtimeView = EngineRuntimeView.EMPTY;

    public DefaultEomEngine() {
        this(EomTieBreakPolicy.DETERMINISTIC_LEXICAL, true);
    }

    public DefaultEomEngine(boolean bindFastGateOnInit) {
        this(EomTieBreakPolicy.DETERMINISTIC_LEXICAL, bindFastGateOnInit);
    }

    public DefaultEomEngine(EomTieBreakPolicy tieBreakPolicy, boolean bindFastGateOnInit) {
        this.tieBreakPolicy = tieBreakPolicy != null ? tieBreakPolicy : EomTieBreakPolicy.DETERMINISTIC_LEXICAL;
        if (bindFastGateOnInit) {
            EomFastGate.ensureClasspathDescriptorsLoaded();
            EomFastGate.bindEngine(this);
        }
    }

    @Override
    public CompiledDispatchPlan registerUnit(EomUnitSpec unit) {
        return registerUnitsBatch(List.of(unit)).get(unit.targetPoint());
    }

    @Override
    public Map<String, CompiledDispatchPlan> registerUnitsBatch(List<EomUnitSpec> units) {
        synchronized (lock) {
            if (units.isEmpty()) {
                return Collections.emptyMap();
            }
            Set<String> affected = new LinkedHashSet<>();
            Map<String, String> batchTargets = new LinkedHashMap<>();
            for (EomUnitSpec u : units) {
                String uid = u.unitId().toLowerCase(Locale.ROOT);
                String existingTarget = batchTargets.getOrDefault(uid, unitIdToTarget.get(uid));
                if (existingTarget != null && !existingTarget.equals(u.targetPoint())) {
                    throw new IllegalArgumentException(
                            "EOM unitId '" + uid + "' is already bound to targetPoint '" + existingTarget
                                    + "' and cannot be rebound to '" + u.targetPoint() + "'"
                    );
                }
                batchTargets.put(uid, u.targetPoint());
            }

            Map<String, Map<String, EomUnitSpec>> candidateUnits = copyUnitsByTarget(unitsByTarget);
            Set<String> candidateRevokedUnits = new LinkedHashSet<>(revokedUnits);
            Set<String> candidateFaultedUnits = new LinkedHashSet<>(faultedUnits);
            for (EomUnitSpec u : units) {
                String uid = u.unitId().toLowerCase(Locale.ROOT);
                candidateRevokedUnits.remove(uid);
                candidateFaultedUnits.remove(uid);
                candidateUnits.computeIfAbsent(u.targetPoint(), k -> new LinkedHashMap<>()).put(uid, u);
                affected.add(u.targetPoint());
            }

            CompilationStageResult staged = compileCandidateStateLocked(
                    candidateUnits, revokedOwners, candidateRevokedUnits, candidateFaultedUnits
            );

            // 仅在全部目标点编译成功后原子提交目录、故障/撤销状态与 FastGate
            unitsByTarget.clear();
            unitsByTarget.putAll(candidateUnits);
            unitIdToTarget.putAll(batchTargets);
            revokedUnits.clear();
            revokedUnits.addAll(candidateRevokedUnits);
            faultedUnits.clear();
            faultedUnits.addAll(candidateFaultedUnits);
            for (String uid : batchTargets.keySet()) {
                faultCounts.remove(uid);
            }
            commitCompiledStateLocked(staged, unitsByTarget, batchTargets.keySet());

            Map<String, CompiledDispatchPlan> out = new LinkedHashMap<>();
            for (String tp : affected) {
                CompiledDispatchPlan plan = staged.runtimeView().compiledSnapshots().get(tp);
                if (plan != null) {
                    out.put(tp, plan);
                }
            }
            return out;
        }
    }

    @Override
    public CompiledDispatchPlan registerUnitFromMap(String defaultOwner, String rawId, Map<?, ?> raw) {
        EomUnitSpec spec = EomV7Codec.parseUnitFromMap(defaultOwner, rawId, raw);
        return registerUnit(spec);
    }

    @Override
    public boolean revokeUnit(String unitId) {
        return markUnitUnavailable(unitId, revokedUnits);
    }

    @Override
    public void tripUnit(String unitId) {
        markUnitUnavailable(unitId, faultedUnits);
    }

    private boolean markUnitUnavailable(String unitId, Set<String> reason) {
        synchronized (lock) {
            String uid = unitId.trim().toLowerCase(Locale.ROOT);
            if (uid.isEmpty() || reason.contains(uid)) {
                return false;
            }
            boolean affected = unitIdToTarget.containsKey(uid);
            if (!affected) {
                reason.add(uid);
                return false;
            }
            Set<String> candidateRevokedUnits = new LinkedHashSet<>(revokedUnits);
            Set<String> candidateFaultedUnits = new LinkedHashSet<>(faultedUnits);
            if (reason == revokedUnits) {
                candidateRevokedUnits.add(uid);
            } else {
                candidateFaultedUnits.add(uid);
            }
            CompilationStageResult staged = compileCandidateStateLocked(
                    unitsByTarget, revokedOwners, candidateRevokedUnits, candidateFaultedUnits
            );
            reason.add(uid);
            commitCompiledStateLocked(staged, unitsByTarget, Collections.emptySet());
            return true;
        }
    }

    @Override
    public boolean resetUnitFault(String unitId) {
        if (unitId == null) {
            return false;
        }
        synchronized (lock) {
            String uid = unitId.trim().toLowerCase(Locale.ROOT);
            if (uid.isEmpty()) {
                return false;
            }
            boolean wasFaulted = faultedUnits.contains(uid);
            boolean exists = unitIdToTarget.containsKey(uid);
            if (wasFaulted && exists) {
                Set<String> candidateFaultedUnits = new LinkedHashSet<>(faultedUnits);
                candidateFaultedUnits.remove(uid);
                CompilationStageResult staged = compileCandidateStateLocked(
                        unitsByTarget, revokedOwners, revokedUnits, candidateFaultedUnits
                );
                faultedUnits.remove(uid);
                faultCounts.remove(uid);
                commitCompiledStateLocked(staged, unitsByTarget, Set.of(uid));
                return true;
            }
            faultedUnits.remove(uid);
            faultCounts.remove(uid);
            return wasFaulted;
        }
    }

    @Override
    public int revokeOwner(String owner) {
        synchronized (lock) {
            String own = owner.trim().toLowerCase(Locale.ROOT);
            if (own.isEmpty()) {
                return 0;
            }
            int recompiledCount = 0;
            for (Map<String, EomUnitSpec> bucket : unitsByTarget.values()) {
                boolean hasOwner = false;
                for (EomUnitSpec s : bucket.values()) {
                    if (s.owner().toLowerCase(Locale.ROOT).equals(own)) {
                        hasOwner = true;
                        break;
                    }
                }
                if (hasOwner) {
                    recompiledCount++;
                }
            }
            if (recompiledCount > 0) {
                Set<String> candidateRevokedOwners = new LinkedHashSet<>(revokedOwners);
                candidateRevokedOwners.add(own);
                CompilationStageResult staged = compileCandidateStateLocked(
                        unitsByTarget, candidateRevokedOwners, revokedUnits, faultedUnits
                );
                revokedOwners.add(own);
                commitCompiledStateLocked(staged, unitsByTarget, Collections.emptySet());
            } else {
                revokedOwners.add(own);
            }
            return recompiledCount;
        }
    }

    @Override
    public boolean recordUnitRuntimeFault(String unitId, int tripThreshold) {
        String uid = unitId.trim().toLowerCase(Locale.ROOT);
        int threshold = Math.max(1, tripThreshold);
        int count = faultCounts.computeIfAbsent(uid, k -> new AtomicInteger(0)).incrementAndGet();
        if (count >= threshold) {
            return markUnitUnavailable(uid, faultedUnits);
        }
        return false;
    }

    @Override
    public boolean isUnitActive(String targetPoint, String unitId) {
        CompiledDispatchPlan plan = runtimeView.compiledSnapshots().get(targetPoint);
        return plan != null && plan.containsAdmittedUnit(unitId);
    }

    @Override
    public CompiledDispatchPlan getPlan(String targetPoint) {
        return runtimeView.compiledSnapshots().get(targetPoint);
    }

    @Override
    public Map<String, Map<String, Object>> exportAllDecisionTrees() {
        Map<String, CompiledDispatchPlan> snap = runtimeView.compiledSnapshots();
        Map<String, Map<String, Object>> out = new LinkedHashMap<>(snap.size());
        for (Map.Entry<String, CompiledDispatchPlan> e : snap.entrySet()) {
            out.put(e.getKey(), e.getValue().toDecisionTreeMap());
        }
        return out;
    }

    @Override
    public Map<String, CompiledDispatchPlan> exportAllPlans() {
        return runtimeView.compiledSnapshots();
    }

    @Override
    public String resolvePresetRedirect(String domain, String presetId) {
        Map<String, String> domainMap = runtimeView.globalPresetRedirects().get(domain.trim().toLowerCase(Locale.ROOT));
        if (domainMap == null) {
            return presetId;
        }
        String redirected = domainMap.get(presetId.trim());
        return redirected != null ? redirected : presetId;
    }

    @Override
    public String resolveInjectionRedirect(String targetPoint) {
        String clean = targetPoint.trim();
        String redirected = runtimeView.globalInjectionRedirects().get(clean);
        return redirected != null ? redirected : clean;
    }

    @Override
    public CompiledObjectGraph getObjectGraph() {
        return runtimeView.globalObjectGraph();
    }

    private record CompilationStageResult(
            EngineRuntimeView runtimeView,
            int nextEpoch
    ) {}

    private static Map<String, Map<String, EomUnitSpec>> copyUnitsByTarget(
            Map<String, Map<String, EomUnitSpec>> source
    ) {
        Map<String, Map<String, EomUnitSpec>> copy = new LinkedHashMap<>(source.size() * 2 + 1);
        for (Map.Entry<String, Map<String, EomUnitSpec>> e : source.entrySet()) {
            copy.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        return copy;
    }

    private static Map<String, EomUnitSpec> buildGlobalCatalog(
            Map<String, Map<String, EomUnitSpec>> candidateUnits,
            Set<String> candidateRevokedOwners,
            Set<String> candidateRevokedUnits,
            Set<String> candidateFaultedUnits
    ) {
        Map<String, EomUnitSpec> catalog = new LinkedHashMap<>();
        for (Map<String, EomUnitSpec> bucket : candidateUnits.values()) {
            for (Map.Entry<String, EomUnitSpec> e : bucket.entrySet()) {
                String uid = e.getKey();
                EomUnitSpec spec = e.getValue();
                String own = spec.owner().toLowerCase(Locale.ROOT);
                if (!candidateRevokedOwners.contains(own)
                        && !candidateRevokedUnits.contains(uid)
                        && !candidateFaultedUnits.contains(uid)) {
                    catalog.put(uid, spec);
                }
            }
        }
        return catalog;
    }

    private CompilationStageResult compileCandidateStateLocked(
            Map<String, Map<String, EomUnitSpec>> candidateUnits,
            Set<String> candidateRevokedOwners,
            Set<String> candidateRevokedUnits,
            Set<String> candidateFaultedUnits
    ) {
        Map<String, EomUnitSpec> globalCatalog = buildGlobalCatalog(
                candidateUnits, candidateRevokedOwners, candidateRevokedUnits, candidateFaultedUnits
        );
        Map<String, CompiledDispatchPlan> nextMap = new LinkedHashMap<>(candidateUnits.size() * 2 + 1);
        int workingEpoch = epochCounter.get();
        for (Map.Entry<String, Map<String, EomUnitSpec>> entry : candidateUnits.entrySet()) {
            String targetPoint = entry.getKey();
            Map<String, EomUnitSpec> bucket = entry.getValue();
            List<EomUnitSpec> candidates = bucket != null ? new ArrayList<>(bucket.values()) : List.of();
            CompiledDispatchPlan plan = EomPlanCompiler.compile(
                    targetPoint,
                    candidates,
                    ++workingEpoch,
                    candidateRevokedOwners,
                    candidateRevokedUnits,
                    tieBreakPolicy,
                    globalCatalog,
                    candidateFaultedUnits
            );
            nextMap.put(targetPoint, plan);
        }

        Map<String, CompiledDispatchPlan> frozenPlans = Collections.unmodifiableMap(nextMap);
        Map<String, Map<String, String>> rawPresetsByDomain = new LinkedHashMap<>();
        Map<String, String> rawInjections = new LinkedHashMap<>();
        Map<String, CompiledObjectNode> mergedNodes = new LinkedHashMap<>();
        // 基于各目标点已准入单元的原始声明执行全局冲突检测，避免局部提前展平导致相同原始声明误判冲突
        for (CompiledDispatchPlan plan : frozenPlans.values()) {
            for (EomUnitSpec unit : plan.orderedUnits()) {
                for (dev.epiphy.objectmodel.api.EomPresetRedirect r : unit.presetRedirects()) {
                    String domain = r.normalizedDomain();
                    Map<String, String> domainMap = rawPresetsByDomain.computeIfAbsent(domain, k -> new LinkedHashMap<>());
                    String from = r.cleanFrom();
                    String to = r.cleanTo();
                    String prev = domainMap.putIfAbsent(from, to);
                    if (prev != null && !prev.equals(to)) {
                        throw new IllegalStateException(
                                "Conflicting cross-target EOM preset redirect in domain '" + domain
                                        + "' for '" + from + "': '" + prev + "' vs '" + to + "'"
                        );
                    }
                }
                for (Map.Entry<String, String> ie : unit.injectionRedirects().entrySet()) {
                    String from = ie.getKey().trim();
                    String to = ie.getValue().trim();
                    String prev = rawInjections.putIfAbsent(from, to);
                    if (prev != null && !prev.equals(to)) {
                        throw new IllegalStateException(
                                "Conflicting cross-target EOM injection redirect for '" + from
                                        + "': '" + prev + "' vs '" + to + "'"
                        );
                    }
                }
            }
            mergedNodes.putAll(plan.objectGraph().nodes());
        }
        Map<String, Map<String, String>> frozenPresets = new LinkedHashMap<>(rawPresetsByDomain.size());
        for (Map.Entry<String, Map<String, String>> e : rawPresetsByDomain.entrySet()) {
            String domain = e.getKey();
            Map<String, String> flattenedDomain = EomPlanCompiler.flattenRedirectMap(
                    e.getValue(),
                    "Cyclic cross-target EOM preset redirect in domain '" + domain + "': "
            );
            frozenPresets.put(domain, Collections.unmodifiableMap(flattenedDomain));
        }
        Map<String, String> flattenedInjections = Collections.unmodifiableMap(
                EomPlanCompiler.flattenRedirectMap(
                        rawInjections,
                        "Cyclic cross-target EOM injection redirect: "
                )
        );
        EngineRuntimeView nextView = new EngineRuntimeView(
                frozenPlans,
                Collections.unmodifiableMap(frozenPresets),
                flattenedInjections,
                new CompiledObjectGraph(mergedNodes)
        );
        return new CompilationStageResult(nextView, workingEpoch);
    }

    private void commitCompiledStateLocked(
            CompilationStageResult stage,
            Map<String, Map<String, EomUnitSpec>> committedUnits,
            Set<String> resetFaultUnitIds
    ) {
        EngineRuntimeView nextView = stage.runtimeView();
        Map<String, Boolean> unitActive = new LinkedHashMap<>();
        Map<String, Integer> unitRanks = new LinkedHashMap<>();
        for (Map.Entry<String, CompiledDispatchPlan> entry : nextView.compiledSnapshots().entrySet()) {
            String targetPoint = entry.getKey();
            CompiledDispatchPlan plan = entry.getValue();
            Map<String, EomUnitSpec> bucket = committedUnits.get(targetPoint);
            if (bucket != null) {
                for (EomUnitSpec cand : bucket.values()) {
                    boolean admitted = plan.containsAdmittedUnit(cand.unitId());
                    unitActive.put(cand.unitId(), admitted);
                    if (!admitted) {
                        unitRanks.put(cand.unitId(), -1);
                    }
                }
            }
            int rank = 0;
            for (EomUnitSpec ordered : plan.orderedUnits()) {
                unitRanks.put(ordered.unitId(), rank++);
            }
        }

        // 仅当前主发布引擎才允许更新全局 FastGate 快照；失去发布权的旧引擎仅维护自身状态
        EomFastGate.syncBatchForEngine(this, unitActive, unitRanks, nextView.globalInjectionRedirects(), resetFaultUnitIds);
        epochCounter.set(stage.nextEpoch());
        runtimeView = nextView;
    }
}
