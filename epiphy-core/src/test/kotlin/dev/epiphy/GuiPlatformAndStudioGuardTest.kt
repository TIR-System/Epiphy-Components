// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import dev.epiphy.GuardTestSupport.discoverFeatureModules
import dev.epiphy.GuardTestSupport.discoverIncludedModules
import dev.epiphy.GuardTestSupport.discoverProdSourceRoots
import dev.epiphy.GuardTestSupport.extractBalancedBraces
import dev.epiphy.GuardTestSupport.locateRepoRoot
import dev.epiphy.api.i18n.BusTextCatalog
import dev.epiphy.api.v7.V7Capability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * GUI 平台契约隔离、面板色板与正交视锥安全、Studio 真实可达性与防敷衍门禁。
 */
class GuiPlatformAndStudioGuardTest {

    @Test
    fun `panel rendering keeps labels separate from semantic dispatch`() {
        val root = locateRepoRoot()
        val screen = Files.readString(root.resolve(
            "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/EpiphyControlPanelScreen.kt"
        ))
        val labelPredicate = Regex("\\.(?:badgeText|primaryText|secondaryText)\\s*\\.\\s*(?:startsWith|endsWith|contains|matches)\\s*\\(")
        assertFalse(labelPredicate.containsMatchIn(screen), "Use typed panel row semantics for rendering decisions")
        val busGraph = Files.readString(root.resolve(
            "epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/BusMixinPanelContributor.kt"
        )).substringAfter("override fun buildGlobalGraphView(").substringBefore("override fun buildModFootprintView(")
        assertTrue(busGraph.isNotBlank())
        assertFalse(Regex("\\.take(?:While)?\\s*\\(").containsMatchIn(busGraph), "An overview must expose every host")
    }

