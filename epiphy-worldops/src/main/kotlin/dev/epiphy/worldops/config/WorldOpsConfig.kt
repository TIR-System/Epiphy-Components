// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.worldops.config

import net.minecraftforge.common.ForgeConfigSpec

/**
 * `epiphy-worldops` 独立公共/服务端配置中心（落盘于 `<gameDir>/config/epiphy_worldops-common.toml`）。
 *
 * 工作机制：
 * - 控制分帧空间作业总开关、每服务端 tick 时间预算、区块列限流、单次半径硬限、活跃作业并发上限与写前撤销日志容量配额；
 * - 配置值经 `@Volatile` 字段镜像，在服务端主线程热路径实现零锁读取。
 *
 * 已知边界：
 * - 调整 `tickBudgetMs` 或 `maxColsPerTick` 会立即影响运行中的分帧作业，但已提交作业的初始半径与选区不会动态重算。
 */
object WorldOpsConfig {

    class Common(builder: ForgeConfigSpec.Builder) {
        val enabled: ForgeConfigSpec.BooleanValue
        val tickBudgetMs: ForgeConfigSpec.DoubleValue
        val maxColsPerTick: ForgeConfigSpec.IntValue
        val smallSphereDirectRadius: ForgeConfigSpec.IntValue
        val ringBlocksPerTick: ForgeConfigSpec.IntValue
        val structureBlocksPerTick: ForgeConfigSpec.IntValue
        val maxActiveJobs: ForgeConfigSpec.IntValue
        val maxRadius: ForgeConfigSpec.IntValue
        val maxUndoJournals: ForgeConfigSpec.IntValue
        val maxUndoEntriesPerJob: ForgeConfigSpec.IntValue

        init {
            builder.comment("Epiphy WorldOps budgeted server-side spatial batching configuration")
                .push("worldops")
            enabled = builder
                .comment("Master switch for budgeted WorldOps spatial jobs.")
                .define("enabled", true)
            tickBudgetMs = builder
                .comment("Maximum server tick time budget (ms) spent on WorldOps jobs per tick.")
                .defineInRange("tickBudgetMs", 8.0, 0.5, 40.0)
            maxColsPerTick = builder
                .comment("Maximum chunk columns processed per server tick across volume jobs.")
                .defineInRange("maxColsPerTick", 160, 8, 2048)
            smallSphereDirectRadius = builder
                .comment("Radius threshold below which fluid purges complete directly within one tick.")
                .defineInRange("smallSphereDirectRadius", 16, 0, 48)
            ringBlocksPerTick = builder
                .comment("Maximum horizontal surface columns processed per tick for contour/ring jobs.")
                .defineInRange("ringBlocksPerTick", 240, 16, 4096)
            structureBlocksPerTick = builder
                .comment("Maximum blocks placed per tick for budgeted structure template jobs.")
                .defineInRange("structureBlocksPerTick", 512, 32, 8192)
            maxActiveJobs = builder
                .comment("Hard upper bound on concurrent active WorldOps jobs to prevent tick exhaustion.")
                .defineInRange("maxActiveJobs", 24, 1, 128)
            maxRadius = builder
                .comment("Hard upper bound on horizontal radius (blocks) for any WorldOps volume job.")
                .defineInRange("maxRadius", 384, 8, 512)
            maxUndoJournals = builder
                .comment("Maximum number of in-memory undo journals retained for rollback.")
                .defineInRange("maxUndoJournals", 16, 0, 64)
            maxUndoEntriesPerJob = builder
                .comment("Maximum recorded block transitions per job undo journal.")
                .defineInRange("maxUndoEntriesPerJob", 65_536, 1024, 524_288)
            builder.pop()
        }
    }

    val COMMON: Common
    val COMMON_SPEC: ForgeConfigSpec

    init {
        val pair = ForgeConfigSpec.Builder().configure(::Common)
        COMMON = pair.left
        COMMON_SPEC = pair.right
    }

    @Volatile var enabled: Boolean = true
    @Volatile var tickBudgetMs: Double = 8.0
    @Volatile var maxColsPerTick: Int = 160
    @Volatile var smallSphereDirectRadius: Int = 16
    @Volatile var ringBlocksPerTick: Int = 240
    @Volatile var structureBlocksPerTick: Int = 512
    @Volatile var maxActiveJobs: Int = 24
    @Volatile var maxRadius: Int = 384
    @Volatile var maxUndoJournals: Int = 16
    @Volatile var maxUndoEntriesPerJob: Int = 65_536

    fun syncFromSpec() {
        enabled = runCatching { COMMON.enabled.get() }.getOrDefault(true)
        tickBudgetMs = runCatching { COMMON.tickBudgetMs.get() }.getOrDefault(8.0)
        maxColsPerTick = runCatching { COMMON.maxColsPerTick.get() }.getOrDefault(160)
        smallSphereDirectRadius = runCatching { COMMON.smallSphereDirectRadius.get() }.getOrDefault(16)
        ringBlocksPerTick = runCatching { COMMON.ringBlocksPerTick.get() }.getOrDefault(240)
        structureBlocksPerTick = runCatching { COMMON.structureBlocksPerTick.get() }.getOrDefault(512)
        maxActiveJobs = runCatching { COMMON.maxActiveJobs.get() }.getOrDefault(24)
        maxRadius = runCatching { COMMON.maxRadius.get() }.getOrDefault(384)
        maxUndoJournals = runCatching { COMMON.maxUndoJournals.get() }.getOrDefault(16)
        maxUndoEntriesPerJob = runCatching { COMMON.maxUndoEntriesPerJob.get() }.getOrDefault(65_536)
    }

    fun saveAndSync() {
        runCatching {
            if (COMMON_SPEC.isLoaded) {
                COMMON_SPEC.save()
            }
        }
        syncFromSpec()
    }

    fun snapshotMap(): Map<String, Any> = linkedMapOf(
        "enabled" to enabled,
        "tickBudgetMs" to tickBudgetMs,
        "maxColsPerTick" to maxColsPerTick,
        "smallSphereDirectRadius" to smallSphereDirectRadius,
        "ringBlocksPerTick" to ringBlocksPerTick,
        "structureBlocksPerTick" to structureBlocksPerTick,
        "maxActiveJobs" to maxActiveJobs,
        "maxRadius" to maxRadius,
        "maxUndoJournals" to maxUndoJournals,
        "maxUndoEntriesPerJob" to maxUndoEntriesPerJob
    )
}
