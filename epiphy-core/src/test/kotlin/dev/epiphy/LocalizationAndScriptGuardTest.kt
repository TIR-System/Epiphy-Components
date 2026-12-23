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

        // 职责边界校验：基础 bug 修复保留在 KubeJS 层（已退役的旧服务端核心脚本检查已归档退役）
        assertTrue(
            Files.isRegularFile(kubejsDir.resolve("server_scripts/通用组件/Epiphy的-基础bug修复.js")),
            "Epiphy的-基础bug修复.js must remain a KubeJS script feature outside the native Mod"
        )
    }


    @Test
    fun `minecraft lang bundles forbid printf format specifiers`() {
        val root = locateRepoRoot()
        val gateSource = root.resolve("tools/EpiphyCommitGate.java").toAbsolutePath()
        val compiledDir = Files.createTempDirectory("epiphy-lang-gate-")
        try {
            val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
                ?: error("JDK ToolProvider JavaCompiler is required to compile EpiphyCommitGate")
            val compileExit = compiler.run(
                null, null, null,
                "-encoding", "UTF-8",
                "-d", compiledDir.toString(),
                gateSource.toString()
            )
            assertEquals(0, compileExit, "Failed to compile tools/EpiphyCommitGate.java")

            java.net.URLClassLoader(arrayOf(compiledDir.toUri().toURL()), this::class.java.classLoader).use { cl ->
                val gateClass = cl.loadClass("EpiphyCommitGate")
                val executeCli = gateClass.getMethod("executeCli", Array<String>::class.java)

                fun runGate(vararg extraArgs: String): Pair<Int, String> {
                    val outBuf = java.io.ByteArrayOutputStream()
                    val ps = java.io.PrintStream(outBuf, true, StandardCharsets.UTF_8)
                    val prevOut = System.out
                    val prevErr = System.err
                    val code = try {
                        System.setOut(ps)
                        System.setErr(ps)
                        executeCli.invoke(null, extraArgs as Any) as Int
                    } finally {
                        System.setOut(prevOut)
                        System.setErr(prevErr)
                        ps.flush()
                    }
                    return code to outBuf.toString(StandardCharsets.UTF_8).trim()
                }

                // 1. 直接复用 EpiphyCommitGate 单一真值解析器校验全仓语言包（预编译一次复用字节码，不再重复冷启动）
                val (repoCode, repoOut) = runGate("check-lang", "--repo", root.toAbsolutePath().toString())
                assertEquals(0, repoCode, "Shared EpiphyCommitGate check-lang failed:\n$repoOut")

                // 2. 独立正反例探针，确保共享解析器对 Minecraft 合法与非法占位符具有持续判别力（含 32 位索引边界）
                for (valid in listOf("%s", "%1\$s", "%%", "50%% %2\$s %1\$s", "%2147483647\$s")) {
                    val (code, out) = runGate("check-lang", "--probe", valid)
                    assertEquals(0, code, "Expected valid Minecraft lang placeholder '$valid' to pass, got: $out")
                }
                for (invalid in listOf("%.2f", "%02d", "%1\$04d", "%b", "%x", "%0\$s", "%-4s", "50%", "%2147483648\$s")) {
                    val (code, out) = runGate("check-lang", "--probe", invalid)
                    assertTrue(
                        code != 0 && out.contains("unsupported by Minecraft lang strings"),
                        "Expected invalid printf specifier '$invalid' to be rejected, got code=$code out='$out'"
                    )
                }
            }
        } finally {
            compiledDir.toFile().deleteRecursively()
        }
    }
}