    @Test
    fun `gui platform charter and IDE-ready EOM inspection guard`() {
        val root = locateRepoRoot()

        // 1. EOM 注入点检视模型必须位于纯 Java 17 epiphy-object-model/inspect 下，且零外部模块/游戏类/Kotlin 引用，保障未来游戏外/IDE 工具直接可用
        val eomInspectDir = root.resolve("epiphy-object-model/src/main/java/dev/epiphy/objectmodel/inspect")
        assertTrue(
            Files.isDirectory(eomInspectDir),
            "Charter §7.1 violation: missing standalone EOM inspection package at $eomInspectDir"
        )
        val forbiddenInspectImports = listOf(
            "dev.epiphy.api.",
            "dev.epiphy.core.",
            "dev.epiphy.bus.",
            "dev.epiphy.surface2d.",
            "dev.epiphy.fx3d.",
            "dev.epiphy.audio.",
            "dev.epiphy.worldops.",
            "net.minecraft.",
            "com.mojang.",
            "net.minecraftforge.",
            "kotlin."
        )
        val inspectViolations = ArrayList<String>()
        var inspectJavaCount = 0
        Files.walk(eomInspectDir).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".java")) continue
                inspectJavaCount++
                val rel = root.relativize(f).toString().replace('\\', '/')
                val src = Files.readString(f, StandardCharsets.UTF_8)
                for (tok in forbiddenInspectImports) {
                    if (src.contains(tok)) {
                        inspectViolations.add("$rel references external/game/Kotlin symbol '$tok'")
                    }
                }
            }
        }
        assertTrue(inspectJavaCount >= 2, "Expected at least 2 pure-Java classes in dev.epiphy.objectmodel.inspect")
        assertEquals(
            emptyList<String>(),
            inspectViolations,
            "Charter §7.1 violation: dev.epiphy.objectmodel.inspect must stay standalone pure Java 17 for IDE/external tooling:\n  - " +
                inspectViolations.joinToString("\n  - ")
        )

        // 2. Surface2D 控制面板包：集中色板令牌、终末地明黄禁令、render() 纯读取幂等、2D 动效基建复用与双语键完整性审查
        val panelKtDir = root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel")
        val panelJavaDir = root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel")
        assertTrue(Files.isDirectory(panelKtDir), "Missing Surface2D control panel package: $panelKtDir")
        assertTrue(Files.isDirectory(panelJavaDir), "Missing Surface2D Java panel utility package: $panelJavaDir")

        val bannedEndfieldYellowHex = listOf("FFFA00", "FFD800", "FFE600", "FFF200")
        val rawArgbHexRegex = Regex("""\b0x[0-9A-Fa-f]{8}\b""")
        val renderHeaderRegex = Regex("""\b(?:fun|void)\s+render[A-Za-z0-9_]*\s*\(""")
        val forbiddenRenderSideEffects = listOf(
            "EpiphyNetwork.send",
            "AtomicJsonStore.",
            "Files.write",
            "Files.createDirectories",
            "Files.list",
            "StudioDraftStorage.list",
            "StudioDraftStorage.save",
            "StudioDraftStorage.delete",
            "GsonBuilder(",
            "ManagementFactory.getRuntimeMXBean",
            "saveAndSync(",
            "commitAndSave(",
            "syncLivePreview(",
            "expireFeedbackIfElapsed("
        )
        val i18nLiteralRegex = Regex(""""((?:epiphy|epiphy_surface2d|epiphy_bus|epiphy_fx3d|epiphy_audio|epiphy_worldops)\.[a-zA-Z0-9_.-]+)"""")
        val ignoredNonI18nPanelTokens = setOf(
            "epiphy.devMode",
            "epiphy.allowForeignMixin",
            "epiphy.strictForeignMixin"
        )

        val coreEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val coreZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-core/src/main/resources/assets/epiphy/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val s2dEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val s2dZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-surface2d/src/main/resources/assets/epiphy_surface2d/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val busEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val busZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-bus/src/main/resources/assets/epiphy_bus/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val fx3dEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val fx3dZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-fx3d/src/main/resources/assets/epiphy_fx3d/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val audioEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val audioZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-audio/src/main/resources/assets/epiphy_audio/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )
        val worldOpsEn = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/en_us.json"), StandardCharsets.UTF_8)
        )
        val worldOpsZh = BusTextCatalog.parseFlatLangJson(
            Files.readString(root.resolve("epiphy-worldops/src/main/resources/assets/epiphy_worldops/lang/zh_cn.json"), StandardCharsets.UTF_8)
        )

        fun isValidBilingualKey(key: String): Boolean = when {
            key.startsWith("epiphy.") -> coreEn.containsKey(key) && coreZh.containsKey(key)
            key.startsWith("epiphy_surface2d.") -> s2dEn.containsKey(key) && s2dZh.containsKey(key)
            key.startsWith("epiphy_bus.") -> busEn.containsKey(key) && busZh.containsKey(key)
            key.startsWith("epiphy_fx3d.") -> fx3dEn.containsKey(key) && fx3dZh.containsKey(key)
            key.startsWith("epiphy_audio.") -> audioEn.containsKey(key) && audioZh.containsKey(key)
            key.startsWith("epiphy_worldops.") -> worldOpsEn.containsKey(key) && worldOpsZh.containsKey(key)
            else -> true
        }

        val panelViolations = ArrayList<String>()
        val combinedPanelCode = StringBuilder()

        for (dir in listOf(panelKtDir, panelJavaDir)) {
            Files.walk(dir).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(file).toString().replace('\\', '/')
                    val rawSrc = Files.readString(file, StandardCharsets.UTF_8)
                    combinedPanelCode.append(rawSrc).append('\n')

                    val lines = rawSrc.lines()
                    var inBlockComment = false
                    val strippedLines = ArrayList<String>(lines.size)
                    for ((idx, line) in lines.withIndex()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("/*")) inBlockComment = true
                        val codeOnly = if (inBlockComment || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                            ""
                        } else {
                            line.substringBefore("//")
                        }
                        if (inBlockComment && trimmed.contains("*/")) inBlockComment = false
                        strippedLines.add(codeOnly)

                        for (yellow in bannedEndfieldYellowHex) {
                            if (codeOnly.contains(yellow, ignoreCase = true)) {
                                panelViolations.add("$rel:${idx + 1} uses banned Endfield bright-yellow palette '$yellow'")
                            }
                        }
                        if (fn != "PanelTheme.kt") {
                            for (m in rawArgbHexRegex.findAll(codeOnly)) {
                                panelViolations.add("$rel:${idx + 1} hardcodes ARGB literal '${m.value}' outside PanelTheme.kt")
                            }
                        }
                        for (m in i18nLiteralRegex.findAll(codeOnly)) {
                            val key = m.groupValues[1]
                            if (key.endsWith(".") || key.endsWith(".mixins.json") || key in ignoredNonI18nPanelTokens) continue
                            if (!isValidBilingualKey(key)) {
                                panelViolations.add("$rel:${idx + 1} references missing bilingual localization key '$key'")
                            }
                        }
                    }

                    // 扫描 render(...) 方法体，严禁在渲染帧内产生网络发包或同步磁盘写操作
                    val cleanCode = strippedLines.joinToString("\n")
                    for (hdr in renderHeaderRegex.findAll(cleanCode)) {
                        val braceOpen = cleanCode.indexOf('{', hdr.range.last)
                        if (braceOpen < 0) continue
                        var depth = 0
                        var cursor = braceOpen
                        while (cursor < cleanCode.length) {
                            when (cleanCode[cursor]) {
                                '{' -> depth++
                                '}' -> {
                                    depth--
                                    if (depth == 0) break
                                }
                            }
                            cursor++
                        }
                        val body = cleanCode.substring(braceOpen, minOf(cursor + 1, cleanCode.length))
                        for (forbidden in forbiddenRenderSideEffects) {
                            if (body.contains(forbidden)) {
                                panelViolations.add("$rel invokes side-effect '$forbidden' inside render(...)")
                            }
                        }
                    }
                }
            }
        }

        val allPanelSrc = combinedPanelCode.toString()
        val requiredInfraSymbols = listOf(
            "TrackInterpolator",
            "Surface2DPrimitiveRenderer",
            "ScissorStack",
            "RenderFaultCircuitBreaker",
            "BusOperatingMode",
            "TopologyGraphRenderer",
            "SmoothVectorRenderer",
            "ControlPanelRegistry"
        )
        for (sym in requiredInfraSymbols) {
            if (!allPanelSrc.contains(sym)) {
                panelViolations.add("Surface2D panel package must integrate required GUI host / AA / topology symbol '$sym'")
            }
        }
        // 纯基座职责隔离与零横向耦合审查：GUI 基座不得直接抓取 EOM/Mixin/Core 内部探针或硬耦合同级业务模块
        val forbiddenHostCouplings = listOf(
            "dev.epiphy.fx3d.",
            "dev.epiphy.audio.",
            "dev.epiphy.worldops.",
            "dev.epiphy.bus.",
            "dev.epiphy.objectmodel.",
            "org.spongepowered.asm.mixin.",
            "EpiphyRenderPerfReporter",
            "debugHub",
            "\"mxmod:",
            "\"mxtgt:"
        )
        for (forbiddenSym in forbiddenHostCouplings) {
            if (allPanelSrc.contains(forbiddenSym)) {
                panelViolations.add("Charter §7.1 GUI base-host boundary violation: Surface2D panel package directly couples to '$forbiddenSym' instead of consuming epiphy-api contributors")
            }
        }

        // 宪章 §7.2 单一事实源守卫：功能模块客户端引导必须使用 adaptToLegacySection + createBestConfigScreen，不再双份手写配置贡献者
        val singleSourceBootstraps = listOf(
            "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/client/EpiphyFx3DClientBootstrap.kt",
            "epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/EpiphyAudioClientBootstrap.kt"
        )
        for (rel in singleSourceBootstraps) {
            val f = root.resolve(rel)
            if (Files.isRegularFile(f)) {
                val src = Files.readString(f, StandardCharsets.UTF_8)
                if (!src.contains("EpiphyPanelHostBridge.adaptToLegacySection")) {
                    panelViolations.add("$rel must bridge PanelSectionContributor via EpiphyPanelHostBridge.adaptToLegacySection (Charter §7.2 single source of truth)")
                }
                if (!src.contains("EpiphyPanelHostBridge.createBestConfigScreen")) {
                    panelViolations.add("$rel must register ConfigScreenFactory via EpiphyPanelHostBridge.createBestConfigScreen")
                }
                if (src.contains("EpiphyConfigSectionContributor")) {
                    panelViolations.add("$rel duplicates legacy EpiphyConfigSectionContributor alongside PanelSectionContributor")
                }
            }
        }

        // OpenAL 上下文生命周期守卫：epiphy-audio 必须监听 SoundEngineLoadEvent 防止切输出设备/重载资源后 OpenAL 句柄悬垂
        val audioBoot = root.resolve("epiphy-audio/src/main/kotlin/dev/epiphy/audio/client/EpiphyAudioClientBootstrap.kt")
        if (Files.isRegularFile(audioBoot)) {
            val src = Files.readString(audioBoot, StandardCharsets.UTF_8)
            if (!src.contains("SoundEngineLoadEvent")) {
                panelViolations.add("EpiphyAudioClientBootstrap.kt must listen to SoundEngineLoadEvent to invalidate stale OpenAL handles on context reload")
            }
        }

        assertEquals(
            emptyList<String>(),
            panelViolations,
            "Charter §7 GUI platform guard failed:\n  - " + panelViolations.joinToString("\n  - ")
        )

        // 3. 全 6 模块缺键同步扫查：所有生产源码中出现的 i18n 键均须双向存在
        val globalMissingI18n = ArrayList<String>()
        for (mod in discoverIncludedModules(root).filter { it != "epiphy-bundle" }) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    for ((idx, line) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue
                        for (m in i18nLiteralRegex.findAll(line.substringBefore("//"))) {
                            val key = m.groupValues[1]
                            if (key.endsWith(".") || key.endsWith(".mixins.json") || key in ignoredNonI18nPanelTokens) continue
                            if (!isValidBilingualKey(key)) {
                                globalMissingI18n.add("$rel:${idx + 1} references missing i18n key '$key'")
                            }
                        }
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            globalMissingI18n,
            "Global missing bilingual i18n keys:\n  - " + globalMissingI18n.joinToString("\n  - ")
        )
    }


    @Test
    fun `GUI orthographic safety, domain visibility boundary, anti-stub preview and Studio reachability hold`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()

        // 1. GUI 正交视锥安全守卫：禁止在 2D GUI 面板向 Matrix4f 注入透视分母 m23/m32 导致近/远裁剪面斜切面板
        val panelDirs = listOf(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel"),
            root.resolve("epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel")
        )
        val forbiddenPerspRegex = Regex("""\.(?:m23|m32|setPerspective|perspective)\s*\(""")
        for (dir in panelDirs) {
            if (!Files.isDirectory(dir)) continue
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    for ((idx, line) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                        val code = line.substringBefore("//")
                        if (forbiddenPerspRegex.containsMatchIn(code)) {
                            violations.add("$rel:${idx + 1} mutates perspective w-divisor inside Minecraft orthographic GUI frustum")
                        }
                    }
                }
            }
        }

        // 2. E01 边界：EpiphyStudioScreen 严禁硬编码领域 paramId，须委托 StudioTargetDescriptor.isParamVisible(...)
        val studioScreenSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/EpiphyStudioScreen.kt"),
            StandardCharsets.UTF_8
        )
        if (studioScreenSrc.contains("isParamRelevantForActiveState") ||
            Regex(""""(?:curvePoints|spreadRadius|bindBlock|presetRedirects|arbitrationPriority)"""").containsMatchIn(studioScreenSrc)
        ) {
            violations.add("E01 boundary violation: EpiphyStudioScreen must delegate parameter visibility to StudioTargetDescriptor.isParamVisible(...)")
        }
        if (studioScreenSrc.contains("importFromClipboardText(")) {
            violations.add("EpiphyStudioScreen.kt bypasses pre-apply diff preview by calling viewModel.importFromClipboardText(...) directly")
        }
        if (Regex("""(?:forceOverwrite|allowConfirmedOverwrite)\s*=\s*true""").containsMatchIn(studioScreenSrc)) {
            violations.add("EpiphyStudioScreen.kt contains direct overwrite-confirmation bypass (`forceOverwrite/allowConfirmedOverwrite = true`)")
        }

        // 3. 动态核验 StudioViewModel.ModalState 中声明的所有模态类型在 EpiphyStudioScreen 中均有真实渲染与输入分支
        val studioVmSrc = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioViewModel.kt"),
            StandardCharsets.UTF_8
        )
        val modalBlock = studioVmSrc.substringAfter("sealed class ModalState {", "").substringBefore("\n    }\n")
        val modalNames = Regex("""data\s+(?:class|object)\s+(\w+)""").findAll(modalBlock)
            .map { it.groupValues[1] }
            .filter { it != "None" }
            .toList()
        if (modalNames.isEmpty()) {
            violations.add("Failed to extract StudioViewModel.ModalState subtypes")
        }
        for (modalName in modalNames) {
            val refs = Regex("""ModalState\.${Regex.escape(modalName)}\b""").findAll(studioScreenSrc).count()
            if (refs < 3) {
                violations.add("StudioViewModel.ModalState.$modalName is not fully wired across render/mouse/key handlers in EpiphyStudioScreen.kt (found $refs refs)")
            }
        }

        // 4. 防敷衍试播反馈键守卫
        val previewHeaderRegex = Regex("""override\s+fun\s+triggerPreview\s*\([^)]*\)\s*:\s*PanelActionFeedback\s*\{""")
        val feedbackKeyRegex = Regex("""PanelActionFeedback\s*\([^,]+,\s*"([^"]+)"""")
        val stubFeedbackSuffixes = listOf(".title", ".sub", ".liveBtn", ".auditionBtn")
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".kt")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (hdr in previewHeaderRegex.findAll(text)) {
                        val body = extractBalancedBraces(text, hdr.range.last)
                        for (fb in feedbackKeyRegex.findAll(body)) {
                            val key = fb.groupValues[1]
                            if (stubFeedbackSuffixes.any { key.endsWith(it) }) {
                                violations.add("$rel triggerPreview(...) returns static title/button label '$key' as a stub action toast")
                            }
                        }
                    }
                }
            }
        }

        // 5. E03 / LC04 真实消费者行为校验：直接驱动 ObjectModelStudioTarget 校验 V7 / KubeJS 往返与非法输入拒绝
        val eomReg = dev.epiphy.client.config.ObjectModelStudioTarget.exportAll(
            mapOf(
                "op" to "register",
                "target" to "studio:guard_probe",
                "targetPoint" to "minecraft.level_chunk.set_block_state",
                "scope" to "SCOPED",
                "intrusiveness" to "OBSERVE",
                "arbitrationPriority" to 120.0,
                "presetRedirects" to "surface:a->b"
            )
        )
        val eomBack = dev.epiphy.client.config.ObjectModelStudioTarget.parseImport(eomReg.kubeJsSnippet)
        if (eomBack !is dev.epiphy.api.panel.StudioImportOutcome.Accepted ||
            eomBack.values["target"] != "studio:guard_probe" ||
            eomBack.values["intrusiveness"] != "OBSERVE"
        ) {
            violations.add("ObjectModelStudioTarget failed behavioral KubeJS consumer round-trip check")
        }
        if (dev.epiphy.client.config.ObjectModelStudioTarget.parseImport("""{"on":"object_model","op":"invalid"}""")
            !is dev.epiphy.api.panel.StudioImportOutcome.Rejected
        ) {
            violations.add("ObjectModelStudioTarget must reject unknown object_model operations via StudioImportOutcome.Rejected")
        }

        assertEquals(
            emptyList<String>(),
            violations,
            "GUI platform & Studio reachability guard failed:\n  - " + violations.joinToString("\n  - ")
        )
    }
}