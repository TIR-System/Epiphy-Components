// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core

import dev.epiphy.core.debug.EpiphyDebugHub
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.debug.RollingNanoSampler
import dev.epiphy.core.log.EpiphyLogEngine
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.core.storage.EpiphyDataManager
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class CoreInfrastructureRobustnessTest {

    @Serializable
    data class SamplePayload(val name: String, val counter: Int)

    @Test
    fun `AtomicJsonStore enforces missing vs backup recovery vs corrupt quarantine lock`(@TempDir tempDir: Path) {
        val storePath = tempDir.resolve("state.json")
        val store = AtomicJsonStore(storePath, SamplePayload.serializer())

        // 1. 即使存在孤儿 .bak，只要正本不存在，必须返回 Missing（严禁复活已删文件）
        Files.writeString(store.backupPath, """{"name":"ghost","counter":99}""", StandardCharsets.UTF_8)
        assertEquals(AtomicJsonStore.LoadOutcome.Missing, store.load())
        Files.deleteIfExists(store.backupPath)

        // 2. 正常写入与幂等跳过
        assertEquals(AtomicJsonStore.SaveOutcome.Written, store.save(SamplePayload("alpha", 1)))
        assertEquals(AtomicJsonStore.SaveOutcome.SkippedUnchanged, store.save(SamplePayload("alpha", 1)))
        assertEquals(AtomicJsonStore.SaveOutcome.Written, store.save(SamplePayload("beta", 2)))
        assertTrue(Files.isRegularFile(store.backupPath), ".bak should be rotated after second write")

        // 3. 正本损坏但 .bak 完好 -> 自动从 .bak (alpha, 1) 自愈恢复并隔离坏正本
        Files.writeString(storePath, "{corrupted-json!!!", StandardCharsets.UTF_8)
        val recovered = store.load()
        assertTrue(recovered is AtomicJsonStore.LoadOutcome.RecoveredFromBackup)
        val recVal = (recovered as AtomicJsonStore.LoadOutcome.RecoveredFromBackup).value
        assertEquals(SamplePayload("alpha", 1), recVal)
        assertNotNull(recovered.quarantinedCorruptFile)
        assertTrue(Files.isRegularFile(recovered.quarantinedCorruptFile!!))
        assertFalse(store.isCorruptLocked)

        // 4. 正本与 .bak 同时损坏 -> 触发 CorruptLocked 防覆写锁，阻断后续写入以保护现场
        Files.writeString(storePath, "<<<broken_main>>>", StandardCharsets.UTF_8)
        Files.writeString(store.backupPath, "<<<broken_bak>>>", StandardCharsets.UTF_8)
        val locked = store.load()
        assertTrue(locked is AtomicJsonStore.LoadOutcome.CorruptLocked)
        assertTrue(store.isCorruptLocked)
        assertEquals(AtomicJsonStore.SaveOutcome.BlockedByCorruptLock, store.save(SamplePayload("overwrite_attempt", 0)))

        // 人工确认解锁后恢复可写
        store.unlockAfterManualRecovery()
        assertEquals(AtomicJsonStore.SaveOutcome.Written, store.save(SamplePayload("recovered_clean", 10)))
    }

    @Test
    fun `EpiphyDataManager normalizes Windows trailing dot paths, preserves same worldId, and forks copied saves`(@TempDir tempDir: Path) {
        val gameDir = tempDir.resolve("mc_instance/.")
        val dm = EpiphyDataManager(gameDir)
        dm.ensureSkeletonDirectories()
        assertTrue(Files.isDirectory(dm.worldsDir))
        assertTrue(Files.isDirectory(dm.rootLogsDir))

        val saveA = tempDir.resolve("saves/My Test World/.")
        Files.createDirectories(saveA)

        // 首次进档与同档重进 -> worldId 与外部目录保持严格一致
        val bind1 = dm.bindWorld(saveA, "My Test World")
        assertFalse(bind1.forkedOnThisLoad)
        val bind2 = dm.bindWorld(tempDir.resolve("saves/My Test World"), "My Test World")
        assertFalse(bind2.forkedOnThisLoad)
        assertEquals(bind1.worldId, bind2.worldId)
        assertEquals(bind1.folderName, bind2.folderName)

        // 模拟玩家复制整个存档目录（含 data/epiphy_world_id.json）到新文件夹
        val saveCopied = tempDir.resolve("saves/My Test World Copy")
        Files.createDirectories(saveCopied.resolve("data"))
        Files.copy(
            EpiphyDataManager.normalizeCleanPath(saveA).resolve("data/epiphy_world_id.json"),
            saveCopied.resolve("data/epiphy_world_id.json")
        )

        val bindForked = dm.bindWorld(saveCopied, "My Test World Copy")
        assertTrue(bindForked.forkedOnThisLoad, "Copied save at a different path must auto-fork!")
        assertNotEquals(bind1.worldId, bindForked.worldId)
        assertNotEquals(bind1.folderName, bindForked.folderName)
        assertEquals(bind1.folderName, bindForked.forkedFromFolderName)

        val notices = dm.consumePendingForkNotices()
        assertEquals(1, notices.size)
        assertEquals(bind1.worldId, notices[0].previousWorldId)
        assertEquals(bindForked.worldId, notices[0].newWorldId)
    }

    @Test
    fun `EpiphyLogEngine rate-limits bursts, switches world log directories, and isolates deprecation warnings`(@TempDir tempDir: Path) {
        val rootLogs = tempDir.resolve("logs")
        val worldLogs = tempDir.resolve("worlds/demo__12345678/logs")

        EpiphyLogEngine(rootLogs, defaultRateLimitMs = 200L).use { log ->
            log.info("TestMod", "Boot", "Root startup line")
            assertFalse(log.warnDeprecatedOnce("TestMod", "oldKey", "Deprecated key used"))
            log.deprecationWarningsEnabled = true
            assertTrue(log.warnDeprecatedOnce("TestMod", "oldKey", "Deprecated key used"))
            assertFalse(log.warnDeprecatedOnce("TestMod", "oldKey", "Deprecated key used again"))

            assertTrue(log.flushSync())
            val rootFiles = Files.list(rootLogs).use { it.toList() }
            assertEquals(1, rootFiles.size)
            val rootText = Files.readString(rootFiles[0], StandardCharsets.UTF_8)
            assertTrue(rootText.contains("Root startup line"))
            assertTrue(rootText.contains("Deprecated key used"))

            // 动态切至世界日志目录并验证限频折叠计数
            log.switchLogDirectory(worldLogs)
            log.warn("Renderer", "HotLoop", "Frame spike", rateLimitMs = 150L)
            log.warn("Renderer", "HotLoop", "Frame spike", rateLimitMs = 150L)
            log.warn("Renderer", "HotLoop", "Frame spike", rateLimitMs = 150L)
            Thread.sleep(170L)
            log.warn("Renderer", "HotLoop", "Frame spike", rateLimitMs = 150L)
            assertTrue(log.flushSync())

            val worldFiles = Files.list(worldLogs).use { it.toList() }
            assertEquals(1, worldFiles.size)
            val worldText = Files.readString(worldFiles[0], StandardCharsets.UTF_8)
            assertTrue(worldText.contains("suppressed 2 repeats"), "Expected rate-limit suppression summary in: $worldText")
        }
    }

    @Test
    fun `EpiphyDebugHub isolates faulty providers and RollingNanoSampler computes accurate percentiles`() {
        val hub = EpiphyDebugHub()
        hub.register(object : EpiphyDebugProvider {
            override val id: String = "broken_mod"
            override fun summary(): String = error("Simulated crash in summary")
            override fun runHealthChecks() = error("Simulated crash in check")
        })
        hub.register(object : EpiphyDebugProvider {
            override val id: String = "healthy_mod"
            override fun summary(): String = "ok=true"
        })

        val summaries = hub.collectSummaries()
        assertTrue(summaries["broken_mod"]!!.startsWith("ERROR("))
        assertEquals("ok=true", summaries["healthy_mod"])

        val checks = hub.collectAllHealthChecks()
        assertEquals(1, checks.size)
        assertFalse(checks[0].ok)
        assertEquals("broken_mod", checks[0].providerId)

        val sampler = RollingNanoSampler(capacity = 100)
        for (i in 1..100) {
            sampler.recordNanos(i * 1_000_000L) // 1ms .. 100ms
        }
        val snap = sampler.snapshot()
        assertEquals(100, snap.windowSamples)
        assertEquals(100L, snap.totalCalls)
        assertEquals(100.0, snap.maxMs, 0.001)
        assertTrue(snap.p50Ms in 49.0..51.0, "Expected p50 ~50ms, got ${snap.p50Ms}")
        assertTrue(snap.p95Ms in 94.0..96.0, "Expected p95 ~95ms, got ${snap.p95Ms}")
        assertTrue(snap.p99Ms in 98.0..100.0, "Expected p99 ~99ms, got ${snap.p99Ms}")
    }

    @Test
    fun `EpiphyDataManager forbids permission configs inside world saves and RawJsonFileStore heals backups`(
        @TempDir tempDir: Path
    ) {
        val dm = EpiphyDataManager(tempDir)
        val saveDir = tempDir.resolve("saves").resolve("TestWorld")
        Files.createDirectories(saveDir)
        val ctx = dm.bindWorld(saveDir, "TestWorld")

        // 外部 epiphy-data/worlds/<folder>/ 与 epiphy-data/config/ 必须放行
        val extSec = dm.resolveExternalWorldSecurityFiles(ctx)
        assertFalse(dm.isPathInsideWorldSave(Path.of(extSec["permissionsFile"]!!)))
        assertFalse(dm.isPathInsideWorldSave(dm.resolveGlobalConfigFile("logging.json")))

        // 存档目录内部 saves/<world>/ 必须被严格拦截
        val inSavePerm = saveDir.resolve("kubejs_epiphy_permissions.json")
        assertTrue(dm.isPathInsideWorldSave(inSavePerm))
        var blocked = false
        try {
            dm.requireExternalSecurityPath(inSavePerm)
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue(blocked, "Permission config inside world save must throw SecurityException")

        val rawStore = dev.epiphy.core.storage.RawJsonFileStore(tempDir.resolve("epiphy-data/config/test_raw.json"))
        assertTrue(rawStore.saveRawJsonText("""{"hello":"world","v":1}"""))
        assertEquals("ok", rawStore.loadRaw().status)
    }

    @Test
    fun `EpiphyDataManager seamlessly upgrades legacy object-valued worlds_index json without false corrupt quarantine`(
        @TempDir tempDir: Path
    ) {
        val dm = EpiphyDataManager(tempDir)
        dm.ensureSkeletonDirectories()
        val indexFile = dm.worldsDir.resolve("worlds_index.json")
        Files.writeString(
            indexFile,
            """
            {
              "version": 1,
              "worlds": {
                "legacy-world-uuid": {
                  "worldId": "legacy-world-uuid",
                  "folderName": "LegacyWorld__legacy-w",
                  "levelName": "LegacyWorld"
                }
              }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )

        val saveDir = tempDir.resolve("saves").resolve("NewWorld")
        Files.createDirectories(saveDir)
        val ctx = dm.bindWorld(saveDir, "NewWorld")
        assertNotNull(ctx.worldId)

        val corruptBackups = Files.list(dm.worldsDir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt") }.toList()
        }
        assertEquals(0, corruptBackups.size, "Legacy object-valued worlds_index.json must not trigger false corrupt quarantine!")
    }

    @Test
    fun `EpiphyDataManager preserves existing worldId when anchor json heals from backup on load`(
        @TempDir tempDir: Path
    ) {
        val dm = EpiphyDataManager(tempDir)
        val saveDir = tempDir.resolve("saves").resolve("BackupHealWorld")
        Files.createDirectories(saveDir)

        val firstBind = dm.bindWorld(saveDir, "BackupHealWorld")
        val anchorPath = saveDir.resolve("data").resolve("epiphy_world_id.json")
        val anchorBakPath = saveDir.resolve("data").resolve("epiphy_world_id.json.bak")
        // 生成有效 .bak 副本并破坏正本，模拟异常断电后锚点文件损坏
        Files.copy(anchorPath, anchorBakPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        Files.writeString(anchorPath, "{truncated_anchor_json", StandardCharsets.UTF_8)

        val rebound = dm.bindWorld(saveDir, "BackupHealWorld")
        assertEquals(
            firstBind.worldId,
            rebound.worldId,
            "RecoveredFromBackup anchor must preserve the original worldId instead of generating a new UUID!"
        )
        assertFalse(rebound.forkedOnThisLoad)
    }

    @Test
    fun `rate limit survives unrelated capacity eviction`(@TempDir tempDir: Path) {
        val capacity = EpiphyLogEngine.MAX_RATE_BUCKETS
        EpiphyLogEngine(tempDir, queueCapacity = capacity * 2).use { log ->
            repeat(capacity - 1) { log.warn("probe", "key$it", "fill", rateLimitMs = 120_000L) }
            log.warn("probe", "recent", "first-marker", rateLimitMs = 120_000L)
            log.warn("probe", "overflow", "overflow-marker", rateLimitMs = 120_000L)
            log.warn("probe", "recent", "duplicate-marker", rateLimitMs = 120_000L)
            log.warn("probe", "control", "control-marker", rateLimitMs = 120_000L)
            assertTrue(log.flushSync())
        }
        val lines = Files.list(tempDir).use { files -> files.toList().joinToString { Files.readString(it) } }
        for (marker in listOf("first-marker", "overflow-marker", "control-marker")) assertTrue(marker in lines)
        assertFalse("duplicate-marker" in lines)
    }

    @Test
    fun `EpiphyLogEngine respects fileLoggingEnabled switch and retains monotonic droppedEntries count`(
        @TempDir tempDir: Path
    ) {
        val silentDir = tempDir.resolve("silent_logs")
        EpiphyLogEngine(silentDir).use { log ->
            log.fileLoggingEnabled = false
            log.info("TestMod", "NoDisk", "Console only message")
            Thread.sleep(50L)
            assertFalse(Files.exists(silentDir), "Disabling fileLoggingEnabled must prevent log directory/file creation")
        }

        val burstDir = tempDir.resolve("burst_logs")
        EpiphyLogEngine(burstDir, defaultRateLimitMs = 0L, queueCapacity = 128).use { log ->
            for (i in 0 until 2000) {
                log.info("BurstTest", "Flood", "Line #$i payload")
            }
            assertTrue(log.flushSync(3_000L))
            val stats = log.statsSnapshot()
            val dropped = (stats["droppedEntries"] as Number).toLong()
            if (dropped > 0L) {
                // 再写一条触发 writer 线程消费后，验证累计 droppedEntries 不会被清零
                log.info("BurstTest", "AfterDrain", "Post-drain check")
                assertTrue(log.flushSync(2_000L))
                val statsAfter = log.statsSnapshot()
                assertEquals(dropped, (statsAfter["droppedEntries"] as Number).toLong())
            }
        }
    }

    @Test
    fun `EpiphyBridgeRegistry requireAccelerator throws actionable diagnostics for missing mod and server dist`() {
        val domain = dev.epiphy.api.bridge.AcceleratorDomain.SURFACE2D_ACCEL
        try {
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.unregisterAcceleratorForTest(domain.domainId)
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = { true }
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.modLoadedProbeForTest = { id -> id == "epiphy" }

            val exMissingMod = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.requireAccelerator(domain)
            }
            assertTrue(exMissingMod.message.orEmpty().contains("epiphy_surface2d"))
            assertTrue(exMissingMod.message.orEmpty().contains("NOT installed"))

            val diag = dev.epiphy.core.bridge.EpiphyBridgeRegistry.getModuleDiagnostics()
            assertEquals("CLIENT", diag["dist"])
            @Suppress("UNCHECKED_CAST")
            val loaded = diag["loadedEpiphyModules"] as List<String>
            assertEquals(listOf("epiphy"), loaded)

            // 模拟 Dedicated Server 环境请求客户端域
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = { false }
            val exServer = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.requireAccelerator(domain)
            }
            assertTrue(exServer.message.orEmpty().contains("client-only"))
            assertTrue(exServer.message.orEmpty().contains("Dedicated Server"))

            // 注册客户端加速域后：在 Dedicated Server 上仍由六态策略拦截，切回客户端后正常返回
            val stub = Any()
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.registerAccelerator(domain, stub)
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.requireAccelerator(domain)
            }
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = { true }
            assertEquals(stub, dev.epiphy.core.bridge.EpiphyBridgeRegistry.requireAccelerator(domain))

            // 联动 EpiphyModuleRegistry 的统一能力可用性校验
            assertEquals(
                dev.epiphy.api.bus.CapabilityAvailability.AVAILABLE,
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.checkCapabilityAvailability(domain.domainId, 1)
            )
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = { false }
            assertEquals(
                dev.epiphy.api.bus.CapabilityAvailability.CLIENT_ONLY_ON_SERVER,
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.checkCapabilityAvailability(domain.domainId, 1)
            )

            // V7 业务能力探针应查询 V7ProgramRuntime 执行器表（含大小写归一化），不误查 accelerators 表
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = { true }
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.modLoadedProbeForTest = { id -> id == "epiphy_fx3d" }
            assertEquals(
                dev.epiphy.api.bus.CapabilityAvailability.EXECUTOR_NOT_REGISTERED,
                dev.epiphy.core.bridge.EpiphyBridgeRegistry.checkCapabilityAvailability("FX3D.Item", 2)
            )
            EpiphyRuntime.v7Runtime.registerExecutor(
                dev.epiphy.api.v7.V7Capability.FX3D_ITEM,
                object : dev.epiphy.api.v7.V7CapabilityExecutor {}
            )
            try {
                assertEquals(
                    dev.epiphy.api.bus.CapabilityAvailability.AVAILABLE,
                    dev.epiphy.core.bridge.EpiphyBridgeRegistry.checkCapabilityAvailability("FX3D.Item", 2)
                )
            } finally {
                EpiphyRuntime.v7Runtime.unregisterExecutor(dev.epiphy.api.v7.V7Capability.FX3D_ITEM)
            }
        } finally {
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.unregisterAcceleratorForTest(domain.domainId)
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.isClientDistForTest = null
            dev.epiphy.core.bridge.EpiphyBridgeRegistry.modLoadedProbeForTest = null
        }
    }

    @Test
    fun `EpiphyLogEngine applies switchLogDirectory reliably under burst load and drains on close`(
        @TempDir tempDir: Path
    ) {
        val dirA = tempDir.resolve("logs_a")
        val dirB = tempDir.resolve("logs_b")
        val log = EpiphyLogEngine(dirA, defaultRateLimitMs = 0L, queueCapacity = 128)
        for (i in 0 until 600) {
            log.info("SwitchTest", "Before", "msg-$i")
        }
        log.switchLogDirectory(dirB)
        log.info("SwitchTest", "After", "final-in-dir-b")
        assertTrue(log.flushSync(3_000L))
        log.close()

        assertTrue(Files.isDirectory(dirB), "Log directory B must be created even when switchLogDirectory is called during burst load")
        val bFiles = Files.list(dirB).use { it.toList() }
        assertTrue(bFiles.isNotEmpty(), "Expected at least one log file in switched directory B")
        val bContent = Files.readString(bFiles.first(), StandardCharsets.UTF_8)
        assertTrue(bContent.contains("final-in-dir-b"), "Expected post-switch log message in directory B")
    }

    @Test
    fun `EpiphyNetwork rejects malformed wire subChannels containing control chars or newlines`() {
        assertEquals("surface2d/s2c_frame", dev.epiphy.core.network.EpiphyNetwork.validateWireSubChannelOrNull("Surface2D/S2C_Frame"))
        assertEquals(null, dev.epiphy.core.network.EpiphyNetwork.validateWireSubChannelOrNull("bad\nchannel"))
        assertEquals(null, dev.epiphy.core.network.EpiphyNetwork.validateWireSubChannelOrNull("bad\r\n[WARN] forged"))
        assertEquals(null, dev.epiphy.core.network.EpiphyNetwork.validateWireSubChannelOrNull("bad space"))
        assertEquals(null, dev.epiphy.core.network.EpiphyNetwork.validateWireSubChannelOrNull(""))
    }

    @Test
    fun `NativeBlockTrackerService shares single tracked pool across multiple subscribers and round-trips SavedData NBT`() {
        // Registry access needs the same bootstrap as the in-game path.
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val svc = dev.epiphy.core.world.NativeBlockTrackerService
        svc.resetAllForTest()
        try {
            val foundA = ArrayList<String>()
            val removedA = ArrayList<String>()
            val foundB = ArrayList<String>()

            svc.subscribe("sub_a", object : dev.epiphy.core.world.NativeBlockTrackerService.SubscriberCallbacks {
                override fun onBlockFound(level: net.minecraft.server.level.ServerLevel?, pos: dev.epiphy.core.world.NativeBlockTrackerService.TrackedBlockPos) {
                    foundA.add("${pos.blockId}@${pos.x},${pos.y},${pos.z}")
                }
                override fun onBlockRemoved(level: net.minecraft.server.level.ServerLevel?, pos: dev.epiphy.core.world.NativeBlockTrackerService.TrackedBlockPos) {
                    removedA.add("${pos.blockId}@${pos.x},${pos.y},${pos.z}")
                }
            })
            svc.subscribe("sub_b", object : dev.epiphy.core.world.NativeBlockTrackerService.SubscriberCallbacks {
                override fun onBlockFound(level: net.minecraft.server.level.ServerLevel?, pos: dev.epiphy.core.world.NativeBlockTrackerService.TrackedBlockPos) {
                    foundB.add("${pos.blockId}@${pos.x},${pos.y},${pos.z}")
                }
            })

            svc.bindBlock("sub_a", "minecraft:beacon")
            assertTrue(svc.recordPositionForTest("minecraft:overworld", 10, 64, -5, "minecraft:beacon"))
            assertEquals(listOf("minecraft:beacon@10,64,-5"), foundA)
            assertEquals(1, svc.totalTrackedCount())

            // 第二个订阅者后加入同一方块时，直接获得池中已有记录，不重复存储
            svc.bindBlock("sub_b", "minecraft:beacon")
            assertEquals(listOf("minecraft:beacon@10,64,-5"), foundB)
            assertEquals(1, svc.totalTrackedCount())

            assertTrue(svc.removePositionForTest("minecraft:overworld", 10, 64, -5, "minecraft:beacon"))
            assertEquals(listOf("minecraft:beacon@10,64,-5"), removedA)
            assertEquals(0, svc.totalTrackedCount())

            // 验证 NativeBlockTrackerSavedData 紧凑 long[] NBT 往返
            val data = dev.epiphy.core.world.NativeBlockTrackerSavedData()
            val p1 = net.minecraft.core.BlockPos.asLong(12, 70, -34)
            assertTrue(data.addPosition("minecraft:beacon", p1))
            val tag = data.save(net.minecraft.nbt.CompoundTag())
            val reloaded = dev.epiphy.core.world.NativeBlockTrackerSavedData.load(tag)
            assertEquals(setOf(p1), reloaded.snapshotAll()["minecraft:beacon"])
        } finally {
            svc.resetAllForTest()
        }
    }

    @Test
    fun `EpiphyDataManager blocks malicious save anchor folderName traversal and enforces script json sandbox`(
        @TempDir tempDir: Path
    ) {
        val dm = EpiphyDataManager(tempDir)
        val saveDir = tempDir.resolve("saves").resolve("UntrustedMap")
        Files.createDirectories(saveDir.resolve("data"))
        Files.writeString(
            saveDir.resolve("data").resolve("epiphy_world_id.json"),
            """{"worldId":"evil-id","slug":"evil","folderName":"../../escape_dir"}""",
            StandardCharsets.UTF_8
        )

        val ctx = dm.bindWorld(saveDir, "UntrustedMap")
        assertTrue(ctx.externalWorldDir.startsWith(dm.worldsDir), "External world dir must stay strictly under worldsDir")
        assertEquals(dm.worldsDir, ctx.externalWorldDir.parent)
        assertTrue(ctx.forkedOnThisLoad, "Untrusted folderName traversal must trigger clean fork")
        assertFalse(Files.exists(tempDir.resolve("escape_dir")))

        // resolveGlobalConfigFile 必须拦截盘符冒号与越界路径
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            dm.resolveGlobalConfigFile("D:/outside.json")
        }

        // requireSafeScriptJsonPath 放行受控目录数据文件，拦截权限文件与外部目录
        val safeTarget = dm.requireSafeScriptJsonPath(dm.configDir.resolve("custom_state.json"))
        assertTrue(safeTarget.startsWith(dm.configDir))
        org.junit.jupiter.api.Assertions.assertThrows(SecurityException::class.java) {
            dm.requireSafeScriptJsonPath(ctx.externalWorldDir.resolve("permissions.json"))
        }
        org.junit.jupiter.api.Assertions.assertThrows(SecurityException::class.java) {
            dm.requireSafeScriptJsonPath(tempDir.resolve("ops.json"))
        }
        org.junit.jupiter.api.Assertions.assertThrows(SecurityException::class.java) {
            dm.requireSafeScriptJsonPath(tempDir.parent.resolve("outside_host.json"))
        }
    }

    @Test
    fun `AtomicJsonStore retains CorruptLocked state across store re-instantiation until manually unlocked`(
        @TempDir tempDir: Path
    ) {
        val target = tempDir.resolve("revocations.json")
        Files.writeString(target, "{corrupted_json_without_backup", StandardCharsets.UTF_8)

        val firstStore = AtomicJsonStore(target, kotlinx.serialization.json.JsonElement.serializer(), lockOnCorrupt = true)
        val firstOut = firstStore.load()
        assertTrue(firstOut is AtomicJsonStore.LoadOutcome.CorruptLocked)
        assertTrue(firstStore.isCorruptLocked)

        // 模拟服务端重启或 /epiphy auth reload 后重新构造 AtomicJsonStore
        val restartedStore = AtomicJsonStore(target, kotlinx.serialization.json.JsonElement.serializer(), lockOnCorrupt = true)
        val secondOut = restartedStore.load()
        assertTrue(
            secondOut is AtomicJsonStore.LoadOutcome.CorruptLocked,
            "Restarted store must stay CorruptLocked instead of silently resetting to Missing"
        )
        assertTrue(restartedStore.isCorruptLocked)

        restartedStore.unlockAfterManualRecovery()
        val afterUnlock = restartedStore.load()
        assertTrue(afterUnlock is AtomicJsonStore.LoadOutcome.Missing)
    }

    @Test
    fun `direct telemetry write channel feeds core debug provider and supports reset`(@TempDir tempDir: Path) {
        EpiphyRuntime.ensureInitialized(tempDir)
        val coreProvider = EpiphyRuntime.debugHub.getProvider("core")
        assertTrue(coreProvider != null, "Expected core debug provider registered")
        coreProvider!!.invokeAction("reset")

        val view = dev.epiphy.core.kernel.CoreKernelBridge.resolveInternalFacet(
            dev.epiphy.api.bus.CorePrimitiveTarget.TELEMETRY_WRITE
        ) as dev.epiphy.api.bus.CoreTelemetryWriteView
        view.recordSampleNanos("fx3d.world", 1_500_000L)
        view.recordSampleNanos("fx3d.world", 2_500_000L)
        view.recordSampleNanos("surface2d.compositor", 800_000L)

        @Suppress("UNCHECKED_CAST")
        val channels = coreProvider.metrics()["telemetryChannels"] as? Map<String, Any?>
        assertTrue(
            channels != null && channels.containsKey("fx3d.world") && channels.containsKey("surface2d.compositor"),
            "Core debug provider metrics must expose recorded telemetryChannels, got $channels"
        )
        val world = channels!!.getValue("fx3d.world") as Map<*, *>
        val surface = channels.getValue("surface2d.compositor") as Map<*, *>
        assertEquals(2L, world["calls"])
        assertEquals(2.5, (world["lastMs"] as Number).toDouble(), 0.00001)
        assertEquals(0.8, (surface["lastMs"] as Number).toDouble(), 0.00001)
        val details = coreProvider.detailLines()
        assertTrue(
            details.any { it.contains("fx3d.world") && it.contains("calls=2") },
            "Core debug provider detailLines must display fx3d.world stats, got $details"
        )

        val resetMsg = coreProvider.invokeAction("reset")
        assertTrue(resetMsg != null && resetMsg.contains("2"), "Expected reset action to report cleared channels, got $resetMsg")
        @Suppress("UNCHECKED_CAST")
        val afterReset = coreProvider.metrics()["telemetryChannels"] as? Map<String, Any?>
        assertTrue(afterReset.isNullOrEmpty(), "Expected telemetryChannels empty after reset, got $afterReset")
        view.recordSampleNanos("fx3d.world", 4_125_000L)
        val reopened = coreProvider.metrics()["telemetryChannels"] as Map<*, *>
        assertEquals(setOf("fx3d.world"), reopened.keys)
        val single = reopened["fx3d.world"] as Map<*, *>
        assertEquals(1L, single["calls"])
        assertEquals(4.125, (single["lastMs"] as Number).toDouble(), 0.00001)
        coreProvider.invokeAction("reset")
    }

    @Test
    fun `concurrent channel admission respects capacity and reset preserves reuse`() {
        val bridge = dev.epiphy.core.kernel.CoreKernelBridge
        val view = bridge.resolveInternalFacet(dev.epiphy.api.bus.CorePrimitiveTarget.TELEMETRY_WRITE)
            as dev.epiphy.api.bus.CoreTelemetryWriteView
        val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
        try {
            repeat(40) {
                bridge.resetTelemetrySamples()
                repeat(63) { view.recordSampleNanos("existing$it", 10) }
                val barrier = java.util.concurrent.CyclicBarrier(16)
                (0 until 16).map { i ->
                    pool.submit {
                        barrier.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        view.recordSampleNanos("new$i", 20)
                    }
                }.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                view.recordSampleNanos("existing0", 30)
                val snapshot = bridge.snapshotTelemetryChannels()
                assertEquals(64, snapshot.size)
                assertEquals(2L, snapshot.getValue("existing0").totalCalls)
            }
        } finally {
            pool.shutdownNow()
            bridge.resetTelemetrySamples()
        }
    }
}
