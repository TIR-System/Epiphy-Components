// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import java.util.List;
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
}
