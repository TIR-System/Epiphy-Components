// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.bus.audit

import dev.epiphy.core.util.runCatchingNonFatal
import org.spongepowered.asm.mixin.MixinEnvironment
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.mixin.extensibility.IMixinConfig
import org.spongepowered.asm.mixin.transformer.Config
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * 准备完成后的 Mixin 配置反向审计器与关键仲裁类合成方法健康检查。
 *
 * 设计修正与已知边界（对应架构推荐书 §4.4）：
 * 1. **非空自检防静默空转**：`Config.getConfig().getTargets()` 在 `prepare()` 之前返回空集合；
 *    本审计器首先核验 Epiphy 自身已知配置（`epiphy.mixins.json`）的目标集合必须非空，若读到空集则立即标记
 *    `probeReady = false` 并记录告警（单测对空集输入强制断言报警，杜绝“0 行静默通过”）；
 * 2. **默认 `WARN` + `/epiphy debug` 披露 + `allowForeignMixin` 逃生舱**：
 *    外部 Mixin 配置命中 `dev.epiphy.(core|bus|api|objectmodel).*` 时，默认仅输出 `WARN` 审计日志并记录完整 `configName -> targets`
 *    供 `/epiphy debug` 查看，避免误伤整合包兼容补丁或玩家 `mixin.debug`；仅在显式开启 `-Depiphy.strictForeignMixin=true` 时抛阻断异常；
 * 3. **已知边界**：只收集 Mixin 环境已登记的配置和待处理队列。其他字节码转换器需要独立取证。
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

    internal val PROTECTED_DOT_PREFIXES: List<String> = listOf(
        "dev.epiphy.core.",
        "dev.epiphy.bus.",
        "dev.epiphy.api.",
        "dev.epiphy.objectmodel."
    )

    internal fun isProtectedCorePackage(dotTarget: String): Boolean =
        PROTECTED_DOT_PREFIXES.any { dotTarget.startsWith(it) }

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
     * 通过公开导出的 [IMixinConfig] 接口（或公开接口方法）提取目标类集合，避免在 Java 17/21/23 JPMS 命名模块下
     * 对包级私有实现类 `org.spongepowered.asm.mixin.transformer.MixinConfig` 发起反射调用触发 `IllegalAccessException` / `InaccessibleObjectException`。
     */
    internal fun extractTargetsFromMixinConfig(inner: Any?): Collection<String> {
        if (inner == null) return emptyList()
        val out = LinkedHashSet<String>()
        if (inner is IMixinConfig) {
            runCatchingNonFatal {
                inner.targets?.forEach { t ->
                    if (!t.isNullOrBlank()) out.add(t)
                }
            }
            if (out.isNotEmpty()) return out
        }

        // 若运行环境包装了非 IMixinConfig 代理对象，优先沿公开类或公开父接口分派 getTargets()，不对包级私有实现类直接反射 invoke
        runCatchingNonFatal {
            val candidateTypes = ArrayList<Class<*>>(4)
            var cur: Class<*>? = inner.javaClass
            while (cur != null) {
                if (Modifier.isPublic(cur.modifiers)) {
                    candidateTypes.add(cur)
                }
                for (itf in cur.interfaces) {
                    if (Modifier.isPublic(itf.modifiers)) {
                        candidateTypes.add(itf)
                    }
                }
                cur = cur.superclass
            }
            for (pubType in candidateTypes) {
                val m = runCatchingNonFatal { pubType.getMethod("getTargets") }.getOrNull() ?: continue
                val col = m.invoke(inner) as? Collection<*>
                col?.forEach { item ->
                    val s = item?.toString()
                    if (!s.isNullOrBlank()) out.add(s)
                }
                if (out.isNotEmpty()) break
            }
        }
        return out
    }

    /**
     * Mixin 从待处理队列移除已选中的配置，但每个环境仍保留已注册的名称。
     * 两种受支持的 Mixin 版本都按该名称从缓存返回同一个 Config，已准备的目标可以经公开接口读取。
     *
     * 说明：显式保留无参重载与带参重载（避免 Kotlin 默认参数 `$default` 抹除无参二进制签名导致增量编译 ABI 失配）。
     */
    @Synchronized
    internal fun readMixinConfigs(): List<IMixinConfig> = readMixinConfigs(true)

    @Synchronized
    @Suppress("DEPRECATION")
    internal fun readMixinConfigs(allowConfigCreate: Boolean): List<IMixinConfig> {
        val defaultEnvironment = MixinEnvironment.getDefaultEnvironment()
        val registered = listOf(
            MixinEnvironment.getEnvironment(MixinEnvironment.Phase.PREINIT),
            MixinEnvironment.getEnvironment(MixinEnvironment.Phase.INIT),
            defaultEnvironment,
            MixinEnvironment.getCurrentEnvironment()
        ).distinct().flatMap { it.mixinConfigs.toList() }
        return mergeRegisteredMixinConfigs(Mixins.getConfigs().map { it.config }, registered) { name ->
            if (allowConfigCreate) Config.create(name, defaultEnvironment)?.config else null
        }
    }

    internal fun mergeRegisteredMixinConfigs(
        queued: List<IMixinConfig>,
        registered: List<String>,
        resolveRegistered: (String) -> IMixinConfig?
    ): List<IMixinConfig> {
        val byName = queued.associateByTo(LinkedHashMap()) { it.name }
        for (name in registered.distinct()) {
            if (name !in byName) {
                resolveRegistered(name)?.let { byName[name] = it }
            }
        }
        return byName.values.toList()
    }

    /** 在 Mixin 准备目标后，从已注册配置采集宿主目标并运行审计。 */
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

            for (config in readMixinConfigs()) {
                recordTargets(config.name, extractTargetsFromMixinConfig(config))
            }
        } catch (ex: Exception) {
            val failed = MixinAuditReport(
                probeReady = false,
                ownBaselineTargetsCount = 0,
                foreignHits = emptyList(),
                syntheticMethodFindings = scanSyntheticMethods(guardedClasses),
                errorNote = "Failed to inspect registered Mixin configurations: ${ex.message ?: ex::class.java.simpleName}"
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
