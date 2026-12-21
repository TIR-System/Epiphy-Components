// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.StudioExportBundle
import dev.epiphy.api.panel.StudioParamSpec
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.api.v7.V7FlatSpecParser
import dev.epiphy.api.v7.V7OperationMatrix
import dev.epiphy.api.v7.V7ProgramParser
import dev.epiphy.core.storage.EpiphyDataManager
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.client.panel.OverviewRuntimeSampler
import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.studio.StudioCanvasProjection
import dev.epiphy.surface2d.client.panel.studio.StudioDraftStorage
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas
import dev.epiphy.surface2d.client.panel.studio.StudioViewModel
import dev.epiphy.surface2d.common.Surface2DEnvelopeParser
import dev.epiphy.surface2d.server.Surface2DCommands
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.UUID
import kotlin.math.abs

class StudioAndOverviewTest {

    @Test
    fun `draft storage round trips externally and rejects world saves paths`() {
        val tempRoot = Files.createTempDirectory("epiphy_studio_drafts_")
        val mgr = EpiphyDataManager(tempRoot)
        StudioDraftStorage.setDataManagerForTest(mgr)
        try {
            assertNull(StudioDraftStorage.sanitizeDraftName("../escape"))
            assertNull(StudioDraftStorage.sanitizeDraftName("nested/bad"))
            assertNull(StudioDraftStorage.sanitizeDraftName("saves"))

            val fakeWorldSavePath = mgr.gameDir.resolve("sav" + "es").resolve("world").resolve("bad.json")
            assertNull(StudioDraftStorage.validateDraftPath(fakeWorldSavePath, mgr))
            val outsidePath = tempRoot.resolve("other").resolve("draft.json")
            assertNull(StudioDraftStorage.validateDraftPath(outsidePath, mgr))

            val savedOk = StudioDraftStorage.saveDraft(
                "boss_banner",
                "surface2d.hud",
                mapOf(
                    "title" to "WARNING",
                    "stay" to 8.0,
                    "typewriter" to true,
                    "transform" to StudioTransform2D(0.5, 0.25, "top", 1.5, -12.0)
                )
            )
            assertTrue(savedOk)
            assertEquals(listOf("boss_banner"), StudioDraftStorage.listDraftNames())

            val loaded = StudioDraftStorage.loadDraft("boss_banner")
            assertNotNull(loaded)
            assertEquals("surface2d.hud", loaded!!.targetId)
            assertEquals("WARNING", loaded.values["title"])
            assertEquals(8.0, loaded.values["stay"])
            assertEquals(true, loaded.values["typewriter"])
            val tf = loaded.values["transform"] as StudioTransform2D
            assertEquals(0.25, tf.y, 1e-6)
            assertEquals("top", tf.anchor)
            assertEquals(1.5, tf.scale, 1e-6)
            assertEquals(-12.0, tf.angle, 1e-6)

            assertTrue(StudioDraftStorage.deleteDraft("boss_banner"))
            assertEquals(emptyList<String>(), StudioDraftStorage.listDraftNames())

            // 若当前文件系统支持符号链接，验证沙箱拦截指向草稿目录之外的符号链接文件
            val outsideSecret = tempRoot.resolve("outside_secret.json")
            Files.writeString(outsideSecret, """{"targetId":"surface2d.hud","values":{"title":"LEAK"}}""")
            val linkDraft = StudioDraftStorage.draftsDir().resolve("symlink_escape.json")
            if (runCatching { Files.createSymbolicLink(linkDraft, outsideSecret) }.isSuccess) {
                assertNull(StudioDraftStorage.validateDraftPath(linkDraft, mgr))
                assertFalse(StudioDraftStorage.listDraftNames().contains("symlink_escape"))
            }
        } finally {
            StudioDraftStorage.setDataManagerForTest(null)
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `canvas projection snaps 9 anchors and preserves pixel normalized round trip`() {
        val snapped = StudioCanvasProjection.snapToAnchor(0.51, 0.49)
        assertEquals(0.50, snapped.first, 1e-6)
        assertEquals(0.50, snapped.second, 1e-6)
        assertEquals("center", snapped.third)

        val pt = StudioCanvasProjection.toCanvasPixel(0.32, 0.78, 100.0, 40.0, 400.0, 200.0)
        val back = StudioCanvasProjection.toNormalizedCoord(pt.px, pt.py, 100.0, 40.0, 400.0, 200.0)
        assertTrue(abs(back.x - 0.32) < 1e-4)
        assertTrue(abs(back.y - 0.78) < 1e-4)

        val safe = StudioCanvasProjection.computeVanillaHudSafeZone(10, 20, 400, 240)
        assertTrue(safe.x > 10 && safe.y > 20)
        assertTrue(safe.w < 400 && safe.h < 240)
    }

    @Test
    fun `panel theme hsva and hex conversion round trip cleanly`() {
        val original = PanelTheme.packArgb(0xC8, 0xD6, 0x5A, 0x31)
        val hsv = PanelTheme.argbToHsv(original)
        val rebuilt = PanelTheme.hsvToArgb(hsv[0], hsv[1], hsv[2], hsv[3])
        for (shift in listOf(24, 16, 8, 0)) {
            val c1 = (original ushr shift) and 0xFF
            val c2 = (rebuilt ushr shift) and 0xFF
            assertTrue(kotlin.math.abs(c1 - c2) <= 2, "Channel mismatch at shift=$shift: $c1 vs $c2")
        }

        val rgbParsed = PanelTheme.parseHexColor("#D65A31", allowAlpha = false)
        assertEquals("#D65A31", PanelTheme.formatHexColor(rgbParsed, includeAlpha = false))
        val argbParsed = PanelTheme.parseHexColor("#804BA8D8", allowAlpha = true)
        assertEquals("#804BA8D8", PanelTheme.formatHexColor(argbParsed, includeAlpha = true))
    }

    @Test
    fun `overview sampler computes percentiles, auth classification and privacy mask`() {
        val stats = OverviewRuntimeSampler.computeFrameStats(
            floatArrayOf(10f, 30f, 20f, 50f, 40f),
            5,
            FloatArray(8)
        )
        assertEquals(30f, stats.first)
        assertEquals(50f, stats.second)
        assertEquals(50f, stats.third)

        assertEquals(
            OverviewRuntimeSampler.AccountAuthKind.MICROSOFT_MSA,
            OverviewRuntimeSampler.classifyAccountAuth("MSA", 4, offlineUuidMatch = false)
        )
        assertEquals(
            OverviewRuntimeSampler.AccountAuthKind.THIRD_PARTY_AUTHLIB,
            OverviewRuntimeSampler.classifyAccountAuth(
                "MSA",
                4,
                jvmArgs = listOf("-javaagent:/opt/authlib-injector.jar=https://example.invalid")
            )
        )
        assertEquals(
            OverviewRuntimeSampler.AccountAuthKind.OFFLINE,
            OverviewRuntimeSampler.classifyAccountAuth("LEGACY", 3, offlineUuidMatch = true)
        )

        val raw = OverviewRuntimeSampler.OverviewRuntimeSnapshot(
            playerName = "AliceDev",
            playerUuid = UUID.randomUUID().toString(),
            serverLabel = "play.example.invalid",
            posX = 120,
            posY = 70,
            posZ = -45
        )
        val masked = OverviewRuntimeSampler.applyPrivacyMask(raw, true)
        assertEquals("Al***", masked.playerName)
        assertEquals("[HIDDEN]", masked.serverLabel)
        assertEquals(0, masked.posX)
        assertEquals(0, masked.posZ)
    }

    @Test
    fun `studio view model honors quarantine lock, preserves non defaults and imports text`() {
        var mode = BusOperatingMode.GOVERNED_CORE_BUS
        val targets = listOf(
            EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget,
            EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
        )
        val vm = StudioViewModel(modeProvider = { mode }, targetsSupplier = { targets })
        vm.initialize("surface2d.hud")

        val revBefore = vm.stateRevision
        vm.setParamValue("surface2d.hud", "title", "BOSS PHASE 2")
        vm.setParamValue("surface2d.hud", "stay", 12.0)
        assertTrue(vm.stateRevision > revBefore)
        vm.selectTarget("surface2d.block")
        vm.selectTarget("surface2d.hud")
        assertEquals("BOSS PHASE 2", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])
        assertEquals(12.0, vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["stay"])

        assertTrue(vm.importFromClipboardText("/epiphy surface2d self title=\"ALERT\" pos=top scale=1.5 angle=15 stay=9s fadeStyle=blur"))
        val importedVals = vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)
        assertEquals("ALERT", importedVals["title"])
        assertEquals("blur", importedVals["fadeStyle"])
        val importedTf = importedVals["transform"] as StudioTransform2D
        assertEquals("top", importedTf.anchor)
        assertEquals(1.5, importedTf.scale, 1e-6)
        assertEquals(15.0, importedTf.angle, 1e-6)

        // 三态底座校验：PASSTHROUGH_CORE_LITE 允许编辑与导出，FAULT_QUARANTINED 禁止写入/预览
        mode = BusOperatingMode.PASSTHROUGH_CORE_LITE
        assertFalse(vm.isReadOnlyLocked)
        assertNotNull(vm.exportActiveBundle())

        mode = BusOperatingMode.FAULT_QUARANTINED
        assertTrue(vm.isReadOnlyLocked)
        assertFalse(vm.triggerActivePreview())
        assertFalse(vm.saveDraft("blocked_by_quarantine"))

        // 验证导入路径通过 coerceParamValue 对超界数值、非线性/换行注入文本、非法枚举与非法 BlockRef 执行清洗
        val fuzzTarget = object : StudioTargetDescriptor {
            override val targetId = "fuzz.target"
            override val moduleId = "test"
            override val sortOrder = 999
            override val titleKey = "t"
            override val subtitleKey = "s"
            override val v7OnTarget = "surface2d.hud"
            override fun buildParams() = listOf(
                StudioParamSpec.Range("num", "n", 1.0, 10.0, 0.5, "", 5.0),
                StudioParamSpec.Text("txt", "t", "ok", 8),
                StudioParamSpec.Choice("opt", "o", listOf(dev.epiphy.api.panel.PanelChoiceOption("a", "la")), "a"),
                StudioParamSpec.BlockRef("blk", "b", "minecraft:stone")
            )
            override fun exportAll(values: Map<String, Any>) = StudioExportBundle("", "", "")
            override fun importFromText(rawText: String) = mapOf<String, Any>(
                "num" to 999.0,
                "txt" to "hi\nworld12345",
                "opt" to "injected_opt",
                "blk" to "../escape"
            )
        }
        val fuzzVm = StudioViewModel(modeProvider = { BusOperatingMode.GOVERNED_CORE_BUS }, targetsSupplier = { listOf(fuzzTarget) })
        fuzzVm.initialize()
        assertTrue(fuzzVm.importFromClipboardText("fuzz"))
        val cleaned = fuzzVm.snapshotValues(fuzzTarget)
        assertEquals(10.0, cleaned["num"] as Double, 1e-6)
        assertEquals("hi world", cleaned["txt"])
        assertEquals("a", cleaned["opt"])
        assertEquals("minecraft:stone", cleaned["blk"])

        // 未挂载可选媒体宿主 SPI 时也不影响无头初始化与导入导出
        assertNull(ControlPanelRegistry.studioMediaHost())
    }

