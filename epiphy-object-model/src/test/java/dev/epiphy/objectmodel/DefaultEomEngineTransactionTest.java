// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 覆盖 {@link DefaultEomEngine} 批量注册的事务原子性、{@link EomFastGate} 状态一致性及批内全局 ID 唯一性。
 */
class DefaultEomEngineTransactionTest {

    @AfterEach
    void tearDown() {
        EomFastGate.setPresetRedirectBridge(null);
        EomFastGate.resetForTestOnly();
    }

    @Test
    void batchCompileFailureLeavesEngineAndFastGateConsistentAndDoesNotPoisonSubsequentRegistrations() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        // 先注册一个已激活的基线单元（Control：失败批次不应破坏原有健康状态）
        EomUnitSpec preUnit = new EomUnitSpec("mod:pre_existing", "mod", "tp.pre");
        int preSlot = EomFastGate.allocateOrGetSlot(preUnit.unitId());
        engine.registerUnit(preUnit);
        assertTrue(engine.isUnitActive("tp.pre", "mod:pre_existing"));
        assertTrue(EomFastGate.isSlotActive(preSlot));

        // 构造一个包含合法目标 + 循环预设重定向失败目标的混合批次
        EomUnitSpec goodUnit = new EomUnitSpec("mod:good_in_batch", "mod", "tp.good");
        int goodSlot = EomFastGate.allocateOrGetSlot(goodUnit.unitId());
        // 刚分配的槽位先同步为未激活，验证失败批次不会把它提前翻成 true
        EomFastGate.syncUnitActiveState(goodUnit.unitId(), false);
        assertFalse(EomFastGate.isSlotActive(goodSlot));

