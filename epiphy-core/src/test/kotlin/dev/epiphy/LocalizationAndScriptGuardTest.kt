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
 * 本地化双语对称、零硬编码中文、禁 printf 占位符与 KubeJS 集成边界门禁。
 */
class LocalizationAndScriptGuardTest {

    @Test
    fun `per-component localization bundles stay symmetric, conflict-free on BusTextCatalog, and decoupled from upstream`() {
        val root = locateRepoRoot()
        data class ModuleBundleSpec(
            val moduleDir: String,
            val ownerId: String,
            val namespace: String,
            val requiredKeyPrefix: String
        )

        val specs = listOf(
            ModuleBundleSpec("epiphy-core", "epiphy", "epiphy", "epiphy."),
            ModuleBundleSpec("epiphy-bus", "epiphy_bus", "epiphy_bus", "epiphy_bus."),
            ModuleBundleSpec("epiphy-surface2d", "epiphy_surface2d", "epiphy_surface2d", "epiphy_surface2d."),
            ModuleBundleSpec("epiphy-fx3d", "epiphy_fx3d", "epiphy_fx3d", "epiphy_fx3d."),
            ModuleBundleSpec("epiphy-audio", "epiphy_audio", "epiphy_audio", "epiphy_audio."),
            ModuleBundleSpec("epiphy-worldops", "epiphy_worldops", "epiphy_worldops", "epiphy_worldops.")
        )

        val catalog = BusTextCatalog()
        for (spec in specs) {
            val enPath = root.resolve("${spec.moduleDir}/src/main/resources/assets/${spec.namespace}/lang/en_us.json")
            val zhPath = root.resolve("${spec.moduleDir}/src/main/resources/assets/${spec.namespace}/lang/zh_cn.json")
            assertTrue(Files.isRegularFile(enPath), "Missing en_us.json for ${spec.moduleDir}: $enPath")
            assertTrue(Files.isRegularFile(zhPath), "Missing zh_cn.json for ${spec.moduleDir}: $zhPath")

            val enMap = BusTextCatalog.parseFlatLangJson(Files.readString(enPath, StandardCharsets.UTF_8))
            val zhMap = BusTextCatalog.parseFlatLangJson(Files.readString(zhPath, StandardCharsets.UTF_8))
            assertTrue(enMap.isNotEmpty(), "Empty en_us.json in ${spec.moduleDir}")
            assertTrue(zhMap.isNotEmpty(), "Empty zh_cn.json in ${spec.moduleDir}")

            for ((k, v) in enMap) {
                assertTrue(v.isNotBlank(), "Blank English translation for '$k' in ${spec.moduleDir}")
                assertTrue(
                    k.startsWith(spec.requiredKeyPrefix),
                    "Localization key '$k' in ${spec.moduleDir} violates component ownership boundary (expected prefix '${spec.requiredKeyPrefix}')"
                )
            }
            for ((k, v) in zhMap) {
                assertTrue(v.isNotBlank(), "Blank Chinese translation for '$k' in ${spec.moduleDir}")
                assertTrue(
                    k.startsWith(spec.requiredKeyPrefix),
                    "Localization key '$k' in ${spec.moduleDir} violates component ownership boundary (expected prefix '${spec.requiredKeyPrefix}')"
                )
            }

            catalog.registerDirectEntries(spec.ownerId, "en_us", enMap)
            catalog.registerDirectEntries(spec.ownerId, "zh_cn", zhMap)

            val symmetryDiffs = catalog.auditLocaleSymmetry(spec.ownerId, "zh_cn")
            assertEquals(
                emptyList<String>(),
                symmetryDiffs,
                "en_us.json and zh_cn.json key sets drifted in ${spec.moduleDir}: $symmetryDiffs"
            )
        }

        assertEquals(
            emptyList<String>(),
            catalog.conflictsSnapshot(),
            "Cross-module key collisions detected when merging into BusTextCatalog: ${catalog.conflictsSnapshot()}"
        )
    }

