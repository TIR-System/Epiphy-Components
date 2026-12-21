// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import dev.epiphy.GuardTestSupport.discoverFeatureModules
import dev.epiphy.GuardTestSupport.discoverIncludedModules
import dev.epiphy.GuardTestSupport.discoverProdSourceRoots
import dev.epiphy.GuardTestSupport.extractBalancedBraces
import dev.epiphy.GuardTestSupport.locateRepoRoot
import dev.epiphy.api.i18n.BusTextCatalog
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.api.v7.V7CapabilityCatalog
import dev.epiphy.api.v7.V7CapabilityExecutor
import dev.epiphy.api.v7.V7Program
import dev.epiphy.api.v7.V7ProgramRuntime
import dev.epiphy.api.v7.V7ResolvedStep
import dev.epiphy.objectmodel.EomPlanCompiler
import dev.epiphy.objectmodel.api.EomUnitSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * 模块单职责归属、Mixin 生态与纯 Java 17 规范、Bus 仲裁边界及组件自洽/联动门禁。
 */
class ModuleOwnershipAndBusGuardTest {

    @Test
    fun `mixin compatibility guard requires explicit justification for high-risk exclusive annotations`() {
        val root = locateRepoRoot()
        val mixinDirs = discoverIncludedModules(root)
            .filter { it != "epiphy-bundle" }
            .map { root.resolve("$it/src/main/java") }
            .filter { Files.isDirectory(it) }

        val destructiveAnnotRegex = Regex("""@(?:org\.spongepowered\.asm\.mixin\.(?:injection\.)?)?(Overwrite|Redirect)\b""")
        val violations = ArrayList<String>()

        for (mixinDir in mixinDirs) {
            assertTrue(Files.isDirectory(mixinDir), "Mixin source directory must exist: $mixinDir")
            Files.walk(mixinDir).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val content = Files.readString(file, StandardCharsets.UTF_8)
                    if (!Regex("""@Mixin\s*\(""").containsMatchIn(content)) continue
                    val hasExplicitJustification = content.contains("charter-approved-exclusive-mixin:")
                    val lines = content.lines()
                    for ((idx, rawLine) in lines.withIndex()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
                        val m = destructiveAnnotRegex.find(trimmed)
                        if (m != null && !hasExplicitJustification) {
                            violations.add(
                                "$relPath:${idx + 1} uses exclusive '@${m.groupValues[1]}' without 'charter-approved-exclusive-mixin:' justification. " +
                                    "Prefer Forge hooks or MixinExtras (@WrapOperation / @WrapWithCondition / @ModifyExpressionValue)."
                            )
                        }
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Violation of Mixin Compatibility Charter (.agent/rules/epiphy-engineering-charter.md §5)!\n  - " +
                    violations.joinToString("\n  - ")
            )
        }

        // 动态发现 settings.gradle.kts 中所有功能模块，强制全量接入 EOM（EomMixinPluginBase + annotationProcessor + 行为注入 @V7Envelope/@EomNode）
        val featureModules = discoverFeatureModules(root)
        assertTrue(featureModules.size >= 3, "Expected >= 3 dynamically discovered feature modules, got $featureModules")
        val behaviorInjectorRegex = Regex(
            """@(?:Inject|WrapOperation|WrapWithCondition|WrapMethod|ModifyVariable|ModifyArg|ModifyArgs|ModifyConstant|ModifyReturnValue|ModifyExpressionValue|ModifyReceiver|Redirect|Overwrite)\b"""
        )
        var verifiedEomEnvelopes = 0
        var verifiedEomPlugins = 0
        for (modDirName in featureModules) {
            val modRoot = root.resolve(modDirName)
            val resDir = modRoot.resolve("src/main/resources")
            val mixinConfigs = if (Files.isDirectory(resDir)) {
                Files.list(resDir).use { s -> s.filter { it.fileName.toString().endsWith(".mixins.json") }.toList() }
            } else emptyList()
            if (mixinConfigs.isEmpty()) continue

            // 1. 凡携带 Mixin 的功能模块，其 build.gradle.kts 必须挂接 EOM 编译期注解处理器
            val gradleText = Files.readString(modRoot.resolve("build.gradle.kts"), StandardCharsets.UTF_8)
            assertTrue(
                gradleText.contains("annotationProcessor(objectModelProject)"),
                "Feature module '$modDirName' declares mixins and must wire annotationProcessor(objectModelProject) (Charter §5.2)"
            )

            // 2. Mixin 插件必须继承 EomMixinPluginBase
            for (cfg in mixinConfigs) {
                val cfgText = Files.readString(cfg, StandardCharsets.UTF_8)
                val pluginFqn = Regex(""""plugin"\s*:\s*"([^"]+)"""").find(cfgText)?.groupValues?.get(1)
                assertTrue(!pluginFqn.isNullOrBlank(), "Mixin config '${cfg.fileName}' in '$modDirName' must declare an EOM plugin")
                val pluginSrc = modRoot.resolve("src/main/java/${pluginFqn!!.replace('.', '/')}.java")
                assertTrue(Files.isRegularFile(pluginSrc), "Mixin plugin source missing: $pluginSrc")
                val pluginText = Files.readString(pluginSrc, StandardCharsets.UTF_8)
                assertTrue(
                    pluginText.contains("extends EomMixinPluginBase"),
                    "Feature module Mixin plugin '$pluginFqn' in '$modDirName' must extend EomMixinPluginBase (Charter §5.2)"
                )
                verifiedEomPlugins++
            }

            // 3. 扫描该模块全部 @Mixin 文件：行为注入类必须使用 @V7Envelope + @EomNode（纯 @Accessor/@Invoker 接口放行）
            val javaMain = modRoot.resolve("src/main/java")
            if (!Files.isDirectory(javaMain)) continue
            Files.walk(javaMain).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".java")) continue
                    val src = Files.readString(file, StandardCharsets.UTF_8)
                    val codeLines = src.lines().filter {
                        val t = it.trim()
                        !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
                    }.joinToString("\n")
                    if (Regex("""@Mixin\s*\(""").containsMatchIn(codeLines)) {
                        val relPath = root.relativize(file).toString().replace('\\', '/')
                        val isPureAccessorInterface = Regex("""\binterface\b""").containsMatchIn(codeLines) &&
                            !behaviorInjectorRegex.containsMatchIn(codeLines)
                        if (!isPureAccessorInterface) {
                            assertTrue(
                                Regex("""@V7Envelope\s*\(""").containsMatchIn(codeLines) &&
                                    Regex("""@EomNode\s*\(""").containsMatchIn(codeLines),
                                "Feature module Mixin file '$relPath' with behavioral injection must wrap static @Mixin classes inside @V7Envelope + @EomNode (Charter §5.2)"
                            )
                            verifiedEomEnvelopes++
                        }
                    }
                }
            }
        }
        assertTrue(verifiedEomPlugins >= 3, "Expected at least 3 feature EomMixinPluginBase plugins, got $verifiedEomPlugins")
        assertTrue(verifiedEomEnvelopes >= 2, "Expected at least 2 @V7Envelope Mixin files across feature modules, got $verifiedEomEnvelopes")
    }


    @Test
    fun `anti-fragmentation and single-responsibility module ownership guard`() {
        val root = locateRepoRoot()
        val kubejsDir = root.resolve("kubejs")

        // 1. 已退役的音频 JS 脚本不得回流
        assertFalse(
            Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-音频组件.js")),
            "Retired Epiphy的-音频组件.js must stay deleted (migrated to :epiphy-audio)"
        )
        assertFalse(
            Files.exists(kubejsDir.resolve("client_scripts/通用组件/Epiphy的-音频播放器.js")),
            "Retired Epiphy的-音频播放器.js must stay deleted (migrated to :epiphy-audio)"
        )
        assertFalse(
            Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-方块与区块组件.js")),
            "Retired Epiphy的-方块与区块组件.js must stay deleted (migrated to :epiphy-worldops)"
        )

        // 2. epiphy-core 严禁混入音频域源码或 WorldOps 地形批处理源码
        val coreMain = root.resolve("epiphy-core/src/main")
        val foreignCoreFiles = ArrayList<String>()
        Files.walk(coreMain).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f)) continue
                val fn = f.fileName.toString()
                if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                if (fn.contains("Audio", ignoreCase = true) ||
                    fn.contains("SoundEngine") ||
                    fn.contains("SoundManager") ||
                    fn.contains("WorldOps", ignoreCase = true)
                ) {
                    foreignCoreFiles.add(root.relativize(f).toString().replace('\\', '/'))
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            foreignCoreFiles,
            "Anti-fragmentation violation: epiphy-core must not own audio or WorldOps classes: $foreignCoreFiles"
        )

        // 3. 功能模块严禁各自私建重复的区块段扫描循环（必须统一订阅 epiphy-core 的 NativeBlockTrackerService）
        val featureMainDirs = discoverFeatureModules(root).map { root.resolve("$it/src/main") }
        val duplicatedScannerViolations = ArrayList<String>()
        for (dir in featureMainDirs) {
            if (!Files.isDirectory(dir)) continue
            Files.walk(dir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains("NativeSectionScanner")) {
                        duplicatedScannerViolations.add(root.relativize(f).toString().replace('\\', '/'))
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            duplicatedScannerViolations,
            "Anti-fragmentation violation: feature modules must subscribe to NativeBlockTrackerService instead of calling NativeSectionScanner directly: $duplicatedScannerViolations"
        )

        // 4. 防止 Java-in-Kotlin 静态工具类回潮：单个生产 .kt 文件内 @JvmStatic 数量不得超过 6 个（超出应改写为纯 Java 17 静态类）
        val jvmStaticBloat = ArrayList<String>()
        val prodModules = discoverIncludedModules(root).filter { it != "epiphy-bundle" && it != "epiphy-object-model" }
        val jvmStaticRegex = Regex("""@JvmStatic\b""")
        for (mod in prodModules) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f) || !f.fileName.toString().endsWith(".kt")) continue
                    val count = jvmStaticRegex.findAll(Files.readString(f, StandardCharsets.UTF_8)).count()
                    if (count > 6) {
                        jvmStaticBloat.add("${root.relativize(f).toString().replace('\\', '/')} ($count @JvmStatic annotations)")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            jvmStaticBloat,
            "Language-convergence violation: Kotlin files with >6 @JvmStatic methods should be pure Java 17 static utilities: $jvmStaticBloat"
        )

        // 5. 禁止功能模块核心调度器 (*Scheduler.kt) 接收弱类型 Map 作为业务入参（须由独立 *Parser 在入口单点转强类型）
        val dictHandoffViolations = ArrayList<String>()
        val schedulerMapParamRegex = Regex("""fun\s+[a-zA-Z0-9_]+\s*\([^)]*:\s*Map<""")
        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || !fn.endsWith("Scheduler.kt")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (m in schedulerMapParamRegex.findAll(text)) {
                        dictHandoffViolations.add("${root.relativize(f).toString().replace('\\', '/')}: ${m.value.trim()}")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            dictHandoffViolations,
            "Charter §6.3 violation: core *Scheduler classes must not accept weakly-typed Map<...> business parameters (parse at boundary first): $dictHandoffViolations"
        )

        // 6. epiphy-core 配置类严禁残留音频等下游功能模块专属字段
        val coreConfigText = Files.readString(
            root.resolve("epiphy-core/src/main/kotlin/dev/epiphy/core/config/EpiphyConfig.kt"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            coreConfigText.contains("spatialAudio", ignoreCase = true) ||
                coreConfigText.contains("vanillaMusicDucking", ignoreCase = true),
            "Module ownership violation: EpiphyConfig in epiphy-core must not retain audio-specific config fields (owned by EpiphyAudioConfig)"
        )

        // 7. 校验全 6 个带语言包模块的双语语言包无悬空死键（每个非白名单键与 .tooltip 均须有对应代码引用）
        val langBundleSpecs = listOf(
            "epiphy-core" to "epiphy",
            "epiphy-bus" to "epiphy_bus",
            "epiphy-surface2d" to "epiphy_surface2d",
            "epiphy-fx3d" to "epiphy_fx3d",
            "epiphy-audio" to "epiphy_audio",
            "epiphy-worldops" to "epiphy_worldops"
        )
        val allowedDynamicLangKeyPrefixes = listOf(
            "epiphy.panel.guide.step",
            "epiphy.panel.health.label.",
            "epiphy.config.button."
        )
        val sharedApiSources = StringBuilder()
        val sharedApiMainDir = root.resolve("epiphy-api/src/main")
        if (Files.isDirectory(sharedApiMainDir)) {
            Files.walk(sharedApiMainDir).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (Files.isRegularFile(f) && (fn.endsWith(".kt") || fn.endsWith(".java"))) {
                        sharedApiSources.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n')
                    }
                }
            }
        }
        val deadKeysAll = ArrayList<String>()
        for ((modDir, modNamespace) in langBundleSpecs) {
            val enPath = root.resolve("$modDir/src/main/resources/assets/$modNamespace/lang/en_us.json")
            val enMap = BusTextCatalog.parseFlatLangJson(Files.readString(enPath, StandardCharsets.UTF_8))
            val mainSources = StringBuilder(sharedApiSources)
            Files.walk(root.resolve("$modDir/src/main")).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (Files.isRegularFile(f) && (fn.endsWith(".kt") || fn.endsWith(".java"))) {
                        mainSources.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n')
                    }
                }
            }
            val srcAll = mainSources.toString()
            for (k in enMap.keys) {
                if (allowedDynamicLangKeyPrefixes.any { k.startsWith(it) }) continue
                val used = if (k.endsWith(".tooltip")) {
                    val base = k.removeSuffix(".tooltip")
                    srcAll.contains("\"$k\"") || srcAll.contains("\"$base\"")
                } else {
                    srcAll.contains("\"$k\"")
                }
                if (!used) {
                    deadKeysAll.add("$modDir:$k")
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            deadKeysAll,
            "Dead localization keys found (declared in en_us.json without production code reference): $deadKeysAll"
        )

        // 8. 全仓 *.mixins.json 必须登记在 ForeignMixinAuditor.OWN_MIXIN_CONFIGS 中，防新增模块被反向审计误报
        val auditorSrc = Files.readString(
            root.resolve("epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/ForeignMixinAuditor.kt"),
            StandardCharsets.UTF_8
        )
        val missingOwnMixinConfigs = ArrayList<String>()
        for (mod in discoverIncludedModules(root)) {
            val resDir = root.resolve("$mod/src/main/resources")
            if (!Files.isDirectory(resDir)) continue
            Files.list(resDir).use { s ->
                s.filter { it.fileName.toString().endsWith(".mixins.json") }.forEach { cfg ->
                    val name = cfg.fileName.toString()
                    if (!auditorSrc.contains("\"$name\"")) {
                        missingOwnMixinConfigs.add("$mod/$name")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            missingOwnMixinConfigs,
            "Every module .mixins.json must be registered in ForeignMixinAuditor.OWN_MIXIN_CONFIGS: $missingOwnMixinConfigs"
        )

        // 9. 功能模块严禁在 /epiphy 子指令中绕过权限阀直接使用 CommandSourceStack.hasPermission(...)
        val rawPermCmdViolations = ArrayList<String>()
        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains(".hasPermission(")) {
                        rawPermCmdViolations.add(root.relativize(f).toString().replace('\\', '/'))
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            rawPermCmdViolations,
            "Governance violation: feature modules must route /epiphy subcommands through ControlBusSpi / NativePermissionValve instead of raw CommandSourceStack.hasPermission(...): $rawPermCmdViolations"
        )

        // 10. 凡携带 META-INF/mods.toml 的 Forge 模组子工程均须提供有效 pack.mcmeta，防止原版资源包管理器跳过模组资源与语言包
        val missingPackMcmeta = ArrayList<String>()
        for (mod in discoverIncludedModules(root)) {
            val resDir = root.resolve("$mod/src/main/resources")
            if (Files.isRegularFile(resDir.resolve("META-INF/mods.toml"))) {
                val packMeta = resDir.resolve("pack.mcmeta")
                if (!Files.isRegularFile(packMeta) || Files.size(packMeta) < 10L) {
                    missingPackMcmeta.add("$mod/src/main/resources/pack.mcmeta")
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            missingPackMcmeta,
            "Every Forge mod subproject with META-INF/mods.toml must include pack.mcmeta: $missingPackMcmeta"
        )

        // 11. 移植与重构变更留档台账强制审查（docs/migration-ledger.md 必须存在、结构完整、无空字段）
        val ledgerPath = root.resolve("docs/migration-ledger.md")
        assertTrue(
            Files.isRegularFile(ledgerPath),
            "Charter §6.4 violation: missing mandatory migration ledger at docs/migration-ledger.md"
        )
        val ledgerLines = Files.readAllLines(ledgerPath, StandardCharsets.UTF_8)
        val validLedgerStatuses = setOf("VERIFIED", "APPROVED_REMOVED", "IN_PROGRESS")
        val ledgerViolations = ArrayList<String>()
        var ledgerEntryCount = 0
        for ((idx, rawLine) in ledgerLines.withIndex()) {
            val line = rawLine.trim()
            if (!line.startsWith("|")) continue
            if (line.startsWith("| ID ") || line.startsWith("| :---")) continue
            val cols = line.trim('|').split('|').map { it.trim() }
            if (cols.size != 7) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} expected 7 columns, found ${cols.size}")
                continue
            }
            ledgerEntryCount++
            if (cols.any { it.isEmpty() }) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} contains empty column(s)")
            }
            if (cols[2] !in setOf("REMOVED", "CHANGED", "REPLACED")) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} invalid change type '${cols[2]}'")
            }
            if (cols[6] !in validLedgerStatuses) {
                ledgerViolations.add("docs/migration-ledger.md:${idx + 1} invalid status '${cols[6]}' (expected one of $validLedgerStatuses)")
            }
        }
        assertTrue(ledgerEntryCount >= 1, "docs/migration-ledger.md must record at least one tracked entry")
        assertEquals(
            emptyList<String>(),
            ledgerViolations,
            "Charter §6.4 migration ledger format guard failed:\n  - " + ledgerViolations.joinToString("\n  - ")
        )

        // 12. 基座专属能力防碎片化强制审查：功能模块严禁私建 SimpleChannel、绕过 EpiphySubcommandRegistry 建根指令、或省略交互帮助元数据
        val wheelReinventionViolations = ArrayList<String>()
        val subcmdMetaViolations = ArrayList<String>()
        val saveDirLeakViolations = ArrayList<String>()
        val versionLiteralViolations = ArrayList<String>()
        val gradleProps = Files.readString(root.resolve("gradle.properties"), StandardCharsets.UTF_8)
        val ssotVersion = Regex("""(?m)^\s*mod_version\s*=\s*(\S+)""").find(gradleProps)?.groupValues?.get(1).orEmpty()

        for (mod in discoverFeatureModules(root)) {
            val mainDir = root.resolve("$mod/src/main")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)

                    if (text.contains("NetworkRegistry.newSimpleChannel") || text.contains("SimpleChannel")) {
                        wheelReinventionViolations.add("$rel creates/references private SimpleChannel instead of reusing EpiphyNetwork")
                    }
                    if (text.contains("Commands.literal(\"epiphy\")")) {
                        wheelReinventionViolations.add("$rel builds private /epiphy root instead of registering via EpiphySubcommandRegistry")
                    }
                    if (text.contains("EpiphySubcommandRegistry.register(")) {
                        if (!text.contains("summary =") || !text.contains("scopes =") || !text.contains("helpItems =")) {
                            subcmdMetaViolations.add("$rel registers subcommand without complete summary/scopes/helpItems metadata")
                        }
                    }
                    if (ssotVersion.isNotEmpty() && !fn.endsWith("BuildConstants.kt") && text.contains("\"$ssotVersion\"")) {
                        versionLiteralViolations.add("$rel hardcodes mod_version '$ssotVersion' instead of referencing *BuildConstants.MOD_VERSION")
                    }
                }
            }
        }
        // 全仓生产代码（除注释外）严禁将权限或全局配置落盘到 saves/<world>/ 目录
        val savesWriteRegex = Regex("""resolve\(\s*"saves"\s*\)""")
        for (pRoot in discoverProdSourceRoots(root)) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (f in stream) {
                    if (!Files.isRegularFile(f)) continue
                    val fn = f.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    if (rel.endsWith("/EpiphyDataManager.kt")) continue
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (savesWriteRegex.containsMatchIn(text)) {
                        saveDirLeakViolations.add("$rel resolves 'saves' directory directly (charter §4.2 storage isolation red line)")
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            wheelReinventionViolations,
            "Charter §1.2 anti-fragmentation guard failed (feature modules must reuse core infrastructure):\n  - " +
                wheelReinventionViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            subcmdMetaViolations,
            "Subcommand metadata guard failed (every registered subcommand must provide summary, scopes, and helpItems):\n  - " +
                subcmdMetaViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            saveDirLeakViolations,
            "Charter §4.2 storage isolation guard failed:\n  - " + saveDirLeakViolations.joinToString("\n  - ")
        )
        assertEquals(
            emptyList<String>(),
            versionLiteralViolations,
            "Charter §4.1 version SSOT guard failed:\n  - " + versionLiteralViolations.joinToString("\n  - ")
        )

        // 13. 上游强类型契约保护门禁：禁止为了迎合下游错误调用而将上游核心查询签名退化为弱类型 Object
        val serverQueriesSrc = Files.readString(
            root.resolve("epiphy-core/src/main/java/dev/epiphy/core/world/ServerWorldQueries.java"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            Regex("""sendParticlesSafe\s*\([^)]*\bObject\b""").containsMatchIn(serverQueriesSrc),
            "Charter §6.1 upstream purity violation: ServerWorldQueries.sendParticlesSafe must keep strongly-typed String particleId (fix downstream callers instead of relaxing upstream)"
        )

        // 14. epiphy-api 纯契约层严禁渗透 Minecraft / Mojang / Rhino / KubeJS / GUI / GL 宿主或渲染符号
        val apiMainDir = root.resolve("epiphy-api/src/main")
        val apiLeakViolations = ArrayList<String>()
        val forbiddenApiTokens = listOf(
            "net.minecraft.",
            "com.mojang.",
            "ConsString",
            "latvian.mods.rhino",
            "GuiGraphics",
            "AbstractWidget",
            "RenderSystem",
            "GL11",
            "GLFW"
        )
        Files.walk(apiMainDir).use { stream ->
            for (f in stream) {
                if (!Files.isRegularFile(f)) continue
                val fn = f.fileName.toString()
                if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                val rel = root.relativize(f).toString().replace('\\', '/')
                var inComment = false
                for ((idx, rawLine) in Files.readAllLines(f, StandardCharsets.UTF_8).withIndex()) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("/*")) inComment = true
                    val codePart = if (inComment || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                        ""
                    } else {
                        rawLine.substringBefore("//")
                    }
                    if (inComment && trimmed.contains("*/")) inComment = false
                    for (tok in forbiddenApiTokens) {
                        if (codePart.contains(tok)) {
                            apiLeakViolations.add("$rel:${idx + 1} leaks host/render/script-engine token '$tok'")
                        }
                    }
                }
            }
        }
        assertEquals(
            emptyList<String>(),
            apiLeakViolations,
            "Charter §6.1 / §7.1 upstream purity violation: epiphy-api must remain strictly host, renderer, and script-engine agnostic:\n  - " +
                apiLeakViolations.joinToString("\n  - ")
        )

        // 15. 安全红线门禁：严禁在 EpiphyBusBootstrap 将裸 GovernedControlBus 实例直接注入全局脚本桥接表
        val busBootstrapSrc = Files.readString(
            root.resolve("epiphy-bus/src/main/kotlin/dev/epiphy/bus/EpiphyBusBootstrap.kt"),
            StandardCharsets.UTF_8
        )
        assertFalse(
            Regex("""registerGlobalComponent\s*\(\s*"EpiphyControlBus"""").containsMatchIn(busBootstrapSrc),
            "Security violation: EpiphyBusBootstrap must not expose raw GovernedControlBus via registerGlobalComponent (bind KubeJsControlBusGateway in EpiphyBusKubeJSPlugin only)"
        )
    }


    @Test
    fun `Java 17 Mixin ecosystem, pure-Java EOM module, and hot-path boxing guards hold`() {
        val root = locateRepoRoot()

        // 1. Mixin 插件底座与紧耦合分发钩子必须统一为纯 Java 17（无同名 .kt）
        val requiredJavaMixinCompanions = listOf(
            "epiphy-object-model/src/main/java/dev/epiphy/objectmodel/weave/EomMixinPluginBase.java" to
                "epiphy-object-model/src/main/kotlin/dev/epiphy/objectmodel/weave/EomMixinPluginBase.kt",
            "epiphy-fx3d/src/main/java/dev/epiphy/fx3d/item/Item3DRenderHooks.java" to
                "epiphy-fx3d/src/main/kotlin/dev/epiphy/fx3d/item/Item3DRenderHooks.kt",
            "epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.java" to
                "epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.kt"
        )
        for ((javaRel, ktRel) in requiredJavaMixinCompanions) {
            assertTrue(Files.isRegularFile(root.resolve(javaRel)), "Expected Java 17 Mixin ecosystem class missing: $javaRel")
            assertFalse(Files.exists(root.resolve(ktRel)), "Legacy Kotlin Mixin companion must be removed: $ktRel")
        }

        // 2. epiphy-object-model 全模块（含测试）必须保持纯 Java 17，严禁混入任何 .kt 文件
        val eomSrcRoot = root.resolve("epiphy-object-model/src")
        assertTrue(Files.isDirectory(eomSrcRoot), "Missing epiphy-object-model/src directory")
        Files.walk(eomSrcRoot).use { stream ->
            val leakedKt = stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                .map { root.relativize(it).toString().replace('\\', '/') }
                .toList()
            assertEquals(
                emptyList<String>(),
                leakedKt,
                "epiphy-object-model is a standalone pure-Java prerequisite library and must not contain Kotlin files: $leakedKt"
            )
        }

        // 3. 拦截热路径 runCatching { withDirectCore } 造成的 Result 装箱
        val boxedDirectCoreRegex = Regex("""runCatching\s*\{[^}]*withDirectCore""")
        val violations = ArrayList<String>()
        for (pRoot in discoverProdSourceRoots(root)) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val content = Files.readString(file, StandardCharsets.UTF_8)
                    if (boxedDirectCoreRegex.containsMatchIn(content)) {
                        violations.add("$relPath wraps withDirectCore inside runCatching{} (boxes Result<T> on hot path; use try/catch)")
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), violations, "Hot-path boxing guard failed:\n  - " + violations.joinToString("\n  - "))
    }

    @Test
    fun `bus arbitration boundary forbids domain workflow orchestration inside epiphy-bus`() {
        val root = locateRepoRoot()
        val busMain = root.resolve("epiphy-bus/src/main")
        assertTrue(Files.isDirectory(busMain), "Missing epiphy-bus/src/main")

        // Package ownership is independent of runtime forwarding, checked in BusDispatchContractTest.
        val domains = discoverFeatureModules(root).map { it.removePrefix("epiphy-").replace("-", "") }
        assertTrue(domains.isNotEmpty())
        val featureImport = Regex("""(?m)^\s*import\s+dev\.epiphy\.(?:${domains.joinToString("|")})\b""")
        for (domain in domains) assertTrue(featureImport.containsMatchIn("import dev.epiphy.${domain}.Example"))
        assertFalse(featureImport.containsMatchIn("import dev.epiphy.api.bus.ControlBusSpi"))

        val violations = ArrayList<String>()
        Files.walk(busMain).use { stream ->
            for (f in stream) {
                val fn = f.fileName.toString()
                if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                val rel = root.relativize(f).toString().replace('\\', '/')
                if (featureImport.containsMatchIn(Files.readString(f))) violations.add(rel)
            }
        }
        assertEquals(
            emptyList<String>(),
            violations,
            "Bus arbitration boundary guard failed (Bus arbitrates only; domain workflow belongs to callers/presets):\n  - " +
                violations.joinToString("\n  - ")
        )
    }

    @Test
    fun `V7 selection executes independent EOM and HUD work and survives withdrawal`() {
        val model = "object_model"
        val hud = "surface2d.hud"
        val installed = mutableSetOf<String>()
        val runtime = V7ProgramRuntime(object : V7CapabilityCatalog {
            override fun supportedMajors(capabilityId: String) = if (capabilityId in installed) setOf(1) else emptySet()
            override fun providerModuleId(capabilityId: String) = when (capabilityId) {
                in installed -> if (capabilityId == model) "epiphy" else "epiphy_surface2d"
                else -> null
            }
        })
        val effects = mutableListOf<String>()
        val point = "minecraft.audit.self_contained"
        val executor = object : V7CapabilityExecutor {
            override fun applyStatic(step: V7ResolvedStep) {
                assertEquals(model, step.on.capabilityId)
                val unit = EomUnitSpec.builder(requireNotNull(step.target), step.owner, point)
                    .handler { _, proceed ->
                        effects.add(step.op)
                        proceed.get()
                    }.build()
                val plan = EomPlanCompiler.compile(point, listOf(unit))
                plan.execute(arrayOfNulls<Any>(plan.stateLayout().slotCount())) { effects.add("baseline") }
            }
            override fun triggerRuntime(step: V7ResolvedStep, runtimeContext: Map<String, Any?>) {
                assertEquals(hud, step.on.capabilityId)
                effects.add("${step.op}:${step.target}")
            }
        }
        fun exercise(selected: Set<String>) {
            effects.clear()
            val program = V7Program.create(owner = "probe", programId = "matrix") {
                if (model in selected) step(on = model, op = "register", target = "probe:unit")
                if (hud in selected) step(on = hud, op = "open", target = "hud")
            }
            val result = runtime.loadBatch(listOf(program))
            if (!installed.containsAll(selected)) {
                assertFalse(result.valid)
                assertTrue(effects.isEmpty())
                assertEquals(0, runtime.triggerRuntimeSteps("matrix"))
                return
            }
            assertTrue(result.valid, result.errors.toString())
            val expected = if (model in selected) mutableListOf("register", "baseline") else mutableListOf()
            assertEquals(expected, effects)
            assertEquals(if (hud in selected) 1 else 0, runtime.triggerRuntimeSteps("matrix"))
            if (hud in selected) expected.add("open:hud")
            assertEquals(expected, effects)
            assertTrue(runtime.revokeProgram("matrix"))
            assertEquals(0, runtime.triggerRuntimeSteps("matrix"))
        }
        val both = setOf(model, hud)
        for (present in listOf(setOf(model), both, setOf(hud), both, setOf(model))) {
            for (id in installed - present) assertTrue(runtime.unregisterExecutor(id))
            for (id in present - installed) runtime.registerExecutor(id, executor)
            installed.clear()
            installed.addAll(present)
            exercise(setOf(model))
            exercise(setOf(hud))
            exercise(both)
        }
    }

    @Test
    fun `core capabilities stay self-contained when optional GUI linkage host is absent`() {
        // 对照 docs/verification-first.md#组件组合验收：无 Surface2D GUI 宿主时，核心 V7 解析、EOM 规划与注册表消费仍独立完成本职任务
        val parsed = dev.epiphy.api.v7.V7ProgramParser.parseUntrusted(
            mapOf(
                "version" to 7,
                "programId" to "self_contained_probe",
                "owner" to "test_owner",
                "use" to listOf("object_model@1"),
                "run" to listOf(mapOf("on" to "object_model", "op" to "register", "target" to "probe:unit"))
            )
        )
        assertEquals("self_contained_probe", parsed.programId)
        assertEquals(1, parsed.run.size)

        val eomExport = dev.epiphy.client.config.ObjectModelStudioTarget.exportAll(
            mapOf(
                "op" to "register",
                "target" to "probe:self_contained",
                "targetPoint" to "minecraft.level_chunk.set_block_state",
                "scope" to "COMPOSABLE",
                "intrusiveness" to "OBSERVE"
            )
        )
        assertTrue(eomExport.v7StepJson.contains("probe:self_contained"), "Core StudioTargetDescriptor must export valid V7 without GUI host")
        val imported = dev.epiphy.client.config.ObjectModelStudioTarget.parseImport(eomExport.v7StepJson)
        assertTrue(imported is dev.epiphy.api.panel.StudioImportOutcome.Accepted, "Core StudioTargetDescriptor must round-trip without GUI host")
    }
}