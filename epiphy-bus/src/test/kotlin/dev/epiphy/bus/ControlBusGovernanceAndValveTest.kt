// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.bus.CoreFrameClockView
import dev.epiphy.api.bus.CorePrimitiveTarget
import dev.epiphy.api.bus.RevokedCoreWindowException
import dev.epiphy.api.bus.WindowRequest
import dev.epiphy.api.module.EpiphyModuleDescriptor
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.preset.PresetRegistry
import dev.epiphy.api.v7.V7Program
import dev.epiphy.bus.audit.ForeignMixinAuditor
import dev.epiphy.bus.valve.NativePermissionValve
import dev.epiphy.bus.valve.PermissionValveStore
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.bridge.EpiphyBridgeRegistry
import dev.epiphy.core.kernel.CoreKernelBridge
import dev.epiphy.core.storage.EpiphyDataManager
import dev.epiphy.objectmodel.runtime.EomFastGate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class ControlBusGovernanceAndValveTest {

    @AfterEach
    fun tearDown() {
        CoreKernelBridge.setDevModeOverrideForTest(null)
        CoreKernelBridge.resetForTestOnly()
    }

    @Test
    fun `Invariant 1 & 5 - single-claim kernel bridge, core-bus vs core-lite gating, and owner revocation`(@TempDir tempDir: Path) {
        EpiphyRuntime.ensureInitialized(tempDir)
        CoreKernelBridge.resetForTestOnly()

        val valve = NativePermissionValve(PermissionValveStore(EpiphyDataManager(tempDir)))
        val governedBus = CoreKernelBridge.claimKernelBridge("epiphy_bus_test") { handle ->
            GovernedControlBus(handle, valve)
        } as GovernedControlBus

        // 单次认领锁：第二次认领必须抛 SecurityException
        assertThrows(SecurityException::class.java) {
            CoreKernelBridge.claimKernelBridge("spoof_second_claim") { handle ->
                GovernedControlBus(handle, valve)
            }
        }

        // 在标准受控 core-bus 下（devMode=false），遗留外部直取底层引擎默认关闭
        EpiphyBridgeRegistry.registerAccelerator(AcceleratorDomain.FX3D_WORLD_BATCH, Any())
        EpiphyBridgeRegistry.setClientDistOverrideForTest { true }
        try {
            CoreKernelBridge.setDevModeOverrideForTest(false)
            assertFalse(governedBus.isDirectEngineAccessAllowed)
            assertNull(EpiphyBridgeRegistry.getExternalAccelerator(AcceleratorDomain.FX3D_WORLD_BATCH))
            assertThrows(SecurityException::class.java) {
                EpiphyBridgeRegistry.requireExternalAccelerator(AcceleratorDomain.FX3D_WORLD_BATCH)
            }

            // 显式开启 -Depiphy.devMode=true 时开放直通访问
            CoreKernelBridge.setDevModeOverrideForTest(true)
            assertTrue(governedBus.isDirectEngineAccessAllowed)
            assertNotNull(EpiphyBridgeRegistry.getExternalAccelerator(AcceleratorDomain.FX3D_WORLD_BATCH))
        } finally {
            EpiphyBridgeRegistry.setClientDistOverrideForTest(null)
            EpiphyBridgeRegistry.unregisterAcceleratorForTest(AcceleratorDomain.FX3D_WORLD_BATCH.domainId)
        }

        // 申请带显式 reason 的特权窗口 -> 强制生成审计记录；封禁 owner 后缓存窗口立即失效
        val window = governedBus.requestDirectWindow(
            WindowRequest(
                featureId = "surface2d.frame_sync",
                ownerModuleId = "epiphy_surface2d",
                targetPrimitive = CorePrimitiveTarget.FRAME_CLOCK,
                reason = "Read shared monotonic frame clock without per-glyph lock"
            ),
            CoreFrameClockView::class.java
        )
        assertTrue(governedBus.listWindowAuditHistory().any { it.featureId == "surface2d.frame_sync" })
        assertTrue(window.access { it.nowNano() } > 0L)

        // M4: object_model 能力在 EOM 在场时归属 epiphy，不与 epiphy_bus 双重提供
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = "epiphy",
                displayName = "Epiphy Core",
                version = "0.1.0",
                capabilities = setOf("core.storage"),
                capabilityContracts = mapOf("object_model" to setOf(1))
            )
        )
        EpiphyModuleRegistry.register(
            EpiphyModuleDescriptor(
                moduleId = EpiphyBusBootstrap.MODULE_ID,
                displayName = "Epiphy Control Bus",
                version = "0.1.0",
                capabilities = setOf("bus.governance", "bus.permission_valve")
            )
        )
        assertEquals("epiphy", EpiphyModuleRegistry.findProviderModule("object_model")?.moduleId)

        // A generic dispatch must preserve the caller's program, filter and context exactly once.
        val core = requireNotNull(EpiphyModuleRegistry.get("epiphy"))
        val runtime = EpiphyRuntime.v7Runtime
        val coord = "bus.coord"
        val received = mutableListOf<Pair<String?, Map<String, Any?>>>()
        assertFalse(runtime.hasExecutor(coord))
        EpiphyModuleRegistry.register(core.copy(capabilityContracts = core.capabilityContracts + (coord to setOf(1))))
        runtime.registerExecutor(coord, object : dev.epiphy.api.v7.V7CapabilityExecutor {
            override fun triggerRuntime(step: dev.epiphy.api.v7.V7ResolvedStep, runtimeContext: Map<String, Any?>) {
                received.add(step.target to runtimeContext)
            }
        })
        try {
            val program = V7Program.create(owner = "probe", programId = "route_probe") {
                step(on = "bus.coord@1", op = "publish", target = "probe:event")
            }
            val report = governedBus.submitV7Batch(listOf(program))
            assertTrue(report.valid, report.errors.toString())
            val payload = mapOf("value" to 7)
            assertEquals(0, governedBus.triggerV7Runtime("other", payload, coord))
            assertEquals(0, governedBus.triggerV7Runtime("route_probe", payload, "object_model"))
            assertTrue(received.isEmpty())
            assertEquals(1, governedBus.triggerV7Runtime("route_probe", payload, coord))
            assertEquals(listOf("probe:event" to payload), received)
        } finally {
            governedBus.revokeV7Program("route_probe")
            runtime.unregisterExecutor(coord)
            EpiphyModuleRegistry.register(core)
        }

        // 验证 EomOptionalIntegration 可选软联动：object_model@1 注册预设重定向可联动 PresetRegistry，denyOwner 自动撤销恢复
        val presetDom = PresetRegistry.domain<String>("bus_eom_bridge_test")
        presetDom.register("base_style", "DEFAULT_STYLE")
        presetDom.register("addon_style", "REDIRECTED_STYLE")
        try {
            val eomProg = V7Program.create(owner = "epiphy_surface2d", programId = "theme_redirect") {
                step(
                    on = "object_model@1",
                    op = "register",
                    target = "epiphy_surface2d:style_patch",
                    params = mapOf(
                        "targetPoint" to "surface2d.style.test",
                        "presetRedirects" to listOf("bus_eom_bridge_test:base_style->addon_style")
                    )
                )
            }
            val subRep = governedBus.submitV7Batch(listOf(eomProg))
            assertTrue(subRep.valid, "Expected object_model@1 program to pass governed submission: ${subRep.errors}")
            assertEquals("REDIRECTED_STYLE", presetDom.resolve("base_style"))

            governedBus.denyOwner("epiphy_surface2d")
            assertFalse(governedBus.submitV7Batch(listOf(eomProg)).valid)
            assertEquals("DEFAULT_STYLE", presetDom.resolve("base_style"))
            assertTrue(governedBus.allowOwner(" EPIPHY_SURFACE2D "))
            assertFalse(governedBus.allowOwner("epiphy_surface2d"))
            assertFalse(governedBus.isOwnerDenied("epiphy_surface2d"))
            assertTrue(governedBus.validateV7(listOf(eomProg)).valid)
            assertEquals("DEFAULT_STYLE", presetDom.resolve("base_style"))
            assertTrue(governedBus.submitV7Batch(listOf(eomProg)).valid)
            assertEquals("REDIRECTED_STYLE", presetDom.resolve("base_style"))
            assertTrue(governedBus.revokeV7Program(eomProg.programId))
            assertEquals("DEFAULT_STYLE", presetDom.resolve("base_style"))
        } finally {
            presetDom.clear()
        }

        assertThrows(RevokedCoreWindowException::class.java) {
            window.access { it.nowNano() }
        }

        // 验证当 epiphy-bus 资源在场时，严禁通过 ensureLiteFallbackIfUnclaimed 发生 Fail-Open 降级
        CoreKernelBridge.resetForTestOnly()
        CoreKernelBridge.setBusPresenceOverrideForTest(true)
        assertThrows(SecurityException::class.java) {
            CoreKernelBridge.ensureLiteFallbackIfUnclaimed()
        }

        // 验证当 epiphy-bus 在场但引导/握手抛错时，自动锁定至 FAULT_QUARANTINED 只读安全隔离态（即使开启 devMode 亦不开放直取）
        CoreKernelBridge.resetForTestOnly()
        val quarantined = CoreKernelBridge.enterQuarantinedSafeMode("test_handshake", IllegalStateException("simulated storage lock fault"))
        assertEquals(BusOperatingMode.FAULT_QUARANTINED, quarantined.mode)
        assertTrue(quarantined.isQuarantined)
        CoreKernelBridge.setDevModeOverrideForTest(true)
        assertFalse(quarantined.isDirectEngineAccessAllowed)
        assertThrows(RevokedCoreWindowException::class.java) {
            quarantined.requestDirectWindow(
                WindowRequest("fx3d.clock", "epiphy_fx3d", CorePrimitiveTarget.FRAME_CLOCK, "Read clock"),
                CoreFrameClockView::class.java
            )
        }
        val qDiag = quarantined.diagnosticsSnapshot()
        assertEquals(true, qDiag["quarantined"])
        assertEquals("test_handshake", qDiag["failedStage"])
        // M6: setPrimaryEngine 确保切入 FAULT_QUARANTINED 后 EomFastGate 仅绑定当前隔离引擎
        assertEquals(1, EomFastGate.activeEngineCount())

        // 验证纯净 core-lite 直通模式（类路径不含 epiphy-bus 资源时）：默认开放直通引擎获取且明确标记 mode = PASSTHROUGH_CORE_LITE
        CoreKernelBridge.resetForTestOnly()
        CoreKernelBridge.setBusPresenceOverrideForTest(false)
        val liteBus = CoreKernelBridge.ensureLiteFallbackIfUnclaimed()
        assertEquals(BusOperatingMode.PASSTHROUGH_CORE_LITE, liteBus.mode)
        assertFalse(liteBus.isGoverned)
        assertTrue(liteBus.isDirectEngineAccessAllowed)
        assertEquals(liteBus, ControlBusHolder.requireCurrent())
    }

    @Test
    fun `PermissionValveStore enforces external path, anti-rollback tombstones, single-vs-subtree revoke, and 2-min confirm token`(
        @TempDir tempDir: Path
    ) {
        var fakeNowMs = 1_700_000_000_000L
        val dm = EpiphyDataManager(tempDir)
        val saveDir = tempDir.resolve("saves").resolve("test_world")
        Files.createDirectories(saveDir.resolve("data"))
        val ctx = dm.bindWorld(saveDir, "TestWorld")

        val store = PermissionValveStore(dm, clockMs = { fakeNowMs })
        val playerUuid = "123e4567-e89b-12d3-a456-426614174000"

        // 1. 授予父级 danmaku 与显式子级 danmaku.self，备份此时磁盘上的 permissions.json 模拟后续回滚快照
        assertTrue(store.grant(playerUuid, "Alice", "danmaku", "AdminOp"))
        assertTrue(store.grant(playerUuid, "Alice", "danmaku.self", "AdminOp"))
        val permFile = ctx.externalWorldDir.resolve("permissions.json")
        val snapshotBeforeRevoke = tempDir.resolve("rollback_permissions_backup.json")
        Files.copy(permFile, snapshotBeforeRevoke, StandardCopyOption.REPLACE_EXISTING)

        // 2. 单节点撤销 danmaku：父级失效，但显式授予的子级 danmaku.self 保留！
        fakeNowMs += 5_000L
        assertTrue(store.revoke(playerUuid, "Alice", "danmaku", "AdminOp"))
        assertFalse(store.checkPlayerAuthorized(playerUuid, "Alice", "danmaku.broadcast"))
        assertTrue(store.checkPlayerAuthorized(playerUuid, "Alice", "danmaku.self"))

        // 3. 子树撤销 danmaku.*：连同全部子作用域写入子树墓碑清空
        fakeNowMs += 5_000L
        assertTrue(store.revoke(playerUuid, "Alice", "danmaku.*", "AdminOp"))
        assertFalse(store.checkPlayerAuthorized(playerUuid, "Alice", "danmaku.self"))

        // 4. 模拟世界回滚或恶意用旧 permissions.json 覆盖：重新加载时外置 revocations.json 墓碑自动拦截复活！
        Files.copy(snapshotBeforeRevoke, permFile, StandardCopyOption.REPLACE_EXISTING)
        store.reloadWorld()
        assertFalse(store.checkPlayerAuthorized(playerUuid, "Alice", "danmaku"))
        assertFalse(store.checkPlayerAuthorized(playerUuid, "Alice", "danmaku.self"))

        // 5. 默认 Fail-Closed 禁止按名字新建授权；必须通过 8 位口令在 2 分钟内二次确认开启
        assertFalse(store.isNameGrantEnabled())
        assertFalse(store.grant(null, "OfflineBob", "audio", "AdminOp"))

        val req = store.requestNameGrantEnable("console")
        assertTrue(req.ok && req.code?.length == 8)
        // 错误口令拒绝
        assertFalse(store.confirmNameGrantEnable("console", "CONSOLE", "wrong123").ok)
        // 超时 2 分钟后口令自动作废
        fakeNowMs += 125_000L
        val expiredRes = store.confirmNameGrantEnable("console", "CONSOLE", req.code)
        assertFalse(expiredRes.ok)
        assertTrue(expiredRes.expired)

        // 重新申请并在有效期内确认 -> 开启按名备用并在登录探测时自动迁入 UUID
        val req2 = store.requestNameGrantEnable("console")
        assertTrue(store.confirmNameGrantEnable("console", "CONSOLE", req2.code).ok)
        assertTrue(store.isNameGrantEnabled())
        assertTrue(store.grant(null, "OfflineBob", "audio", "AdminOp"))
        val bobUuid = "223e4567-e89b-12d3-a456-426614174999"
        assertTrue(store.checkPlayerAuthorized(bobUuid, "OfflineBob", "audio"))
        // 关闭按名模式后，已迁入 UUID 的记录继续有效，未迁入的新按名记录暂停生效
        store.disableNameGrantMode("console", "CONSOLE")
        assertTrue(store.checkPlayerAuthorized(bobUuid, "OfflineBob", "audio"))
    }

    @Test
    fun `NativePermissionValve enforces opaque CallerToken and strict Epiphy-only command jurisdiction`(@TempDir tempDir: Path) {
        val valve = NativePermissionValve(PermissionValveStore(EpiphyDataManager(tempDir)))

        // 禁止空列表、通配符 '*' 或保留域 'auth'
        assertNull(valve.declareCaller("empty_mod", emptyList()))
        assertNull(valve.declareCaller("wild_mod", listOf("*")))
        assertNull(valve.declareCaller("auth_hijack", listOf("auth")))

        // write-once：首次注册成功，重复同名扩容注册拒绝
        val token = valve.declareCaller("telemetry_helper", listOf("danmaku"))
        assertNotNull(token)
        assertNull(valve.declareCaller("telemetry_helper", listOf("danmaku", "world_ops")))
        assertEquals("telemetry_helper", valve.verifyCallerToken(token))
        assertNull(valve.verifyCallerToken("telemetry_helper"))

        // 严格管辖边界：非 /epiphy 命令一律不触碰返回 false
        valve.registerSubcommandSummary("danmaku", "Screen danmaku", "admin")
        assertFalse(valve.interceptUnauthorizedCommandInput(null, "/gamemode creative"))
        assertFalse(valve.interceptUnauthorizedCommandInput(null, "/kubejs reload startup_scripts"))
        assertFalse(valve.interceptUnauthorizedCommandInput(null, "say hello"))
    }

    @Test
    fun `ForeignMixinAuditor rejects empty target sets and handles WARN vs allowForeignMixin vs strict mode`() {
        // 1. 0 行空集防静默通过：当 epiphy.mixins.json 目标集为空时，probeReady 必须为 false！
        val emptyReport = ForeignMixinAuditor.evaluateConfigTargetsSnapshot(
            configTargets = mapOf("epiphy.mixins.json" to emptyList()),
            strictFailFast = false
        )
        assertFalse(emptyReport.probeReady)
        assertTrue(emptyReport.errorNote!!.contains("empty"))

        // 2. 准备完成后：外部 Mixin 命中 dev.epiphy.core.* 或 dev.epiphy.objectmodel.* 默认非严格模式记录明细
        val hitSnapshot = mapOf(
            "epiphy.mixins.json" to listOf("com.mojang.blaze3d.vertex.PoseStack"),
            "pack_compat.mixins.json" to listOf("dev.epiphy.core.EpiphyRuntime", "dev.epiphy.objectmodel.EomPlanCompiler", "net.minecraft.world.item.Item")
        )
        val warnReport = ForeignMixinAuditor.evaluateConfigTargetsSnapshot(
            configTargets = hitSnapshot,
            allowedForeignConfigs = emptySet(),
            strictFailFast = false
        )
        assertTrue(warnReport.probeReady)
        assertEquals(1, warnReport.unapprovedHits.size)
        assertEquals("pack_compat.mixins.json", warnReport.unapprovedHits[0].configName)
        assertEquals(listOf("dev.epiphy.core.EpiphyRuntime", "dev.epiphy.objectmodel.EomPlanCompiler"), warnReport.unapprovedHits[0].matchedTargets)

        // 3. 加入 allowForeignMixin 逃生舱白名单后标记为已豁免
        val exemptedReport = ForeignMixinAuditor.evaluateConfigTargetsSnapshot(
            configTargets = hitSnapshot,
            allowedForeignConfigs = setOf("pack_compat.mixins.json"),
            strictFailFast = true
        )
        assertTrue(exemptedReport.unapprovedHits.isEmpty())

        // 4. 显式开启 strictFailFast 且未豁免时抛出 SecurityException
        assertThrows(SecurityException::class.java) {
            ForeignMixinAuditor.evaluateConfigTargetsSnapshot(
                configTargets = hitSnapshot,
                allowedForeignConfigs = emptySet(),
                strictFailFast = true
            )
        }

        // 5. 回归验证（Java 17/23 JPMS 命名模块场景）：包级私有 MixinConfig 实现类通过公开 IMixinConfig 接口读取目标集，不触发 IllegalAccessException
        val hiddenCfg = dev.epiphy.bus.testpkg.PackagePrivateMixinConfigStub.createHiddenImpl(
            "epiphy.mixins.json",
            setOf("net.minecraft.world.level.chunk.LevelChunk", "com.mojang.blaze3d.vertex.PoseStack")
        )
        assertThrows(IllegalAccessException::class.java) {
            hiddenCfg.javaClass.getMethod("getTargets").invoke(hiddenCfg)
        }
        val extracted = ForeignMixinAuditor.extractTargetsFromMixinConfig(hiddenCfg)
        assertEquals(
            setOf("net.minecraft.world.level.chunk.LevelChunk", "com.mojang.blaze3d.vertex.PoseStack"),
            extracted.toSet()
        )
    }

    @Test
    fun `prepared Mixin hosts are recovered when the pending queue is empty`() {
        val own = dev.epiphy.bus.testpkg.PackagePrivateMixinConfigStub.createHiddenImpl(
            "epiphy.mixins.json",
            setOf("net/minecraft/client/renderer/GameRenderer")
        )
        val foreign = dev.epiphy.bus.testpkg.PackagePrivateMixinConfigStub.createHiddenImpl(
            "pack_compat.mixins.json",
            setOf("dev/epiphy/core/EpiphyRuntime")
        )
        val registered = mapOf(own.name to own, foreign.name to foreign)
        val snapshot = ForeignMixinAuditor.mergeRegisteredMixinConfigs(
            queued = emptyList(),
            registered = listOf(own.name, foreign.name, own.name),
            resolveRegistered = registered::get
        )
        val hostsByConfig = snapshot.associate { it.name to ForeignMixinAuditor.extractTargetsFromMixinConfig(it) }
        assertEquals(
            mapOf(own.name to setOf("net/minecraft/client/renderer/GameRenderer"), foreign.name to setOf("dev/epiphy/core/EpiphyRuntime")),
            hostsByConfig
        )
        val report = ForeignMixinAuditor.evaluateConfigTargetsSnapshot(
            configTargets = hostsByConfig,
            allowedForeignConfigs = emptySet(),
            strictFailFast = false
        )
        assertTrue(report.probeReady)
        assertEquals(listOf("dev.epiphy.core.EpiphyRuntime"), report.unapprovedHits.single().matchedTargets)
    }

    @Test
    fun `epiphy-bus bytecode contains zero client-only class references for Dedicated Server safety`() {
        val rawDirs = System.getProperty("epiphy.busClassesDirs").orEmpty()
        val roots = rawDirs.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
        val forbiddenPrefixes = listOf("net/minecraft/client/", "com/mojang/blaze3d/", "net/minecraftforge/client/")

        var scannedClassCount = 0
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            Files.walk(root).use { stream ->
                for (clsFile in stream) {
                    if (!Files.isRegularFile(clsFile) || !clsFile.fileName.toString().endsWith(".class")) continue
                    scannedClassCount++
                    val refs = LinkedHashSet<String>()
                    ClassReader(Files.readAllBytes(clsFile)).accept(object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?
                        ): MethodVisitor {
                            descriptor?.let { refs.add(it) }
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitMethodInsn(op: Int, owner: String?, n: String?, d: String?, itf: Boolean) {
                                    owner?.let { refs.add(it) }
                                    d?.let { refs.add(it) }
                                }

                                override fun visitFieldInsn(op: Int, owner: String?, n: String?, d: String?) {
                                    owner?.let { refs.add(it) }
                                }

                                override fun visitTypeInsn(op: Int, type: String?) {
                                    type?.let { refs.add(it) }
                                }
                            }
                        }
                    }, 0)

                    for (r in refs) {
                        for (forb in forbiddenPrefixes) {
                            assertFalse(
                                r.contains(forb),
                                "Dedicated Server violation in ${clsFile.fileName}: references client-only '$forb' via '$r'"
                            )
                        }
                    }
                }
            }
        }
        assertTrue(scannedClassCount >= 4, "Expected compiled epiphy-bus classes to be scanned, got $scannedClassCount")
    }

    @Test
    fun `BusMixinPanelContributor extracts @Mixin value, targets and priority from bytecode without reflection or class loading`() {
        val cw = org.objectweb.asm.ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/external/SampleExternalMixin", null, "java/lang/Object", null)
        val av = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false)
        av.visit("priority", 1250)
        val valArr = av.visitArray("value")
        valArr.visit(null, org.objectweb.asm.Type.getObjectType("net/minecraft/client/gui/GuiGraphics"))
        valArr.visitEnd()
        val tgtArr = av.visitArray("targets")
        tgtArr.visit(null, "net/minecraft/client/renderer/entity/ItemRenderer")
        tgtArr.visitEnd()
        av.visitEnd()

        val mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "onRenderSlotHead", "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, null)
        val injAv = mv.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true)
        val mArr = injAv.visitArray("method")
        mArr.visit(null, "renderSlot(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/world/inventory/Slot;)V")
        mArr.visitEnd()
        val atArr = injAv.visitArray("at")
        val atAv = atArr.visitAnnotation(null, "Lorg/spongepowered/asm/mixin/injection/At;")
        atAv.visit("value", "HEAD")
        atAv.visitEnd()
        atArr.visitEnd()
        injAv.visitEnd()
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()

        val parsed = dev.epiphy.bus.audit.BusMixinPanelContributor.extractMixinAnnotationTargets(cw.toByteArray())
        assertEquals(1250, parsed.priority)
        assertEquals(
            listOf("net.minecraft.client.gui.GuiGraphics", "net.minecraft.client.renderer.entity/ItemRenderer".replace('/', '.')),
            parsed.targets
        )
        assertEquals(1, parsed.injections.size)
        assertEquals("@Inject", parsed.injections[0].injectorTag)
        assertEquals("onRenderSlotHead", parsed.injections[0].handlerName)
        assertEquals("HEAD", parsed.injections[0].atSummary)
        assertTrue(parsed.injections[0].targetMethods[0].startsWith("renderSlot"))
    }

    @Test
    fun `BusMixinPanelContributor filters static arrays by dist side and merges runtime targets with ASM without dropping dynamic mixins`() {
        val json = """
            {
              "package": "com.example.demo.mixin",
              "mixins": ["CommonMixin"],
              "client": ["ClientOnlyMixin"],
              "server": ["ServerOnlyMixin"]
            }
        """.trimIndent()

        val (pkgClient, clientEntries) = dev.epiphy.bus.audit.BusMixinPanelContributor.extractActiveMixinEntriesFromJson(json, isClientSide = true)
        assertEquals("com.example.demo.mixin", pkgClient)
        assertEquals(listOf("CommonMixin", "ClientOnlyMixin"), clientEntries)

        val (_, serverEntries) = dev.epiphy.bus.audit.BusMixinPanelContributor.extractActiveMixinEntriesFromJson(json, isClientSide = false)
        assertEquals(listOf("CommonMixin", "ServerOnlyMixin"), serverEntries)

        // 运行时目标包含插件动态提供的 TargetDynamic 与普通目标 TargetAsm；ASM 额外扫出被插件否决的 TargetDenied
        val merged = dev.epiphy.bus.audit.BusMixinPanelContributor.mergeRuntimeTargetClassesForTest(
            cfgName = "demo.mixins.json",
            cleanPkg = "com.example.demo.mixin",
            runtimeTargets = listOf("net.minecraft.TargetAsm", "net.minecraft.TargetDynamic"),
            runtimeMixinsByTarget = emptyMap(),
            asmMixinsByTarget = mapOf(
                "net.minecraft.TargetAsm" to listOf("com.example.demo.mixin.AsmResolvedMixin"),
                "net.minecraft.TargetDenied" to listOf("com.example.demo.mixin.DeniedByPluginMixin")
            )
        )
        assertEquals(listOf("com.example.demo.mixin.AsmResolvedMixin"), merged["net.minecraft.TargetAsm"])
        assertEquals(listOf("com.example.demo.mixin.*"), merged["net.minecraft.TargetDynamic"])
        assertFalse(merged.containsKey("net.minecraft.TargetDenied"), "Plugin-rejected static target must not appear when runtime targets are known")
    }
    @Test
    fun `method identity preserves overload descriptors and does not assert an unknown signature`() {
        val audit = dev.epiphy.bus.audit.BusMixinPanelContributor
        val reference = "render(Lgame/Context;)V"
        assertEquals(reference, audit.exactMethodKey("Lgame/Host;" + reference))
        assertEquals(reference, audit.exactMethodKey(reference))
        assertFalse(audit.exactMethodKey(reference) == audit.exactMethodKey("render(Lgame/Context;I)V"))
        assertEquals(null, audit.exactMethodKey("Lgame/Other;" + reference, "game.Host"))
        assertEquals(null, audit.exactMethodKey("render"))
        assertEquals(null, audit.exactMethodKey("render*(I)V"))
    }

    @Test
    fun `S01 & P1-04 - NativePermissionValve full carrier, actor, revocation, automation and quarantine access matrix`(
        @TempDir tempDir: Path
    ) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()

        var fakeNowMs = 1_750_000_000_000L
        val dm = EpiphyDataManager(tempDir)
        val saveDir = tempDir.resolve("saves").resolve("matrix_world")
        Files.createDirectories(saveDir.resolve("data"))
        val worldCtx = dm.bindWorld(saveDir, "MatrixWorld")
        val store = PermissionValveStore(dm, clockMs = { fakeNowMs })

        // 通过 Unsafe 为无头单测分配真实 JVM 类型实例（确保 rawSource is ServerPlayer / MinecraftServer / RconConsoleSource 走真实 instanceof 分支）
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val stubLevel = unsafe.allocateInstance(net.minecraft.server.level.ServerLevel::class.java) as net.minecraft.server.level.ServerLevel

        data class FakeServerState(
            var dedicated: Boolean = true,
            var allowCheatsForAll: Boolean = false,
            var worldAllowCommands: Boolean = true,
            val opUuids: MutableSet<java.util.UUID> = HashSet(),
            var singleplayerOwnerUuid: java.util.UUID? = null
        )

        data class FakePlayerState(
            val uuid: java.util.UUID,
            val name: String,
            var directPermLevel: Int = 0,
            val server: net.minecraft.server.MinecraftServer
        )

        val serverStates = java.util.IdentityHashMap<net.minecraft.server.MinecraftServer, FakeServerState>()
        val playerStates = java.util.IdentityHashMap<net.minecraft.server.level.ServerPlayer, FakePlayerState>()

        fun newServerStub(state: FakeServerState): net.minecraft.server.MinecraftServer {
            val srv = unsafe.allocateInstance(net.minecraft.server.dedicated.DedicatedServer::class.java) as net.minecraft.server.MinecraftServer
            serverStates[srv] = state
            return srv
        }

        fun newPlayerStub(uuidStr: String, name: String, srv: net.minecraft.server.MinecraftServer, permLv: Int = 0): net.minecraft.server.level.ServerPlayer {
            val p = unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer::class.java) as net.minecraft.server.level.ServerPlayer
            playerStates[p] = FakePlayerState(java.util.UUID.fromString(uuidStr), name, permLv, srv)
            return p
        }

        val rconCarrier = unsafe.allocateInstance(net.minecraft.server.rcon.RconConsoleSource::class.java) as net.minecraft.server.rcon.RconConsoleSource
        val commandBlockCarrier = object : net.minecraft.world.level.BaseCommandBlock() {
            override fun getLevel(): net.minecraft.server.level.ServerLevel = throw UnsupportedOperationException()
            override fun onUpdated() {}
            override fun getPosition(): net.minecraft.world.phys.Vec3 = net.minecraft.world.phys.Vec3.ZERO
            override fun createCommandSourceStack(): net.minecraft.commands.CommandSourceStack = throw UnsupportedOperationException()
            override fun isValid(): Boolean = true
        }

        val inspector = object : NativePermissionValve.SourceRuntimeInspector {
            override fun rawSourceOf(stack: net.minecraft.commands.CommandSourceStack): Any? = stack.source
            override fun playerOf(stack: net.minecraft.commands.CommandSourceStack): net.minecraft.server.level.ServerPlayer? =
                stack.entity as? net.minecraft.server.level.ServerPlayer
            override fun serverOf(stack: net.minecraft.commands.CommandSourceStack): net.minecraft.server.MinecraftServer? = stack.server
            override fun stackHasPermission(stack: net.minecraft.commands.CommandSourceStack, level: Int): Boolean = stack.hasPermission(level)
            override fun playerUuidOf(player: net.minecraft.server.level.ServerPlayer): String = playerStates.getValue(player).uuid.toString()
            override fun playerUuidObjOf(player: net.minecraft.server.level.ServerPlayer): java.util.UUID = playerStates.getValue(player).uuid
            override fun playerNameOf(player: net.minecraft.server.level.ServerPlayer): String = playerStates.getValue(player).name
            override fun playerHasPermissions(player: net.minecraft.server.level.ServerPlayer, level: Int): Boolean =
                playerStates.getValue(player).directPermLevel >= level
            override fun serverOfPlayer(player: net.minecraft.server.level.ServerPlayer): net.minecraft.server.MinecraftServer =
                playerStates.getValue(player).server
            override fun isDedicatedServer(server: net.minecraft.server.MinecraftServer): Boolean = serverStates.getValue(server).dedicated
            override fun isAllowCheatsForAllPlayers(server: net.minecraft.server.MinecraftServer): Boolean =
                serverStates.getValue(server).allowCheatsForAll
            override fun isWorldAllowCommands(server: net.minecraft.server.MinecraftServer): Boolean =
                serverStates.getValue(server).worldAllowCommands
            override fun isPlayerListOp(server: net.minecraft.server.MinecraftServer, player: net.minecraft.server.level.ServerPlayer): Boolean =
                playerStates.getValue(player).uuid in serverStates.getValue(server).opUuids
            override fun isSingleplayerOwner(server: net.minecraft.server.MinecraftServer, player: net.minecraft.server.level.ServerPlayer): Boolean =
                serverStates.getValue(server).singleplayerOwnerUuid == playerStates.getValue(player).uuid
        }

        val valve = NativePermissionValve(store, inspector)
        val authorizedSubScopes = NativePermissionValve.PermissionPolicy.AUTHORIZED.copy(allowSubScopes = true)
        valve.registerSubcommandMeta(
            NativePermissionValve.RegisteredSubcommandMeta(
                name = "worldops",
                summary = "WorldOps spatial jobs",
                policy = authorizedSubScopes,
                scopes = listOf(
                    "worldops.purge" to "Purge fluid",
                    "worldops.place" to "Place blocks",
                    "worldops.cancel" to "Cancel jobs",
                    "worldops.status" to "Read status"
                )
            )
        )

        fun buildStack(
            raw: net.minecraft.commands.CommandSource,
            srv: net.minecraft.server.MinecraftServer,
            permLevel: Int,
            entity: net.minecraft.world.entity.Entity? = null
        ): net.minecraft.commands.CommandSourceStack = net.minecraft.commands.CommandSourceStack(
            raw,
            net.minecraft.world.phys.Vec3.ZERO,
            net.minecraft.world.phys.Vec2.ZERO,
            stubLevel,
            permLevel,
            "test",
            net.minecraft.network.chat.Component.literal("test"),
            srv,
            entity
        )

        // --- 1. 专用服务端：真实 OP vs 普通玩家 vs withPermission(4) 伪造提权 vs 命令方块借壳 /execute as <OP> ---
        val dedState = FakeServerState(dedicated = true)
        val dedServer = newServerStub(dedState)
        val opPlayer = newPlayerStub("11111111-1111-1111-1111-111111111111", "RealOp", dedServer, permLv = 0)
        dedState.opUuids.add(playerStates.getValue(opPlayer).uuid)
        val normalPlayer = newPlayerStub("22222222-2222-2222-2222-222222222222", "NormalUser", dedServer, permLv = 0)

        val opStack = buildStack(opPlayer, dedServer, permLevel = 4, entity = opPlayer)
        val normalStack = buildStack(normalPlayer, dedServer, permLevel = 0, entity = normalPlayer)
        val spoofedPermStack = normalStack.withPermission(4) // 模拟外部指令执行器临时抬高 stack permission

        assertTrue(valve.isPlayerRealAdmin(dedServer, opPlayer, 2))
        assertFalse(valve.isPlayerRealAdmin(dedServer, normalPlayer, 2))
        assertTrue(valve.evaluateSourceAccess(opStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)

        // 普通玩家即使 stack.hasPermission(4) == true，访问 STRICT_OP / ADMIN / 未授权 AUTHORIZED / 专服 CHEATS 均必须拒绝
        assertTrue(spoofedPermStack.hasPermission(4))
        assertFalse(valve.evaluateSourceAccess(spoofedPermStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)
        assertFalse(valve.evaluateSourceAccess(spoofedPermStack, "debug.status", NativePermissionValve.PermissionPolicy.ADMIN).allowed)
        assertFalse(valve.evaluateSourceAccess(spoofedPermStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertFalse(valve.evaluateSourceAccess(normalStack, "danmaku", NativePermissionValve.PermissionPolicy.CHEATS).allowed)
        assertTrue(valve.evaluateSourceAccess(normalStack, "public_ping", NativePermissionValve.PermissionPolicy.PUBLIC).allowed)

        // 命令方块借壳 `/execute as <在线OP>`（底层 rawSource 是 BaseCommandBlock，entity 指向 opPlayer，等级 4）
        val hijackedCbStack = buildStack(commandBlockCarrier, dedServer, permLevel = 4, entity = opPlayer)
        assertEquals(NativePermissionValve.SourceKind.COMMAND_BLOCK, valve.classifyCommandSource(hijackedCbStack).kind)
        val cbStrictDec = valve.evaluateSourceAccess(hijackedCbStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP)
        assertFalse(cbStrictDec.allowed)
        assertEquals("epiphy_bus.valve.deny.command_block", cbStrictDec.reasonKey)
        assertTrue(valve.evaluateSourceAccess(hijackedCbStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)

        // --- 2. 限域授权、越界兄弟域拒绝、撤销墓碑与存档回滚防复活 ---
        val normalUuid = playerStates.getValue(normalPlayer).uuid.toString()
        assertTrue(store.grant(normalUuid, "NormalUser", "worldops.purge", "RealOp"))
        val permBackup = tempDir.resolve("matrix_perm_backup.json")
        Files.copy(worldCtx.externalWorldDir.resolve("permissions.json"), permBackup, StandardCopyOption.REPLACE_EXISTING)

        assertTrue(valve.evaluateSourceAccess(normalStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertFalse(valve.evaluateSourceAccess(normalStack, "worldops.place", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertFalse(valve.evaluateSourceAccess(normalStack, "audio.play", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)

        fakeNowMs += 10_000L
        assertTrue(store.revoke(normalUuid, "NormalUser", "worldops.purge", "RealOp"))
        assertFalse(valve.evaluateSourceAccess(normalStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)

        // 模拟服务器世界回滚后重新加载权限表 -> 外部撤销墓碑必须阻断旧授权复活
        Files.copy(permBackup, worldCtx.externalWorldDir.resolve("permissions.json"), StandardCopyOption.REPLACE_EXISTING)
        store.reloadWorld()
        assertFalse(valve.evaluateSourceAccess(normalStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)

        // --- 3. 控制台 / RCON / 未声明非交互源 ---
        val consoleStack = buildStack(dedServer, dedServer, permLevel = 4)
        val lowConsoleStack = buildStack(dedServer, dedServer, permLevel = 0)
        val rconStack = buildStack(rconCarrier, dedServer, permLevel = 4)
        val untrustedStack = buildStack(net.minecraft.commands.CommandSource.NULL, dedServer, permLevel = 4)

        assertEquals(NativePermissionValve.SourceKind.CONSOLE, valve.classifyCommandSource(consoleStack).kind)
        assertEquals(NativePermissionValve.SourceKind.CONSOLE, valve.classifyCommandSource(rconStack).kind)
        assertEquals(NativePermissionValve.SourceKind.UNTRUSTED_OTHER, valve.classifyCommandSource(untrustedStack).kind)
        assertTrue(valve.evaluateSourceAccess(consoleStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)
        assertTrue(valve.evaluateSourceAccess(rconStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)
        assertFalse(valve.evaluateSourceAccess(lowConsoleStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)
        assertFalse(valve.evaluateSourceAccess(untrustedStack, "worldops.purge", NativePermissionValve.PermissionPolicy.PUBLIC).allowed)

        // --- 4. 单人集成服房主（作弊关 vs 作弊开）与局域网加入者 ---
        val hostUuid = java.util.UUID.fromString("33333333-3333-3333-3333-333333333333")
        val spState = FakeServerState(
            dedicated = false,
            allowCheatsForAll = false,
            worldAllowCommands = false,
            singleplayerOwnerUuid = hostUuid
        )
        val spServer = newServerStub(spState)
        val hostPlayer = newPlayerStub(hostUuid.toString(), "LocalHost", spServer, permLv = 0)
        val lanGuest = newPlayerStub("44444444-4444-4444-4444-444444444444", "LanGuest", spServer, permLv = 0)
        val hostStack = buildStack(hostPlayer, spServer, permLevel = 0, entity = hostPlayer)
        val guestStack = buildStack(lanGuest, spServer, permLevel = 0, entity = lanGuest)

        // 未开作弊时，连单机房主也不可执行需作弊/OP命令
        assertFalse(valve.isPlayerRealAdmin(spServer, hostPlayer, 2))
        assertFalse(valve.evaluateSourceAccess(hostStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)

        // 开启世界作弊后，房主具备管理员资格，而局域网加入者仅获 CHEATS 资格、无 ADMIN/未授权 AUTHORIZED 资格
        spState.worldAllowCommands = true
        assertTrue(valve.isPlayerRealAdmin(spServer, hostPlayer, 2))
        assertFalse(valve.isPlayerRealAdmin(spServer, lanGuest, 2))
        assertTrue(valve.evaluateSourceAccess(hostStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertTrue(valve.evaluateSourceAccess(guestStack, "danmaku", NativePermissionValve.PermissionPolicy.CHEATS).allowed)
        assertFalse(valve.evaluateSourceAccess(guestStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertFalse(valve.evaluateSourceAccess(guestStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)

        // --- 5. DECLARED_FUNCTION 自动化代调（作用域边界、载体安全、单次配额防链式派发） ---
        val autoToken = valve.declareCaller("pack_automation", listOf("worldops.purge"))!!
        assertNull(valve.withDeclaration(autoToken, pinnedRunner = normalPlayer) { "blocked_player_runner" })
        assertNull(valve.withDeclaration(autoToken, pinnedRunner = commandBlockCarrier) { "blocked_cb_runner" })

        valve.withDeclaration(autoToken, pinnedRunner = dedServer, maxDispatches = 1) {
            assertEquals(NativePermissionValve.SourceKind.DECLARED_FUNCTION, valve.classifyCommandSource(consoleStack).kind)
            // 未授权作用域与 ADMIN / STRICT_OP 策略拒绝（不消耗成功配额）
            val wrongScope = valve.evaluateSourceAccess(consoleStack, "worldops.place", NativePermissionValve.PermissionPolicy.AUTHORIZED)
            assertFalse(wrongScope.allowed)
            assertEquals("epiphy_bus.valve.deny.caller_scope", wrongScope.reasonKey)
            assertFalse(valve.evaluateSourceAccess(consoleStack, "auth", NativePermissionValve.PermissionPolicy.STRICT_OP).allowed)

            // 首次合法派发通过并消耗唯一配额；二次链式派发立即报 dispatch_quota 拒绝
            val firstOk = valve.evaluateSourceAccess(consoleStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED)
            assertTrue(firstOk.allowed)
            val secondBlocked = valve.evaluateSourceAccess(consoleStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED)
            assertFalse(secondBlocked.allowed)
            assertEquals("epiphy_bus.valve.deny.dispatch_quota", secondBlocked.reasonKey)
        }

        // --- 6. FAULT_QUARANTINED 故障只读隔离态允许/拒绝矩阵 ---
        CoreKernelBridge.resetForTestOnly()
        CoreKernelBridge.enterQuarantinedSafeMode("audit_matrix_test", IllegalStateException("simulated fault"))
        assertEquals(BusOperatingMode.FAULT_QUARANTINED, ControlBusHolder.requireCurrent().mode)

        // 控制台与真实 OP 仍可执行只读状态、健康自检与查看授权表
        assertTrue(valve.evaluateSourceAccess(consoleStack, "debug.status", NativePermissionValve.PermissionPolicy.ADMIN).allowed)
        assertTrue(valve.evaluateSourceAccess(opStack, "debug.checks", NativePermissionValve.PermissionPolicy.ADMIN).allowed)
        assertTrue(valve.evaluateSourceAccess(opStack, "auth.read", NativePermissionValve.PermissionPolicy.ADMIN).allowed)
        assertTrue(valve.evaluateSourceAccess(opStack, "worldops.status", NativePermissionValve.PermissionPolicy.AUTHORIZED).allowed)
        assertTrue(valve.canSeeSubcommand(opStack, "worldops", authorizedSubScopes))

        // 一切写操作、权限变更、命令方块与自动化代调在隔离态下一律以 fault_quarantined 拒绝
        for ((sub, pol) in listOf(
            "worldops.purge" to NativePermissionValve.PermissionPolicy.AUTHORIZED,
            "worldops.cancel" to NativePermissionValve.PermissionPolicy.AUTHORIZED,
            "debug.action" to NativePermissionValve.PermissionPolicy.ADMIN,
            "auth" to NativePermissionValve.PermissionPolicy.STRICT_OP
        )) {
            val opWrite = valve.evaluateSourceAccess(opStack, sub, pol)
            assertFalse(opWrite.allowed, "Expected $sub to be blocked in FAULT_QUARANTINED")
            assertEquals("epiphy_bus.valve.deny.fault_quarantined", opWrite.reasonKey)
            val consoleWrite = valve.evaluateSourceAccess(consoleStack, sub, pol)
            assertFalse(consoleWrite.allowed, "Expected console $sub to be blocked in FAULT_QUARANTINED")
            assertEquals("epiphy_bus.valve.deny.fault_quarantined", consoleWrite.reasonKey)
        }
        assertFalse(valve.evaluateSourceAccess(hijackedCbStack, "worldops.status", NativePermissionValve.PermissionPolicy.PUBLIC).allowed)
        valve.withDeclaration(autoToken, pinnedRunner = dedServer) {
            val autoInQuarantine = valve.evaluateSourceAccess(consoleStack, "worldops.purge", NativePermissionValve.PermissionPolicy.AUTHORIZED)
            assertFalse(autoInQuarantine.allowed)
            assertEquals("epiphy_bus.valve.deny.fault_quarantined", autoInQuarantine.reasonKey)
        }
        assertEquals(0, valve.runDeclaredCommand(dedServer, autoToken, "/epiphy worldops purge"))

        // --- 7. P1-04 交互帮助直接运行安全门禁 ---
        fun helpItem(cmd: String, direct: Boolean) = dev.epiphy.core.command.EpiphySubcommandRegistry.CommandHelpItem(
            syntax = cmd,
            descKey = "test",
            clickCommand = cmd,
            runDirectly = direct
        )
        assertTrue(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy worldops status", true)))
        assertTrue(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy audio list", true)))
        assertTrue(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy fx3d presets", true)))
        assertTrue(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy debug checks", true)))
        assertTrue(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy auth scopes", true)))
        // 任何批量写/停止/取消/清空操作即使误传 runDirectly=true 也必须被安全门禁降级为 false
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy worldops cancel all", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy audio stopall 500ms", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy fx3d stop *", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy fx3d clear", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy surface2d stop * 500ms 10", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy surface2d clear", true)))
        assertFalse(NativePermissionValve.isDirectHelpExecutionSafe(helpItem("/epiphy auth grant @a *", true)))
    }
}
