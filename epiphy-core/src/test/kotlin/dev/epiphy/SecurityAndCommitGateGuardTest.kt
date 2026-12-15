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
import java.nio.file.Paths

/**
 * C2S 子通道白名单、符号链接沙箱、反面案例治理构件与真实 Git pre-commit 钩子集成门禁。
 */
class SecurityAndCommitGateGuardTest {

    @Test
    fun `C2S subchannels, symlink sandboxes, and pre-commit governance artifacts stay enforced`() {
        val root = locateRepoRoot()
        val violations = ArrayList<String>()

        // 1. C2S 子通道白名单（具体处理器权限校验与离帧 IO 由 BytecodeSafetyGuardTest 基于字节码调用图统一守护）
        val c2sRegex = Regex("""EpiphyNetwork\.registerC2SHandler\s*\(\s*([^,\s)]+)""")
        val approvedC2SSubchannels = setOf(
            "core/renderperf_req",
            "SUBCHANNEL_REQUEST",
            "SUBCHANNEL_CATALOG_REQ",
            "SUBCHANNEL_AUDITION_REQ",
            "Surface2DConstants.SUBCHANNEL_C2S_INTERACT"
        )
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    for (m in c2sRegex.findAll(text)) {
                        val chToken = m.groupValues[1].trim('"')
                        if (chToken !in approvedC2SSubchannels) {
                            violations.add("$rel registers unapproved/unclassified C2S subchannel '$chToken'")
                        }
                    }
                }
            }
        }

        // 2. 运行期目录 Files.walk / validateDraftPath 符号链接真实路径校验守卫
        for (srcRoot in discoverProdSourceRoots(root)) {
            Files.walk(srcRoot).use { stream ->
                for (f in stream) {
                    val fn = f.fileName.toString()
                    if (!Files.isRegularFile(f) || (!fn.endsWith(".kt") && !fn.endsWith(".java"))) continue
                    val rel = root.relativize(f).toString().replace('\\', '/')
                    val text = Files.readString(f, StandardCharsets.UTF_8)
                    if (text.contains("Files.walk(") && (!text.contains("toRealPath(") || !text.contains("startsWith("))) {
                        violations.add("$rel uses Files.walk(...) without enforcing toRealPath() + startsWith(...) symlink sandbox validation")
                    }
                }
            }
        }
        val draftStorageText = Files.readString(
            root.resolve("epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/studio/StudioDraftStorage.kt"),
            StandardCharsets.UTF_8
        )
        if (!draftStorageText.contains("isSymbolicLink(") || !draftStorageText.contains("toRealPath(")) {
            violations.add("StudioDraftStorage must enforce symlink / toRealPath() validation inside validateDraftPath")
        }

        // 3. 反面案例归档制度与提交前门禁构件存在性校验
        val counterexamplesPath = root.resolve(".agents/skills/epiphy-engineering/references/counterexamples.md")
        val preCommitHookPath = root.resolve(".githooks/pre-commit")
        val commitGatePath = root.resolve("tools/EpiphyCommitGate.java")
        if (!Files.isRegularFile(counterexamplesPath) || Files.readString(counterexamplesPath, StandardCharsets.UTF_8).isBlank()) {
            violations.add("Missing or empty `.agents/skills/epiphy-engineering/references/counterexamples.md`")
        }
        if (!Files.isRegularFile(preCommitHookPath) || !Files.isRegularFile(commitGatePath)) {
            violations.add("Missing `.githooks/pre-commit` or `tools/EpiphyCommitGate.java` pre-commit gate files")
        } else {
            val hookBytes = Files.readAllBytes(preCommitHookPath)
            if (hookBytes.contains('\r'.code.toByte())) {
                violations.add(".githooks/pre-commit must use LF line endings so POSIX `sh` executes cleanly on all platforms")
            }
            val hookText = String(hookBytes, StandardCharsets.UTF_8)
            if (!hookText.contains("tools/EpiphyCommitGate.java")) {
                violations.add(".githooks/pre-commit must delegate to tools/EpiphyCommitGate.java")
            }
        }
        val charterText = Files.readString(root.resolve(".agent/rules/epiphy-engineering-charter.md"), StandardCharsets.UTF_8)
        if (!charterText.contains("counterexamples.md") || !charterText.contains("EpiphyCommitGate.java")) {
            violations.add("epiphy-engineering-charter.md must codify counterexample archiving and pre-commit documentation/audit gating")
        }

        assertEquals(emptyList<String>(), violations, "Security & commit-gate guard failed:\n  - " + violations.joinToString("\n  - "))
    }
    @Test
    fun `pre-commit gate enforces complete documentation, bilingual parity, and matching audit records via real Git hook`() {
        val root = locateRepoRoot()
        val gateSource = root.resolve("tools/EpiphyCommitGate.java")
        val hookSource = root.resolve(".githooks/pre-commit")
        val tempRepo = Files.createTempDirectory("epiphy_commit_gate_it_")

        fun runCmd(vararg cmd: String): Pair<Int, String> {
            val proc = ProcessBuilder(*cmd)
                .directory(tempRepo.toFile())
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val exit = proc.waitFor()
            return exit to out
        }

        val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString()

        try {
            // 初始化隔离 Git 仓库并安装真实 .githooks/pre-commit 与 tools/EpiphyCommitGate.java
            assertEquals(0, runCmd("git", "init").first)
            assertEquals(0, runCmd("git", "config", "user.name", "GateTest").first)
            assertEquals(0, runCmd("git", "config", "user.email", "gate@example.invalid").first)
            Files.createDirectories(tempRepo.resolve(".githooks"))
            Files.createDirectories(tempRepo.resolve("tools"))
            Files.createDirectories(tempRepo.resolve("docs"))
            Files.createDirectories(tempRepo.resolve("epiphy-demo/src/main/kotlin"))
            Files.createDirectories(tempRepo.resolve("epiphy-demo/src/test/kotlin"))

            Files.copy(hookSource, tempRepo.resolve(".githooks/pre-commit"))
            tempRepo.resolve(".githooks/pre-commit").toFile().setExecutable(true)
            Files.copy(gateSource, tempRepo.resolve("tools/EpiphyCommitGate.java"))

            val handoffDoc = "# Lifecycle\n\n<a id=\"engineering-handoff\"></a>\n\nContext handoff.\n"
            Files.writeString(tempRepo.resolve("docs/handoff.md"), handoffDoc, StandardCharsets.UTF_8)
            for (entry in listOf("CONTRIBUTING.md", "AGENTS.md", "README-LLM.md")) {
                Files.writeString(tempRepo.resolve(entry), "# $entry\n\nSee [`docs/handoff.md`](docs/handoff.md#engineering-handoff).\n", StandardCharsets.UTF_8)
            }
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n初始架构与使用说明。\n", StandardCharsets.UTF_8)
            Files.writeString(tempRepo.resolve("README_EN.md"), "# Demo\n\nInitial architecture and usage guide.\n", StandardCharsets.UTF_8)
            Files.writeString(
                tempRepo.resolve("docs/migration-ledger.md"),
                "# Ledger\n\n| ID | 来源模块 | 变更类型 | 原形态 | 新形态/替代方案 | 原因 | 审查状态 |\n| :--- | :--- | :--- | :--- | :--- | :--- | :--- |\n| MIG-001 | demo | CHANGED | old_cmd | new_cmd | initial baseline | VERIFIED |\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() { Commands.literal(\"legacy_action\") }\n}\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest\n",
                StandardCharsets.UTF_8
            )

            // 先提交初始基线，再挂载 .githooks
            assertEquals(0, runCmd("git", "add", ".").first)
            assertEquals(0, runCmd("git", "commit", "-m", "chore: initial baseline").first)
            assertEquals(0, runCmd("git", "config", "--local", "core.hooksPath", ".githooks").first)

            // 负例 1：缺少 .git/epiphy-audit 记录直接执行 git commit -> 必须被真实 pre-commit 钩子拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest { fun ok() {} }\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)
            val (noAuditExit, noAuditOut) = runCmd("git", "commit", "-m", "test: missing audit")
            assertTrue(noAuditExit != 0, "git commit without pre-commit audit record must fail, output:\n$noAuditOut")
            assertTrue(noAuditOut.contains("epiphy-audit"), "Expected audit block diagnostic, got:\n$noAuditOut")

            // 正例对照 (Control)：仅修改单语 README.md 修正错别字（无公开表面变化、无单边正式文档导航漂移）-> 允许签发凭证，不误报 Bilingual README drift
            assertEquals(0, runCmd("git", "checkout", "HEAD", "--", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n初始架构与使用说明（修正一处中文错别字）。\n", StandardCharsets.UTF_8)
            assertEquals(0, runCmd("git", "add", "README.md").first)
            val (typoRecExit, typoRecOut) = runCmd(
                javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "record",
                "--repo", tempRepo.toString(),
                "--ai", "JUnit / GateIntegrationFixture",
                "--role", "Verify single-language typo fix contract",
                "--changes", "修正中文错别字",
                "--removed", "无删除",
                "--unfinished", "无未完项",
                "--doc-impact", "仅修正中文表述",
                "--verification", "scan passed"
            )
            assertEquals(0, typoRecExit, "Typo fix in single README without contract drift must be allowed:\n$typoRecOut")

            // 负例 2：单边在 README.md 新增正式文档导航入口而 README_EN.md 未同步 -> 必须被拦截
            Files.writeString(tempRepo.resolve("README.md"), "# Demo\n\n详见[迁移台账](docs/migration-ledger.md)。\n", StandardCharsets.UTF_8)
            assertEquals(0, runCmd("git", "add", "README.md").first)
            val (driftExit, driftOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(driftExit != 0 && driftOut.contains("Bilingual README drift"), "Expected bilingual navigation drift rejection, got:\n$driftOut")
            assertEquals(0, runCmd("git", "checkout", "HEAD", "--", "README.md").first)
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest { fun ok() {} }\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)

            // 负例 3：新增公开指令字面量与 Studio 参数，但未更新任何文档 -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() {\n        Commands.literal(\"legacy_action\")\n        Commands.literal(\"force\")\n        StudioParamSpec.Toggle(\"forceUndo\", \"lbl\", false)\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/main/kotlin/DemoCommands.kt").first)
            val (undocExit, undocOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                undocExit != 0 && undocOut.contains("Public surface changed without complete documentation update"),
                "Expected undocumented public surface rejection, got:\n$undocOut"
            )

            // 负例 4：补了双语文档，但文档内含有失效相对链接与 TODO 占位词 -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n新增 `force` 与 `forceUndo` 参数，详见[缺失文档](docs/non_existent.md)。TODO 以后再写。\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nAdded `force` and `forceUndo` options; see [guide](docs/migration-ledger.md).\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "README.md", "README_EN.md").first)
            val (badDocExit, badDocOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                badDocExit != 0 &&
                    badDocOut.contains("broken relative documentation link") &&
                    badDocOut.contains("unfinished documentation placeholder"),
                "Expected broken link and placeholder rejection, got:\n$badDocOut"
            )

            // 正例 1：补齐完整双语文档（链接有效、无占位词、无未闭合围栏），签发预提交审计记录后真实 git commit 放行
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n新增 `force` 子命令与 `forceUndo` Studio 参数，详见[迁移台账](docs/migration-ledger.md)。\n\n```kotlin\nval forceUndo = true\n```\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nAdded `force` subcommand and `forceUndo` Studio option; see [ledger](docs/migration-ledger.md).\n\n```kotlin\nval forceUndo = true\n```\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "README.md", "README_EN.md").first)
            val (recExit, recOut) = runCmd(
                javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "record",
                "--repo", tempRepo.toString(),
                "--ai", "JUnit / GateIntegrationFixture",
                "--role", "Verify full pre-commit audit and hook pipeline",
                "--test-contract", "preserved", "--reason", "DemoTest fixture adds a helper only, no assertion changes",
                "--changes", "新增 force 指令与 forceUndo 参数并同步中英文档",
                "--removed", "无删除项",
                "--unfinished", "无未完成占位项",
                "--doc-impact", "已同步更新 README.md 与 README_EN.md 参数说明",
                "--verification", "./gradlew :epiphy-demo:test EngineeringCharterGuardTest passed"
            )
            assertEquals(0, recExit, "Expected record to succeed on complete docs, output:\n$recOut")

            val (okCommitExit, okCommitOut) = runCmd("git", "commit", "-m", "feat (demo) 新增 force 参数 | Add force option")
            assertEquals(0, okCommitExit, "Expected compliant git commit to pass pre-commit hook, output:\n$okCommitOut")

            // 负例 5：删除既有公开指令 legacy_action 但未登记 docs/migration-ledger.md -> 必须被拦截
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/main/kotlin/DemoCommands.kt"),
                "package demo\nobject DemoCommands {\n    fun reg() {\n        Commands.literal(\"force\")\n        StudioParamSpec.Toggle(\"forceUndo\", \"lbl\", false)\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README.md"),
                "# Demo\n\n移除旧 `legacy_action`，保留 `force` 与 `forceUndo`。\n",
                StandardCharsets.UTF_8
            )
            Files.writeString(
                tempRepo.resolve("README_EN.md"),
                "# Demo\n\nRemoved `legacy_action`; kept `force` and `forceUndo`.\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/main/kotlin/DemoCommands.kt", "README.md", "README_EN.md").first)
            val (noLedgerExit, noLedgerOut) = runCmd(javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "verify", "--repo", tempRepo.toString())
            assertTrue(
                noLedgerExit != 0 && noLedgerOut.contains("migration-ledger.md"),
                "Expected missing migration-ledger entry rejection when removing public command, got:\n$noLedgerOut"
            )
        } finally {
            tempRepo.toFile().deleteRecursively()
        }
    }
}