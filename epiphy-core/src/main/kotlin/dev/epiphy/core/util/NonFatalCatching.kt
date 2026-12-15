// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.util

/**
 * 仅捕获可恢复的 [Exception]，绝不吞没 [VirtualMachineError]、[LinkageError] 等致命 JVM [Error] 的安全结果封装。
 */
inline fun <R> runCatchingNonFatal(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (e: Exception) {
    Result.failure(e)
}
