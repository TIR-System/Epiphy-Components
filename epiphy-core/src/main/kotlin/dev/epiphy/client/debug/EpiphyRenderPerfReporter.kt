// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.debug

import com.mojang.blaze3d.platform.GlUtil
import com.mojang.blaze3d.systems.RenderSystem
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.perf.PerfSubsystemProvider
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.config.EpiphyConfig
import dev.epiphy.core.debug.EpiphyDebugProvider
import dev.epiphy.core.storage.AtomicJsonStore
import net.minecraft.client.Minecraft
import net.minecraftforge.fml.ModList
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 客户端渲染提交段帧耗时遥测聚合与五元组基准报告导出器（对齐迁移计划书 §7.2 测量协议）。
 *
 * 工作机制：
 * 1. 各独立渲染子模块（如 `epiphy-surface2d`、`epiphy-fx3d`）在加载时通过 [registerSubsystem] 注册各自的 [PerfSubsystemProvider]，
 *    核心底座无需反向引用任何具体渲染引擎类；
 * 2. 当启用 `EpiphyConfig.debugPerfSamplingEnabled` 时，在每帧 `RenderTickEvent.Phase.END` 驱动已注册提供者采集本帧耗时；
 * 3. 导出报告时一并记录测量五元组（计时口径、分辨率与 GUI 缩放、光影及渲染模组在场状态、各子系统负载规模计数、GPU/GL/CPU/JVM 硬件基线）。
 *
 * 已知边界：
 * - 采样值为 CPU 侧顶点变换与缓冲提交段耗时，不包含驱动异步命令队列在 GPU 侧的光栅化执行耗时；未发生新增绘制的空闲帧不计入对应子系统的分位数窗口。
 */
object EpiphyRenderPerfReporter : EpiphyDebugProvider {
    override val id: String = "client.render_perf"
    override val label: String = "Client Render 5-Tuple Telemetry"
    override val order: Int = 30

    private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val providers = CopyOnWriteArrayList<PerfSubsystemProvider>()
    private val sampledFramesTotal = AtomicLong(0L)

    @Volatile
    private var lastSamplingActive: Boolean = false
    private var autoExportCounter: Int = 0

