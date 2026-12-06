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

    private volatile Map<String, CompiledDispatchPlan> compiledSnapshots = Collections.emptyMap();
    private volatile Map<String, Map<String, String>> globalPresetRedirects = Collections.emptyMap();
    private volatile Map<String, String> globalInjectionRedirects = Collections.emptyMap();
    private volatile CompiledObjectGraph globalObjectGraph = CompiledObjectGraph.EMPTY;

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
        synchronized (lock) {
            String uid = unit.unitId().toLowerCase(Locale.ROOT);
            String existingTarget = unitIdToTarget.get(uid);
            if (existingTarget != null && !existingTarget.equals(unit.targetPoint())) {
                throw new IllegalArgumentException(
                        "EOM unitId '" + uid + "' is already bound to targetPoint '" + existingTarget
                                + "' and cannot be rebound to '" + unit.targetPoint() + "'"
                );
            }
            faultCounts.remove(uid);
            faultedUnits.remove(uid);
            revokedUnits.remove(uid);
            unitIdToTarget.put(uid, unit.targetPoint());
            unitsByTarget.computeIfAbsent(unit.targetPoint(), k -> new LinkedHashMap<>()).put(uid, unit);
            return recompileAllAffectedLocked(unit.targetPoint());
        }
    }

    @Override
    public Map<String, CompiledDispatchPlan> registerUnitsBatch(List<EomUnitSpec> units) {
        synchronized (lock) {
            Set<String> affected = new LinkedHashSet<>();
            for (EomUnitSpec u : units) {
                String uid = u.unitId().toLowerCase(Locale.ROOT);
                String existingTarget = unitIdToTarget.get(uid);
                if (existingTarget != null && !existingTarget.equals(u.targetPoint())) {
                    throw new IllegalArgumentException(
                            "EOM unitId '" + uid + "' is already bound to targetPoint '" + existingTarget
                                    + "' and cannot be rebound to '" + u.targetPoint() + "'"
                    );
                }
            }
            for (EomUnitSpec u : units) {
                String uid = u.unitId().toLowerCase(Locale.ROOT);
                faultCounts.remove(uid);
                faultedUnits.remove(uid);
                revokedUnits.remove(uid);
                unitIdToTarget.put(uid, u.targetPoint());
                unitsByTarget.computeIfAbsent(u.targetPoint(), k -> new LinkedHashMap<>()).put(uid, u);
                affected.add(u.targetPoint());
            }
            Map<String, CompiledDispatchPlan> out = new LinkedHashMap<>();
            for (String tp : new ArrayList<>(unitsByTarget.keySet())) {
                CompiledDispatchPlan plan = recompileTargetLocked(tp);
                if (affected.contains(tp)) {
                    out.put(tp, plan);
                }
            }
            rebuildGlobalAggregatesLocked();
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
            if (uid.isEmpty()) {
                return false;
            }
            if (!reason.add(uid)) return false;
            boolean affected = false;
            for (Map<String, EomUnitSpec> bucket : unitsByTarget.values()) {
                if (bucket.containsKey(uid)) {
                    affected = true;
                }
            }
            if (affected) {
                for (String tp : new ArrayList<>(unitsByTarget.keySet())) {
                    recompileTargetLocked(tp);
                }
                rebuildGlobalAggregatesLocked();
            }
            return affected;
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
            boolean wasRevoked = faultedUnits.remove(uid);
            faultCounts.remove(uid);
            boolean exists = false;
            for (Map<String, EomUnitSpec> bucket : unitsByTarget.values()) {
                if (bucket.containsKey(uid)) {
                    exists = true;
                    break;
                }
            }
            if (wasRevoked && exists) {
                for (String tp : new ArrayList<>(unitsByTarget.keySet())) {
                    recompileTargetLocked(tp);
                }
                rebuildGlobalAggregatesLocked();
            }
            return wasRevoked;
        }
    }

    @Override
    public int revokeOwner(String owner) {
        synchronized (lock) {
            String own = owner.trim().toLowerCase(Locale.ROOT);
            if (own.isEmpty()) {
                return 0;
            }
            revokedOwners.add(own);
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
                for (String tp : new ArrayList<>(unitsByTarget.keySet())) {
                    recompileTargetLocked(tp);
                }
                rebuildGlobalAggregatesLocked();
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
        CompiledDispatchPlan plan = compiledSnapshots.get(targetPoint);
        return plan != null && plan.containsAdmittedUnit(unitId);
    }

    @Override
    public CompiledDispatchPlan getPlan(String targetPoint) {
        return compiledSnapshots.get(targetPoint);
    }

    @Override
    public Map<String, Map<String, Object>> exportAllDecisionTrees() {
        Map<String, CompiledDispatchPlan> snap = compiledSnapshots;
        Map<String, Map<String, Object>> out = new LinkedHashMap<>(snap.size());
        for (Map.Entry<String, CompiledDispatchPlan> e : snap.entrySet()) {
            out.put(e.getKey(), e.getValue().toDecisionTreeMap());
        }
        return out;
    }

    @Override
    public Map<String, CompiledDispatchPlan> exportAllPlans() {
        return compiledSnapshots;
    }

    @Override
    public String resolvePresetRedirect(String domain, String presetId) {
        Map<String, String> domainMap = globalPresetRedirects.get(domain.trim().toLowerCase(Locale.ROOT));
        if (domainMap == null) {
            return presetId;
        }
        String redirected = domainMap.get(presetId.trim());
        return redirected != null ? redirected : presetId;
    }

    @Override
    public String resolveInjectionRedirect(String targetPoint) {
        String clean = targetPoint.trim();
        String redirected = globalInjectionRedirects.get(clean);
        return redirected != null ? redirected : clean;
    }

    @Override
    public CompiledObjectGraph getObjectGraph() {
        return globalObjectGraph;
    }

    private Map<String, EomUnitSpec> buildGlobalCatalogLocked() {
        Map<String, EomUnitSpec> catalog = new LinkedHashMap<>();
        for (Map<String, EomUnitSpec> bucket : unitsByTarget.values()) {
            for (Map.Entry<String, EomUnitSpec> e : bucket.entrySet()) {
                String uid = e.getKey();
                EomUnitSpec spec = e.getValue();
                String own = spec.owner().toLowerCase(Locale.ROOT);
                if (!revokedOwners.contains(own) && !revokedUnits.contains(uid) && !faultedUnits.contains(uid)) {
                    catalog.put(uid, spec);
                }
            }
        }
        return catalog;
    }

    private CompiledDispatchPlan recompileAllAffectedLocked(String primaryTargetPoint) {
        CompiledDispatchPlan primaryPlan = null;
        for (String tp : new ArrayList<>(unitsByTarget.keySet())) {
            CompiledDispatchPlan plan = recompileTargetLocked(tp);
            if (tp.equals(primaryTargetPoint)) {
                primaryPlan = plan;
            }
        }
        rebuildGlobalAggregatesLocked();
        return primaryPlan != null ? primaryPlan : compiledSnapshots.get(primaryTargetPoint);
    }

    private CompiledDispatchPlan recompileTargetLocked(String targetPoint) {
        Map<String, EomUnitSpec> bucket = unitsByTarget.get(targetPoint);
        List<EomUnitSpec> candidates = bucket != null ? new ArrayList<>(bucket.values()) : List.of();
        CompiledDispatchPlan plan = EomPlanCompiler.compile(
                targetPoint,
                candidates,
                epochCounter.incrementAndGet(),
                revokedOwners,
                revokedUnits,
                tieBreakPolicy,
                buildGlobalCatalogLocked(),
                faultedUnits
        );
        for (EomUnitSpec cand : candidates) {
            boolean admitted = plan.containsAdmittedUnit(cand.unitId());
            EomFastGate.syncUnitActiveState(cand.unitId(), admitted);
            if (!admitted) {
                EomFastGate.syncUnitOrderRank(cand.unitId(), -1);
            }
        }
        int rank = 0;
        for (EomUnitSpec ordered : plan.orderedUnits()) {
            EomFastGate.syncUnitOrderRank(ordered.unitId(), rank++);
        }
        Map<String, CompiledDispatchPlan> nextMap = new LinkedHashMap<>(compiledSnapshots);
        nextMap.put(targetPoint, plan);
        compiledSnapshots = Collections.unmodifiableMap(nextMap);
        return plan;
    }

    private void rebuildGlobalAggregatesLocked() {
        Map<String, Map<String, String>> mergedPresets = new LinkedHashMap<>();
        Map<String, String> mergedInjections = new LinkedHashMap<>();
        Map<String, CompiledObjectNode> mergedNodes = new LinkedHashMap<>();

        for (CompiledDispatchPlan plan : compiledSnapshots.values()) {
            for (Map.Entry<String, Map<String, String>> e : plan.presetRedirects().entrySet()) {
                mergedPresets.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).putAll(e.getValue());
            }
            mergedInjections.putAll(plan.injectionRedirects());
            mergedNodes.putAll(plan.objectGraph().nodes());
        }

        Map<String, Map<String, String>> frozenPresets = new LinkedHashMap<>(mergedPresets.size());
        for (Map.Entry<String, Map<String, String>> e : mergedPresets.entrySet()) {
            frozenPresets.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(e.getValue())));
        }
        globalPresetRedirects = Collections.unmodifiableMap(frozenPresets);
        globalInjectionRedirects = Collections.unmodifiableMap(mergedInjections);
        globalObjectGraph = new CompiledObjectGraph(mergedNodes);
        EomFastGate.syncInjectionRedirects(globalInjectionRedirects);
    }
}
