// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.perf

/**
 * 单个渲染或计算子系统的滑动窗口耗时快照（纯数据契约，供五元组性能报告聚合器消费）。
 */
data class SubsystemLatencySnapshot(
    val subsystemId: String,
    val displayLabel: String,
    val windowSamples: Int,
    val totalCalls: Long,
    val avgMs: Double,
    val p50Ms: Double,
    val p95Ms: Double,
    val p99Ms: Double,
    val maxMs: Double,
    val workloadCounters: Map<String, Any?> = emptyMap()
)

/**
 * 跨模块性能遥测提供者接口（定义于 `epiphy-api`，使 `epiphy-core` 无需反向引用具体渲染子模块即可导出完整五元组报告）。
 *
 * 已知边界：
 * - [onRenderFrameEnd] 在客户端每帧渲染结束且开启性能采样时调用，实现类应仅执行轻量计数器差值换算与环形缓冲写入；
 * - [captureSnapshot] 在手动导出报告或调试查询时调用，可包含对采样窗口副本的排序计算。
 */
interface PerfSubsystemProvider {
    val subsystemId: String
    val displayLabel: String
    val sortOrder: Int get() = 100

    fun onRenderFrameEnd() {}

    fun resetBaseline() {}

    fun captureSnapshot(): SubsystemLatencySnapshot
}
