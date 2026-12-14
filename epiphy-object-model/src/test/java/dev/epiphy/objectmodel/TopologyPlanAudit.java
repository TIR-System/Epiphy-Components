// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.EomExecutionContext;
import dev.epiphy.objectmodel.api.EomMergeCombinator;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import java.lang.management.ManagementFactory;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EOM {@link CompiledDispatchPlan#executeTopology} 预编译拓扑组边界与并发调用状态隔离行为审查。
 *
 * <ul>
 *   <li><b>Control</b>：多组交错（含无处理器末尾成员、无组穿插节点）、递归重入及多线程并发调用同一个计划实例时，各次调用的返回值、组结果、分支结果、状态槽与基线单次求值严格隔离且结果一致；</li>
 *   <li><b>Red</b>：① 热路径 {@code executeTopology} 不得在每次调用时通过 {@code Map.computeIfAbsent} / {@code Map.merge} 动态重建组表与递减计数（不限定预编译的私有字段名或数据结构）；② 组归约传入及默认落盘的分支映射只读不可变，且 {@code mergeCombinators} 键的首尾空白与 {@code EomUnitSpec} / {@code readGroupResult} 对齐规范化。</li>
 * </ul>
 */
public final class TopologyPlanAudit {

    private TopologyPlanAudit() {
    }

    public static void main(String[] args) throws Exception {
        List<String> failures = new ArrayList<>();

        CompiledDispatchPlan plan = buildInterleavedPlan();

        // ==================== Control 1: 多组交错与无处理器组末尾成员行为 ====================
        AtomicInteger baselineCalls = new AtomicInteger(0);
        EomMergeCombinator alphaSum = (group, branches) -> {
            int acc = 0;
            for (Object v : branches.values()) {
                if (v instanceof Integer n) {
                    acc += n;
                }
            }
            return acc;
        };
        EomExecutionContext controlCtx = plan.executeTopology(
            plan.stateLayout().allocateStateArray(),
            Map.of("seed", 10),
            Map.of("alpha", alphaSum),
            () -> {
                baselineCalls.incrementAndGet();
                return 100;
            }
        );
        // alpha 组成员: a1 -> seed+3=13, a2 -> baseline(100)+7=107 => alphaSum = 120
        // beta 组成员: b1 -> "B1:10", b2 (handler == null) -> null => 默认 Map {"demo:b1"="B1:10", "demo:b2"=null}
        // sink: alpha(120) + baseline(100) + (beta size 2) = 222
        check(
            Objects.equals(120, controlCtx.readGroupResult("alpha"))
                && Objects.equals(222, controlCtx.result())
                && baselineCalls.get() == 1,
            "Control interleaved topology failed: alpha=" + controlCtx.readGroupResult("alpha")
                + ", result=" + controlCtx.result() + ", baselineCalls=" + baselineCalls.get(),
            failures
        );
        Object rawBeta = controlCtx.readGroupResult("beta");
        Map<String, Object> expectedBeta = new LinkedHashMap<>();
        expectedBeta.put("demo:b1", "B1:10");
        expectedBeta.put("demo:b2", null);
        check(
            expectedBeta.equals(rawBeta),
            "Control null-handler terminal group member lost or reordered: got " + rawBeta,
            failures
        );

        // Source compatibility control: literal `null` 3rd argument must remain unambiguous and return default maps
        EomExecutionContext nullCombinatorsCtx = plan.executeTopology(
            plan.stateLayout().allocateStateArray(),
            Map.of("seed", 10),
            null,
            () -> 100
        );
        check(
            nullCombinatorsCtx.readGroupResult("alpha") instanceof Map<?, ?> am && am.size() == 2,
            "Source-compatible executeTopology(..., null, ...) did not produce default alpha group map",
            failures
        );

        // ==================== Control 2: 同一计划实例的递归重入与多线程并发状态隔离 ====================
        EomUnitSpec reentrantBranchA = EomUnitSpec.builder("demo:re_a", "demo", "tp.reentrant")
            .mergeGroup("pair")
            .sharedStateKeys(Set.of("local_slot"))
            .before(Set.of("demo:re_b"))
            .handler((ctx, proceed) -> {
                int depth = (Integer) ctx.arguments().get("depth");
                int factor = (Integer) ctx.arguments().get("factor");
                ctx.writeState("local_slot", factor * 10 + depth);
                int nested = 0;
                @SuppressWarnings("unchecked")
                CompiledDispatchPlan[] holder = (CompiledDispatchPlan[]) ctx.arguments().get("planRef");
                if (depth > 0 && holder != null && holder[0] != null) {
                    EomExecutionContext inner = holder[0].executeTopology(
                        holder[0].stateLayout().allocateStateArray(),
                        Map.of("depth", depth - 1, "factor", factor + 100, "planRef", holder),
                        Map.of("pair", (g, m) -> ((Integer) m.get("demo:re_a")) + ((Integer) m.get("demo:re_b"))),
                        () -> factor + 1
                    );
                    nested = (Integer) inner.result();
                }
                return ((Integer) ctx.readState("local_slot")) + nested + (Integer) proceed.get();
            })
            .build();
        EomUnitSpec reentrantBranchB = EomUnitSpec.builder("demo:re_b", "demo", "tp.reentrant")
            .mergeGroup("pair")
            .sharedStateKeys(Set.of("local_slot"))
            .handler((ctx, proceed) -> ((Integer) ctx.readState("local_slot")) + (Integer) proceed.get())
            .build();
        CompiledDispatchPlan reentrantPlan = EomPlanCompiler.compile(
            "tp.reentrant",
            List.of(reentrantBranchA, reentrantBranchB)
        );
        CompiledDispatchPlan[] planRef = {reentrantPlan};

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int t = 1; t <= 160; t++) {
                final int factor = t;
                tasks.add(() -> {
                    AtomicInteger localBaseCount = new AtomicInteger(0);
                    Object[] slots = reentrantPlan.stateLayout().allocateStateArray();
                    EomExecutionContext c = reentrantPlan.executeTopology(
                        slots,
                        Map.of("depth", 1, "factor", factor, "planRef", planRef),
                        Map.of("pair", (g, m) -> ((Integer) m.get("demo:re_a")) + ((Integer) m.get("demo:re_b"))),
                        () -> {
                            localBaseCount.incrementAndGet();
                            return factor * 3;
                        }
                    );
                    // 内层(depth=0, f2=factor+100, base2=factor+1): slot2 = f2*10, re_a2 = f2*10 + base2, re_b2 = f2*10 + base2 => inner = 2*(f2*10 + base2)
                    int f2 = factor + 100;
                    int base2 = factor + 1;
                    int expectedInner = 2 * (f2 * 10 + base2);
                    int slot1 = factor * 10 + 1;
                    int base1 = factor * 3;
                    int expectedOuter = (slot1 + expectedInner + base1) + (slot1 + base1);
                    return localBaseCount.get() == 1
                        && Objects.equals(slot1, c.readState("local_slot"))
                        && Objects.equals(expectedOuter, c.result())
                        && Objects.equals(expectedOuter, c.readGroupResult("pair"));
                });
            }
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                if (!Boolean.TRUE.equals(f.get())) {
                    failures.add("Concurrent / reentrant executeTopology isolation corrupted per-call state.");
                    break;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // ==================== Red 1: 重复调用的不变组标识/成员键实例复用、堆分配规模无关性与归约查找线性复杂度 ====================
        verifyInvariantInstanceReuseAcrossCalls(plan, failures);
        verifyHotPathAllocationReuseAndScaleInvariance(failures);
        verifyCombinatorLookupLinearComplexity(failures);

        // ==================== Red 2: 组映射快照只读保护（防下游或归约器原地篡改上下文快照） ====================
        if (rawBeta instanceof Map<?, ?> betaMap) {
            boolean blockedMutation = false;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) betaMap;
                cast.put("demo:injected", "corrupted");
            } catch (UnsupportedOperationException expected) {
                blockedMutation = true;
            }
            check(
                blockedMutation && !((Map<?, ?>) controlCtx.readGroupResult("beta")).containsKey("demo:injected"),
                "Default mergeGroup result map exposed mutable internal state allowing downstream corruption",
                failures
            );
        }

        // ==================== Red 3: mergeCombinators 键的首尾空白与 EomUnitSpec / readGroupResult 对齐 ====================
        EomExecutionContext paddedKeyCtx = plan.executeTopology(
            plan.stateLayout().allocateStateArray(),
            Map.of("seed", 5),
            Map.of("  alpha  ", alphaSum),
            () -> 10
        );
        // a1 = 5+3=8, a2 = 10+7=17 => alphaSum = 25; sink = 25 + 10 + 2 = 37
        check(
            Objects.equals(25, paddedKeyCtx.readGroupResult("  alpha  "))
                && Objects.equals(37, paddedKeyCtx.result()),
            "Whitespace-padded mergeCombinators key missed precompiled group 'alpha' (got groupResult="
                + paddedKeyCtx.readGroupResult("alpha") + ")",
            failures
        );

        if (!failures.isEmpty()) {
            for (String f : failures) {
                System.err.println("[TopologyPlanAudit] FAIL: " + f);
            }
            throw new AssertionError("TopologyPlanAudit failed (" + failures.size() + "): " + failures);
        }
        System.out.println("[TopologyPlanAudit] Control + Red invariants passed.");
    }

    private static CompiledDispatchPlan buildInterleavedPlan() {
        EomUnitSpec a1 = EomUnitSpec.builder("demo:a1", "demo", "tp.interleaved")
            .mergeGroup(" alpha ")
            .before(Set.of("demo:b1"))
            .handler((ctx, proceed) -> ((Integer) ctx.arguments().get("seed")) + 3)
            .build();
        EomUnitSpec b1 = EomUnitSpec.builder("demo:b1", "demo", "tp.interleaved")
            .mergeGroup("beta")
            .before(Set.of("demo:mid"))
            .handler((ctx, proceed) -> "B1:" + ctx.arguments().get("seed"))
            .build();
        EomUnitSpec mid = EomUnitSpec.builder("demo:mid", "demo", "tp.interleaved")
            .before(Set.of("demo:b2"))
            .handler((ctx, proceed) -> "MID")
            .build();
        EomUnitSpec b2NullHandler = EomUnitSpec.builder("demo:b2", "demo", "tp.interleaved")
            .mergeGroup("beta")
            .before(Set.of("demo:a2"))
            .build();
        EomUnitSpec a2 = EomUnitSpec.builder("demo:a2", "demo", "tp.interleaved")
            .mergeGroup("alpha")
            .before(Set.of("demo:sink"))
            .handler((ctx, proceed) -> ((Integer) proceed.get()) + 7)
            .build();
        EomUnitSpec sink = EomUnitSpec.builder("demo:sink", "demo", "tp.interleaved")
            .handler((ctx, proceed) -> {
                Object alphaVal = ctx.readGroupResult("alpha");
                Object betaVal = ctx.readGroupResult("beta");
                int alphaInt = alphaVal instanceof Integer n ? n : -1000;
                int betaSize = betaVal instanceof Map<?, ?> m ? m.size() : 0;
                return alphaInt + ((Integer) proceed.get()) + betaSize;
            })
            .build();
        return EomPlanCompiler.compile("tp.interleaved", List.of(a1, b1, mid, b2NullHandler, a2, sink));
    }

    private static void verifyInvariantInstanceReuseAcrossCalls(
        CompiledDispatchPlan plan,
        List<String> failures
    ) {
        List<String> firstGroupRefs = new ArrayList<>();
        List<String> firstMemberKeyRefs = new ArrayList<>();
        Object[] reusableSlots = plan.stateLayout().allocateStateArray();
        Map<String, Object> args = Map.of("seed", 7);

        for (int run = 0; run < 4; run++) {
            List<String> curGroups = new ArrayList<>();
            List<String> curKeys = new ArrayList<>();
            EomMergeCombinator probe = (group, branches) -> {
                curGroups.add(group);
                curKeys.addAll(branches.keySet());
                return branches.size();
            };
            plan.executeTopology(
                reusableSlots,
                args,
                Map.of("alpha", probe, "beta", probe),
                () -> 10
            );
            if (run == 0) {
                firstGroupRefs.addAll(curGroups);
                firstMemberKeyRefs.addAll(curKeys);
            } else {
                if (curGroups.size() != firstGroupRefs.size() || curKeys.size() != firstMemberKeyRefs.size()) {
                    failures.add("Merge group invocation shape drifted across repeated calls on immutable plan.");
                    return;
                }
                for (int i = 0; i < curGroups.size(); i++) {
                    if (curGroups.get(i) != firstGroupRefs.get(i)) {
                        failures.add(
                            "Merge group identifier was re-allocated per call instead of reusing precompiled String instance: '"
                                + curGroups.get(i) + "'"
                        );
                        return;
                    }
                }
                for (int i = 0; i < curKeys.size(); i++) {
                    if (curKeys.get(i) != firstMemberKeyRefs.get(i)) {
                        failures.add(
                            "Merge group member key was re-allocated per call instead of reusing precompiled unitId instance: '"
                                + curKeys.get(i) + "'"
                        );
                        return;
                    }
                }
            }
        }
    }

    private static void verifyHotPathAllocationReuseAndScaleInvariance(List<String> failures) {
        com.sun.management.ThreadMXBean allocBean = ManagementFactory.getPlatformMXBean(
            com.sun.management.ThreadMXBean.class
        );
        if (allocBean == null || !allocBean.isThreadAllocatedMemorySupported()) {
            failures.add("JVM ThreadMXBean thread allocation measurement is unavailable; cannot verify hot-path allocation contract.");
            return;
        }
        if (!allocBean.isThreadAllocatedMemoryEnabled()) {
            allocBean.setThreadAllocatedMemoryEnabled(true);
        }

        // 1. Scale-invariance probe: 6 units vs 254 units with the exact same 2 mergeGroups (4 grouped units).
        // Any hot-path per-unit grouping array, counter table, list copy, or per-call lowercasing scales linearly with unit count.
        CompiledDispatchPlan smallPlan = buildScaledTopologyPlan(2, 2, 2);
        CompiledDispatchPlan largePlan = buildScaledTopologyPlan(2, 2, 250);
        Object[] smallSlots = smallPlan.stateLayout().allocateStateArray();
        Object[] largeSlots = largePlan.stateLayout().allocateStateArray();
        EomMergeCombinator countCombinator = (g, branches) -> branches.size();
        Map<String, EomMergeCombinator> twoGroupCombinators = Map.of("g_0", countCombinator, "g_1", countCombinator);

        // 2. Dense multi-group probe: 12 interleaved mergeGroups x 4 members = 48 grouped units.
        // Rebuilding per-call group lists + counter maps/arrays in any data structure doubles+ per-call heap allocation.
        CompiledDispatchPlan densePlan = buildScaledTopologyPlan(12, 4, 0);
        Object[] denseSlots = densePlan.stateLayout().allocateStateArray();
        Map<String, EomMergeCombinator> denseCombinators = new LinkedHashMap<>();
        for (int g = 0; g < 12; g++) {
            denseCombinators.put("g_" + g, countCombinator);
        }

        CompiledDispatchPlan.BoundCombinators smallBound = smallPlan.bindCombinators(twoGroupCombinators);
        CompiledDispatchPlan.BoundCombinators largeBound = largePlan.bindCombinators(twoGroupCombinators);
        CompiledDispatchPlan.BoundCombinators denseBound = densePlan.bindCombinators(denseCombinators);

        // Warm up JIT across all three plans so classloading and compilation allocations do not pollute measurements
        for (int w = 0; w < 3500; w++) {
            smallPlan.executeBoundTopology(smallSlots, Collections.emptyMap(), smallBound, () -> Boolean.TRUE);
            largePlan.executeBoundTopology(largeSlots, Collections.emptyMap(), largeBound, () -> Boolean.TRUE);
            densePlan.executeBoundTopology(denseSlots, Collections.emptyMap(), denseBound, () -> Boolean.TRUE);
        }

        long bytesSmall = measureAverageAllocatedBytesPerCall(allocBean, 2000, () ->
            smallPlan.executeBoundTopology(smallSlots, Collections.emptyMap(), smallBound, () -> Boolean.TRUE)
        );
        long bytesLarge = measureAverageAllocatedBytesPerCall(allocBean, 2000, () ->
            largePlan.executeBoundTopology(largeSlots, Collections.emptyMap(), largeBound, () -> Boolean.TRUE)
        );
        long scaleDeltaBytes = bytesLarge - bytesSmall;
        // 248 additional non-grouped units must add ~0 bytes per call when topology steps are precompiled (allow <= 160B TLAB noise;
        // even a minimal `new int[N]` or `toLowerCase` scan over 248 extra units adds >= 1,000..8,000 bytes/call).
        check(
            scaleDeltaBytes <= 160L,
            "executeBoundTopology hot-path allocation scaled with unit count instead of reusing precompiled plan "
                + "(6-unit=" + bytesSmall + " B/call, 254-unit=" + bytesLarge + " B/call, delta=" + scaleDeltaBytes + " B/call)",
            failures
        );

        // Measure per-call allocation of 12-group x 4-member topology vs minimal theoretical context baseline:
        // Precompiled path only allocates 1 EomExecutionContext (with 48 branch entries + 12 group entries) + 12 read-only branch maps (~5.5..7.0 KB on 64-bit compressed oops).
        // Any per-call regrouping (whether via HashMap.get/put + ArrayList, arrays + dynamic lists, or streams) adds >= 2.5..5.0 KB of redundant group/counter allocations.
        long bytesDense = measureAverageAllocatedBytesPerCall(allocBean, 2000, () ->
            densePlan.executeBoundTopology(denseSlots, Collections.emptyMap(), denseBound, () -> Boolean.TRUE)
        );
        long baselineContextBytes = measureContextAndResultMapsBaseline(allocBean, densePlan, denseSlots, 2000);
        // Excess overhead beyond unavoidable per-call isolated context + 12 group snapshots must stay strictly bounded (<= 768 B/call)
        long excessRegroupingBytes = bytesDense - baselineContextBytes;
        check(
            excessRegroupingBytes <= 768L,
            "executeBoundTopology allocated excessive per-call grouping/counting state beyond isolated call context "
                + "(actual=" + bytesDense + " B/call, isolatedContextBaseline=" + baselineContextBytes
                + " B/call, excess=" + excessRegroupingBytes + " B/call)",
            failures
        );
    }

    private static CompiledDispatchPlan buildScaledTopologyPlan(int groupCount, int membersPerGroup, int extraPlainUnits) {
        List<EomUnitSpec> specs = new ArrayList<>(groupCount * membersPerGroup + extraPlainUnits);
        String prevId = null;
        // Interleave members across groups (m=0 for all groups, then extra plain units, then m=1..M-1)
        for (int m = 0; m < membersPerGroup; m++) {
            for (int g = 0; g < groupCount; g++) {
                String uid = "bench:g" + g + "_m" + m;
                EomUnitSpec.Builder b = EomUnitSpec.builder(uid, "bench", "tp.alloc")
                    .mergeGroup("g_" + g)
                    .handler((ctx, proceed) -> Boolean.TRUE);
                if (prevId != null) {
                    b.after(Set.of(prevId));
                }
                specs.add(b.build());
                prevId = uid;
            }
            if (m == 0) {
                for (int p = 0; p < extraPlainUnits; p++) {
                    String uid = "bench:plain_" + p;
                    EomUnitSpec.Builder b = EomUnitSpec.builder(uid, "bench", "tp.alloc");
                    if (prevId != null) {
                        b.after(Set.of(prevId));
                    }
                    specs.add(b.build());
                    prevId = uid;
                }
            }
        }
        return EomPlanCompiler.compile("tp.alloc", specs);
    }

    private static long measureAverageAllocatedBytesPerCall(
        com.sun.management.ThreadMXBean allocBean,
        int iterations,
        Runnable call
    ) {
        long tid = Thread.currentThread().getId();
        long before = allocBean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            call.run();
        }
        long after = allocBean.getThreadAllocatedBytes(tid);
        return Math.max(0L, (after - before) / iterations);
    }

    private static long measureContextAndResultMapsBaseline(
        com.sun.management.ThreadMXBean allocBean,
        CompiledDispatchPlan densePlan,
        Object[] denseSlots,
        int iterations
    ) {
        // Warm up and measure the unavoidable per-call isolated context + 12 unmodifiable 4-entry branch maps
        String[] sampleKeys = new String[48];
        for (int i = 0; i < 48; i++) {
            sampleKeys[i] = "bench:k_" + i;
        }
        Runnable baselineWork = () -> {
            EomExecutionContext ctx = new EomExecutionContext(
                "tp.alloc",
                denseSlots,
                densePlan.stateLayout().keyToIndex(),
                Collections.emptyMap()
            );
            for (int i = 0; i < 48; i++) {
                ctx.branchResults().put(sampleKeys[i], Boolean.TRUE);
            }
            for (int g = 0; g < 12; g++) {
                Map<String, Object> m = new LinkedHashMap<>(8);
                int base = g * 4;
                for (int j = 0; j < 4; j++) {
                    m.put(sampleKeys[base + j], Boolean.TRUE);
                }
                ctx.groupResults().put(sampleKeys[g], Collections.unmodifiableMap(m));
            }
        };
        for (int w = 0; w < 2000; w++) {
            baselineWork.run();
        }
        return measureAverageAllocatedBytesPerCall(allocBean, iterations, baselineWork);
    }

    private static final class CountingCombinatorMap extends AbstractMap<String, EomMergeCombinator> {
        private final Map<String, EomMergeCombinator> backing;
        int getCalls;
        int entryVisits;

        CountingCombinatorMap(Map<String, EomMergeCombinator> backing) {
            this.backing = backing;
        }

        void resetCounters() {
            getCalls = 0;
            entryVisits = 0;
        }

        @Override
        public EomMergeCombinator get(Object key) {
            getCalls++;
            return backing.get(key);
        }

        @Override
        public boolean isEmpty() {
            return backing.isEmpty();
        }

        @Override
        public int size() {
            return backing.size();
        }

        @Override
        public Set<Entry<String, EomMergeCombinator>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<String, EomMergeCombinator>> iterator() {
                    Iterator<Entry<String, EomMergeCombinator>> it = backing.entrySet().iterator();
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return it.hasNext();
                        }

                        @Override
                        public Entry<String, EomMergeCombinator> next() {
                            entryVisits++;
                            return it.next();
                        }
                    };
                }

                @Override
                public int size() {
                    return backing.size();
                }
            };
        }
    }

    private static void verifyCombinatorLookupLinearComplexity(List<String> failures) {
        EomMergeCombinator countCombinator = (g, branches) -> branches.size();
        for (int groupCount : List.of(8, 16, 32, 64)) {
            CompiledDispatchPlan scaledPlan = buildScaledTopologyPlan(groupCount, 2, 0);
            Object[] slots = scaledPlan.stateLayout().allocateStateArray();

            Map<String, EomMergeCombinator> exactBacking = new LinkedHashMap<>();
            Map<String, EomMergeCombinator> paddedBacking = new LinkedHashMap<>();
            for (int g = 0; g < groupCount; g++) {
                exactBacking.put("g_" + g, countCombinator);
                paddedBacking.put("g_" + g + "   ", countCombinator);
            }

            CountingCombinatorMap exactMap = new CountingCombinatorMap(exactBacking);
            scaledPlan.executeTopology(slots, Collections.emptyMap(), exactMap, () -> Boolean.TRUE);
            check(
                exactMap.entryVisits == groupCount,
                "Raw Map executeTopology should perform a single fail-fast O(K) upfront pass (groups=" + groupCount
                    + ", entryVisits=" + exactMap.entryVisits + ")",
                failures
            );

            CountingCombinatorMap paddedMap = new CountingCombinatorMap(paddedBacking);
            EomExecutionContext paddedRes = scaledPlan.executeTopology(
                slots,
                Collections.emptyMap(),
                paddedMap,
                () -> Boolean.TRUE
            );
            check(
                Objects.equals(2, paddedRes.readGroupResult("g_" + (groupCount - 1))),
                "Padded combinator key failed to resolve on groupCount=" + groupCount,
                failures
            );
            // Must stay strictly O(G) (at most 1 full pass over the map per call, never O(G^2) = G*(G+1)/2)
            check(
                paddedMap.entryVisits <= groupCount,
                "Quadratic combinator lookup fallback detected for whitespace-padded keys (groups=" + groupCount
                    + ", entryVisits=" + paddedMap.entryVisits + ", maxLinearAllowed=" + groupCount + ")",
                failures
            );

            // Bind-stage normalization: 1 pass during bindCombinators, then 0 Map lookups and 0 Map iterations on hot path
            paddedMap.resetCounters();
            CompiledDispatchPlan.BoundCombinators bound = scaledPlan.bindCombinators(paddedMap);
            check(
                paddedMap.entryVisits == groupCount && paddedMap.getCalls == 0,
                "bindCombinators should perform exactly one O(K) pass (groups=" + groupCount
                    + ", visits=" + paddedMap.entryVisits + ")",
                failures
            );
            paddedMap.resetCounters();
            for (int r = 0; r < 10; r++) {
                EomExecutionContext boundCtx = scaledPlan.executeBoundTopology(
                    slots,
                    Collections.emptyMap(),
                    bound,
                    () -> Boolean.TRUE
                );
                if (!Objects.equals(2, boundCtx.readGroupResult("g_" + (groupCount - 1)))) {
                    failures.add("Prebound combinators produced wrong group result on groupCount=" + groupCount);
                    break;
                }
            }
            check(
                paddedMap.getCalls == 0 && paddedMap.entryVisits == 0,
                "Prebound executeBoundTopology touched raw combinator Map on hot path (getCalls=" + paddedMap.getCalls
                    + ", entryVisits=" + paddedMap.entryVisits + ")",
                failures
            );
        }

        // Conflict handling: distinct raw keys normalizing to the same mergeGroup must be rejected deterministically
        // BEFORE any handler or combinator callback executes (regardless of whether other groups direct-hit).
        CompiledDispatchPlan conflictPlan = buildScaledTopologyPlan(2, 2, 0);
        Object[] conflictSlots = conflictPlan.stateLayout().allocateStateArray();
        Map<String, EomMergeCombinator> conflicting = new LinkedHashMap<>();
        conflicting.put("g_0", countCombinator);
        conflicting.put("  g_0  ", (g, b) -> -1);
        boolean rejectedOnBind = false;
        try {
            conflictPlan.bindCombinators(conflicting);
        } catch (IllegalArgumentException expected) {
            rejectedOnBind = true;
        }
        check(
            rejectedOnBind,
            "bindCombinators accepted colliding keys ('g_0' vs '  g_0  ') after whitespace normalization",
            failures
        );

        // Scenario A: all groups direct-hit ('g_0', 'g_1'), while an extra colliding key ('g_0 ') is present -> must reject with 0 side effects
        AtomicInteger sideEffectsAllHit = new AtomicInteger(0);
        Map<String, EomMergeCombinator> allHitWithConflict = new LinkedHashMap<>();
        allHitWithConflict.put("g_0", (g, b) -> {
            sideEffectsAllHit.incrementAndGet();
            return b.size();
        });
        allHitWithConflict.put("g_1", (g, b) -> {
            sideEffectsAllHit.incrementAndGet();
            return b.size();
        });
        allHitWithConflict.put("g_0 ", (g, b) -> {
            sideEffectsAllHit.incrementAndGet();
            return -1;
        });
        boolean rejectedAllHit = false;
        try {
            conflictPlan.executeTopology(conflictSlots, Collections.emptyMap(), allHitWithConflict, () -> Boolean.TRUE);
        } catch (IllegalArgumentException expected) {
            rejectedAllHit = true;
        }
        check(
            rejectedAllHit && sideEffectsAllHit.get() == 0,
            "Conflicting combinator map with all groups direct-hitting was not rejected before side effects "
                + "(rejected=" + rejectedAllHit + ", sideEffects=" + sideEffectsAllHit.get() + ")",
            failures
        );

        // Scenario B: first group ('g_0') direct-hits while second group ('g_1') misses -> must reject BEFORE g_0 combinator runs
        AtomicInteger sideEffectsPartialHit = new AtomicInteger(0);
        Map<String, EomMergeCombinator> partialHitWithConflict = new LinkedHashMap<>();
        partialHitWithConflict.put("g_0", (g, b) -> {
            sideEffectsPartialHit.incrementAndGet();
            return b.size();
        });
        partialHitWithConflict.put("g_0 ", (g, b) -> {
            sideEffectsPartialHit.incrementAndGet();
            return -1;
        });
        boolean rejectedPartialHit = false;
        try {
            conflictPlan.executeTopology(conflictSlots, Collections.emptyMap(), partialHitWithConflict, () -> Boolean.TRUE);
        } catch (IllegalArgumentException expected) {
            rejectedPartialHit = true;
        }
        check(
            rejectedPartialHit && sideEffectsPartialHit.get() == 0,
            "Conflicting combinator map leaked partial callback side effects before rejection "
                + "(rejected=" + rejectedPartialHit + ", sideEffects=" + sideEffectsPartialHit.get() + ")",
            failures
        );
    }

    private static void check(boolean ok, String msg, List<String> failures) {
        if (!ok) {
            failures.add(msg);
        }
    }
}
