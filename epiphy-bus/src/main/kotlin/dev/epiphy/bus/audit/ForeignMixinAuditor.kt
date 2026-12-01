// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.audit

import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.transformer.Config
import java.util.Locale

/**
 * 准备完成后的 `Mixins.getConfigs()` 反向审计器与关键仲裁类合成方法健康检查。
 *
 * 设计修正与已知边界（对应架构推荐书 §4.4）：
 * 1. **非空自检防静默空转**：`Config.getConfig().getTargets()` 在 `prepare()` 之前返回空集合；
 *    本审计器首先核验 Epiphy 自身已知配置（`epiphy.mixins.json`）的目标集合必须非空，若读到空集则立即标记
 *    `probeReady = false` 并记录告警（单测对空集输入强制断言报警，杜绝“0 行静默通过”）；
 * 2. **默认 `WARN` + `/epiphy debug` 披露 + `allowForeignMixin` 逃生舱**：
 *    外部 Mixin 配置命中 `dev.epiphy.(core|bus|api).*` 时，默认仅输出 `WARN` 审计日志并记录完整 `configName -> targets`
 *    供 `/epiphy debug` 查看，避免误伤整合包兼容补丁或玩家 `mixin.debug`；仅在显式开启 `-Depiphy.strictForeignMixin=true` 时抛阻断异常；
 * 3. **已知边界**：非 Mixin 机制的底层 `Instrumentation` Agent 或早于 `GAMELIBRARY` 的字节码转换器不在 `Mixins.getConfigs()` 统计范围内。
 */
object ForeignMixinAuditor {
    const val ALLOW_FOREIGN_MIXIN_PROP: String = "epiphy.allowForeignMixin"
    const val STRICT_FOREIGN_MIXIN_PROP: String = "epiphy.strictForeignMixin"

    val OWN_MIXIN_CONFIGS: Set<String> = setOf(
        "epiphy.mixins.json",
        "epiphy_surface2d.mixins.json",
        "epiphy_fx3d.mixins.json"
    )

    private val PROTECTED_PREFIXES: List<String> = listOf(
        "dev.epiphy.core.",
        "dev.epiphy.bus.",
        "dev.epiphy.api.",
        "dev.epiphy.objectmodel.",
        "dev/epiphy/core/",
        "dev/epiphy/bus/",
        "dev/epiphy/api/",
        "dev/epiphy/objectmodel/"
    )

    private val SYNTHETIC_MIXIN_METHOD_PREFIXES: List<String> = listOf(
        "handler$",
        "redirect$",
        "wrapOperation$",
        "modifyExpressionValue$",
        "modifyReturnValue$",
        "md$"
    )

    data class ForeignMixinHit(
        val configName: String,
        val matchedTargets: List<String>,
        val allowedByEscapeHatch: Boolean
    )

    data class MixinAuditReport(
        val probeReady: Boolean,
        val ownBaselineTargetsCount: Int,
        val foreignHits: List<ForeignMixinHit>,
        val syntheticMethodFindings: Map<String, List<String>>,
        val errorNote: String? = null
    ) {
        val unapprovedHits: List<ForeignMixinHit>
            get() = foreignHits.filter { !it.allowedByEscapeHatch }
    }

    @Volatile
    var latestReport: MixinAuditReport = MixinAuditReport(
        probeReady = false,
        ownBaselineTargetsCount = 0,
        foreignHits = emptyList(),
        syntheticMethodFindings = emptyMap(),
        errorNote = "Audit has not executed yet"
    )
        private set