    @Test
    fun `production mod sources contain zero hardcoded CJK string literals`() {
        val root = locateRepoRoot()
        val prodRoots = discoverProdSourceRoots(root)

        val stringLiteralRegex = Regex(""""(?:\\.|[^"\\])*"""")
        val cjkCharRegex = Regex("""[\u4E00-\u9FFF]""")
        val violations = ArrayList<String>()

        for (pRoot in prodRoots) {
            if (!Files.isDirectory(pRoot)) continue
            Files.walk(pRoot).use { stream ->
                for (file in stream) {
                    if (!Files.isRegularFile(file)) continue
                    val fn = file.fileName.toString()
                    if (!fn.endsWith(".kt") && !fn.endsWith(".java")) continue
                    val relPath = root.relativize(file).toString().replace('\\', '/')
                    val lines = Files.readAllLines(file, StandardCharsets.UTF_8)
                    var inBlockComment = false
                    for ((idx, rawLine) in lines.withIndex()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("/*")) inBlockComment = true
                        if (inBlockComment) {
                            if (trimmed.contains("*/")) inBlockComment = false
                            continue
                        }
                        if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue

                        val codePart = rawLine.substringBefore("//")
                        for (m in stringLiteralRegex.findAll(codePart)) {
                            if (cjkCharRegex.containsMatchIn(m.value)) {
                                violations.add("$relPath:${idx + 1} hardcoded CJK literal ${m.value} -> route via BusTextCatalog / lang JSON")
                            }
                        }
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail<Unit>(
                "Hardcoded single-language CJK string literals are forbidden in production Java/Kotlin code! " +
                    "Define keys in the owning component's en_us.json + zh_cn.json and query via BusTextCatalog / BusMessages:\n  - " +
                    violations.take(25).joinToString("\n  - ")
            )
        }
    }


    @Test
    fun `kubejs scripts export only declared symbols and guard direct engine getters behind bus gate`() {
        val root = locateRepoRoot()
        val kubejsDir = root.resolve("kubejs")
        if (!Files.isDirectory(kubejsDir)) return

        val jsBuiltinGlobals = setOf(
            "undefined", "null", "true", "false", "NaN", "Infinity", "arguments", "this",
            "Object", "Array", "String", "Number", "Boolean", "Math", "Date", "JSON", "RegExp", "Error", "Map", "Set",
            "parseInt", "parseFloat", "isNaN", "isFinite",
            "console", "global", "Client", "Utils", "Java", "Platform", "Text", "Item", "Block", "Ingredient",
            "EpiphyNative", "EpiphyMath", "EpiphyControlBus", "EpiphySurface2D", "EpiphyFX3D", "EpiphyAudio", "EpiphyWorldOps",
            "StartupEvents", "ServerEvents", "ClientEvents", "PlayerEvents", "BlockEvents", "ItemEvents",
            "EntityEvents", "LevelEvents", "NetworkEvents", "ForgeEvents", "KubeJSEvents", "RenderJSEvents",
            "Component", "NBT", "JsonIO", "ClientEvents", "KubeJS", "RenderJS", "Vec3d", "AABB", "BlockPos",
            "if", "for", "while", "switch", "catch", "return", "typeof", "new", "throw", "delete", "void", "function", "try", "else"
        )
        val fnDeclRegex = Regex("""\bfunction(?:\s+([A-Za-z_$][A-Za-z0-9_$]*))?\s*\(([^)]*)\)""")
        val arrowParenRegex = Regex("""\(([^()]*)\)\s*=>""")
        val arrowSingleRegex = Regex("""\b([A-Za-z_$][A-Za-z0-9_$]*)\s*=>""")
        val catchRegex = Regex("""\bcatch\s*\(\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\)""")
        val varStmtRegex = Regex("""\b(?:var|let|const)\s+([^;\n]+)""")
        val identStartRegex = Regex("""^([A-Za-z_$][A-Za-z0-9_$]*)""")
        val propRefRegex = Regex("""(?:^|[,{]\s*)(?:['"][^'"]+['"]|[A-Za-z_$][A-Za-z0-9_$]*)\s*:\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*(?=[,}])""", RegexOption.MULTILINE)
        val standaloneCallRegex = Regex("""(?<![.\w$])([A-Za-z_$][A-Za-z0-9_$]*)\s*\(""")

        fun addParamList(rawParams: String, sink: MutableSet<String>) {
            for (part in rawParams.split(',')) {
                val clean = part.substringBefore('=').trim().removePrefix("...")
                val m = identStartRegex.find(clean)
                if (m != null) sink.add(m.groupValues[1])
            }
        }

        fun splitTopLevelCommas(stmt: String): List<String> {
            val res = ArrayList<String>()
            var depth = 0
            var start = 0
            for (i in stmt.indices) {
                when (stmt[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> if (depth > 0) depth--
                    ',' -> if (depth == 0) {
                        res.add(stmt.substring(start, i))
                        start = i + 1
                    }
                }
            }
            res.add(stmt.substring(start))
            return res
        }

        fun stripJsCommentsAndStrings(src: String): String {
            val sb = StringBuilder(src.length)
            var i = 0
            val n = src.length
            while (i < n) {
                val c = src[i]
                if (c == '/' && i + 1 < n && src[i + 1] == '/') {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                } else if (c == '/' && i + 1 < n && src[i + 1] == '*') {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) {
                        if (src[i] == '\n') sb.append('\n')
                        i++
                    }
                    i += 2
                } else if (c == '\'' || c == '"' || c == '`') {
                    val quote = c
                    sb.append("\"\"")
                    i++
                    while (i < n && src[i] != quote) {
                        if (src[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else {
                            if (src[i] == '\n') sb.append('\n')
                            i++
                        }
                    }
                    i++
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        val violations = ArrayList<String>()
        var scannedScripts = 0

        Files.walk(kubejsDir).use { stream ->
            for (file in stream) {
                if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".js")) continue
                scannedScripts++
                val relPath = root.relativize(file).toString().replace('\\', '/')
                val rawSrc = Files.readString(file, StandardCharsets.UTF_8)
                val cleanSrc = stripJsCommentsAndStrings(rawSrc)

                val declared = HashSet<String>(jsBuiltinGlobals)
                for (m in fnDeclRegex.findAll(cleanSrc)) {
                    val fnName = m.groupValues[1]
                    if (fnName.isNotEmpty()) declared.add(fnName)
                    addParamList(m.groupValues[2], declared)
                }
                for (m in arrowParenRegex.findAll(cleanSrc)) {
                    addParamList(m.groupValues[1], declared)
                }
                for (m in arrowSingleRegex.findAll(cleanSrc)) {
                    declared.add(m.groupValues[1])
                }
                for (m in catchRegex.findAll(cleanSrc)) {
                    declared.add(m.groupValues[1])
                }
                for (m in varStmtRegex.findAll(cleanSrc)) {
                    for (clause in splitTopLevelCommas(m.groupValues[1])) {
                        val idMatch = identStartRegex.find(clause.trim())
                        if (idMatch != null) declared.add(idMatch.groupValues[1])
                    }
                }

                for (m in propRefRegex.findAll(cleanSrc)) {
                    val refIdent = m.groupValues[1]
                    if (refIdent !in declared) {
                        violations.add("$relPath references undeclared identifier '$refIdent' in object property -> '${m.value.trim()}'")
                    }
                }
                for (m in standaloneCallRegex.findAll(cleanSrc)) {
                    val fnIdent = m.groupValues[1]
                    if (fnIdent !in declared) {
                        val before = cleanSrc.substring(0, m.range.first).trimEnd()
                        if (!before.endsWith("function") && !before.endsWith(":")) {
                            violations.add("$relPath invokes undeclared standalone function '$fnIdent(...)'")
                        }
                    }
                }

                if (cleanSrc.contains(".getAudioClient(") && !cleanSrc.contains("isDirectEngineAccessAllowed")) {
                    violations.add("$relPath calls direct engine getter .getAudioClient() without checking isDirectEngineAccessAllowed()")
                }
            }
        }

        assertTrue(scannedScripts >= 10, "Expected at least 10 KubeJS scripts scanned, got $scannedScripts")
        if (violations.isNotEmpty()) {
            fail<Unit>(
                "KubeJS script integrity / bus-gate guard failed:\n  - " + violations.joinToString("\n  - ")
            )
        }

        // 退役门禁与职责边界校验：已迁入原生底座的服务端核心脚本不得复活，而基础 bug 修复必须保留在 KubeJS 层
        assertTrue(
            !Files.exists(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-服务端核心.js")),
            "Retired Epiphy的-服务端核心.js must not reappear in kubejs/server_scripts"
        )
        assertTrue(
            Files.isRegularFile(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-基础bug修复.js")),
            "Epiphy的-基础bug修复.js must remain a KubeJS script feature outside the native Mod"
        )

        // Kotlin 纯度门禁：禁止在生产 .kt 源码中直接写 java.lang.Boolean.parseBoolean 等 Java 包装类解析写法
        val javaInKtRegex = Regex("""\bjava\.lang\.(?:Boolean|Integer|Long|Double|Float)\.parse""")
        val ktPurityViolations = ArrayList<String>()
        val modules = discoverIncludedModules(root).filter { it != "epiphy-bundle" }
        for (mod in modules) {
            val srcRoot = root.resolve("$mod/src")
            if (!Files.isDirectory(srcRoot)) continue
            Files.walk(srcRoot).use { s ->
                for (f in s) {
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    if (!Files.isRegularFile(f) || !rel.endsWith(".kt") || "/test/" in rel) continue
                    val txt = Files.readString(f, StandardCharsets.UTF_8)
                    if (javaInKtRegex.containsMatchIn(txt)) {
                        ktPurityViolations.add(rel)
                    }
                }
            }
        }
        assertTrue(
            ktPurityViolations.isEmpty(),
            "Do not write Java-style boxed wrapper parsers inside .kt files: $ktPurityViolations"
        )
    }


    @Test
    fun `minecraft lang bundles forbid printf format specifiers`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()
        val printfFormatRegex = Regex("""%(?:\.\d+[fFeEgG]|[0-9]*d)""")
        val langDirs = listOf(
            "epiphy-core" to "epiphy",
            "epiphy-bus" to "epiphy_bus",
            "epiphy-surface2d" to "epiphy_surface2d",
            "epiphy-fx3d" to "epiphy_fx3d",
            "epiphy-audio" to "epiphy_audio",
            "epiphy-worldops" to "epiphy_worldops"
        )
        for ((modDir, modNs) in langDirs) {
            for (langName in listOf("en_us.json", "zh_cn.json")) {
                val p = root.resolve("$modDir/src/main/resources/assets/$modNs/lang/$langName")
                if (!Files.exists(p)) continue
                val map = BusTextCatalog.parseFlatLangJson(Files.readString(p, StandardCharsets.UTF_8))
                for ((k, v) in map) {
                    if (printfFormatRegex.containsMatchIn(v)) {
                        violations.add("$modDir/$langName key '$k' uses printf formatter forbidden in Minecraft lang strings: '$v'")
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), violations, "Forbidden printf formatters in lang files:\n  - " + violations.joinToString("\n  - "))
    }
}