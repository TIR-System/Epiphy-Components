// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.util

/**
 * 供 `epiphy-core` 内部测试钩子复用的 JUnit 调用栈守卫（防止生产运行期误调测试覆写入口）。
 */
internal fun requireJUnitTestStack(component: String) {
    val inJUnit = StackWalker.getInstance().walk { frames ->
        frames.anyMatch { it.className.startsWith("org.junit.") }
    }
    if (!inJUnit) {
        throw SecurityException("Test-only $component hook invoked outside JUnit test runner")
    }
}