        EomUnitSpec badCycleA = EomUnitSpec.builder("mod:bad_cycle_a", "mod", "tp.bad")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "p1", "p2")))
                .build();
        EomUnitSpec badCycleB = EomUnitSpec.builder("mod:bad_cycle_b", "mod", "tp.bad")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "p2", "p1")))
                .build();

        assertThrows(
                IllegalStateException.class,
                () -> engine.registerUnitsBatch(List.of(goodUnit, badCycleA, badCycleB)),
                "Batch containing cyclic preset redirect must fail compilation"
        );

        // Red 断言 1：引擎与 FastGate 必须保持一致，不得出现 isUnitActive=false 而 isSlotActive=true 的状态分裂
        assertFalse(engine.isUnitActive("tp.good", "mod:good_in_batch"),
                "Failed batch must not activate goodUnit in engine snapshot");
        assertFalse(EomFastGate.isSlotActive(goodSlot),
                "Failed batch must not leave goodUnit active in EomFastGate");

        // Control 断言：原有健康单元在引擎与 FastGate 中均未受损
        assertTrue(engine.isUnitActive("tp.pre", "mod:pre_existing"));
        assertTrue(EomFastGate.isSlotActive(preSlot));

        // Red 断言 2：失败批次的坏数据不得残留在内部目录中导致后续无关注册连坐失败
        EomUnitSpec unrelated = new EomUnitSpec("mod:unrelated_after_fail", "mod", "tp.unrelated");
        int unrelatedSlot = EomFastGate.allocateOrGetSlot(unrelated.unitId());
        engine.registerUnit(unrelated);
        assertTrue(engine.isUnitActive("tp.unrelated", "mod:unrelated_after_fail"));
        assertTrue(EomFastGate.isSlotActive(unrelatedSlot));
    }

    @Test
    void batchRegistrationRejectsDuplicateUnitIdAcrossDifferentTargets() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        EomUnitSpec first = new EomUnitSpec("mod:dup_unit", "mod", "tp.alpha");
        EomUnitSpec second = new EomUnitSpec("MOD:DUP_UNIT", "mod", "tp.beta");

        assertThrows(
                IllegalArgumentException.class,
                () -> engine.registerUnitsBatch(List.of(first, second)),
                "Batch with duplicate normalized unitId across different targetPoints must be rejected"
        );

        assertFalse(engine.isUnitActive("tp.alpha", "mod:dup_unit"));
        assertFalse(engine.isUnitActive("tp.beta", "mod:dup_unit"));

        // Control：合法不同 ID 批次应正常激活，且允许同一 targetPoint 上重复注册更新
        EomUnitSpec ok1 = new EomUnitSpec("mod:ok_1", "mod", "tp.alpha");
        EomUnitSpec ok2 = new EomUnitSpec("mod:ok_2", "mod", "tp.beta");
        engine.registerUnitsBatch(List.of(ok1, ok2));
        assertTrue(engine.isUnitActive("tp.alpha", "mod:ok_1"));
        assertTrue(engine.isUnitActive("tp.beta", "mod:ok_2"));

        EomUnitSpec ok1Updated = EomUnitSpec.builder("mod:ok_1", "mod", "tp.alpha")
                .arbitrationPriority(10)
                .build();
        engine.registerUnitsBatch(List.of(ok1Updated));
        assertTrue(engine.isUnitActive("tp.alpha", "mod:ok_1"));
    }

    @Test
    void concurrentReaderNeverObservesEngineActiveBeforeFastGateDuringLargeBatchCommit() throws Exception {
        for (int round = 0; round < 3; round++) {
            EomFastGate.resetForTestOnly();
            DefaultEomEngine engine = new DefaultEomEngine(true);

            final int count = 1000;
            List<EomUnitSpec> batch = new ArrayList<>(count);
            int lastSlot = -1;
            String lastTarget = "tp.batch_" + (count - 1);
            String lastUnitId = "mod:batch_unit_" + (count - 1);
            for (int i = 0; i < count; i++) {
                String uid = "mod:batch_unit_" + i;
                String tp = "tp.batch_" + i;
                int slot = EomFastGate.allocateOrGetSlot(uid);
                EomFastGate.syncUnitActiveState(uid, false);
                if (i == count - 1) {
                    lastSlot = slot;
                }
                batch.add(new EomUnitSpec(uid, "mod", tp));
            }
            assertFalse(EomFastGate.isSlotActive(lastSlot));

            final int observedSlot = lastSlot;
            AtomicBoolean done = new AtomicBoolean(false);
            AtomicInteger splitCount = new AtomicInteger(0);
            CountDownLatch readerReady = new CountDownLatch(1);

            Thread reader = new Thread(() -> {
                readerReady.countDown();
                while (!done.get()) {
                    if (engine.isUnitActive(lastTarget, lastUnitId)) {
                        if (!EomFastGate.isSlotActive(observedSlot)) {
                            splitCount.incrementAndGet();
                        }
                        break;
                    }
                }
            }, "eom-publish-observer-" + round);
            reader.start();
            readerReady.await();

            engine.registerUnitsBatch(batch);
            done.set(true);
            reader.join(5000);

            assertEquals(0, splitCount.get(),
                    "Concurrent reader observed Engine.isUnitActive=true while EomFastGate.isSlotActive=false (round " + round + ")");
            assertTrue(engine.isUnitActive(lastTarget, lastUnitId));
            assertTrue(EomFastGate.isSlotActive(observedSlot));
        }
    }

    @Test
    void crossTargetRedirectsEnforceGlobalCycleConflictAndTransitiveChainResolution() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        // 1. 跨目标点传递链展开：tp.one 定义 A->B，tp.two 定义 B->C，聚合后 A 应直接解析到 C
        EomUnitSpec presetChain1 = EomUnitSpec.builder("mod:preset_chain_1", "mod", "tp.one")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "a", "b")))
                .injectionRedirects(Map.of("inj.a", "inj.b"))
                .build();
        EomUnitSpec presetChain2 = EomUnitSpec.builder("mod:preset_chain_2", "mod", "tp.two")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "b", "c")))
                .injectionRedirects(Map.of("inj.b", "inj.c"))
                .build();
        engine.registerUnitsBatch(List.of(presetChain1, presetChain2));

        assertEquals("c", engine.resolvePresetRedirect("audio", "a"),
                "Cross-target preset redirect chain A->B->C must resolve transitively to C");
        assertEquals("c", engine.resolvePresetRedirect("audio", "b"));
        assertEquals("inj.c", engine.resolveInjectionRedirect("inj.a"),
                "Cross-target injection redirect chain A->B->C must resolve transitively to C");
        assertEquals("inj.c", EomFastGate.resolveActiveInjectionRedirect("inj.a"));

        // 2. 跨目标点构成环：tp.three 追加 C->A，聚合后 A->B->C->A 必须被拒绝且不污染原有状态
        EomUnitSpec closingPresetCycle = EomUnitSpec.builder("mod:preset_cycle_close", "mod", "tp.three")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "c", "a")))
                .build();
        assertThrows(
                IllegalStateException.class,
                () -> engine.registerUnit(closingPresetCycle),
                "Cross-target preset redirect cycle must be rejected"
        );
        assertFalse(engine.isUnitActive("tp.three", "mod:preset_cycle_close"));
        assertEquals("c", engine.resolvePresetRedirect("audio", "a"));

        EomUnitSpec closingInjCycle = EomUnitSpec.builder("mod:inj_cycle_close", "mod", "tp.four")
                .injectionRedirects(Map.of("inj.c", "inj.a"))
                .build();
        assertThrows(
                IllegalStateException.class,
                () -> engine.registerUnit(closingInjCycle),
                "Cross-target injection redirect cycle must be rejected"
        );
        assertFalse(engine.isUnitActive("tp.four", "mod:inj_cycle_close"));
        assertEquals("inj.c", engine.resolveInjectionRedirect("inj.a"));
    }

    @Test
    void reRegisteringFaultTrippedUnitClearsFastGateFaultAndRestoresConsistency() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        EomUnitSpec unit = new EomUnitSpec("mod:faulty_unit", "mod", "tp.faulty");
        int slot = EomFastGate.allocateOrGetSlot(unit.unitId());
        engine.registerUnit(unit);
        assertTrue(engine.isUnitActive("tp.faulty", "mod:faulty_unit"));
        assertTrue(EomFastGate.isSlotActive(slot));

        // 触发运行时故障直至达到默认熔断阈值（3）
        int threshold = EomFastGate.faultThresholdForSlot(slot);
        for (int i = 0; i < threshold; i++) {
            EomFastGate.onMethodFault(slot, new RuntimeException("boom-" + i));
        }
        assertTrue(EomFastGate.isSlotFaultTripped(slot), "Slot should be fault-tripped");
        assertFalse(EomFastGate.isSlotActive(slot), "Tripped slot must be inactive in FastGate");
        assertFalse(engine.isUnitActive("tp.faulty", "mod:faulty_unit"), "Tripped unit must be inactive in engine");

        // 重新注册同一节点：引擎与 FastGate 均应清除熔断残留并恢复一致激活态
        engine.registerUnit(unit);
        assertTrue(engine.isUnitActive("tp.faulty", "mod:faulty_unit"), "Re-registered unit must be active in engine");
        assertFalse(EomFastGate.isSlotFaultTripped(slot), "Re-registered unit must clear FastGate fault-tripped state");
        assertTrue(EomFastGate.isSlotActive(slot), "Re-registered unit must be active in FastGate");
    }

    @Test
    void primaryEngineHandoverEnforcesPublicationAuthorityAndCleansPredecessorState() {
        DefaultEomEngine engineA = new DefaultEomEngine(true);
        EomUnitSpec unit = new EomUnitSpec("mod:handover_unit", "mod", "tp.handover");
        int slot = EomFastGate.allocateOrGetSlot(unit.unitId());

        engineA.registerUnit(unit);
        assertTrue(engineA.isUnitActive("tp.handover", "mod:handover_unit"));
        assertTrue(EomFastGate.isSlotActive(slot));

        // 切换至空引擎 B：必须清理前任引擎 A 在 FastGate 留下的活跃态
        DefaultEomEngine engineB = new DefaultEomEngine(false);
        EomFastGate.setPrimaryEngine(engineB);
        assertFalse(engineB.isUnitActive("tp.handover", "mod:handover_unit"));
        assertFalse(EomFastGate.isSlotActive(slot),
                "Switching primary engine to empty engine B must deactivate predecessor A's FastGate slot");

        // B 注册单元后，旧引擎 A 撤销该单元：A 已失去发布权，不得关闭 B 在 FastGate 的活跃态
        engineB.registerUnit(unit);
        assertTrue(engineB.isUnitActive("tp.handover", "mod:handover_unit"));
        assertTrue(EomFastGate.isSlotActive(slot));

        engineA.revokeUnit(unit.unitId());
        assertFalse(engineA.isUnitActive("tp.handover", "mod:handover_unit"),
                "Predecessor engine A should still update its own local state");
        assertTrue(engineB.isUnitActive("tp.handover", "mod:handover_unit"),
                "Current primary engine B must remain active");
        assertTrue(EomFastGate.isSlotActive(slot),
                "Revoking on deposed engine A must not mutate primary engine B's FastGate state");
    }

    @Test
    void concurrentRedirectSnapshotPublicationNeverExposesEmptyWindow() throws Exception {
        DefaultEomEngine engine = new DefaultEomEngine(true);
        EomUnitSpec unit = EomUnitSpec.builder("mod:redir_live", "mod", "tp.redir")
                .injectionRedirects(Map.of("inj.live", "inj.target"))
                .build();
        engine.registerUnit(unit);
        assertEquals("inj.target", EomFastGate.resolveActiveInjectionRedirect("inj.live"));

        AtomicBoolean done = new AtomicBoolean(false);
        AtomicInteger emptyMisses = new AtomicInteger(0);
        AtomicInteger rankMisses = new AtomicInteger(0);
        CountDownLatch readerReady = new CountDownLatch(1);

        Thread reader = new Thread(() -> {
            readerReady.countDown();
            while (!done.get()) {
                if (!"inj.target".equals(EomFastGate.resolveActiveInjectionRedirect("inj.live"))) {
                    emptyMisses.incrementAndGet();
                }
                if (EomFastGate.getUnitOrderRank("mod:redir_live") != 0) {
                    rankMisses.incrementAndGet();
                }
            }
        }, "eom-redirect-reader");
        reader.start();
        readerReady.await();

        for (int i = 0; i < 2000; i++) {
            engine.registerUnit(unit);
        }
        done.set(true);
        reader.join(5000);

        assertEquals(0, emptyMisses.get(),
                "Concurrent reader observed empty/raw injection redirect during atomic snapshot republish");
        assertEquals(0, rankMisses.get(),
                "Concurrent reader observed missing unit order rank during atomic snapshot republish");
    }

    @Test
    void identicalRawRedirectsAcrossTargetsDoNotConflictWhenOneTargetFlattensTransitively() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        EomUnitSpec targetA1 = EomUnitSpec.builder("mod:a1", "mod", "tp.a")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "a", "b")))
                .injectionRedirects(Map.of("inj.a", "inj.b"))
                .build();
        EomUnitSpec targetA2 = EomUnitSpec.builder("mod:a2", "mod", "tp.a")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "b", "c")))
                .injectionRedirects(Map.of("inj.b", "inj.c"))
                .build();
        EomUnitSpec targetB = EomUnitSpec.builder("mod:b1", "mod", "tp.b")
                .presetRedirects(List.of(new EomPresetRedirect("audio", "a", "b")))
                .injectionRedirects(Map.of("inj.a", "inj.b"))
                .build();

        engine.registerUnitsBatch(List.of(targetA1, targetA2, targetB));
        assertEquals("c", engine.resolvePresetRedirect("audio", "a"));
        assertEquals("c", engine.resolvePresetRedirect("audio", "b"));
        assertEquals("inj.c", engine.resolveInjectionRedirect("inj.a"));
        assertEquals("inj.c", EomFastGate.resolveActiveInjectionRedirect("inj.a"));

        // Control：真正的原始声明冲突（a -> d）仍必须被拒绝
        EomUnitSpec conflicting = EomUnitSpec.builder("mod:c_conflict", "mod", "tp.c")
                .injectionRedirects(Map.of("inj.a", "inj.d"))
                .build();
        assertThrows(
                IllegalStateException.class,
                () -> engine.registerUnit(conflicting),
                "True cross-target raw redirect conflict must still be rejected"
        );
        assertEquals("inj.c", engine.resolveInjectionRedirect("inj.a"));
    }

    private static EomUnitSpec link(String id, String from, String to) {
        return EomUnitSpec.builder("mod:" + id, "mod", "tp." + id)
                .injectionRedirects(Map.of("inj." + from, "inj." + to))
                .presetRedirects(List.of(new EomPresetRedirect("audio", from, to))).build();
    }

    private record Observation(boolean admitted, boolean open, int rank, String injection, String preset,
                               int faults, boolean tripped) {}

    private static Observation observe(DefaultEomEngine engine, int slot) {
        assertEquals(engine.resolveInjectionRedirect("inj.a"), EomFastGate.resolveActiveInjectionRedirect("inj.a"));
        assertEquals(engine.resolvePresetRedirect("audio", "a"), EomFastGate.resolveActivePresetRedirect("audio", "a"));
        return new Observation(engine.isUnitActive("tp.a", "mod:a"), EomFastGate.isSlotActive(slot),
                EomFastGate.getUnitOrderRank("mod:a"), EomFastGate.resolveActiveInjectionRedirect("inj.a"),
                EomFastGate.resolveActivePresetRedirect("audio", "a"),
                EomFastGate.faultCountForSlot(slot), EomFastGate.isSlotFaultTripped(slot));
    }

    @Test
    void equivalentSequencesPublishSameTransitiveResult() {
        var a = link("a", "a", "b");
        var b = link("b", "b", "c");
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        var direct = new DefaultEomEngine(true);
        direct.registerUnitsBatch(List.of(a, b));
        var expected = new Observation(true, true, 0, "inj.c", "c", 0, false);
        assertEquals(expected, observe(direct, slot));
        var prepared = new DefaultEomEngine(false);
        prepared.registerUnit(b);
        prepared.registerUnit(a);
        EomFastGate.bindEngine(prepared);
        assertEquals(expected, observe(prepared, slot));
        EomFastGate.unbindEngine(prepared);
        assertEquals(expected, observe(direct, slot));
        EomFastGate.setPrimaryEngine(prepared);
        assertEquals(expected, observe(prepared, slot));
        prepared.revokeUnit(a.unitId());
        assertFalse(EomFastGate.isSlotActive(slot));
        prepared.registerUnit(a);
        assertEquals(expected, observe(prepared, slot));
    }

    @Test
    void failedTransferPreservesCurrentPublisherAndItsSubsequentRevocation() {
        var a = link("a", "a", "b");
        var old = new DefaultEomEngine(true);
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        EomFastGate.registerNodeDescriptor(new dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor(
                a, "prog", "node", "Host", "Mixin", "method", "", 3, null, slot, null, null, null));
        var before = observe(old, slot);
        var incompatible = new DefaultEomEngine(false);
        incompatible.registerUnit(link("other", "a", "d"));
        assertThrows(IllegalStateException.class, () -> EomFastGate.bindEngine(incompatible));
        assertEquals(1, EomFastGate.activeEngineCount());
        assertEquals(before, observe(old, slot));
        assertThrows(IllegalStateException.class, () -> EomFastGate.setPrimaryEngine(incompatible));
        assertEquals(before, observe(old, slot));
        old.revokeUnit(a.unitId());
        assertFalse(observe(old, slot).open());
    }

    @Test
    void cleanHandoverEqualsFreshActivationAfterPartialOrFullFaults() {
        var a = link("a", "a", "b");
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        for (int count : List.of(1, EomFastGate.faultThresholdForSlot(slot))) {
            var old = new DefaultEomEngine(true);
            old.registerUnit(a);
            var clean = observe(old, slot);
            for (int i = 0; i < count; i++) EomFastGate.onMethodFault(slot, new RuntimeException());
            var faulted = observe(old, slot);
            EomFastGate.setPrimaryEngine(old);
            assertEquals(faulted, observe(old, slot), "Re-selecting a publisher must not heal faults");
            var next = new DefaultEomEngine(false);
            next.registerUnit(a);
            EomFastGate.setPrimaryEngine(next);
            assertEquals(clean, observe(next, slot));
        }
    }

    @Test
    void lateSlotAllocationAndFaultedFallbackMatchEarlyAllocation() {
        var a = link("a", "a", "b");
        var old = new DefaultEomEngine(true);
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        assertFalse(EomFastGate.isSlotActive(slot), "An unregistered slot cannot become live by allocating it late");
        old.registerUnit(a);
        assertTrue(EomFastGate.isSlotActive(slot));
        for (int i = 0; i < EomFastGate.faultThresholdForSlot(slot); i++)
            EomFastGate.onMethodFault(slot, new RuntimeException());
        var tripped = observe(old, slot);
        assertTrue(tripped.tripped());
        var temp = new DefaultEomEngine(false);
        temp.registerUnit(a);
        EomFastGate.bindEngine(temp);
        assertTrue(observe(temp, slot).open());
        EomFastGate.unbindEngine(temp);
        assertEquals(tripped, observe(old, slot));
        assertTrue(EomFastGate.resetSlotFaultAndSetActive(slot, true));
        assertTrue(observe(old, slot).open());
    }

    @Test
    void reattachingDescriptorsMustNotUndoRevocation() {
        var a = link("a", "a", "b");
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        EomFastGate.registerNodeDescriptor(new dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor(
                a, "prog", "node", "Host", "Mixin", "method", "", 3, null, slot, null, null, null));
        var engine = new DefaultEomEngine(true);
        engine.revokeUnit(a.unitId());
        var expected = observe(engine, slot);
        EomFastGate.setPrimaryEngine(new DefaultEomEngine(false));
        EomFastGate.setPrimaryEngine(engine);
        assertEquals(expected, observe(engine, slot));
        engine.registerUnit(a);
        assertTrue(observe(engine, slot).open());
    }

    @Test
    void ownershipAndRegistrationCommuteEvenWhenTheyRace() throws Exception {
        var a = link("a", "a", "b");
        var b = link("b", "b", "c");
        int slot = EomFastGate.allocateOrGetSlot(a.unitId());
        var baseline = new DefaultEomEngine(true);
        baseline.registerUnitsBatch(List.of(a, b));
        var expected = observe(baseline, slot);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 100; round++) {
                var staged = new DefaultEomEngine(false);
                staged.registerUnit(a);
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var compile = pool.submit(() -> { barrier.await(); return staged.registerUnit(b); });
                var transfer = pool.submit(() -> { barrier.await(); EomFastGate.bindEngine(staged); return null; });
                compile.get(5, java.util.concurrent.TimeUnit.SECONDS);
                transfer.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(expected, observe(staged, slot));
                EomFastGate.unbindEngine(staged);
                assertEquals(expected, observe(baseline, slot));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ownerRecoveryRequiresExplicitResubmissionAndKeepsOtherUnitsRevoked() {
        var engine = new DefaultEomEngine(true);
        var a = link("a", "a", "b");
        var b = link("b", "b", "c");
        engine.registerUnitsBatch(List.of(a, b));
        engine.revokeOwner("mod");
        engine.allowFutureRegistrations(" MOD ");
        assertFalse(engine.isUnitActive("tp.a", a.unitId()));
        assertFalse(engine.isUnitActive("tp.b", b.unitId()));
        engine.registerUnit(a);
        assertEquals("inj.b", EomFastGate.resolveActiveInjectionRedirect("inj.a"));
        assertFalse(engine.isUnitActive("tp.b", b.unitId()));
    }

    @Test
    void spiWithOnlyExportedPlansUsesTheSameGlobalCompilation() {
        var source = new DefaultEomEngine(false);
        source.registerUnitsBatch(List.of(link("a", "a", "b"), link("b", "b", "c")));
        int slot = EomFastGate.allocateOrGetSlot("mod:a");
        var spi = dev.epiphy.objectmodel.api.EomEngineSpi.class;
        var external = spi.cast(java.lang.reflect.Proxy.newProxyInstance(spi.getClassLoader(), new Class<?>[]{spi},
                (proxy, method, args) -> {
                    if (method.getName().equals("equals")) return proxy == args[0];
                    if (method.isDefault() && !method.getName().equals("exportAllPlans"))
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    return method.invoke(source, args);
                }));
        EomFastGate.setPrimaryEngine(external);
        assertEquals(new Observation(true, true, 0, "inj.c", "c", 0, false), observe(source, slot));
    }

    @Test
    void singleTransferNeverExposesNewPublisherWithOldGate() throws Exception {
        var a = new DefaultEomEngine(false);
        var b = new DefaultEomEngine(false);
        a.registerUnit(link("a", "a", "b"));
        int slot = EomFastGate.allocateOrGetSlot("mod:a");
        for (int i = 0; i < 1500; i++) EomFastGate.allocateOrGetSlot("mod:p" + i);
        EomFastGate.setPrimaryEngine(a);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 12; i++) {
                EomFastGate.setPrimaryEngine(a);
                var ready = new CountDownLatch(1);
                var reader = pool.submit(() -> {
                    assertEquals(a, EomFastGate.primaryOrLatestEngine());
                    assertTrue(EomFastGate.isSlotActive(slot));
                    ready.countDown();
                    while (EomFastGate.primaryOrLatestEngine() != b) {
                        if (Thread.interrupted()) throw new AssertionError("Reader interrupted");
                        Thread.onSpinWait();
                    }
                    assertFalse(EomFastGate.isSlotActive(slot), "Previous slot still open after observing B");
                    assertEquals(-1, EomFastGate.getUnitOrderRank("mod:a"));
                    assertEquals("inj.a", EomFastGate.resolveActiveInjectionRedirect("inj.a"));
                });
                assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
                EomFastGate.setPrimaryEngine(b);
                reader.get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally { pool.shutdownNow(); }
    }
}
