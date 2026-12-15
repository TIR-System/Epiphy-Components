// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * 工程宪章与架构门禁共享定位工具（纯文件树只读辅助，供各功能域门禁测试复用）。
 */
internal object GuardTestSupport {

    fun extractBalancedBraces(text: String, openBraceIdx: Int): String {
        if (openBraceIdx < 0 || openBraceIdx >= text.length || text[openBraceIdx] != '{') return ""
        var depth = 0
        var i = openBraceIdx
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(openBraceIdx, i + 1)
                }
            }
            i++
        }
        return text.substring(openBraceIdx)
    }

    fun locateRepoRoot(): Path {
        val candidates = listOf(
            Paths.get("").toAbsolutePath().normalize(),
            Paths.get("..").toAbsolutePath().normalize()
        )
        return candidates.firstOrNull { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
            ?: error("Unable to locate repository root containing settings.gradle.kts from ${Paths.get("").toAbsolutePath()}")
    }

    fun discoverIncludedModules(root: Path): List<String> {
        val settingsText = Files.readString(root.resolve("settings.gradle.kts"), StandardCharsets.UTF_8)
        val includeBlock = Regex("""include\s*\(([^)]*)\)""", RegexOption.DOT_MATCHES_ALL)
            .find(settingsText)?.groupValues?.get(1)
            ?: error("Unable to parse include(...) in settings.gradle.kts")
        return Regex(""""([a-z0-9-]+)"""").findAll(includeBlock).map { it.groupValues[1] }.toList()
    }

    fun discoverFeatureModules(root: Path): List<String> {
        val infraModules = setOf("epiphy-api", "epiphy-object-model", "epiphy-core", "epiphy-bus", "epiphy-bundle")
        return discoverIncludedModules(root).filter { it !in infraModules }
    }

    fun discoverProdSourceRoots(root: Path): List<Path> {
        val out = ArrayList<Path>()
        for (mod in discoverIncludedModules(root)) {
            if (mod == "epiphy-bundle") continue
            val mainDir = root.resolve("$mod/src/main")
            if (Files.isDirectory(mainDir)) out.add(mainDir)
            val compatDir = root.resolve("$mod/src/compat")
            if (Files.isDirectory(compatDir)) out.add(compatDir)
        }
        return out
    }
}