    fun resolveAllowedForeignConfigsFromSysProp(): Set<String> {
        val raw = System.getProperty(ALLOW_FOREIGN_MIXIN_PROP, "").trim()
        if (raw.isEmpty()) return emptySet()
        return raw.split(',', ';')
            .mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }
            .toSet()
    }

    fun isStrictModeEnabled(): Boolean =
        java.lang.Boolean.parseBoolean(System.getProperty(STRICT_FOREIGN_MIXIN_PROP, "false"))

    /**
     * 对给定的 `configName -> targets` 快照执行纯逻辑审计（可直接注入单元测试验证非空守卫、命中识别与逃生舱）。
     */
    fun evaluateConfigTargetsSnapshot(
        configTargets: Map<String, Collection<String>>,
        allowedForeignConfigs: Set<String> = resolveAllowedForeignConfigsFromSysProp(),
        guardedClasses: List<Class<*>> = emptyList(),
        strictFailFast: Boolean = isStrictModeEnabled()
    ): MixinAuditReport {
        val ownTargets = configTargets["epiphy.mixins.json"]
        if (ownTargets == null || ownTargets.isEmpty()) {
            val report = MixinAuditReport(
                probeReady = false,
                ownBaselineTargetsCount = 0,
                foreignHits = emptyList(),
                syntheticMethodFindings = scanSyntheticMethods(guardedClasses),
                errorNote = "Self-check failed: 'epiphy.mixins.json' targets set is missing or empty (Mixin configs not prepared yet; refusing silent pass)"
            )
            latestReport = report
            return report
        }

        val normAllow = allowedForeignConfigs.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        val hits = ArrayList<ForeignMixinHit>()

        for ((cfgName, rawTargets) in configTargets) {
            if (cfgName in OWN_MIXIN_CONFIGS) continue
            val matched = rawTargets
                .filter { t -> PROTECTED_PREFIXES.any { p -> t.startsWith(p) } }
                .map { it.replace('/', '.') }
                .distinct()
                .sorted()
            if (matched.isNotEmpty()) {
                val allowed = cfgName.trim().lowercase(Locale.ROOT) in normAllow || "*" in normAllow
                hits.add(ForeignMixinHit(cfgName, matched, allowed))
            }
        }

        val syntheticMap = scanSyntheticMethods(guardedClasses)
        val report = MixinAuditReport(
            probeReady = true,
            ownBaselineTargetsCount = ownTargets.size,
            foreignHits = hits.sortedBy { it.configName },
            syntheticMethodFindings = syntheticMap
        )
        latestReport = report

        if (strictFailFast && report.unapprovedHits.isNotEmpty()) {
            val summary = report.unapprovedHits.joinToString("; ") { "${it.configName} -> ${it.matchedTargets}" }
            throw SecurityException(
                "[EpiphyBus] Strict foreign Mixin guard rejected external Mixin targeting core/bus/api: $summary " +
                    "(add to -D$ALLOW_FOREIGN_MIXIN_PROP=<config> if intentional)"
            )
        }
        return report
    }

    /**
     * 在 Mixin `prepare()` 完成后采集当前运行时的 `Mixins.getConfigs()` 并运行审计。
     */
    fun runLiveMixinAudit(guardedClasses: List<Class<*>>): MixinAuditReport {
        val snapshot = LinkedHashMap<String, Collection<String>>()
        try {
            val configs: Set<Config> = Mixins.getConfigs()
            for (cfg in configs) {
                val name = cfg.name ?: continue
                val inner = cfg.config
                val targets: Collection<String> = runCatching { inner.targets }.getOrDefault(emptyList())
                snapshot[name] = targets
            }
        } catch (ex: Throwable) {
            val failed = MixinAuditReport(
                probeReady = false,
                ownBaselineTargetsCount = 0,
                foreignHits = emptyList(),
                syntheticMethodFindings = scanSyntheticMethods(guardedClasses),
                errorNote = "Failed to inspect Mixins.getConfigs(): ${ex.message ?: ex::class.java.simpleName}"
            )
            latestReport = failed
            return failed
        }
        return evaluateConfigTargetsSnapshot(
            configTargets = snapshot,
            guardedClasses = guardedClasses
        )
    }

    fun scanSyntheticMethods(classes: List<Class<*>>): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        for (cls in classes) {
            val found = cls.declaredMethods
                .map { it.name }
                .filter { mName -> SYNTHETIC_MIXIN_METHOD_PREFIXES.any { mName.startsWith(it) } }
                .sorted()
            if (found.isNotEmpty()) {
                out[cls.name] = found
            }
        }
        return out
    }
}
