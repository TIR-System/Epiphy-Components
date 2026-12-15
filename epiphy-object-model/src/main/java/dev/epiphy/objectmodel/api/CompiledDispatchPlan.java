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

    private record PrecompiledMergeGroup(
            int groupOrdinal,
            String groupName,
            String[] memberUnitIds,
            String[] memberLowerIds
    ) {}

    /**
     * 绑定期一次性完成键空白规范化、重复键冲突校验与组序号对齐的不可变汇合归约器表（热路径执行零哈希查找、零映射遍历）。
     */
    public static final class BoundCombinators {
        private static final BoundCombinators EMPTY = new BoundCombinators(null, new EomMergeCombinator[0]);

        private final CompiledDispatchPlan ownerPlan;
        private final EomMergeCombinator[] byOrdinal;

        private BoundCombinators(CompiledDispatchPlan ownerPlan, EomMergeCombinator[] byOrdinal) {
            this.ownerPlan = ownerPlan;
            this.byOrdinal = byOrdinal;
        }

        boolean belongsTo(CompiledDispatchPlan plan) {
            return ownerPlan == null || ownerPlan == plan;
        }

        EomMergeCombinator combinatorAt(int ordinal) {
            return (ordinal >= 0 && ordinal < byOrdinal.length) ? byOrdinal[ordinal] : null;
        }
    }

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
    private final String[] orderedLowerUnitIds;
    private final PrecompiledMergeGroup[] terminalGroupAtStep;
    private final Map<String, Integer> mergeGroupOrdinals;
    private final List<EomArbitrationRecord> arbitrationTrace;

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
        this(
                targetPoint,
                epoch,
                orderedUnits,
                rejectedUnits,
                warnings,
                flattenedColdFields,
                stateLayout,
                dagPredecessors,
                dagSuccessors,
                objectGraph,
                presetRedirects,
                injectionRedirects,
                List.of()
        );
    }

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
            Map<String, String> injectionRedirects,
            List<EomArbitrationRecord> arbitrationTrace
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

        int unitCount = this.orderedUnits.size();
        Set<String> admitted = new HashSet<>(unitCount * 2 + 1);
        String[] lowerIds = new String[unitCount];
        Map<String, List<EomUnitSpec>> membersByGroup = new LinkedHashMap<>();
        Map<String, Integer> lastStepByGroup = new HashMap<>();
        for (int i = 0; i < unitCount; i++) {
            EomUnitSpec u = this.orderedUnits.get(i);
            String lower = u.unitId().toLowerCase(Locale.ROOT);
            lowerIds[i] = lower;
            admitted.add(lower);
            String rawGroup = u.mergeGroup();
            if (rawGroup != null) {
                String g = rawGroup.trim();
                if (!g.isEmpty()) {
                    membersByGroup.computeIfAbsent(g, ignored -> new ArrayList<>()).add(u);
                    lastStepByGroup.put(g, i);
                }
            }
        }
        this.admittedUnitIdSet = Collections.unmodifiableSet(admitted);
        this.orderedLowerUnitIds = lowerIds;

        PrecompiledMergeGroup[] triggers = new PrecompiledMergeGroup[unitCount];
        Map<String, Integer> ordinals = new LinkedHashMap<>(membersByGroup.size() * 2 + 1);
        int nextGroupOrdinal = 0;
        for (Map.Entry<String, List<EomUnitSpec>> entry : membersByGroup.entrySet()) {
            String groupName = entry.getKey();
            List<EomUnitSpec> members = entry.getValue();
            int mSize = members.size();
            String[] origArr = new String[mSize];
            String[] lowerArr = new String[mSize];
            for (int j = 0; j < mSize; j++) {
                EomUnitSpec m = members.get(j);
                origArr[j] = m.unitId();
                lowerArr[j] = m.unitId().toLowerCase(Locale.ROOT);
            }
            int ordinal = nextGroupOrdinal++;
            ordinals.put(groupName, ordinal);
            Integer terminalIdx = lastStepByGroup.get(groupName);
            if (terminalIdx != null) {
                triggers[terminalIdx] = new PrecompiledMergeGroup(ordinal, groupName, origArr, lowerArr);
            }
        }
        this.terminalGroupAtStep = triggers;
        this.mergeGroupOrdinals = ordinals.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(ordinals);
        this.arbitrationTrace = arbitrationTrace == null ? List.of() : List.copyOf(arbitrationTrace);
    }

    public String targetPoint() { return targetPoint; }
    public int epoch() { return epoch; }
    public List<EomUnitSpec> orderedUnits() { return orderedUnits; }
    public List<EomRejectionRecord> rejectedUnits() { return rejectedUnits; }
    public List<String> warnings() { return warnings; }
    public List<EomArbitrationRecord> arbitrationTrace() { return arbitrationTrace; }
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
        ctx.branchResults().put(orderedLowerUnitIds[index], out);
        ctx.setResult(out);
        return out;
    }

    /**
     * 在冷路径/绑定阶段一次性规范化归约器键、拒绝空白规范化后的重复键冲突，并对齐为当前计划组序号定长数组。
     */
    public BoundCombinators bindCombinators(Map<String, EomMergeCombinator> rawCombinators) {
        if (rawCombinators == null || rawCombinators.isEmpty()) {
            return BoundCombinators.EMPTY;
        }
        EomMergeCombinator[] table = new EomMergeCombinator[mergeGroupOrdinals.size()];
        Set<String> seenNormalized = new HashSet<>(rawCombinators.size() * 2 + 1);
        for (Map.Entry<String, EomMergeCombinator> entry : rawCombinators.entrySet()) {
            String rawKey = entry.getKey();
            if (rawKey == null) {
                throw new IllegalArgumentException("EOM mergeGroup combinator key must not be null");
            }
            String normKey = rawKey.trim();
            if (normKey.isEmpty()) {
                throw new IllegalArgumentException("EOM mergeGroup combinator key must not be blank");
            }
            if (!seenNormalized.add(normKey)) {
                throw new IllegalArgumentException(
                        "Duplicate EOM mergeGroup combinator key after whitespace normalization: '" + normKey + "'"
                );
            }
            Integer ordinal = mergeGroupOrdinals.get(normKey);
            if (ordinal != null) {
                table[ordinal] = entry.getValue();
            }
        }
        return new BoundCombinators(this, table);
    }

    /**
     * 使用预绑定的 {@link BoundCombinators} 按拓扑序执行非线性 DAG 分支，热路径直接按预编译序号索引归约器。
     * 与 {@link #executeTopology(Object[], Map, Map, Supplier)} 分离命名以保持 {@code executeTopology(..., null, ...)} 源码兼容性。
     *
     * <p>传入 {@link EomMergeCombinator#merge(String, Map)} 的 {@code branchResults} 为只读不可变视图；
     * 若自定义归约器需要修改内容，应先复制到新的可变映射（如 {@code new LinkedHashMap<>(branchResults)}）。
     */
    public EomExecutionContext executeBoundTopology(
            Object[] stateArray,
            Map<String, Object> arguments,
            BoundCombinators boundCombinators,
            Supplier<Object> baselineCall
    ) {
        BoundCombinators effective = boundCombinators != null ? boundCombinators : BoundCombinators.EMPTY;
        if (!effective.belongsTo(this)) {
            throw new IllegalArgumentException("BoundCombinators instance was bound to a different CompiledDispatchPlan");
        }
        return executeTopologyWithBound(stateArray, arguments, effective, baselineCall);
    }

    /**
     * 按 Kahn 拓扑序执行非线性 DAG 分支，并在冷路径预编译的各 {@code mergeGroup} 末尾节点处触发对应汇合归约器（单次调用状态隔离）。
     *
     * <p>若传入非空 {@code mergeCombinators}，在执行任何单元处理器或归约器回调之前一次性以 O(K) 完成键规范化与冲突校验，
     * 避免非法配置在产生部分业务副作用后才失败；高频热路径可提前调用 {@link #bindCombinators(Map)} 并使用 {@link #executeBoundTopology}。
     * 传入 {@link EomMergeCombinator#merge(String, Map)} 的 {@code branchResults} 为只读不可变视图。
     */
    public EomExecutionContext executeTopology(
            Object[] stateArray,
            Map<String, Object> arguments,
            Map<String, EomMergeCombinator> mergeCombinators,
            Supplier<Object> baselineCall
    ) {
        BoundCombinators bound = (mergeCombinators == null || mergeCombinators.isEmpty())
                ? BoundCombinators.EMPTY
                : bindCombinators(mergeCombinators);
        return executeTopologyWithBound(stateArray, arguments, bound, baselineCall);
    }

    private EomExecutionContext executeTopologyWithBound(
            Object[] stateArray,
            Map<String, Object> arguments,
            BoundCombinators activeBound,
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
        int stepCount = orderedUnits.size();
        if (stepCount == 0) {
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

        for (int i = 0; i < stepCount; i++) {
            EomUnitSpec u = orderedUnits.get(i);
            EomInvocationHandler h = u.handler();
            if (h != null) {
                Object out = h.invoke(ctx, evalBaselineOnce);
                ctx.branchResults().put(orderedLowerUnitIds[i], out);
                ctx.setResult(out);
            }
            PrecompiledMergeGroup trigger = terminalGroupAtStep[i];
            if (trigger != null) {
                int memberCount = trigger.memberUnitIds.length;
                Map<String, Object> groupBranchMap = new LinkedHashMap<>(memberCount * 2);
                Map<String, Object> callBranches = ctx.branchResults();
                for (int j = 0; j < memberCount; j++) {
                    groupBranchMap.put(trigger.memberUnitIds[j], callBranches.get(trigger.memberLowerIds[j]));
                }
                Map<String, Object> immutableBranches = Collections.unmodifiableMap(groupBranchMap);
                EomMergeCombinator combinator = activeBound.combinatorAt(trigger.groupOrdinal);
                Object merged = combinator != null ? combinator.merge(trigger.groupName, immutableBranches) : immutableBranches;
                ctx.groupResults().put(trigger.groupName, merged);
                ctx.setResult(merged);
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
