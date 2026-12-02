// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 冷路径编译产出的不可变扁平执行计划快照。
 *
 * <p>已知边界：
 * <ul>
 *   <li>单次 {@link #execute} 或 {@link #executeTopology} 调用需由调用方传入长度不小于 {@code stateLayout().slotCount()} 的 {@code Object[]} 状态槽数组；</li>
 *   <li>快照在创建后保持只读不可变，运行期热摘除或新注册单元将生成新世代（{@code epoch}）计划实例。</li>
 * </ul>
 */
public final class CompiledDispatchPlan {

    private final String targetPoint;
    private final int epoch;
    private final List<EomUnitSpec> orderedUnits;
    private final List<EomRejectionRecord> rejectedUnits;
    private final List<String> warnings;
    private final Map<String, Map<String, Object>> flattenedColdFields;
    private final EomStateSlotLayout stateLayout;
    private final Map<String, Set<String>> dagPredecessors;
    private final Map<String, Set<String>> dagSuccessors;
    private final CompiledObjectGraph objectGraph;
    private final Map<String, Map<String, String>> presetRedirects;
    private final Map<String, String> injectionRedirects;
    private final Set<String> admittedUnitIdSet;

    public CompiledDispatchPlan(
            String targetPoint,
            int epoch,
            List<EomUnitSpec> orderedUnits,
            List<EomRejectionRecord> rejectedUnits,
            List<String> warnings,
            Map<String, Map<String, Object>> flattenedColdFields,
            EomStateSlotLayout stateLayout,
            Map<String, Set<String>> dagPredecessors,
            Map<String, Set<String>> dagSuccessors,
            CompiledObjectGraph objectGraph,
            Map<String, Map<String, String>> presetRedirects,
            Map<String, String> injectionRedirects
    ) {
        this.targetPoint = Objects.requireNonNull(targetPoint, "targetPoint");
        this.epoch = epoch;
        this.orderedUnits = orderedUnits == null ? List.of() : List.copyOf(orderedUnits);
        this.rejectedUnits = rejectedUnits == null ? List.of() : List.copyOf(rejectedUnits);
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        this.flattenedColdFields = freezeNestedObjectMap(flattenedColdFields);
        this.stateLayout = Objects.requireNonNull(stateLayout, "stateLayout");
        this.dagPredecessors = freezeEdgeMap(dagPredecessors);
        this.dagSuccessors = freezeEdgeMap(dagSuccessors);
        this.objectGraph = objectGraph != null ? objectGraph : CompiledObjectGraph.EMPTY;
        this.presetRedirects = freezeNestedStringMap(presetRedirects);
        this.injectionRedirects = injectionRedirects == null || injectionRedirects.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(injectionRedirects));

        Set<String> admitted = new HashSet<>(this.orderedUnits.size() * 2 + 1);
        for (EomUnitSpec u : this.orderedUnits) {
            admitted.add(u.unitId().toLowerCase(Locale.ROOT));
        }
        this.admittedUnitIdSet = Collections.unmodifiableSet(admitted);
    }

    public String targetPoint() { return targetPoint; }
    public int epoch() { return epoch; }
    public List<EomUnitSpec> orderedUnits() { return orderedUnits; }
    public List<EomRejectionRecord> rejectedUnits() { return rejectedUnits; }
    public List<String> warnings() { return warnings; }
    public Map<String, Map<String, Object>> flattenedColdFields() { return flattenedColdFields; }
    public EomStateSlotLayout stateLayout() { return stateLayout; }
    public Map<String, Set<String>> dagPredecessors() { return dagPredecessors; }
    public Map<String, Set<String>> dagSuccessors() { return dagSuccessors; }
    public CompiledObjectGraph objectGraph() { return objectGraph; }
    public Map<String, Map<String, String>> presetRedirects() { return presetRedirects; }
    public Map<String, String> injectionRedirects() { return injectionRedirects; }

    public boolean isPassthrough() {
        return orderedUnits.isEmpty();
    }

    public boolean containsAdmittedUnit(String unitId) {
        if (unitId == null) {
            return false;
        }
        return admittedUnitIdSet.contains(unitId.toLowerCase(Locale.ROOT));
    }

    public EomExecutionContext execute(Object[] stateArray, Supplier<Object> baselineCall) {
        return execute(stateArray, Collections.emptyMap(), baselineCall);
    }

    public EomExecutionContext execute(
            Object[] stateArray,
            Map<String, Object> arguments,
            Supplier<Object> baselineCall
    ) {
        Objects.requireNonNull(stateArray, "stateArray");
        Objects.requireNonNull(baselineCall, "baselineCall");
        if (stateArray.length < stateLayout.slotCount()) {
            throw new IllegalArgumentException(
                    "State array length (" + stateArray.length + ") is smaller than required slotCount ("
                            + stateLayout.slotCount() + ")"
            );
        }
        EomExecutionContext ctx = new EomExecutionContext(targetPoint, stateArray, stateLayout.keyToIndex(), arguments);
        if (orderedUnits.isEmpty()) {
            ctx.setResult(baselineCall.get());
            return ctx;
        }
        invokeChainAt(0, ctx, baselineCall);
        return ctx;
    }

    private Object invokeChainAt(int index, EomExecutionContext ctx, Supplier<Object> baselineCall) {
        if (index >= orderedUnits.size()) {
            Object r = baselineCall.get();
            ctx.setResult(r);
            return r;
        }
        EomUnitSpec unit = orderedUnits.get(index);
        EomInvocationHandler h = unit.handler();
        if (h == null) {
            return invokeChainAt(index + 1, ctx, baselineCall);
        }
        Object out = h.invoke(ctx, () -> invokeChainAt(index + 1, ctx, baselineCall));
        ctx.branchResults().put(unit.unitId().toLowerCase(Locale.ROOT), out);
        ctx.setResult(out);
        return out;
    }

    /**
     * 按 Kahn 拓扑序执行非线性 DAG 分支，并在同一 {@code mergeGroup} 全部成员完成后调用对应汇合归约器。
     */
    public EomExecutionContext executeTopology(
            Object[] stateArray,
            Map<String, Object> arguments,
            Map<String, EomMergeCombinator> mergeCombinators,
            Supplier<Object> baselineCall
    ) {
        Objects.requireNonNull(stateArray, "stateArray");
        Objects.requireNonNull(baselineCall, "baselineCall");
        if (stateArray.length < stateLayout.slotCount()) {
            throw new IllegalArgumentException(
                    "State array length (" + stateArray.length + ") is smaller than required slotCount ("
                            + stateLayout.slotCount() + ")"
            );
        }
        EomExecutionContext ctx = new EomExecutionContext(targetPoint, stateArray, stateLayout.keyToIndex(), arguments);
        if (orderedUnits.isEmpty()) {
            ctx.setResult(baselineCall.get());
            return ctx;
        }

        boolean[] baselineEvaluated = {false};
        Object[] baselineCached = {null};
        Supplier<Object> evalBaselineOnce = () -> {
            if (!baselineEvaluated[0]) {
                baselineEvaluated[0] = true;
                baselineCached[0] = baselineCall.get();
            }
            return baselineCached[0];
        };

        Map<String, List<EomUnitSpec>> unitsByGroup = new LinkedHashMap<>();
        Map<String, Integer> remainingInGroup = new HashMap<>();
        for (EomUnitSpec u : orderedUnits) {
            String g = u.mergeGroup();
            if (g == null || g.isEmpty()) {
                continue;
            }
            unitsByGroup.computeIfAbsent(g, k -> new ArrayList<>()).add(u);
            remainingInGroup.merge(g, 1, Integer::sum);
        }

        Map<String, EomMergeCombinator> combinatorMap = mergeCombinators != null
                ? mergeCombinators
                : Collections.emptyMap();

        for (EomUnitSpec u : orderedUnits) {
            String uidLower = u.unitId().toLowerCase(Locale.ROOT);
            EomInvocationHandler h = u.handler();
            if (h != null) {
                Object out = h.invoke(ctx, evalBaselineOnce);
                ctx.branchResults().put(uidLower, out);
                ctx.setResult(out);
            }
            String g = u.mergeGroup();
            if (g != null && !g.isEmpty()) {
                int left = remainingInGroup.getOrDefault(g, 1) - 1;
                remainingInGroup.put(g, left);
                if (left == 0) {
                    List<EomUnitSpec> members = unitsByGroup.getOrDefault(g, List.of());
                    Map<String, Object> groupBranchMap = new LinkedHashMap<>(members.size());
                    for (EomUnitSpec m : members) {
                        String mid = m.unitId().toLowerCase(Locale.ROOT);
                        groupBranchMap.put(m.unitId(), ctx.branchResults().get(mid));
                    }
                    EomMergeCombinator combinator = combinatorMap.get(g);
                    Object merged = combinator != null ? combinator.merge(g, groupBranchMap) : groupBranchMap;
                    ctx.groupResults().put(g, merged);
                    ctx.setResult(merged);
                }
            }
        }
        return ctx;
    }

    public Map<String, Object> toDecisionTreeMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("targetPoint", targetPoint);
        out.put("epoch", epoch);

        List<Map<String, Object>> admittedList = new ArrayList<>(orderedUnits.size());
        for (EomUnitSpec u : orderedUnits) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("unitId", u.unitId());
            m.put("owner", u.owner());
            m.put("scope", u.scope().name());
            m.put("intrusiveness", u.intrusiveness().name());
            m.put("arbitrationPriority", u.arbitrationPriority());
            m.put("mergeGroup", u.mergeGroup() != null ? u.mergeGroup() : "");
            admittedList.add(m);
        }
        out.put("admittedOrder", admittedList);

        List<Map<String, Object>> rejectedList = new ArrayList<>(rejectedUnits.size());
        for (EomRejectionRecord r : rejectedUnits) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("unitId", r.unitId());
            m.put("owner", r.owner());
            m.put("stage", r.stage());
            m.put("reasonCode", r.reasonCode());
            m.put("detail", r.detail());
            rejectedList.add(m);
        }
        out.put("rejected", rejectedList);
        out.put("warnings", warnings);
        out.put("stateSlotCount", stateLayout.slotCount());

        Map<String, List<String>> predLists = new LinkedHashMap<>(dagPredecessors.size());
        for (Map.Entry<String, Set<String>> e : dagPredecessors.entrySet()) {
            predLists.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        out.put("dagPredecessors", predLists);
        out.put("presetRedirects", presetRedirects);
        out.put("injectionRedirects", injectionRedirects);

        Map<String, Object> graphNodes = new LinkedHashMap<>(objectGraph.nodes().size());
        for (Map.Entry<String, CompiledObjectNode> e : objectGraph.nodes().entrySet()) {
            CompiledObjectNode n = e.getValue();
            Map<String, Object> nm = new LinkedHashMap<>();
            nm.put("parents", n.resolvedParents());
            nm.put("ancestors", n.linearizedAncestors());
            Map<String, List<String>> linkLists = new LinkedHashMap<>(n.outgoingLinks().size());
            for (Map.Entry<String, Set<String>> le : n.outgoingLinks().entrySet()) {
                linkLists.put(le.getKey(), new ArrayList<>(le.getValue()));
            }
            nm.put("links", linkLists);
            graphNodes.put(e.getKey(), nm);
        }
        out.put("objectGraphNodes", graphNodes);
        return out;
    }

    private static Map<String, Set<String>> freezeEdgeMap(Map<String, ? extends Set<String>> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Set<String>> out = new LinkedHashMap<>(src.size());
        for (Map.Entry<String, ? extends Set<String>> e : src.entrySet()) {
            Set<String> s = e.getValue();
            out.put(
                    e.getKey(),
                    s == null || s.isEmpty()
                            ? Collections.emptySet()
                            : Collections.unmodifiableSet(new LinkedHashSet<>(s))
            );
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Map<String, Object>> freezeNestedObjectMap(Map<String, Map<String, Object>> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>(src.size());
        for (Map.Entry<String, Map<String, Object>> e : src.entrySet()) {
            Map<String, Object> inner = e.getValue();
            out.put(
                    e.getKey(),
                    inner == null || inner.isEmpty()
                            ? Collections.emptyMap()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(inner))
            );
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Map<String, String>> freezeNestedStringMap(Map<String, Map<String, String>> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, String>> out = new LinkedHashMap<>(src.size());
        for (Map.Entry<String, Map<String, String>> e : src.entrySet()) {
            Map<String, String> inner = e.getValue();
            out.put(
                    e.getKey(),
                    inner == null || inner.isEmpty()
                            ? Collections.emptyMap()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(inner))
            );
        }
        return Collections.unmodifiableMap(out);
    }
}
