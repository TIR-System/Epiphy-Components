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

            // 负例：缺少 .git/epiphy-audit 记录直接执行 git commit -> 必须被真实 .githooks/pre-commit 钩子拦截
            // （其余双语漂移、断链、占位词、公开表面与台账矩阵均由 tools/GateControls.java 完整覆盖，不在此重复）
            Files.writeString(
                tempRepo.resolve("epiphy-demo/src/test/kotlin/DemoTest.kt"),
                "package demo\nclass DemoTest { fun ok() {} }\n",
                StandardCharsets.UTF_8
            )
            assertEquals(0, runCmd("git", "add", "epiphy-demo/src/test/kotlin/DemoTest.kt").first)
            val (noAuditExit, noAuditOut) = runCmd("git", "commit", "-m", "test: missing audit")
            assertTrue(noAuditExit != 0, "git commit without pre-commit audit record must fail, output:\n$noAuditOut")
            assertTrue(noAuditOut.contains("epiphy-audit"), "Expected audit block diagnostic, got:\n$noAuditOut")

            // 正例：按规程签发 STAGED 留档记录后，真实 git commit 经 pre-commit 钩子放行
            val (recExit, recOut) = runCmd(
                javaBin, "-Dfile.encoding=UTF-8", "tools/EpiphyCommitGate.java", "record",
                "--repo", tempRepo.toString(),
                "--ai", "JUnit / GateIntegrationFixture",
                "--role", "Verify pre-commit hook end-to-end wiring",
                "--test-contract", "preserved", "--reason", "DemoTest fixture adds a helper only, no assertion changes",
                "--changes", "为 DemoTest 增加辅助方法",
                "--removed", "无删除项",
                "--unfinished", "无未完成项",
                "--doc-impact", "无公开表面变更",
                "--verification", "GateControls passed"
            )
            assertEquals(0, recExit, "Expected record to succeed on valid staged tree, output:\n$recOut")

            val (okCommitExit, okCommitOut) = runCmd("git", "commit", "-m", "test (demo) 验证预提交钩子接线 | Verify pre-commit hook wiring")
            assertEquals(0, okCommitExit, "Expected compliant git commit to pass pre-commit hook, output:\n$okCommitOut")
        } finally {
            tempRepo.toFile().deleteRecursively()
        }
    }
}