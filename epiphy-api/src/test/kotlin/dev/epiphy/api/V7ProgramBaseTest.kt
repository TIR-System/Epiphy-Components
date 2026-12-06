// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api

import dev.epiphy.api.v7.QuantityDimension
import dev.epiphy.api.v7.V7CapabilityCatalog
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7CapabilityRef
import dev.epiphy.api.v7.V7CommonDefaults
import dev.epiphy.api.v7.V7ConflictPolicy
import dev.epiphy.api.v7.V7Defaults
import dev.epiphy.api.v7.V7DefineKind
import dev.epiphy.api.v7.V7Format
import dev.epiphy.api.v7.V7Program
import dev.epiphy.api.v7.V7ProgramManifest
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.api.v7.V7RunStep
import dev.epiphy.api.v7.V7TypedValue
import dev.epiphy.api.v7.V7Values
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI

/**
 * V7 通用声明式基座全量回归测试：
 * 覆盖量纲换算、强类型 API 与纯数据 IR 同构、执行器缺失拦截、STATIC/RUNTIME 分流、
 * 锁外派发防死锁、Phase 2 异常补偿回滚、基于 catalog 的主版本解析、词表/cost 配额与 Builder 类型防护。
 */
class V7ProgramBaseTest {

    private fun stubCatalog(caps: Map<String, Pair<String, Set<Int>>>): V7CapabilityCatalog =
        object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = caps[capabilityId]?.second ?: emptySet()
            override fun providerModuleId(capabilityId: String): String? = caps[capabilityId]?.first
        }

    @Test
    fun `typed quantities convert losslessly within dimension and reject cross-dimension assignments`() {
        val durTicks = V7Values.parseUntrustedVar("20 tick", "fade") as V7TypedValue.Duration
        assertEquals(1000.0, durTicks.millis, 1e-6)
        assertEquals(1.0, durTicks.toSeconds(), 1e-6)

        val angleDeg = V7Values.parseUntrustedVar("180 deg", "tilt") as V7TypedValue.Angle
        assertEquals(PI, angleDeg.radians, 1e-6)
        assertEquals(180.0, angleDeg.toDegrees(), 1e-6)

        val rate = V7Values.parseUntrustedVar("90 deg/s", "spin") as V7TypedValue.AngularRate
        assertEquals(PI / 2.0, rate.radPerSec, 1e-6)

        val px64 = V7Values.parseUntrustedVar("32 px@64", "origin") as V7TypedValue.ItemLength
        assertEquals(0.5, px64.normalizedUnits, 1e-6)

        val col = V7Values.parseUntrustedVar("#E89B24", "color") as V7TypedValue.Color
        assertEquals(0xFFE89B24.toInt(), col.argb)
        assertEquals("#E89B24", col.toHexString())

        assertThrows(IllegalArgumentException::class.java) {
            V7Values.requireDimension(durTicks, QuantityDimension.WORLD_LENGTH, "audio.range")
        }
    }

    @Test
    fun `V7 separates STATIC_LOAD execution from RUNTIME_DISPATCH template registration and resolves versions from catalog`() {
        val catalog = stubCatalog(
            mapOf(
                "fx3d.item" to ("epiphy_fx3d" to setOf(2)),
                "fx3d.point_instance" to ("epiphy_fx3d" to setOf(1)),
                "audio.field" to ("epiphy" to setOf(1)),
                "surface2d.hud" to ("epiphy_surface2d" to setOf(1))
            )
        )
        val runtime = V7ProgramRuntime(catalog)
        val staticApplied = ArrayList<V7ResolvedStep>()
        val runtimeRegistered = ArrayList<V7ResolvedStep>()
        val runtimeTriggered = ArrayList<Pair<V7ResolvedStep, Map<String, Any?>>>()
        val revokedIds = ArrayList<String>()

        val recorder = object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) { staticApplied.add(step) }
            override fun registerRuntimeTemplate(step: V7ResolvedStep) { runtimeRegistered.add(step) }
            override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
                runtimeTriggered.add(step to runtimeContext)
            }
            override fun onProgramRevoked(programId: String) { revokedIds.add(programId) }
        }
        runtime.registerExecutor("fx3d.item", recorder)
        runtime.registerExecutor("audio.field", recorder)
        runtime.registerExecutor("surface2d.hud", recorder)

        // 不显式写 @major，自动按 catalog 唯一主版本解析（fx3d.item -> 2）
        val progFromApi = V7Program.create(owner = "example_pack", programId = "demo_prog") {
            localMaterial("ribbon_glow", mapOf("texture" to "epiphy:textures/effect/white_pixel.png", "blend" to "additive"))
            defineMaterial("flare_mat", mapOf("texture" to "epiphy:textures/effect/white_pixel.png", "blend" to "additive"))
            definePreset("cross3_flare", "fx3d.point_instance", mapOf("shape" to "cross3", "mat" to "example_pack:flare_mat"))
            commonDefaults(namespace = "example_pack", group = "demo_group")
            runtimeDefaults(tier = "high", lifeMode = "timed", priority = 80, cost = 2)
            variable("effectRadius", V7Values.blocks(30.0))
            variable("fadeDur", V7Values.ticks(20.0))
            step(
                on = "fx3d.item",
                op = "bind",
                target = "example_pack:demo_item",
                params = mapOf("mat" to "\$locals.materials.ribbon_glow", "extraOffset" to "12 px@64")
            )
            step(
                on = "audio.field",
                op = "bind",
                target = "example_pack:demo_block",
                params = mapOf("range" to "\$vars.effectRadius", "fadeIn" to "\$vars.fadeDur", "sound" to "example_pack:test_sound")
            )
            step(
                on = "surface2d.hud",
                op = "open",
                target = "hud",
                meta = mapOf("includeOnce" to true),
                params = mapOf("duration" to "3000 ms", "text" to "ready")
            )
        }

        val rawMap = mapOf(
            "format" to 7,
            "owner" to "example_pack",
            "programId" to "demo_prog",
            "locals" to mapOf(
                "materials" to mapOf(
                    "ribbon_glow" to mapOf("texture" to "epiphy:textures/effect/white_pixel.png", "blend" to "additive")
                )
            ),
            "define" to mapOf(
                "materials" to mapOf(
                    "example_pack:flare_mat" to mapOf("texture" to "epiphy:textures/effect/white_pixel.png", "blend" to "additive")
                ),
                "presets" to mapOf(
                    "example_pack:cross3_flare" to mapOf(
                        "capability" to "fx3d.point_instance",
                        "shape" to "cross3",
                        "mat" to "example_pack:flare_mat"
                    )
                )
            ),
            "defaults" to mapOf(
                "common" to mapOf("namespace" to "example_pack", "group" to "demo_group"),
                "runtime" to mapOf("tier" to "high", "lifeMode" to "timed", "priority" to 80, "cost" to 2),
                "vars" to mapOf("effectRadius" to "30 block", "fadeDur" to "20 tick")
            ),
            "run" to listOf(
                mapOf("on" to "fx3d.item", "op" to "bind", "target" to "example_pack:demo_item", "params" to mapOf("mat" to "\$locals.materials.ribbon_glow", "extraOffset" to "12 px@64")),
                mapOf("on" to "audio.field", "op" to "bind", "target" to "example_pack:demo_block", "params" to mapOf("range" to "\$vars.effectRadius", "fadeIn" to "\$vars.fadeDur", "sound" to "example_pack:test_sound")),
                mapOf("on" to "surface2d.hud", "op" to "open", "target" to "hud", "meta" to mapOf("includeOnce" to true), "params" to mapOf("duration" to "3000 ms", "text" to "ready"))
            )
        )
        val progFromUntrusted = V7ProgramParser.parseUntrusted(rawMap)
        assertEquals(progFromApi.inferRequiredCapabilities(), progFromUntrusted.inferRequiredCapabilities())

        val report = runtime.loadBatch(listOf(progFromUntrusted))
        assertTrue(report.valid, "Expected valid load, got errors: ${report.errors}")
        assertEquals(2, report.staticStepCount)
        assertEquals(1, report.runtimeTemplateCount)

        // 加载期：仅执行 2 个 STATIC_LOAD，surface2d.hud/open 仅登记模板，绝不提前触发！
        assertEquals(2, staticApplied.size)
        assertEquals(2, staticApplied[0].resolvedMajor)
        assertEquals("12 px@64", staticApplied[0].params["extraOffset"])
        assertEquals(1, runtimeRegistered.size)
        assertEquals(0, runtimeTriggered.size)

        // 显式触发运行期模板才真正执行
        val triggeredCount = runtime.triggerRuntimeSteps("demo_prog", mapOf("player" to "tester"))
        assertEquals(1, triggeredCount)
        assertEquals(1, runtimeTriggered.size)
        assertEquals("tester", runtimeTriggered[0].second["player"])
        assertEquals("high", runtimeTriggered[0].first.runtimeMeta["tier"])
        assertEquals(true, runtimeTriggered[0].first.runtimeMeta["includeOnce"])

        // 原子撤销同时清理 define 与运行期模板
        assertTrue(runtime.revokeProgram("demo_prog"))
        assertNull(runtime.getDefined(V7DefineKind.MATERIAL, "example_pack:flare_mat"))
        assertTrue(runtime.getRuntimeTemplates("demo_prog").isEmpty())
        assertTrue(revokedIds.contains("demo_prog"))
    }

    @Test
    fun `loadBatch rejects missing executor instead of silently dropping steps, and dispatches outside internal lock with rollback on failure`() {
        val catalog = stubCatalog(
            mapOf(
                "fx3d.item" to ("epiphy_fx3d" to setOf(2)),
                "audio.field" to ("epiphy" to setOf(1))
            )
        )
        val runtime = V7ProgramRuntime(catalog)

        val prog = V7Program.create("pack_x", "prog_x") {
            defineMaterial("m1", mapOf("blend" to "additive"))
            step("fx3d.item", "bind", target = "pack_x:item1")
            step("audio.field", "bind", target = "pack_x:blk1", params = mapOf("range" to "15 block", "sound" to "pack:sample"))
        }

        // 1. validateBatch（纯静态检查）允许无 executor，但 loadBatch 必须拒绝，绝不静默丢弃步骤
        assertTrue(runtime.validateBatch(listOf(prog)).valid)
        val noExecLoad = runtime.loadBatch(listOf(prog))
        assertFalse(noExecLoad.valid)
        assertTrue(noExecLoad.errors.any { it.contains("no V7CapabilityExecutor is registered") })
        assertNull(runtime.getDefined(V7DefineKind.MATERIAL, "pack_x:m1"))

        // 2. 验证 dispatch 在内部锁外执行：executor 内部在另一条线程并发读取 activeProgramIds 不会死锁
        val unlockedReadOk = AtomicBoolean(false)
        runtime.registerExecutor("fx3d.item", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                val latch = CountDownLatch(1)
                val t = Thread {
                    if ("prog_x" in runtime.activeProgramIds()) {
                        unlockedReadOk.set(true)
                    }
                    latch.countDown()
                }
                t.start()
                assertTrue(latch.await(2, TimeUnit.SECONDS), "Deadlock detected: dispatchPhase2 must not hold internal lock")
            }
        })
        runtime.registerExecutor("audio.field", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {}
        })
        assertTrue(runtime.loadBatch(listOf(prog)).valid)
        assertTrue(unlockedReadOk.get())

        // 3. 验证 Phase 2 中途抛异常时，自动回滚新提交的 define/activePrograms 并回调 onProgramRevoked 清理已执行的前序步骤
        val revokedOnFailure = ArrayList<String>()
        runtime.registerExecutor("fx3d.item", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {}
            override fun onProgramRevoked(programId: String) { revokedOnFailure.add(programId) }
        })
        runtime.registerExecutor("audio.field", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                throw IllegalStateException("simulated GPU context failure")
            }
        })
        val progFail = V7Program.create("pack_fail", "prog_fail") {
            defineMaterial("m_fail", mapOf("blend" to "screen"))
            step("fx3d.item", "bind", target = "pack_fail:item")
            step("audio.field", "bind", target = "pack_fail:blk", params = mapOf("range" to "8 block", "sound" to "pack:sample"))
        }
        val failReport = runtime.loadBatch(listOf(progFail))
        assertFalse(failReport.valid)
        assertTrue(failReport.errors.any { it.contains("simulated GPU context failure") })
        assertNull(runtime.getDefined(V7DefineKind.MATERIAL, "pack_fail:m_fail"))
        assertFalse("prog_fail" in runtime.activeProgramIds())
        assertTrue("prog_fail" in revokedOnFailure)
        // 先前已成功的 prog_x 必须毫发无损
        assertNotNull(runtime.getDefined(V7DefineKind.MATERIAL, "pack_x:m1"))
    }

    @Test
    fun `V7 enforces multi-major ambiguity rejection, vocab and cost quotas, builder type safety, and atomic reload rollback`() {
        val catalog = stubCatalog(
            mapOf(
                "fx3d.item" to ("epiphy_fx3d" to setOf(1, 2)), // 故意提供双主版本以验证无 @ 时的歧义拒绝
                "surface2d.hud" to ("epiphy_surface2d" to setOf(1)),
                "audio.field" to ("epiphy" to setOf(1))
            )
        )
        val runtime = V7ProgramRuntime(catalog)
        val noopExec = object : V7CapabilityExecutor {}
        runtime.registerExecutor("fx3d.item", noopExec)
        runtime.registerExecutor("surface2d.hud", noopExec)
        runtime.registerExecutor("audio.field", noopExec)

        // 1. 多主版本提供方 + 未显式写 @major 时必须拒绝猜测，要求显式写出 @1 或 @2
        val ambiguousVer = V7Program.create("pack_a") {
            step("fx3d.item", "bind", target = "pack_a:item")
        }
        val ambReport = runtime.validateBatch(listOf(ambiguousVer))
        assertFalse(ambReport.valid)
        assertTrue(ambReport.errors.any { it.contains("supports multiple majors [1, 2]") })

        // 2. 词表（tier / lifeMode）与单步/累计 cost 配额校验
        val badQuota = V7Program.create("pack_q") {
            runtimeDefaults(tier = "unknown_tier", lifeMode = "forever_invalid", cost = V7Format.SINGLE_STEP_MAX_COST + 1)
            step("surface2d.hud", "push", params = mapOf("text" to "hi"))
        }
        val quotaReport = runtime.validateBatch(listOf(badQuota))
        assertFalse(quotaReport.valid)
        assertTrue(quotaReport.errors.any { it.contains("Invalid runtime tier") })
        assertTrue(quotaReport.errors.any { it.contains("Invalid runtime lifeMode") })
        assertTrue(quotaReport.errors.any { it.contains("Runtime cost") })

        // 累计 cost 超过 PROGRAM_TOTAL_RUNTIME_MAX_COST (600)：26 步 × 24 = 624 > 600
        val overTotalCost = V7Program.create("pack_total_cost") {
            runtimeDefaults(cost = 24)
            repeat(26) { i ->
                step("surface2d.hud", "push", params = mapOf("text" to "msg_$i"))
            }
        }
        val totalCostReport = runtime.validateBatch(listOf(overTotalCost))
        assertFalse(totalCostReport.valid)
        assertTrue(totalCostReport.errors.any { it.contains("total runtime cost 624 exceeds cap ${V7Format.PROGRAM_TOTAL_RUNTIME_MAX_COST}") })

        // 3. Builder localMaterial 在 locals["materials"] 被占用为非 Map 时给出清晰异常而非 ClassCastException
        val builderEx = assertThrows(IllegalStateException::class.java) {
            V7Program.create("pack_b") {
                local("materials", "wrong_type_string")
                localMaterial("m1", mapOf("blend" to "additive"))
            }
        }
        assertTrue(builderEx.message.orEmpty().contains("non-map value"))

        // 4. define 禁止跨 owner、禁止 $locals 逃逸、循环 $locals 拒绝、同 owner conflict 策略与 reloadAll 失败保护
        val badSec = V7Program.create("pack_sec") {
            local("a", "\$locals.b")
            local("b", "\$locals.a")
            localMaterial("priv", mapOf("blend" to "additive"))
            defineMaterial("other:stolen", mapOf("blend" to "additive"))
            definePreset("pack_sec:leaked", "audio.field", mapOf("mat" to "\$locals.materials.priv"))
            variable("badRange", V7Values.ms(500.0))
            step("audio.field", "bind", target = "pack_sec:b", meta = mapOf("cost" to 1), params = mapOf("range" to "\$vars.badRange", "cyc" to "\$locals.a"))
        }
        val secReport = runtime.validateBatch(listOf(badSec))
        assertFalse(secReport.valid)
        assertTrue(secReport.errors.any { it.contains("foreign namespace") })
        assertTrue(secReport.errors.any { it.contains("\$locals.*") })

        val good = V7Program.create("pack_good", "good_1") {
            defineMaterial("mat1", mapOf("blend" to "additive"))
            step("audio.field", "bind", target = "pack_good:blk", params = mapOf("range" to "10 block", "sound" to "pack:sample"))
        }
        assertTrue(runtime.loadBatch(listOf(good)).valid)

        // reloadAll 失败不损旧态
        assertFalse(runtime.reloadAll(listOf(badSec)).valid)
        assertNotNull(runtime.getDefined(V7DefineKind.MATERIAL, "pack_good:mat1"))

        // 同 owner 默认 REJECT，显式 REPLACE 允许覆盖
        val dupReject = V7Program.create("pack_good", "good_2") {
            onConflict(V7ConflictPolicy.REJECT)
            defineMaterial("mat1", mapOf("blend" to "screen"))
        }
        assertFalse(runtime.loadBatch(listOf(dupReject)).valid)

        val dupReplace = V7Program.create("pack_good", "good_3") {
            onConflict(V7ConflictPolicy.REPLACE)
            defineMaterial("mat1", mapOf("blend" to "screen"))
        }
        assertTrue(runtime.loadBatch(listOf(dupReplace)).valid)
        assertEquals("screen", runtime.getDefined(V7DefineKind.MATERIAL, "pack_good:mat1")!!.body["blend"])
    }

    @Test
    fun `V7Capability binds operation matrix, normalizes case across all layers, blocks define $vars escape, preserves STRING literals, and replays previous programs on reloadAll rollback`() {
        // 1. 门禁：每个非 presetOnly 的 V7Capability 枚举必须在 V7OperationMatrix 中至少有一条合法操作规则
        for (cap in dev.epiphy.api.v7.V7Capability.entries) {
            if (!cap.presetOnly) {
                assertTrue(
                    dev.epiphy.api.v7.V7OperationMatrix.allowedOpsFor(cap.id).isNotEmpty(),
                    "V7Capability.${cap.name} ('${cap.id}') has no operations registered in V7OperationMatrix"
                )
            }
        }

        // 2. 全链路大小写统一（EpiphyModuleDescriptor + V7CapabilityRef + V7OperationMatrix + V7ProgramRuntime.executors）
        val mixedCaseDescriptor = dev.epiphy.api.module.EpiphyModuleDescriptor(
            moduleId = "Test_Mod",
            displayName = "Test Mod",
            version = "1.0.0",
            capabilityContracts = mapOf(
                "FX3D.Item" to setOf(2),
                "Surface2D.HUD" to setOf(1)
            )
        )
        assertEquals(setOf(2), mixedCaseDescriptor.supportedMajors("fx3d.item"))
        assertEquals(setOf(2), mixedCaseDescriptor.supportedMajors("FX3D.ITEM"))

        val catalog = object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String): Set<Int> = mixedCaseDescriptor.supportedMajors(capabilityId)
            override fun providerModuleId(capabilityId: String): String? =
                if (mixedCaseDescriptor.supportedMajors(capabilityId).isNotEmpty()) mixedCaseDescriptor.moduleId else null
        }
        val runtime = V7ProgramRuntime(catalog)

        // 3. define 同时拦截 $vars.* 与 $locals.* 私有引用，杜绝字面量漏网进全局表
        val varEscape = V7Program.create("pack_v") {
            variable("r", V7Values.blocks(20.0))
            defineMaterial("bad_mat", mapOf("range" to "\$vars.r"))
            definePreset("bad_preset", "fx3d.item", mapOf("nested" to listOf("\$vars")))
        }
        val varEscapeReport = runtime.validateBatch(listOf(varEscape))
        assertFalse(varEscapeReport.valid)
        assertEquals(2, varEscapeReport.errors.size)
        assertTrue(varEscapeReport.errors.all { it.contains("\$vars.*") })

        // 4. 混合大小写注册执行器与调用 + STRING 维度字段不被误解析为 Color / Duration
        val liveBindings = LinkedHashSet<String>()
        val hudTexts = ArrayList<V7TypedValue.Text>()
        var failNextItemBind = false
        runtime.registerExecutor("FX3D.ITEM", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                if (failNextItemBind) throw IllegalStateException("new program bind boom")
                liveBindings.add("${step.programId}:${step.target}")
            }
            override fun onProgramRevoked(programId: String) {
                liveBindings.removeIf { it.startsWith("$programId:") }
            }
        })
        runtime.registerExecutor("SURFACE2D.HUD", object : V7CapabilityExecutor {
            override fun registerRuntimeTemplate(step: V7ResolvedStep) {
                val txt = step.params["text"] as V7TypedValue.Text
                hudTexts.add(txt)
            }
        })

        val oldProg = V7Program.create("pack_old", "old_id") {
            step("Fx3D.Item", "BIND", target = "pack_old:tool")
            step("Surface2D.Hud", "open", target = "hud", params = mapOf("text" to "#FF0000", "duration" to "100 ms"))
            step("Surface2D.Hud", "push", params = mapOf("text" to "100 s"))
        }
        assertTrue(runtime.loadBatch(listOf(oldProg)).valid)
        assertTrue("old_id:pack_old:tool" in liveBindings)
        assertEquals(listOf("#FF0000", "100 s"), hudTexts.map { it.value })

        // 5. reloadAll：先撤销旧程序，新程序 Phase 2 失败时必须重播旧程序恢复外部执行器真实绑定！
        val newBadProg = V7Program.create("pack_new", "new_id") {
            step("fx3d.item", "bind", target = "pack_new:tool")
        }
        failNextItemBind = true
        // 使 newBadProg 触发失败，随后在 replay 旧程序前关闭故障注入（模拟仅新程序参数触发失败）
        runtime.registerExecutor(dev.epiphy.api.v7.V7Capability.FX3D_ITEM, object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                if (step.programId == "new_id") throw IllegalStateException("new program bind boom")
                liveBindings.add("${step.programId}:${step.target}")
            }
            override fun onProgramRevoked(programId: String) {
                liveBindings.removeIf { it.startsWith("$programId:") }
            }
        })

        val reloadFail = runtime.reloadAll(listOf(newBadProg))
        assertFalse(reloadFail.valid)
        assertTrue(reloadFail.errors.any { it.contains("new program bind boom") })
        // 关键断言：内存与外部执行器双双恢复旧程序绑定，无 split-brain！
        assertEquals(listOf("old_id"), runtime.activeProgramIds())
        assertTrue("old_id:pack_old:tool" in liveBindings)
        assertFalse("new_id:pack_new:tool" in liveBindings)
    }

    @Test
    fun `failed append restores an active binding replaced before the failure`() {
        val runtime = V7ProgramRuntime(stubCatalog(mapOf("fx3d.item" to ("epiphy_fx3d" to setOf(2)))))
        val bindings = mutableMapOf<String, String>()
        runtime.registerExecutor("fx3d.item", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                val target = requireNotNull(step.target)
                check(target != "pack:invalid")
                bindings[target] = step.programId
            }

            override fun onProgramRevoked(programId: String) {
                bindings.entries.removeIf { it.value == programId }
            }
        })
        val existing = V7Program.create("pack_a", "existing") {
            step("fx3d.item", "bind", target = "pack:shared")
        }
        val rejected = V7Program.create("pack_b", "rejected") {
            step("fx3d.item", "bind", target = "pack:shared")
            step("fx3d.item", "bind", target = "pack:invalid")
        }

        assertTrue(runtime.loadBatch(listOf(existing)).valid)
        assertFalse(runtime.loadBatch(listOf(rejected)).valid)
        assertEquals(listOf("existing"), runtime.activeProgramIds())
        assertEquals(mapOf("pack:shared" to "existing"), bindings)
    }

    @Test
    fun `concurrent failing loadBatch cannot overwrite another concurrent committed batch and invalid ResourceLocation target fails precheck`() {
        val catalog = stubCatalog(
            mapOf(
                "fx3d.item" to ("epiphy_fx3d" to setOf(2)),
                "surface2d.block" to ("epiphy_surface2d" to setOf(1))
            )
        )
        val runtime = V7ProgramRuntime(catalog)
        val enteredSlowFail = java.util.concurrent.CountDownLatch(1)
        val allowSlowFailToThrow = java.util.concurrent.CountDownLatch(1)
        val liveBindings = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        runtime.registerExecutor("fx3d.item", object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                if (step.programId == "batch_fail") {
                    enteredSlowFail.countDown()
                    allowSlowFailToThrow.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    throw IllegalStateException("simulated failure in batch_fail")
                }
                liveBindings.add("${step.programId}:${step.target}")
            }

            override fun onProgramRevoked(programId: String) {
                liveBindings.removeIf { it.startsWith("$programId:") }
            }
        })
        runtime.registerExecutor("surface2d.block", object : V7CapabilityExecutor {})

        // 1. 非法 ResourceLocation 静态目标在 Phase 2 预检即被拒绝
        val badTargetProg = V7Program.create("pack_bad", "bad_target") {
            step("surface2d.block", "bind", target = "Invalid Block ID!!")
        }
        val badReport = runtime.loadBatch(listOf(badTargetProg))
        assertFalse(badReport.valid)
        assertTrue(badReport.errors.any { it.contains("invalid ResourceLocation target") })
        assertTrue(runtime.activeProgramIds().isEmpty())

        // 2. 并发写事务：batch_fail 进入 Phase 2 后，batch_ok 并发提交必须串行等待，绝不被 batch_fail 的旧快照抹除
        val failProg = V7Program.create("pack_a", "batch_fail") {
            step("fx3d.item", "bind", target = "pack_a:bad_item")
        }
        val okProg = V7Program.create("pack_b", "batch_ok") {
            step("fx3d.item", "bind", target = "pack_b:good_item")
        }

        val executorPool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val f1 = executorPool.submit(java.util.concurrent.Callable { runtime.loadBatch(listOf(failProg)) })
            assertTrue(enteredSlowFail.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val f2 = executorPool.submit(java.util.concurrent.Callable { runtime.loadBatch(listOf(okProg)) })
            Thread.sleep(60)
            allowSlowFailToThrow.countDown()

            val r1 = f1.get(5, java.util.concurrent.TimeUnit.SECONDS)
            val r2 = f2.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(r1.valid)
            assertTrue(r2.valid)
            assertEquals(listOf("batch_ok"), runtime.activeProgramIds())
            assertTrue("batch_ok:pack_b:good_item" in liveBindings)
            assertFalse("batch_fail:pack_a:bad_item" in liveBindings)
        } finally {
            executorPool.shutdownNow()
        }
    }
    @Test
    fun `audio binding preflight uses the same required parameter rule as loading`() {
        val runtime = V7ProgramRuntime(stubCatalog(mapOf("audio.field" to ("epiphy_audio" to setOf(1)))))
        runtime.registerExecutor("audio.field", object : V7CapabilityExecutor {})
        val invalid = V7Program.create("pack_a", "invalid") {
            step("audio.field", "bind", target = "pack:block")
        }
        val valid = V7Program.create("pack_a", "valid") {
            step("audio.field", "bind", target = "pack:block", params = mapOf("sound" to "pack:sound"))
        }
        assertFalse(runtime.validateBatch(listOf(invalid)).valid)
        assertFalse(runtime.loadBatch(listOf(invalid)).valid)
        assertTrue(runtime.validateBatch(listOf(valid)).valid)
        assertTrue(runtime.loadBatch(listOf(valid)).valid)
    }

    @Test
    fun `V7 blocks billion-laughs locals expansion bomb and supports idempotent upsertBatch without clobbering default priority`() {
        val runtime = V7ProgramRuntime(
            stubCatalog(
                mapOf(
                    "surface2d.hud" to ("epiphy_surface2d" to setOf(1)),
                    "audio.field" to ("epiphy_audio" to setOf(1))
                )
            )
        )
        val registeredRuntimeSteps = ArrayList<V7ResolvedStep>()
        runtime.registerExecutor(
            "surface2d.hud",
            object : V7CapabilityExecutor {
                override fun registerRuntimeTemplate(step: V7ResolvedStep) {
                    registeredRuntimeSteps.add(step)
                }
            }
        )
        runtime.registerExecutor("audio.field", object : V7CapabilityExecutor {})

        // 1. 构造 10 层无环 6 叉本地展开炸弹（6^10 > 60,000,000 >> 16,384），必须快速被节点预算拦截
        val bombLocals = LinkedHashMap<String, Any?>()
        for (lvl in 0 until 10) {
            val nextRef = if (lvl == 9) "leaf" else "\$locals.l${lvl + 1}"
            bombLocals["l$lvl"] = List(6) { nextRef }
        }
        val bombManifest = V7ProgramManifest(
            owner = "pack_bomb",
            programId = "pack_bomb:dag",
            locals = bombLocals,
            defaults = V7Defaults(common = V7CommonDefaults(namespace = "pack_bomb")),
            run = listOf(
                V7RunStep(
                    on = V7CapabilityRef("surface2d.hud"),
                    op = "push",
                    params = mapOf("payload" to "\$locals.l0")
                )
            )
        )
        val bombReport = runtime.validateBatch(listOf(bombManifest))
        assertFalse(bombReport.valid, "Billion-laughs locals DAG bomb must be rejected")
        assertTrue(bombReport.errors.any { it.contains("budget") || it.contains("depth") })

        // 2. upsertBatch 仅替换同 programId 且保留其他脚本程序；未声明 priority 时 runtimeMeta 不注入魔法 50
        val progA = V7Program.create("pack_a", "prog_a") {
            step("surface2d.hud", "push", params = mapOf("title" to "v1"))
        }
        val progB = V7Program.create("pack_b", "prog_b") {
            step("audio.field", "bind", target = "pack_b:block", params = mapOf("sound" to "pack_b:tone"))
        }
        assertTrue(runtime.loadBatch(listOf(progA, progB)).valid)
        assertFalse(registeredRuntimeSteps.last().runtimeMeta.containsKey("priority"))
        assertFalse(registeredRuntimeSteps.last().runtimeMeta.containsKey("renderPriority"))

        val progA2 = V7Program.create("pack_a", "prog_a") {
            runtimeDefaults(lifeMode = "active")
            step("surface2d.hud", "push", params = mapOf("title" to "v2"))
        }
        val upsertReport = runtime.upsertBatch(listOf(progA2))
        assertTrue(upsertReport.valid, "upsertBatch must replace existing programId cleanly: ${upsertReport.errors}")
        assertEquals(listOf("prog_a", "prog_b"), runtime.activeProgramIds())
        assertEquals("v2", runtime.getRuntimeTemplates("prog_a").single().params["title"])
    }
}
