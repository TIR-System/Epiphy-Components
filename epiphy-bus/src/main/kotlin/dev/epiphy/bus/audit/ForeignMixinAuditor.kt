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
        "epiphy_fx3d.mixins.json",
        "epiphy_audio.mixins.json"
    )

    private val PROTECTED_DOT_PREFIXES: List<String> = listOf(
        "dev.epiphy.core.",
        "dev.epiphy.bus.",
        "dev.epiphy.api.",
        "dev.epiphy.objectmodel."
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
        System.getProperty(STRICT_FOREIGN_MIXIN_PROP, "false").toBoolean()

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
                .map { it.replace('/', '.') }
                .filter { dotTarget -> PROTECTED_DOT_PREFIXES.any { p -> dotTarget.startsWith(p) } }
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
     * 在 Mixin `prepare()` 完成后采集当前运行时的 `Mixins.getConfigs()` 与活跃 `MixinProcessor` 已准备配置并运行审计。
     */
    fun runLiveMixinAudit(guardedClasses: List<Class<*>>): MixinAuditReport {
        val snapshot = LinkedHashMap<String, MutableSet<String>>()
        try {
            fun recordTargets(cfgName: String?, rawTargets: Collection<String>) {
                val clean = cfgName?.trim().orEmpty()
                if (clean.isEmpty()) return
                val bucket = snapshot.computeIfAbsent(clean) { LinkedHashSet() }
                for (t in rawTargets) {
                    if (t.isNotBlank()) bucket.add(t)
                }
            }

            fun extractTargetsFromMixinConfig(inner: Any?): Collection<String> {
                if (inner == null) return emptyList()
                val out = LinkedHashSet<String>()
                runCatching {
                    val m = inner.javaClass.getMethod("getTargets")
                    @Suppress("UNCHECKED_CAST")
                    val col = m.invoke(inner) as? Collection<*>
                    col?.forEach { it?.toString()?.let(out::add) }
                }
                if (out.isEmpty()) {
                    // MixinBooster / Fabric Mixin 下部分配置在目标应用后需直接读取 mixinMapping 键集
                    runCatching {
                        var cls: Class<*>? = inner.javaClass
                        while (cls != null) {
                            val f = runCatching { cls.getDeclaredField("mixinMapping") }.getOrNull()
                            if (f != null) {
                                f.isAccessible = true
                                val map = f.get(inner) as? Map<*, *>
                                map?.keys?.forEach { it?.toString()?.let(out::add) }
                                break
                            }
                            cls = cls.superclass
                        }
                    }
                }
                return out
            }

            // 1. 标准 Mixins.getConfigs()
            val configs: Set<Config> = Mixins.getConfigs()
            for (cfg in configs) {
                recordTargets(cfg.name, extractTargetsFromMixinConfig(cfg.config))
            }

            // 2. 补充从活跃 MixinTransformer -> processor -> configs 读取已由 MANIFEST.MF MixinConfigs 加载并 prepare 完成的配置
            runCatching {
                val env = org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment()
                val transformer = env?.activeTransformer
                if (transformer != null) {
                    var cls: Class<*>? = transformer.javaClass
                    var processor: Any? = null
                    while (cls != null && processor == null) {
                        val pf = runCatching { cls.getDeclaredField("processor") }.getOrNull()
                        if (pf != null) {
                            pf.isAccessible = true
                            processor = pf.get(transformer)
                        }
                        cls = cls.superclass
                    }
                    if (processor != null) {
                        var pCls: Class<*>? = processor.javaClass
                        var preparedList: Collection<*>? = null
                        while (pCls != null && preparedList == null) {
                            val cf = runCatching { pCls.getDeclaredField("configs") }.getOrNull()
                            if (cf != null) {
                                cf.isAccessible = true
                                preparedList = cf.get(processor) as? Collection<*>
                            }
                            pCls = pCls.superclass
                        }
                        preparedList?.forEach { rawCfg ->
                            if (rawCfg != null) {
                                val name = runCatching { rawCfg.javaClass.getMethod("getName").invoke(rawCfg)?.toString() }.getOrNull()
                                recordTargets(name, extractTargetsFromMixinConfig(rawCfg))
                            }
                        }
                    }
                }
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
