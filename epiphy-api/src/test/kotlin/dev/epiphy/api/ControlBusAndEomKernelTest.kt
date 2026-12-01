// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.bus.CapabilityAction
import dev.epiphy.api.bus.CapabilityAvailability
import dev.epiphy.api.bus.CapabilityAvailabilityPolicy
import dev.epiphy.api.bus.CoordinationBroker
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.DirectCoreWindow
import dev.epiphy.api.bus.RevokedCoreWindowException
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.objectmodel.EomScope
import dev.epiphy.api.objectmodel.EomUnitSpec
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7CapabilityCatalog
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7Program
import dev.epiphy.api.v7.V7ProgramRuntime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class ControlBusAndEomKernelTest {

    @Test
    fun `DirectCoreWindow enforces epoch check on every call even when cached across frames`() {
        val epochSlot = AtomicInteger(7)
        val fakeClock = object : CoreFrameClockView {
            override fun nowNano(): Long = 123_456_789L
            override fun elapsedMillis(): Double = 123.4
        }

        assertThrows(IllegalArgumentException::class.java) {
            WindowRequest("fx3d.batch", "epiphy_fx3d", CorePrimitiveTarget.FRAME_CLOCK, "   ")
        }

        val cachedWindowField = DirectCoreWindow(
            featureId = "fx3d.batch_clock",
            ownerModuleId = "epiphy_fx3d",
            targetPrimitive = CorePrimitiveTarget.FRAME_CLOCK,
            reason = "Per-vertex orbit transform monotonic timestamp read",
            grantedEpoch = 7,
            epochSlot = epochSlot,
            rawFacet = fakeClock
        )

        assertEquals(123_456_789L, cachedWindowField.access { it.nowNano() })
        assertTrue(cachedWindowField.isActive)

        epochSlot.incrementAndGet()
        assertFalse(cachedWindowField.isActive)

        assertThrows(RevokedCoreWindowException::class.java) {
            cachedWindowField.access { it.nowNano() }
        }
        assertNull(cachedWindowField.accessOrNull { it.elapsedMillis() })
    }

    @Test
    fun `EOM thin contract and object_model@1 V7 capability enforce ISOLATED minimal slots and static matrix`() {
        assertEquals(EomScope.COMPOSABLE, EomScope.parse(null))
        assertEquals(EomScope.COMPOSABLE, EomUnitSpec("demo:default_scope", "demo", "tp.default").scope)

        assertThrows(IllegalArgumentException::class.java) {
            EomUnitSpec(
                unitId = "epiphy_fx3d:empty_isolated",
                owner = "epiphy_fx3d",
                targetPoint = "fx3d.item.render",
                scope = EomScope.ISOLATED,
                isolatedSlots = emptySet()
            )
        }
        val valid = EomUnitSpec(
            unitId = "epiphy_fx3d:item_hook",
            owner = "epiphy_fx3d",
            targetPoint = "fx3d.item.render",
            scope = EomScope.ISOLATED,
            isolatedSlots = setOf("item_renderer.render")
        )
        assertEquals(EomScope.ISOLATED, valid.scope)

        // PresetRegistry 冷路径重定向与环保护验证
        val reg = PresetRegistry.domain<String>("test_redirect_domain")
        reg.register("vanilla_preset", "base_value")
        reg.register("addon_preset", "override_value")
        try {
            PresetRegistry.globalRedirectResolver = { dom, pid ->
                if (dom == "test_redirect_domain" && pid == "vanilla_preset") "addon_preset" else null
            }
            assertEquals("override_value", reg.resolve("vanilla_preset"))
            assertTrue(reg.has("vanilla_preset"))

            // 成环重定向时安全检测环路并回退原始预设
            PresetRegistry.globalRedirectResolver = { _, pid ->
                when (pid) {
                    "vanilla_preset" -> "cyc_a"
                    "cyc_a" -> "cyc_b"
                    else -> "cyc_a"
                }
            }
            assertEquals("base_value", reg.resolve("vanilla_preset"))
        } finally {
            PresetRegistry.globalRedirectResolver = null
            reg.clear()
        }

        assertEquals("object_model", V7Capability.OBJECT_MODEL.id)
        assertNotNull(V7OperationMatrix.resolve("object_model", "register"))
        assertNotNull(V7OperationMatrix.resolve("object_model", "revoke"))

        val catalog = object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = setOf(1)
            override fun providerModuleId(capabilityId: String): String = "epiphy"
        }
        val runtime = V7ProgramRuntime(catalog)
        val eomManifest = V7Program.create(owner = "demo_mod", programId = "eom_decl") {
            step(
                on = "object_model@1",
                op = "register",
                target = "demo_mod:overlay_a",
                params = mapOf("targetPoint" to "surface2d.panel.compose", "scope" to "COMPOSABLE")
            )
        }
        val report = runtime.validateBatch(listOf(eomManifest))
        assertTrue(report.valid, "Expected object_model@1 manifest to pass validation: ${report.errors}")
        assertEquals(1, report.staticStepCount)
    }

    @Test
    fun `bus signal capability is strictly blocked for external V7 manifests`() {
        val catalog = object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = setOf(1)
            override fun providerModuleId(capabilityId: String): String = "epiphy"
        }
        val runtime = V7ProgramRuntime(catalog)

        val spoofedManifest = V7Program.create(owner = "rogue_pack", programId = "spoof_trip") {
            step(
                on = V7Capability.BUS_SIGNAL.id,
                op = "trip",
                params = mapOf("reason" to "forged circuit breaker trip")
            )
        }

        val report = runtime.validateBatch(listOf(spoofedManifest))
        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("INTERNAL_MODULE_ONLY") })
    }

    @Test
    fun `CoordinationBroker cuts ping-pong recursion at maxHopDepth without stack overflow`() {
        val broker = CoordinationBroker(maxHopDepth = 4)
        var hopObserved = 0

        broker.subscribe("sync.anchor") { payload ->
            hopObserved++
            broker.publish("mod_b", "sync.beat", payload)
        }
        broker.subscribe("sync.beat") { payload ->
            hopObserved++
            broker.publish("mod_a", "sync.anchor", payload)
        }

        val completedWithoutCut = broker.publish("mod_a", "sync.anchor", mapOf("tick" to 10))
        assertFalse(completedWithoutCut)
        assertEquals(4, hopObserved)
        assertEquals(1L, broker.droppedLoopEvents)
    }

    @Test
    fun `six-state capability availability policy maps every state to deterministic caller action`() {
        assertEquals(
            CapabilityAction.PROCEED,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.AVAILABLE, strictRequired = true)
        )
        assertEquals(
            CapabilityAction.FAIL,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.CLIENT_ONLY_ON_SERVER, strictRequired = true, crossDistSharedManifest = false)
        )
        assertEquals(
            CapabilityAction.SKIP_SIDE,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.CLIENT_ONLY_ON_SERVER, strictRequired = true, crossDistSharedManifest = true)
        )
        assertEquals(
            CapabilityAction.FAIL,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.MODULE_MISSING, strictRequired = true)
        )
        assertEquals(
            CapabilityAction.DEGRADE,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.MODULE_MISSING, strictRequired = false)
        )
        assertEquals(
            CapabilityAction.FAIL,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.VERSION_MISMATCH, strictRequired = false)
        )
        assertEquals(
            CapabilityAction.FAIL,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.EXECUTOR_NOT_REGISTERED, strictRequired = false)
        )
        assertEquals(
            CapabilityAction.DEGRADE,
            CapabilityAvailabilityPolicy.resolveAction(CapabilityAvailability.NOT_BOOTSTRAPPED, strictRequired = false)
        )
    }
}