    @Test
    fun `surface2d studio targets satisfy v7 contracts, flat parser and round-trip import`() {
        val hud = EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget
        val hudVals = mapOf<String, Any>(
            "op" to "push",
            "slotId" to "sector_banner",
            "transform" to StudioTransform2D(0.5, 0.25, "top", 1.25, -10.0),
            "title" to "SECTOR CLEAR",
            "sub" to "Proceed Forward",
            "color" to "#FF6B35",
            "subColor" to "#99AABB",
            "stay" to 7.0,
            "nodeTemplate" to "progress_bar",
            "trackPreset" to "smooth_lerp",
            "fadeStyle" to "shatter",
            "shakeMode" to "decay",
            "outlineMode" to "stroke",
            "typewriter" to true,
            "lifeMode" to "active"
        )
        val hudExport = hud.exportAll(hudVals)
        assertTrue(hudExport.v7StepJson.isNotBlank())
        assertTrue(hudExport.flatCommand.startsWith("/epiphy surface2d"))
        assertTrue(hudExport.definePresetJson.isNotBlank())
        assertTrue(hudExport.kubeJsSnippet.contains("EpiphyNative.upsertV7Program"))

        val hudJson = JsonParser.parseString(hudExport.v7StepJson).asJsonObject
        val hudRule = V7OperationMatrix.resolve(hudJson.get("on").asString, hudJson.get("op").asString)
        assertNotNull(hudRule)
        assertFalse(hudRule!!.requiresTarget)
        val hudParamsJson = hudJson.getAsJsonObject("params")
        assertTrue(hudParamsJson.getAsJsonArray("nodes").size() >= 2)
        assertTrue(hudParamsJson.getAsJsonObject("tracks").has("hud_track"))
        assertTrue(hudParamsJson.getAsJsonObject("vars").has("progress"))
        val hudProgram = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "studio",
                "programId" to "studio:hud_test",
                "run" to listOf(Gson().fromJson(hudExport.v7StepJson, Map::class.java) as Map<*, *>)
            )
        )
        assertEquals("surface2d.hud", hudProgram.run.single().on.capabilityId)

        val flatBody = hudExport.flatCommand.removePrefix("/epiphy surface2d self ").trim()
        val parsedFlat = V7FlatSpecParser.parse(flatBody, Surface2DCommands.SPEC_SCHEMA)
        assertEquals("SECTOR CLEAR", parsedFlat.getString("title", ""))
        assertEquals("shatter", parsedFlat.getString("fadeStyle", ""))
        val env = Surface2DEnvelopeParser.parsePureEnvelope(parsedFlat.rawValues())
        assertEquals("SECTOR CLEAR", env.title)
        assertEquals(-10f, env.angleDeg, 0.01f)
        // 验证带单位字符串 "-10 deg" 也可经 PureEnvelope 解析为 -10°
        val envDegUnit = Surface2DEnvelopeParser.parsePureEnvelope(mapOf("title" to "U", "angle" to "-10 deg"))
        assertEquals(-10f, envDegUnit.angleDeg, 0.01f)

        val backFromV7 = hud.importFromText(hudExport.v7StepJson)
        assertNotNull(backFromV7)
        assertEquals("SECTOR CLEAR", backFromV7!!["title"])
        assertEquals("shatter", backFromV7["fadeStyle"])
        assertTrue(hud.importFromText(hudExport.flatCommand)?.get("title") == "SECTOR CLEAR")

        val blk = EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
        val blkExport = blk.exportAll(
            mapOf(
                "op" to "bind",
                "target" to "minecraft:beacon",
                "title" to "BEACON ONLINE",
                "face" to "vertical",
                "conflictMode" to "nearest",
                "range" to 32.0,
                "interval" to 8.0,
                "scale" to 1.4,
                "color" to "#4BA8D8",
                "seeThrough" to true,
                "clearOnBreak" to false
            )
        )
        assertEquals("", blkExport.flatCommand)
        assertEquals("", blkExport.definePresetJson)
        val blkJson = JsonParser.parseString(blkExport.v7StepJson).asJsonObject
        val blkRule = V7OperationMatrix.resolve(blkJson.get("on").asString, blkJson.get("op").asString)
        assertNotNull(blkRule)
        assertTrue(blkRule!!.requiresTarget)
        assertEquals("minecraft:beacon", blkJson.get("target").asString)
        assertEquals("nearest", blkJson.getAsJsonObject("params").get("conflictMode").asString)
        val blkProgram = V7ProgramParser.parseUntrusted(
            mapOf(
                "format" to 7,
                "owner" to "studio",
                "programId" to "studio:blk_test",
                "run" to listOf(Gson().fromJson(blkExport.v7StepJson, Map::class.java) as Map<*, *>)
            )
        )
        assertEquals("bind", blkProgram.run.single().op)

        val blkUnbind = blk.exportAll(mapOf("op" to "unbind", "target" to "minecraft:beacon"))
        assertEquals("", blkUnbind.flatCommand)
        assertEquals("", blkUnbind.definePresetJson)
        assertEquals("unbind", JsonParser.parseString(blkUnbind.v7StepJson).asJsonObject.get("op").asString)

        val blkBack = blk.importFromText(blkExport.v7StepJson)
        assertNotNull(blkBack)
        assertEquals("minecraft:beacon", blkBack!!["target"])
        assertEquals("nearest", blkBack["conflictMode"])
        assertEquals(false, blkBack["clearOnBreak"])
    }

    @Test
    fun `item ring continuity, audio curve drag math, scrollbar geom, target point registry and time window sampler stay accurate`() {
        // 1. fx3d.item ribbon_ring 闭环起点与终点坐标连续性验证
        val p0 = StudioPreviewCanvas.computeItemRingPoint(0.75f, 0, 28, 0.9f)
        val pEnd = StudioPreviewCanvas.computeItemRingPoint(0.75f, 28, 28, 0.9f)
        assertEquals(p0.first, pEnd.first, 1e-4f)
        assertEquals(p0.second, pEnd.second, 1e-4f)
        assertEquals(p0.third, pEnd.third, 1e-4f)

        // 2. audio.field 曲线双向拖拽反推验证
        val (rNext, vSame) = StudioPreviewCanvas.computeAudioDragUpdate(0.5f, 0.2f, isRangeHandle = true, curRange = 32f, curVol = 1.2f)
        assertEquals(64f, rNext, 4.1f)
        assertEquals(1.2f, vSame, 1e-4f)
        val (rSame, vNext) = StudioPreviewCanvas.computeAudioDragUpdate(0.5f, 0.25f, isRangeHandle = false, curRange = 64f, curVol = 1.0f)
        assertEquals(64f, rSame, 1e-4f)
        assertEquals(1.5f, vNext, 1e-4f)

        // 3. PanelScrollbar 滑块几何计算
        val geomTop = PanelIndustrialWidgets.PanelScrollbar.computeThumb(10, 20, 6, 100, viewportH = 50, contentH = 200, scrollY = 0.0)
        assertEquals(20, geomTop.thumbY)
        assertTrue(geomTop.thumbH >= 16 && geomTop.thumbH < 100)
        val geomBot = PanelIndustrialWidgets.PanelScrollbar.computeThumb(10, 20, 6, 100, viewportH = 50, contentH = 200, scrollY = 150.0)
        assertEquals(20 + 100 - geomBot.thumbH, geomBot.thumbY)

        // 4. ControlPanelRegistry 目标织入点快照排序
        ControlPanelRegistry.clearAllForTest()
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.server_level.tick", "epiphy.tp.tick")
        ControlPanelRegistry.registerTargetPointTitleKey("minecraft.level_chunk.set_block_state", "epiphy.tp.blk")
        assertEquals(
            listOf("minecraft.level_chunk.set_block_state", "minecraft.server_level.tick"),
            ControlPanelRegistry.snapshotRegisteredTargetPoints()
        )
        ControlPanelRegistry.clearAllForTest()

        // 5. OverviewRuntimeSampler 真实时间窗口映射验证
        OverviewRuntimeSampler.resetFrameStateForTest()
        val t0 = 1_000_000L
        OverviewRuntimeSampler.recordFrameSample(1_000_000_000L, t0 - 16_000L)
        OverviewRuntimeSampler.recordFrameSample(1_016_000_000L, t0 - 4_000L)
        OverviewRuntimeSampler.recordFrameSample(1_032_000_000L, t0 - 1_000L)
        val outMs = FloatArray(16)
        val outX = FloatArray(16)
        val n5s = OverviewRuntimeSampler.sampleTimeWindow(5_000L, t0, outMs, outX)
        assertTrue(n5s >= 2)
        assertTrue(outX[n5s - 1] > outX[n5s - 2])
    }

    @Test
    fun `overview 30s time buckets reject screen-open gap spikes, picker page slice clamps bounds, and studio supports non-monotonic audio curves`() {
        // 1. 100ms 时间桶覆盖 30s 窗口，且 >500ms 断档不写入 250ms 虚高尖峰
        OverviewRuntimeSampler.resetFrameStateForTest()
        val baseMs = 50_000_000L
        var ns = 50_000_000_000L
        // 30s 跨度内每隔 1s 写入一个 16ms 样本，中间包含一次 900ms 切屏断档
        for (sec in 0..30) {
            val wall = baseMs + sec * 1_000L
            ns += if (sec == 15) 900_000_000L else 16_000_000L
            OverviewRuntimeSampler.recordFrameSample(ns, wall)
            if (sec == 15) {
                // 断档后紧跟正常一帧，确认基准时间已刷新且无 250ms 尖峰
                ns += 16_000_000L
                OverviewRuntimeSampler.recordFrameSample(ns, wall + 16L)
            }
        }
        val ms30 = FloatArray(400)
        val x30 = FloatArray(400)
        val count30 = OverviewRuntimeSampler.sampleTimeWindow(30_000L, baseMs + 30_000L, ms30, x30)
        assertTrue(count30 >= 25, "Expected >= 25 bucketed points across 30s window, got $count30")
        assertTrue(x30[0] <= 0.10f && x30[count30 - 1] >= 0.90f, "30s window must span start to NOW without truncation")
        for (i in 0 until count30) {
            assertTrue(ms30[i] <= 25.0f, "Screen-open >500ms gap must not inject spike at idx=$i: ${ms30[i]}ms")
        }

        // 2. BlockItemPickerModal 分页切分边界验证
        val pValid = dev.epiphy.surface2d.client.panel.studio.BlockItemPickerModal.computePageSlice(250, 80, 2)
        assertEquals(Triple(2, 4, 160), pValid)
        val pClamped = dev.epiphy.surface2d.client.panel.studio.BlockItemPickerModal.computePageSlice(250, 80, 99)
        assertEquals(Triple(3, 4, 240), pClamped)
        val pEmpty = dev.epiphy.surface2d.client.panel.studio.BlockItemPickerModal.computePageSlice(0, 80, 5)
        assertEquals(Triple(0, 1, 0), pEmpty)

        // 3. StudioPreviewCanvas 自定义非单调衰减曲线（允许后段高于前段）
        val parsed = StudioPreviewCanvas.parseCurvePoints("0.0:0.25,0.70:1.65,1.0:0.0")
        assertEquals(3, parsed.size)
        val gStart = StudioPreviewCanvas.evaluateCurvePoints(parsed, 0.0)
        val gPeak = StudioPreviewCanvas.evaluateCurvePoints(parsed, 0.70)
        val gEnd = StudioPreviewCanvas.evaluateCurvePoints(parsed, 1.0)
        assertEquals(0.25, gStart, 1e-4)
        assertEquals(1.65, gPeak, 1e-4)
        assertTrue(gPeak > gStart, "Rear distance stop must allow higher gain than origin")
        assertEquals(0.0, gEnd, 1e-4)
        assertEquals("0.00:0.25,0.70:1.65,1.00:0.00", StudioPreviewCanvas.formatCurvePoints(parsed))
    }

    @Test
    fun `overview 2d affine inverse projection, 6-sector annular dial hit-test, scalar heightfield, scissor point guard and live preview sync hold`() {
        // 1. Overview 零 Z 2D 仿射前缩变换与解析逆投影往返精度 (< 1e-3 px)
        val cx = 320f
        val cy = 190f
        val px = 0.72f
        val py = -0.58f
        val weight = 1.0f
        val aff = FloatArray(6)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeOverviewAffineParams(px, py, weight, aff)
        val lx = 412.5
        val ly = 128.25
        val dx = lx - cx
        val dy = ly - cy
        val screenX = cx + aff[4] + aff[0] * dx + aff[2] * dy
        val screenY = cy + aff[5] + aff[3] * dx + aff[1] * dy
        val inv = DoubleArray(2)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.inverseProjectOverviewPoint(
            screenX, screenY, cx, cy, px, py, weight, inv
        )
        assertEquals(lx, inv[0], 1e-3)
        assertEquals(ly, inv[1], 1e-3)

        // 2. 6 扇区环形圆盘极坐标命中与间隙拒绝测试
        val innerR = 46f
        val outerR = 76f
        val midR = 61.0
        for (expectedIdx in 0 until 6) {
            val rad = Math.toRadians(-90.0 + expectedIdx * 60.0)
            val mx = cx + kotlin.math.cos(rad) * midR
            val my = cy + kotlin.math.sin(rad) * midR
            assertEquals(
                expectedIdx,
                dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.hitTestAnnularSector(
                    mx, my, cx, cy, innerR, outerR, 6, -90.0, 4.5
                )
            )
        }
        // 扇区交界缝隙 (-60° = -90° + 30°) 与圆心空腔必须返回 -1
        val gapRad = Math.toRadians(-60.0)
        assertEquals(
            -1,
            dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.hitTestAnnularSector(
                cx + kotlin.math.cos(gapRad) * midR,
                cy + kotlin.math.sin(gapRad) * midR,
                cx, cy, innerR, outerR, 6, -90.0, 4.5
            )
        )
        assertEquals(
            -1,
            dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.hitTestAnnularSector(
                cx.toDouble(), cy.toDouble(), cx, cy, innerR, outerR, 6, -90.0, 4.5
            )
        )

        // 3. 单标量地形高度场有限性与非退化梯度校验
        var hMin = Float.POSITIVE_INFINITY
        var hMax = Float.NEGATIVE_INFINITY
        for (iy in 0..10) {
            for (ix in 0..10) {
                val h = dev.epiphy.surface2d.client.panel.SmoothVectorRenderer.sampleTopographicHeight(
                    ix / 10f, iy / 10f, 0.35f
                )
                assertTrue(h.isFinite())
                if (h < hMin) hMin = h
                if (h > hMax) hMax = h
            }
        }
        assertTrue(hMax - hMin > 0.35f, "Topographic scalar field must exhibit non-trivial relief")

        // 4. ScissorStack.containsPoint 嵌套视口裁剪判定
        val sc = dev.epiphy.surface2d.client.panel.ScissorStack()
        assertTrue(sc.containsPoint(999, 999))
        sc.pushRect(null, 100, 50, 200, 120)
        sc.pushRect(null, 150, 80, 300, 200)
        assertTrue(sc.containsPoint(180, 100))
        assertTrue(!sc.containsPoint(120, 100)) // 被内层左边界 150 裁掉
        assertTrue(!sc.containsPoint(260, 175)) // 被外层底边界 170 裁掉
        sc.pop(null)
        sc.pop(null)

        // 5. StudioViewModel.syncLivePreview 实时同步、60ms 节流与无断流音频热调制
        var livePushCount = 0
        var modulatedVol = -1f
        val fakeAudioTarget = object : dev.epiphy.api.panel.StudioTargetDescriptor {
            override val targetId = "test.audio"
            override val moduleId = "epiphy_test"
            override val sortOrder = 1
            override val titleKey = "t"
            override val subtitleKey = "s"
            override val v7OnTarget = "audio.field"
            override val previewCapabilities = setOf(dev.epiphy.api.panel.StudioPreviewCapability.AUDIO_AUDITION)
            override fun buildParams() = listOf(
                dev.epiphy.api.panel.StudioParamSpec.SoundRef("sound", "l", "minecraft:block.note_block.harp"),
                dev.epiphy.api.panel.StudioParamSpec.Range("volume", "v", 0.1, 2.0, 0.05, "", 1.0),
                dev.epiphy.api.panel.StudioParamSpec.Choice("presetChoice", "p", listOf(dev.epiphy.api.panel.PanelChoiceOption("a", "la"), dev.epiphy.api.panel.PanelChoiceOption("b", "lb")), "a")
            )
            override fun onParamMutated(paramId: String, newValue: Any, currentValues: Map<String, Any>): Map<String, Any> =
                if (paramId == "presetChoice" && newValue == "b") mapOf("volume" to 1.45) else emptyMap()
            override fun exportAll(values: Map<String, Any>) = dev.epiphy.api.panel.StudioExportBundle("{}", "", "")
            override fun triggerPreview(values: Map<String, Any>): dev.epiphy.api.panel.PanelActionFeedback {
                livePushCount++
                return dev.epiphy.api.panel.PanelActionFeedback(true, "ok")
            }
        }
        ControlPanelRegistry.clearAllForTest()
        try {
            ControlPanelRegistry.registerStudioMediaHost(object : dev.epiphy.api.panel.StudioMediaHostSpi {
                override fun listLocalAudioFiles() = emptyList<dev.epiphy.api.panel.StudioMediaAssetEntry>()
                override fun listLocalAudioAliases() = emptyMap<String, String>()
                override fun upsertLocalAudioAlias(aliasId: String, fileRef: String) = false
                override fun deleteLocalAudioAlias(aliasId: String) = false
                override fun openLocalAudioDirectory() = false
                override fun listServerSharedAudio() = emptyList<dev.epiphy.api.panel.StudioMediaAssetEntry>()
                override fun requestRefreshServerSharedAudio() {}
                override fun auditionSound(soundId: String, volume: Float, pitch: Float, range: Float, falloff: String, spatial3D: Boolean) = true
                override fun stopAudition() {}
                override fun activeAuditionSoundId(): String? = "minecraft:block.note_block.harp"
                override fun modulateAudition(volume: Float, pitch: Float, range: Float, falloff: String, spatial3D: Boolean): Boolean {
                    modulatedVol = volume
                    return true
                }
            })
            val vm = dev.epiphy.surface2d.client.panel.studio.StudioViewModel(
                modeProvider = { dev.epiphy.api.bus.BusOperatingMode.GOVERNED_CORE_BUS },
                targetsSupplier = { listOf(fakeAudioTarget) }
            )
            vm.initialize("test.audio")
            assertTrue(vm.triggerActivePreview())
            assertEquals(1, livePushCount)

            // 派生回填 + 试播中热调制（不重新触发 triggerPreview 断流）
            vm.setParamValue("test.audio", "presetChoice", "b")
            assertEquals(1.45, (vm.snapshotValues(fakeAudioTarget)["volume"] as Number).toDouble(), 1e-4)
            val tNow = System.currentTimeMillis() + 120L
            assertTrue(!vm.syncLivePreview(tNow - 110L)) // 60ms 节流窗口内不重复推送
            assertTrue(vm.syncLivePreview(tNow))
            assertEquals(1.45f, modulatedVol, 1e-3f)
            assertEquals(1, livePushCount)

            // Withdraw only the optional media host. Edits and target preview must still complete.
            val host = requireNotNull(ControlPanelRegistry.studioMediaHost())
            ControlPanelRegistry.registerStudioMediaHost(null)
            vm.setParamValue("test.audio", "volume", 0.75)
            assertTrue(vm.syncLivePreview(tNow + 100L))
            assertEquals(0.75, (vm.snapshotValues(fakeAudioTarget)["volume"] as Number).toDouble(), 1e-4)
            assertEquals(2, livePushCount)
            assertEquals(1.45f, modulatedVol, 1e-3f)
            ControlPanelRegistry.registerStudioMediaHost(host)
            vm.setParamValue("test.audio", "volume", 0.9)
            assertTrue(vm.syncLivePreview(tNow + 200L))
            assertEquals(0.9f, modulatedVol, 1e-3f)
            assertEquals(2, livePushCount)
        } finally {
            ControlPanelRegistry.clearAllForTest()
        }
    }

    @Test
    fun `overview 5-layer depth parallax, tangential upright sector labels, and large topology camera readable zoom floor hold`() {
        // 1. 概览五层深度视差偏移随深度单调区分（远景负移、中景/前景递增）
        val offBg = FloatArray(2)
        val offCard = FloatArray(2)
        val offDial = FloatArray(2)
        val offCore = FloatArray(2)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeOverviewLayerOffset(0.8f, -0.6f, 1.0f, -0.85f, offBg)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeOverviewLayerOffset(0.8f, -0.6f, 1.0f, 0.62f, offCard)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeOverviewLayerOffset(0.8f, -0.6f, 1.0f, 1.12f, offDial)
        dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeOverviewLayerOffset(0.8f, -0.6f, 1.0f, 1.68f, offCore)
        assertTrue(offBg[0] < 0f && offCard[0] > 0f && offDial[0] > offCard[0] && offCore[0] > offDial[0])
        assertTrue(offBg[1] > 0f && offCard[1] < 0f && offDial[1] < offCard[1] && offCore[1] < offDial[1])

        // 2. 6 瓣扇区切向旋转角全部处于 [-90°, +90°] 正向可读区间（12 点与 6 点为 0°，其余 4 瓣为 ±60°）
        val centers = doubleArrayOf(-90.0, -30.0, 30.0, 90.0, 150.0, 210.0)
        for (c in centers) {
            val rot = dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeSectorLabelAngleDeg(c)
            assertTrue(rot in -90.0f..90.0f, "Sector label at $c deg must stay upright, got $rot")
        }
        assertEquals(0f, dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeSectorLabelAngleDeg(-90.0), 1e-3f)
        assertEquals(0f, dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeSectorLabelAngleDeg(90.0), 1e-3f)
        assertEquals(60f, dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeSectorLabelAngleDeg(-30.0), 1e-3f)
        assertEquals(-60f, dev.epiphy.surface2d.client.panel.EpiphyControlPanelScreen.computeSectorLabelAngleDeg(30.0), 1e-3f)

        // 3. 超大拓扑图（模拟 1444 节点高 46,000px）自动适配后缩放保持 >= 0.45f，杜绝 0%/4% 条码柱退化
        val cam = dev.epiphy.surface2d.client.panel.GraphCamera2D()
        cam.updateContentFit(
            minLocalX = 12f,
            minLocalY = 25f,
            maxLocalX = 380f,
            maxLocalY = 46_200f,
            canvasW = 420,
            canvasH = 220,
            anchorFocusY = 180f
        )
        assertTrue(cam.zoom >= 0.45f, "Large topology initial auto-fit zoom must stay readable (>=0.45f), got ${cam.zoom}")
        cam.focusOnLocalPoint(200f, 1200f, 420, 220)
        repeat(40) { cam.step(0.05f) }
        assertTrue(cam.zoom >= 0.74f, "Focused node zoom should settle at readable scale, got ${cam.zoom}")
    }

    @Test
    fun `U01 U02 U03 U04 S02 F04 F05 - responsive 320-454-840 layout, draft lifecycle, text editor, replace vs merge diff, quarantine lock and schematic previews`() {
        // 1. U01: 响应式布局在 320 / 454 / 840 GUI 宽度及中英文按钮宽度下不越界、零按钮丢失
        for ((langTag, widths) in listOf(
            "en_us" to listOf(62, 54, 58, 72, 64, 52),
            "zh_cn" to listOf(56, 48, 52, 68, 58, 48)
        )) {
            val specs = listOf("preview", "passthrough", "importMode", "import", "drafts", "reset").mapIndexed { i, id ->
                dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.TopActionSpec(id, "$langTag:$id", i == 0, widths[i])
            }
            for (vw in listOf(320, 454, 840)) {
                val body = dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.computeWorkspaceBodyLayout(
                    viewportWidth = vw,
                    viewportHeight = 240,
                    exportExpanded = false,
                    compactTab = dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.CompactWorkspaceTab.PARAMS
                )
                assertTrue(body.shellRect.x >= 0 && body.shellRect.right <= vw, "Shell out of viewport at width=$vw ($langTag)")
                if (vw < 500) {
                    assertTrue(body.compactMode, "Expected compact mode at width=$vw")
                    assertNotNull(body.compactTargetSelectorRect)
                    assertNotNull(body.compactParamsTabRect)
                    assertNotNull(body.compactPreviewTabRect)
                    assertNotNull(body.inspectorRect)
                    assertNull(body.previewRect)
                    val switched = dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.computeWorkspaceBodyLayout(
                        viewportWidth = vw,
                        viewportHeight = 240,
                        compactTab = dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.CompactWorkspaceTab.PREVIEW
                    )
                    assertNull(switched.inspectorRect)
                    assertNotNull(switched.previewRect)
                } else {
                    assertFalse(body.compactMode)
                    assertNotNull(body.targetListRect)
                    assertNotNull(body.inspectorRect)
                    assertNotNull(body.previewRect)
                }

                val top = dev.epiphy.surface2d.client.panel.studio.StudioResponsiveLayout.computeTopBarLayout(
                    barX = body.shellRect.x + 2,
                    barY = body.shellRect.y + 2,
                    barW = body.shellRect.w - 4,
                    backButtonWidth = 46,
                    titleBlockWidth = 104,
                    actions = specs
                )
                assertEquals(
                    specs.map { it.id }.toSet(),
                    (top.visibleActions.map { it.spec.id } + top.overflowActions.map { it.id }).toSet(),
                    "Zero top-bar actions may disappear at width=$vw ($langTag)"
                )
                if (top.overflowActions.isNotEmpty()) {
                    assertNotNull(top.overflowButtonRect)
                }
            }
        }

        // 2. U03: 单行文本与数值直输编辑器（光标、Shift 选区、复制/剪切/粘贴、长度上限、多步撤销）
        val editor = dev.epiphy.surface2d.client.panel.studio.StudioTextEditorState("12.5", initialMaxLength = 12)
        editor.moveHome(extendSelection = false)
        assertEquals(0, editor.cursor)
        editor.moveRight(extendSelection = true)
        editor.moveRight(extendSelection = true)
        assertEquals("12", editor.copy())
        assertEquals("12", editor.cut())
        assertEquals(".5", editor.text)
        assertTrue(editor.insertText("64"))
        assertEquals("64.5", editor.text)
        editor.selectAll()
        assertTrue(editor.insertText("128.759999999999")) // 超出 maxLength=12 自动截断
        assertEquals(12, editor.text.length)
        assertTrue(editor.undo())
        assertEquals("64.5", editor.text)
        assertTrue(editor.undo())
        assertEquals(".5", editor.text)
        assertTrue(editor.undo())
        assertEquals("12.5", editor.text)

        // 3. U02 + U03 + U04 + S02: 草稿中文名与内部文件名分离、覆盖确认、另存为、误删恢复、未保存关闭确认、替换 vs 合并差异预览及隔离态只读锁
        val tempRoot = Files.createTempDirectory("epiphy_studio_audit_u02_u04_")
        val mgr = EpiphyDataManager(tempRoot)
        StudioDraftStorage.setDataManagerForTest(mgr)
        try {
            var mode = BusOperatingMode.GOVERNED_CORE_BUS
            val targets = listOf(
                EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget,
                EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
            )
            val vm = StudioViewModel(modeProvider = { mode }, targetsSupplier = { targets })
            vm.initialize("surface2d.hud")
            assertFalse(vm.hasUnsavedChanges)
            assertTrue(vm.requestCloseStudio())

            // 修改字段后关闭必须先弹 UnsavedCloseConfirm
            assertTrue(vm.setParamValue("surface2d.hud", "title", "STAGE ONE"))
            assertTrue(vm.setParamValue("surface2d.hud", "sub", "CUSTOM SUBTITLE"))
            assertTrue(vm.hasUnsavedChanges)
            assertFalse(vm.requestCloseStudio())
            assertEquals(StudioViewModel.ModalState.UnsavedCloseConfirm, vm.activeModal)
            vm.closeModal()

            // 中文显示名与安全 ASCII slug 分离保存
            assertTrue(vm.requestSaveDraftInteractive("主城Boss战横幅"))
            assertFalse(vm.hasUnsavedChanges)
            assertEquals("主城Boss战横幅", vm.currentDraftTitle)
            val entries = StudioDraftStorage.listDraftSummaries()
            assertEquals(1, entries.size)
            assertEquals("主城Boss战横幅", entries.single().displayTitle)
            assertTrue(entries.single().fileSlug.matches(Regex("^[a-z0-9_-]+$")))

            // 切换到另一份新草稿后，尝试以已存在的“主城Boss战横幅”交互保存 -> 必须挂起覆盖确认而非静默覆盖
            assertTrue(vm.saveDraftAsCopy("主城Boss战横幅"))
            org.junit.jupiter.api.Assertions.assertNotEquals("主城Boss战横幅", vm.currentDraftTitle)
            assertTrue(vm.setParamValue("surface2d.hud", "title", "OVERWRITE CANDIDATE"))
            assertFalse(vm.requestSaveDraftInteractive("主城Boss战横幅"))
            assertEquals("主城Boss战横幅", vm.pendingOverwriteDraftTitle)
            assertEquals("STAGE ONE", StudioDraftStorage.loadDraft("主城Boss战横幅")?.values?.get("title"))
            assertTrue(vm.confirmOverwriteDraft())
            assertNull(vm.pendingOverwriteDraftTitle)
            assertEquals("OVERWRITE CANDIDATE", StudioDraftStorage.loadDraft("主城Boss战横幅")?.values?.get("title"))

            // 误删恢复 + 载入后标题同步
            val savedSlug = entries.single().fileSlug
            assertTrue(vm.deleteDraft(savedSlug))
            assertNull(StudioDraftStorage.loadDraft(savedSlug))
            assertTrue(vm.restoreLastDeletedDraft())
            assertTrue(vm.setParamValue("surface2d.hud", "title", "TEMP DIRTY"))
            vm.updateDraftTitleInput("other_name")
            assertTrue(vm.loadDraft(savedSlug))
            assertEquals("主城Boss战横幅", vm.currentDraftTitle)
            assertEquals("OVERWRITE CANDIDATE", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])

            // U03: 切换到 surface2d.block（无扁平指令与 define）时自动切离不可用页签，并解释不可用原因
            vm.selectExportTab(StudioViewModel.ExportFormatTab.FLAT_COMMAND)
            vm.selectTarget("surface2d.block")
            assertEquals(StudioViewModel.ExportFormatTab.V7_JSON, vm.activeExportTab)
            val reason = vm.explainUnsupportedExport(StudioViewModel.ExportFormatTab.FLAT_COMMAND)
            assertNotNull(reason)
            assertEquals("epiphy_surface2d.studio.export.blockBindOnlyReason", reason!!.first)

            // surface2d.block unbind 与 KubeJS 往返 + 查询指令拒绝
            val blkTarget = EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
            val unbindExp = blkTarget.exportAll(mapOf("op" to "unbind", "target" to "minecraft:RESPAWN_ANCHOR".lowercase()))
            val unbindBack = blkTarget.importFromText(unbindExp.kubeJsSnippet)
            assertNotNull(unbindBack)
            assertEquals("unbind", unbindBack!!["op"])
            assertEquals("minecraft:respawn_anchor", unbindBack["target"])
            assertTrue(
                EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget.parseImport("/epiphy surface2d status")
                    is dev.epiphy.api.panel.StudioImportOutcome.Rejected
            )

            // U04: REPLACE vs MERGE 导入模式与无副作用差异预览 + 失败导入零改动保护
            vm.selectTarget("surface2d.hud")
            assertTrue(vm.setParamValue("surface2d.hud", "sub", "STALE_SUBTITLE"))
            val incomingCmd = "/epiphy surface2d self title=\"FRESH\" stay=6s"
            val (previewOutcome, mergeDiff) = vm.previewClipboardImport(incomingCmd, StudioViewModel.ImportApplyMode.MERGE)
            assertTrue(previewOutcome is dev.epiphy.api.panel.StudioImportOutcome.Accepted)
            assertNotNull(mergeDiff)
            assertTrue(mergeDiff!!.resetToDefaultFields.isEmpty())
            // preview 不得改动当前表单
            assertEquals("OVERWRITE CANDIDATE", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])

            assertTrue(vm.importFromClipboardText(incomingCmd, StudioViewModel.ImportApplyMode.MERGE))
            assertEquals("FRESH", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])
            assertEquals("STALE_SUBTITLE", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["sub"])

            assertTrue(vm.importFromClipboardText(incomingCmd, StudioViewModel.ImportApplyMode.REPLACE))
            assertEquals("FRESH", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])
            org.junit.jupiter.api.Assertions.assertNotEquals(
                "STALE_SUBTITLE",
                vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["sub"],
                "REPLACE import must reset unmentioned fields back to target defaults"
            )

            // 导入被拒绝的查询指令时，已有表单值毫发无损
            assertFalse(vm.importFromClipboardText("/epiphy surface2d clear"))
            assertEquals("FRESH", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])

            // S02: FAULT_QUARANTINED 彻底锁死临时编辑、重置、剪贴板导入、草稿载入/保存/删除与预览，但保留目标浏览与导出文本读取
            mode = BusOperatingMode.FAULT_QUARANTINED
            assertTrue(vm.isReadOnlyLocked)
            assertFalse(vm.setParamValue("surface2d.hud", "title", "MUTATED_IN_QUARANTINE"))
            assertEquals("FRESH", vm.snapshotValues(EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget)["title"])
            assertFalse(vm.resetActiveTarget())
            assertFalse(vm.importFromClipboardText("/epiphy surface2d self title=\"HACK\""))
            assertFalse(vm.loadDraft(savedSlug))
            assertFalse(vm.saveDraft("quarantine_save"))
            assertFalse(vm.deleteDraft(savedSlug))
            assertFalse(vm.triggerActivePreview())
            vm.selectTarget("surface2d.block")
            assertEquals("surface2d.block", vm.activeTargetId)
            assertTrue(vm.exportActiveBundle()!!.v7StepJson.isNotBlank())
        } finally {
            StudioDraftStorage.setDataManagerForTest(null)
            tempRoot.toFile().deleteRecursively()
        }

        // 4. F04: 点实例数量 24 / 25 / 64 简化采样标记与半径 > 8 时的严格单调投影缩放
        val m24 = StudioPreviewCanvas.computePreview3DMetrics("fx3d.point_instance", 2.5f, 24)
        val m25 = StudioPreviewCanvas.computePreview3DMetrics("fx3d.point_instance", 8.0f, 25)
        val m64 = StudioPreviewCanvas.computePreview3DMetrics("fx3d.point_instance", 16.0f, 64)
        assertFalse(m24.simplifiedCount)
        assertEquals(24, m24.renderedCount)
        assertTrue(m25.simplifiedCount)
        assertEquals(24, m25.renderedCount)
        assertEquals(25, m25.requestedCount)
        assertTrue(m64.simplifiedCount)
        assertEquals(24, m64.renderedCount)
        assertEquals(64, m64.requestedCount)
        assertTrue(
            m24.normalizedViewportScale < m25.normalizedViewportScale &&
                m25.normalizedViewportScale < m64.normalizedViewportScale,
            "3D preview viewport scale must remain strictly monotonic above radius 8 up to 16 (${m24.normalizedViewportScale}, ${m25.normalizedViewportScale}, ${m64.normalizedViewportScale})"
        )

        // 5. F05: WorldOps 预览按操作区分范围示意、结构原点与旋转角、取消/撤销任务摘要
        val structPreview = StudioPreviewCanvas.describeWorldOpsPreview(
            mapOf("op" to "place_structure", "template" to "minecraft:igloo/top", "rotation" to "180", "snap" to false)
        )
        assertFalse(structPreview.isLifecycleSummaryOnly)
        assertTrue(structPreview.showOriginAxes)
        assertEquals(180, structPreview.rotationDeg)
        assertTrue(structPreview.detailLine.contains("Origin (0,0,0)"))

        val cancelPreview = StudioPreviewCanvas.describeWorldOpsPreview(
            mapOf("op" to "cancel", "jobId" to "987654321123")
        )
        assertTrue(cancelPreview.isLifecycleSummaryOnly)
        assertTrue(cancelPreview.headline.contains("#987654321123"))

        val undoPreview = StudioPreviewCanvas.describeWorldOpsPreview(
            mapOf("op" to "undo", "jobId" to "42")
        )
        assertTrue(undoPreview.isLifecycleSummaryOnly)
        assertTrue(undoPreview.headline.contains("SKIP_MODIFIED"))
        assertTrue(undoPreview.detailLine.contains("BlockEntity NBT"))

        val forceUndoPreview = StudioPreviewCanvas.describeWorldOpsPreview(
            mapOf("op" to "undo", "jobId" to "42", "forceUndo" to true)
        )
        assertTrue(forceUndoPreview.headline.contains("FORCE_OVERWRITE"))
    }

    @Test
    fun `per-target edit sessions isolate draft ownership on Save & Exit, and interactive import preview stages diffs before mutation`() {
        val tempRoot = Files.createTempDirectory("epiphy_studio_sessions_import_modal_")
        val mgr = EpiphyDataManager(tempRoot)
        StudioDraftStorage.setDataManagerForTest(mgr)
        try {
            val hudTarget = EpiphySurface2DClientBootstrap.Surface2DHudStudioTarget
            val blkTarget = EpiphySurface2DClientBootstrap.Surface2DBlockStudioTarget
            val targets = listOf(hudTarget, blkTarget)
            val vm = StudioViewModel(
                modeProvider = { BusOperatingMode.GOVERNED_CORE_BUS },
                targetsSupplier = { targets }
            )
            vm.initialize("surface2d.hud")

            // 预置两份磁盘草稿：一份归属 surface2d.hud ("hud_draft_a")，另一份为未关联同名文件 ("shared_conflict")
            assertTrue(StudioDraftStorage.saveDraft("hud_draft_a", "surface2d.hud", mapOf("title" to "HUD INITIAL")))
            assertTrue(StudioDraftStorage.saveDraft("shared_conflict", "surface2d.block", mapOf("title" to "EXISTING DISK BLOCK")))

            // 1. 复现跨目标切换与退出保存场景：
            // 载入 surface2d.hud 草稿 A -> 修改参数 -> 切换至 surface2d.block -> 修改参数 -> 保存并退出
            assertTrue(vm.loadDraft("hud_draft_a"))
            assertEquals("hud_draft_a", vm.currentDraftTitle)
            assertFalse(vm.hasUnsavedChanges)

            assertTrue(vm.setParamValue("surface2d.hud", "title", "HUD UPDATED IN SESSION"))
            assertTrue(vm.isTargetDirty("surface2d.hud"))
            assertFalse(vm.isTargetDirty("surface2d.block"))

            vm.selectTarget("surface2d.block")
            // surface2d.block 必须拥有自己独立的默认草稿标题，绝不共享 "hud_draft_a"，且不得清除 surface2d.hud 的脏状态
            org.junit.jupiter.api.Assertions.assertNotEquals("hud_draft_a", vm.currentDraftTitle)
            assertNull(vm.loadedDraftSlug)
            assertTrue(vm.isTargetDirty("surface2d.hud"))

            assertTrue(vm.setParamValue("surface2d.block", "title", "BLOCK UPDATED IN SESSION"))
            assertEquals(listOf("surface2d.hud", "surface2d.block"), vm.dirtyTargetIds())

            // (a) 若 surface2d.block 的草稿名指向未关联的已有磁盘草稿 ("shared_conflict") 或跨目标草稿 ("hud_draft_a")，
            //     退出保存必须拦截并转入草稿箱覆盖确认，绝不能静默 forceOverwrite！
            vm.updateDraftTitleInput("hud_draft_a")
            val crossTargetConflict = vm.requestSaveDirtySessionsForExit()
            assertTrue(crossTargetConflict is StudioViewModel.ExitSaveOutcome.ConflictRequiresResolution)
            assertEquals(
                "surface2d.block",
                (crossTargetConflict as StudioViewModel.ExitSaveOutcome.ConflictRequiresResolution).conflictTargetId
            )
            assertEquals(StudioViewModel.ModalState.DraftDrawer, vm.activeModal)
            assertEquals("hud_draft_a", vm.pendingOverwriteDraftTitle)
            // 磁盘上的 hud_draft_a 绝未被 surface2d.block 参数覆盖，两个目标的脏状态均完整保留
            assertEquals("surface2d.hud", StudioDraftStorage.loadDraft("hud_draft_a")?.targetId)
            assertEquals("HUD INITIAL", StudioDraftStorage.loadDraft("hud_draft_a")?.values?.get("title"))
            assertEquals(listOf("surface2d.hud", "surface2d.block"), vm.dirtyTargetIds())

            // (b) 为 surface2d.block 指定不冲突草稿名 "block_draft_b" 后再次执行退出保存 -> 两个目标各自落入对应草稿并清空全部脏标记
            vm.cancelOverwriteDraft()
            vm.closeModal()
            vm.updateDraftTitleInput("block_draft_b")
            val savedAll = vm.requestSaveDirtySessionsForExit()
            assertEquals(StudioViewModel.ExitSaveOutcome.AllSavedAndReadyToClose, savedAll)
            assertFalse(vm.hasUnsavedChanges)
            assertTrue(vm.dirtyTargetIds().isEmpty())

            val reloadedHud = StudioDraftStorage.loadDraft("hud_draft_a")
            assertNotNull(reloadedHud)
            assertEquals("surface2d.hud", reloadedHud!!.targetId)
            assertEquals("HUD UPDATED IN SESSION", reloadedHud.values["title"])

            val reloadedBlk = StudioDraftStorage.loadDraft("block_draft_b")
            assertNotNull(reloadedBlk)
            assertEquals("surface2d.block", reloadedBlk!!.targetId)
            assertEquals("BLOCK UPDATED IN SESSION", reloadedBlk.values["title"])

            // 2. 验证 GUI 两阶段交互式剪贴板导入预览（U04）：确认前零修改，弹窗内可实时切换 REPLACE / MERGE
            vm.selectTarget("surface2d.hud")
            assertTrue(vm.setParamValue("surface2d.hud", "title", "BEFORE IMPORT"))
            assertTrue(vm.setParamValue("surface2d.hud", "sub", "KEEP_IN_MERGE"))
            vm.setImportApplyMode(StudioViewModel.ImportApplyMode.REPLACE)

            val clipCmd = "/epiphy surface2d self title=\"STAGED IMPORT\" stay=5s"
            assertTrue(vm.beginClipboardImportInteractive(clipCmd))
            assertEquals(StudioViewModel.ModalState.ImportDiffConfirm, vm.activeModal)
            val replacePlan = vm.pendingClipboardImport
            assertNotNull(replacePlan)
            assertTrue(replacePlan!!.fieldChanges.any { it.paramId == "title" && !it.isResetToDefault && it.afterText == "STAGED IMPORT" })
            assertTrue(replacePlan.fieldChanges.any { it.paramId == "sub" && it.isResetToDefault })
            // 尚未确认应用前，表单当前值必须原封不动
            assertEquals("BEFORE IMPORT", vm.snapshotValues(hudTarget)["title"])
            assertEquals("KEEP_IN_MERGE", vm.snapshotValues(hudTarget)["sub"])

            // 在预览弹窗内切换为 MERGE -> 实时重算差异，sub 不再被重置为默认
            assertEquals(StudioViewModel.ImportApplyMode.MERGE, vm.toggleImportModeInPreview())
            val mergePlan = vm.pendingClipboardImport
            assertNotNull(mergePlan)
            assertTrue(mergePlan!!.diff.resetToDefaultFields.isEmpty())
            assertFalse(mergePlan.fieldChanges.any { it.paramId == "sub" })
            assertEquals("BEFORE IMPORT", vm.snapshotValues(hudTarget)["title"])

            // 点击取消 -> 弹窗关闭且表单零改动
            vm.cancelPendingClipboardImport()
            assertEquals(StudioViewModel.ModalState.None, vm.activeModal)
            assertNull(vm.pendingClipboardImport)
            assertEquals("BEFORE IMPORT", vm.snapshotValues(hudTarget)["title"])
            assertEquals("KEEP_IN_MERGE", vm.snapshotValues(hudTarget)["sub"])

            // 再次打开预览并确认应用 -> 正式写入表单
            assertTrue(vm.beginClipboardImportInteractive(clipCmd))
            assertTrue(vm.confirmPendingClipboardImport())
            assertEquals(StudioViewModel.ModalState.None, vm.activeModal)
            assertNull(vm.pendingClipboardImport)
            assertEquals("STAGED IMPORT", vm.snapshotValues(hudTarget)["title"])
            assertEquals("KEEP_IN_MERGE", vm.snapshotValues(hudTarget)["sub"])
            assertTrue(vm.isTargetDirty("surface2d.hud"))
        } finally {
            StudioDraftStorage.setDataManagerForTest(null)
            tempRoot.toFile().deleteRecursively()
        }
    }
}