    private val exportExecutor: ExecutorService = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(2),
        { r -> Thread(r, "Epiphy-PerfReportIO").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun registerSubsystem(provider: PerfSubsystemProvider) {
        providers.removeIf { it.subsystemId.equals(provider.subsystemId, ignoreCase = true) }
        providers.add(provider)
    }

    fun snapshotProvidersSorted(): List<PerfSubsystemProvider> =
        providers.sortedWith(compareBy<PerfSubsystemProvider> { it.sortOrder }.thenBy { it.subsystemId })

    fun registerToDebugHub() {
        runCatching {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.debugHub.register(this)
        }
    }

    fun onRenderFrameEnd() {
        val active = EpiphyConfig.debugPerfSamplingEnabled
        if (!active) {
            lastSamplingActive = false
            return
        }
        if (!lastSamplingActive) {
            lastSamplingActive = true
            for (p in providers) {
                runCatching { p.resetBaseline() }
            }
            autoExportCounter = 0
            return
        }

        sampledFramesTotal.incrementAndGet()
        for (p in providers) {
            runCatching { p.onRenderFrameEnd() }
        }

        autoExportCounter++
        if (autoExportCounter >= 1200) {
            autoExportCounter = 0
            exportMarkdownReportAsync()
        }
    }

    override fun summary(): String {
        val parts = snapshotProvidersSorted().map { p ->
            val s = p.captureSnapshot()
            "${s.subsystemId}(p50=${fmtMs(s.p50Ms)}ms, p95=${fmtMs(s.p95Ms)}ms, n=${s.windowSamples})"
        }
        val joined = if (parts.isEmpty()) "no-subsystems" else parts.joinToString(" | ")
        return "sampling=${EpiphyConfig.debugPerfSamplingEnabled} | $joined"
    }

    override fun metrics(): Map<String, Any?> {
        val env = collectEnvironmentTuple()
        val subsystemMap = LinkedHashMap<String, Any?>()
        for (p in snapshotProvidersSorted()) {
            val s = p.captureSnapshot()
            subsystemMap[s.subsystemId] = mapOf(
                "label" to s.displayLabel,
                "windowSamples" to s.windowSamples,
                "totalCalls" to s.totalCalls,
                "avgMs" to s.avgMs,
                "p50Ms" to s.p50Ms,
                "p95Ms" to s.p95Ms,
                "p99Ms" to s.p99Ms,
                "maxMs" to s.maxMs,
                "workloadCounters" to s.workloadCounters
            )
        }
        return linkedMapOf(
            "fiveTupleEnvironment" to env,
            "loadedModules" to EpiphyModuleRegistry.snapshotAll().map { "${it.moduleId}@${it.version}" },
            "subsystems" to subsystemMap
        )
    }

    fun collectEnvironmentTuple(): Map<String, Any?> {
        val mc = runCatching { Minecraft.getInstance() }.getOrNull()
        val win = mc?.window
        val resStr = if (win != null) {
            "${win.width}x${win.height} (scaled ${win.guiScaledWidth}x${win.guiScaledHeight}, guiScale=${win.guiScale})"
        } else {
            "headless"
        }
        val modList = runCatching { ModList.get() }.getOrNull()
        val oculusLoaded = modList?.isLoaded("oculus") == true
        val irisLoaded = modList?.isLoaded("iris") == true
        val modernUiLoaded = modList?.isLoaded("modernui") == true
        val embeddiumLoaded = modList?.isLoaded("embeddium") == true

        val glRenderer = if (RenderSystem.isOnRenderThread()) {
            runCatching { GlUtil.getRenderer() }.getOrDefault("unknown")
        } else {
            "non-render-thread"
        }
        val glVersion = if (RenderSystem.isOnRenderThread()) {
            runCatching { GlUtil.getOpenGLVersion() }.getOrDefault("unknown")
        } else {
            "non-render-thread"
        }
        val cpuInfo = runCatching { GlUtil.getCpuInfo() }.getOrDefault("unknown")

        return linkedMapOf(
            "timingMethod" to "CPU submit span via System.nanoTime() (512-frame rolling window)",
            "resolutionAndGuiScale" to resStr,
            "shaderAndRenderMods" to "oculus=$oculusLoaded, iris=$irisLoaded, embeddium=$embeddiumLoaded, modernui=$modernUiLoaded",
            "gpuRenderer" to glRenderer,
            "openGlVersion" to glVersion,
            "cpuInfo" to cpuInfo,
            "jvmVersion" to System.getProperty("java.version", "unknown")
        )
    }

    fun exportMarkdownReportAsync(onComplete: ((Path?) -> Unit)? = null) {
        val env = collectEnvironmentTuple()
        val snaps = snapshotProvidersSorted().map { it.captureSnapshot() }
        val modulesStr = EpiphyModuleRegistry.snapshotAll().joinToString(", ") { "${it.moduleId}@${it.version}" }
        val samplingActive = EpiphyConfig.debugPerfSamplingEnabled
        val totalFrames = sampledFramesTotal.get()
        exportExecutor.execute {
            val out = runCatching {
                writeMarkdownReport(env, snaps, modulesStr, samplingActive, totalFrames)
            }.getOrNull()
            if (onComplete != null) {
                runCatching { onComplete(out) }
            }
        }
    }

    fun exportMarkdownReport(): Path {
        EpiphyRuntime.ensureInitialized()
        val env = collectEnvironmentTuple()
        val snaps = snapshotProvidersSorted().map { it.captureSnapshot() }
        val modulesStr = EpiphyModuleRegistry.snapshotAll().joinToString(", ") { "${it.moduleId}@${it.version}" }
        return writeMarkdownReport(env, snaps, modulesStr, EpiphyConfig.debugPerfSamplingEnabled, sampledFramesTotal.get())
    }

    private fun writeMarkdownReport(
        env: Map<String, Any?>,
        snaps: List<dev.epiphy.api.perf.SubsystemLatencySnapshot>,
        modulesStr: String,
        samplingActive: Boolean,
        totalFrames: Long
    ): Path {
        EpiphyRuntime.ensureInitialized()
        val nowStr = TIME_FMT.format(Instant.now().atZone(ZoneId.systemDefault()))

        val md = buildString {
            appendLine("# Epiphy Client Render Performance Report (5-Tuple Protocol)")
            appendLine()
            appendLine("- **Generated At**: `$nowStr`")
            appendLine("- **Active Modules**: `${modulesStr.ifEmpty { "epiphy-core" }}`")
            appendLine("- **Sampling Active**: `$samplingActive` (Total sampled frames: `$totalFrames`)")
            appendLine()
            appendLine("## 1. Measurement 5-Tuple Context")
            appendLine("| Dimension | Value |")
            appendLine("| :--- | :--- |")
            appendLine("| **1. Timing Scope** | `${env["timingMethod"]}` |")
            appendLine("| **2. Resolution & GUI Scale** | `${env["resolutionAndGuiScale"]}` |")
            appendLine("| **3. Shader / Render Mods** | `${env["shaderAndRenderMods"]}` |")
            val workloadDesc = if (snaps.isEmpty()) {
                "none"
            } else {
                snaps.joinToString("; ") { s ->
                    val kvs = s.workloadCounters.entries.joinToString(", ") { "${it.key}=${it.value}" }
                    "${s.subsystemId}: [$kvs]"
                }
            }
            appendLine("| **4. Workload Counters** | `$workloadDesc` |")
            appendLine("| **5. Hardware & Driver** | `GPU=${env["gpuRenderer"]} | GL=${env["openGlVersion"]} | CPU=${env["cpuInfo"]} | JVM=${env["jvmVersion"]}` |")
            appendLine()
            appendLine("## 2. Rolling Window Latency Distribution (Active Frames Only)")
            appendLine("| Subsystem | Window Samples | Avg (ms) | P50 (ms) | P95 (ms) | P99 (ms) | Max (ms) |")
            appendLine("| :--- | ---: | ---: | ---: | ---: | ---: | ---: |")
            for (s in snaps) {
                appendLine("| `${s.displayLabel}` | ${s.windowSamples} | ${fmtMs(s.avgMs)} | ${fmtMs(s.p50Ms)} | ${fmtMs(s.p95Ms)} | ${fmtMs(s.p99Ms)} | ${fmtMs(s.maxMs)} |")
            }
        }

        val outDir = EpiphyRuntime.dataManager.activeWorldContext?.worldLogsDir ?: EpiphyRuntime.dataManager.rootLogsDir
        val outPath = outDir.resolve("render-perf-report.md")
        AtomicJsonStore.writeRawStringAtomically(outPath, md, rotateBackup = false)
        return outPath
    }

    private fun fmtMs(v: Double): String = String.format(Locale.ROOT, "%.3f", v)
}
