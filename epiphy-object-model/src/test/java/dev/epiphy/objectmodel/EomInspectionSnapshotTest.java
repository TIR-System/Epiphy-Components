// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.inspect.EomInspectionJsonExporter;
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证跨环境纯 Java 17 {@link EomInspectionSnapshot}（在线运行态与离线无副作用模式）及 JSON 导出的准确性。
 */
public class EomInspectionSnapshotTest {

    @BeforeEach
    void setUp() {
        EomFastGate.resetForTestOnly();
    }

    @AfterEach
    void tearDown() {
        EomFastGate.resetForTestOnly();
    }

    @Test
    void offlineCaptureDoesNotMutateGlobalFastGateAndExportsValidSchema() {
        Properties p1 = new Properties();
        p1.setProperty("owner", "epiphy_surface2d");
        p1.setProperty("programId", "gui_interception");
        p1.setProperty("nodeId", "slot_before");
        p1.setProperty("unitId", "epiphy_surface2d:gui_interception/slot_before");
        p1.setProperty("targetPoint", "mc.gui.slot.render");
        p1.setProperty("scope", "COMPOSABLE");
        p1.setProperty("intrusiveness", "WRAP");
        p1.setProperty("arbitrationPriority", "20");
        p1.setProperty("enclosingClass", "dev.epiphy.surface2d.mixin.client.Surface2DGuiMixins");
        p1.setProperty("mixinClass", "dev.epiphy.surface2d.mixin.client.Surface2DGuiMixins$SlotMixin");
        p1.setProperty("sourceMethodName", "epiphy$beforeSlot");
        p1.setProperty("sourceMethodDesc", "(Lgame/Context;)V");

        Properties p2 = new Properties();
        p2.setProperty("owner", "addon_demo");
        p2.setProperty("programId", "slot_ext");
        p2.setProperty("nodeId", "after_overlay");
        p2.setProperty("unitId", "addon_demo:slot_ext/after_overlay");
        p2.setProperty("targetPoint", "mc.gui.slot.render");
        p2.setProperty("scope", "COMPOSABLE");
        p2.setProperty("intrusiveness", "OBSERVE");
        p2.setProperty("after", "epiphy_surface2d:gui_interception/slot_before");

        EomManagedNodeDescriptor d1 = EomFastGate.parseNodeDescriptorDetached(p1, 1);
        EomManagedNodeDescriptor d2 = EomFastGate.parseNodeDescriptorDetached(p2, 2);

        // 离线捕获不应向全局 EomFastGate 注册任何节点
        assertEquals(0, EomFastGate.allLoadedNodes().size());

        EomInspectionSnapshot offline = EomInspectionSnapshot.captureFromOfflineDescriptors(List.of(d2, d1));
        assertFalse(offline.liveRuntime());
        assertEquals(EomInspectionSnapshot.SCHEMA_VERSION, offline.schemaVersion());
        assertEquals(2, offline.totalManagedNodes());
        assertEquals(1, offline.targetPoints().size());

        EomInspectionSnapshot.TargetPointReport tp = offline.targetPoints().get(0);
        assertEquals("mc.gui.slot.render", tp.targetPoint());
        assertEquals(2, tp.admittedNodes().size());
        assertEquals("epiphy_surface2d:gui_interception/slot_before", tp.admittedNodes().get(0).unitId());
        assertEquals("addon_demo:slot_ext/after_overlay", tp.admittedNodes().get(1).unitId());
        assertEquals(1, tp.dagEdges().size());
        assertEquals("epiphy_surface2d:gui_interception/slot_before", tp.dagEdges().get(0).fromUnitId());
        assertEquals("addon_demo:slot_ext/after_overlay", tp.dagEdges().get(0).toUnitId());

        var hook = offline.managedHooks().stream()
                .filter(known -> known.sourceMethodName().equals("epiphy$beforeSlot"))
                .findFirst().orElseThrow();
        assertEquals("(Lgame/Context;)V", hook.sourceMethodDescriptor());
        assertFalse(hook.slotActive());

        String json = EomInspectionJsonExporter.toJson(offline, true);
        assertTrue(json.contains("\"managedHooks\":"));
        assertTrue(json.contains("\"sourceMethodDescriptor\": \"(Lgame/Context;)V\""));
        assertTrue(json.contains("\"schemaVersion\": \"eom.inspect@1\""));
        assertTrue(json.contains("\"liveRuntime\": false"));
        assertTrue(json.contains("\"targetPoint\": \"mc.gui.slot.render\""));
        assertTrue(json.contains("\"from\": \"epiphy_surface2d:gui_interception/slot_before\""));
    }

    @Test
    void liveCaptureReflectsFastGateFaultTripAndManualSlotReset() {
        DefaultEomEngine engine = new DefaultEomEngine(true);

        Properties props = new Properties();
        props.setProperty("owner", "epiphy_surface2d");
        props.setProperty("programId", "gui_interception");
        props.setProperty("nodeId", "inner_blit");
        props.setProperty("unitId", "epiphy_surface2d:gui_interception/inner_blit");
        props.setProperty("targetPoint", "mc.gui.blit");
        props.setProperty("faultTripThreshold", "2");
        EomManagedNodeDescriptor liveDesc = EomFastGate.parseNodeDescriptorFromProperties(props);
        EomFastGate.registerNodeDescriptor(liveDesc);

        // 同时注册一条互斥落选节点，验证 rejectedNodes 汇总
        engine.registerUnitFromMap("conflict_mod", "rival_blit", Map.of(
                "targetPoint", "mc.gui.blit",
                "scope", "COMPOSABLE",
                "intrusiveness", "REPLACE",
                "arbitrationPriority", 1,
                "conflictsWith", List.of("epiphy_surface2d:gui_interception/inner_blit")
        ));

        EomInspectionSnapshot snap1 = EomInspectionSnapshot.captureLive(engine);
        assertTrue(snap1.liveRuntime());
        assertEquals(1, snap1.targetPoints().size());
        EomInspectionSnapshot.TargetPointReport tp1 = snap1.targetPoints().get(0);
        assertEquals(1, tp1.admittedNodes().size());
        assertEquals(1, tp1.rejectedNodes().size());
        assertTrue(tp1.admittedNodes().get(0).slotActive());

        // 连续触发 2 次故障使槽位熔断
        EomFastGate.onMethodFault(liveDesc.slotId, new IllegalStateException("simulated render fault 1"));
        EomFastGate.onMethodFault(liveDesc.slotId, new IllegalStateException("simulated render fault 2"));
        assertFalse(EomFastGate.isSlotActive(liveDesc.slotId));
        assertEquals(2, EomFastGate.faultCountForSlot(liveDesc.slotId));

        // 复位槽位并恢复激活
        assertTrue(EomFastGate.resetSlotFaultAndSetActive(liveDesc.slotId, true));
        assertTrue(EomFastGate.isSlotActive(liveDesc.slotId));
        assertEquals(0, EomFastGate.faultCountForSlot(liveDesc.slotId));
    }
}
