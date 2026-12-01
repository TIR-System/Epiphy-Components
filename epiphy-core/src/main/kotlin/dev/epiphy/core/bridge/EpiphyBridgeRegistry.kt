// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.bridge

import dev.epiphy.api.bridge.AcceleratorDomain
import dev.epiphy.api.bus.CapabilityAction
import dev.epiphy.api.bus.CapabilityAvailability
import dev.epiphy.api.bus.CapabilityAvailabilityPolicy
import dev.epiphy.api.bus.ControlBusHolder
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.v7.V7Capability
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.kernel.CoreKernelBridge
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.fml.ModList
import net.minecraftforge.fml.loading.FMLEnvironment
import java.util.concurrent.ConcurrentHashMap

/**
 * 原生核心 (`src/main`) 与可选脚本桥接层 (`src/compat`) 之间的零第三方依赖解耦注册中心。
 *
 * - 基础设施底座与各独立视听子模块在初始化时向本中心注册受控门面与加速算子；
 * - 已知加速域由 [AcceleratorDomain] 统一描述其所属 `ownerModId` 与运行端约束：
 *   - 强依赖调用方应使用 [requireAccelerator]，在缺失对应模块或误在专用服务端调用时直接抛出可读诊断异常；
 *   - 需要降级的调用方可使用 [getAccelerator]（返回 `null`），并在首次命中已知缺失域时输出一次性 `warnOnce` 提示。
 *
 * 已知边界：
 * - 在标准 `core-bus` 受控模式下，外部直取底层可变引擎引用（[getExternalAccelerator] / [requireExternalAccelerator]）默认关闭，仅在 `core-lite` 或显式附带 `-Depiphy.devMode=true` 调试参数时开放。
 */
object EpiphyBridgeRegistry {
    @Volatile
    var coreVersion: String = "0.0.0"
        private set

    @Volatile
    var mixinBoosterActive: Boolean = false
        private set

    private val globalExports = ConcurrentHashMap<String, Any>()
    private val accelerators = ConcurrentHashMap<String, Any>()

    @Volatile
    var onGlobalExportRegistered: ((String, Any) -> Unit)? = null

    /** 供无头单元测试覆盖模组安装探测；生产环境下保持为 null，默认查询 Forge `ModList`。 */
    @Volatile
    internal var modLoadedProbeForTest: ((String) -> Boolean)? = null

    /** 供无头单元测试覆盖当前运行端（true = 客户端）；生产环境下保持为 null，默认查询 `FMLEnvironment.dist`。 */
    @Volatile
    internal var isClientDistForTest: (() -> Boolean)? = null

    fun markCoreBootstrapped(version: String, boosterActive: Boolean) {
        coreVersion = version
        mixinBoosterActive = boosterActive
    }

    /**
     * 注册将直接挂载至 KubeJS `global.<name>` 与顶层绑定的原生模块门面。
     */
    fun registerGlobalComponent(name: String, facade: Any, vararg officialAliases: String) {
        require(officialAliases.size <= 2) {
            "Component '$name' may declare at most 2 official aliases, got ${officialAliases.toList()}"
        }
        globalExports[name] = facade
        onGlobalExportRegistered?.invoke(name, facade)
        for (alias in officialAliases) {
            if (alias.isNotBlank()) {
                globalExports[alias] = facade
                onGlobalExportRegistered?.invoke(alias, facade)
            }
        }
    }

    /**
     * 使用强类型 [AcceleratorDomain] 注册原生加速算子后端。
     */
    fun registerAccelerator(domain: AcceleratorDomain, backend: Any) {
        accelerators[domain.domainId] = backend
    }

    /**
     * 注册供 KubeJS 视听脚本按需调用的原生高性能加速算子后端（兼容外部扩展自定义域名）。
     */
    fun registerAccelerator(domain: String, backend: Any) {
        require(domain.isNotBlank()) { "Accelerator domain must not be blank" }
        accelerators[domain.trim()] = backend
    }

    private fun requireJUnitTestStack() {
        val inJUnit = StackWalker.getInstance().walk { frames ->
            frames.anyMatch { it.className.startsWith("org.junit.") }
        }
        if (!inJUnit) {
            throw SecurityException("Test-only bridge hook invoked outside JUnit test runner")
        }
    }

    fun setClientDistOverrideForTest(probe: (() -> Boolean)?) {
        requireJUnitTestStack()
        isClientDistForTest = probe
    }

    /**
     * 供单元测试清理临时注册域；生产环境调用将被 JUnit 栈门禁拦截。
     */
    fun unregisterAcceleratorForTest(domain: String) {
        requireJUnitTestStack()
        accelerators.remove(domain.trim())
    }

    fun isClientDist(): Boolean {
        val override = isClientDistForTest
        if (override != null) return override.invoke()
        return runCatching { FMLEnvironment.dist == Dist.CLIENT }.getOrDefault(false)
    }

    fun isModLoaded(modId: String): Boolean {
        val clean = V7Capability.normalizeId(modId)
        if (clean.isEmpty()) return false
        val override = modLoadedProbeForTest
        if (override != null) return override.invoke(clean)
        if (EpiphyModuleRegistry.isLoaded(clean)) return true
        return runCatching { ModList.get()?.isLoaded(clean) == true }.getOrDefault(false)
    }

    /**
     * 联动 [EpiphyModuleRegistry]（静态能力声明）、[EpiphyBridgeRegistry]（底层加速域实例）与
     * [EpiphyRuntime.v7Runtime]（V7 能力执行器），全链路经 [V7Capability.normalizeId] 统一规范化大小写，
     * 避免查询 V7 业务能力时误查底层 `accelerators` 表。
     */
    @JvmOverloads
    fun checkCapabilityAvailability(domainId: String, requiredMajor: Int? = null): CapabilityAvailability {
        val norm = V7Capability.normalizeId(domainId)
        if (norm.isEmpty()) return CapabilityAvailability.MODULE_MISSING

        val knownAccel = AcceleratorDomain.findById(norm)
        val knownV7 = V7Capability.findById(norm)
        val isClientOnly = (knownAccel?.clientOnly == true) || (knownV7?.clientOnly == true)
        if (isClientOnly && !isClientDist()) {
            return CapabilityAvailability.CLIENT_ONLY_ON_SERVER
        }

        val supported = EpiphyModuleRegistry.supportedMajors(norm)
        if (requiredMajor != null && supported.isNotEmpty() && requiredMajor !in supported) {
            return CapabilityAvailability.VERSION_MISMATCH
        }

        // 1. V7 业务能力域：检查 V7ProgramRuntime 是否挂载执行器（presetOnly 能力只需模块声明支持）
        if (knownV7 != null || EpiphyRuntime.v7Runtime.hasExecutor(norm)) {
            if (knownV7?.presetOnly == true) {
                return if (supported.isNotEmpty()) CapabilityAvailability.AVAILABLE else CapabilityAvailability.MODULE_MISSING
            }
            if (EpiphyRuntime.v7Runtime.hasExecutor(norm)) {
                return CapabilityAvailability.AVAILABLE
            }
            val providerLoaded = EpiphyModuleRegistry.findProviderModule(norm) != null ||
                (knownV7 != null && isModLoaded(knownV7.ownerModId))
            return if (providerLoaded) CapabilityAvailability.EXECUTOR_NOT_REGISTERED else CapabilityAvailability.MODULE_MISSING
        }

        // 2. 底层加速域：大小写不敏感匹配 accelerators 表
        val hasAccel = accelerators.keys.any { V7Capability.normalizeId(it) == norm }
        if (hasAccel) {
            return CapabilityAvailability.AVAILABLE
        }
        val provider = EpiphyModuleRegistry.findProviderModule(norm)
        if (provider != null || (knownAccel != null && isModLoaded(knownAccel.ownerModId))) {
            return CapabilityAvailability.NOT_BOOTSTRAPPED
        }
        return CapabilityAvailability.MODULE_MISSING
    }

    fun getAccelerator(domain: AcceleratorDomain): Any? = getAccelerator(domain.domainId)

    fun getAccelerator(domain: String): Any? {
        val clean = domain.trim()
        val availability = checkCapabilityAvailability(clean)
        val action = CapabilityAvailabilityPolicy.resolveAction(availability, strictRequired = false)
        if (action == CapabilityAction.PROCEED) {
            accelerators[clean]?.let { return it }
            accelerators.entries.firstOrNull { V7Capability.normalizeId(it.key) == V7Capability.normalizeId(clean) }
                ?.value?.let { return it }
        }
        if (action == CapabilityAction.DEGRADE || action == CapabilityAction.FAIL) {
            val known = AcceleratorDomain.findById(clean)
            if (known != null) {
                runCatching {
                    EpiphyRuntime.ensureInitialized()
                    EpiphyRuntime.logEngine.warnOnce(
                        "EpiphyBridge",
                        "missing_accel:$clean:${availability.name}",
                        buildMissingAcceleratorMessage(clean, known)
                    )
                }
            }
        }
        return null
    }

    /**
     * 强依赖获取指定域；按六态处置矩阵在非 `AVAILABLE` 时直接抛出包含所属 `modId`、运行端与当前状态的诊断异常。
     */
    fun requireAccelerator(domain: AcceleratorDomain): Any = requireAccelerator(domain.domainId)

    fun requireAccelerator(domain: String): Any {
        val clean = domain.trim()
        val availability = checkCapabilityAvailability(clean)
        val action = CapabilityAvailabilityPolicy.resolveAction(availability, strictRequired = true)
        if (action == CapabilityAction.PROCEED) {
            accelerators[clean]?.let { return it }
            accelerators.entries.firstOrNull { V7Capability.normalizeId(it.key) == V7Capability.normalizeId(clean) }
                ?.value?.let { return it }
        }
        val known = AcceleratorDomain.findById(clean)
        throw IllegalStateException("${buildMissingAcceleratorMessage(clean, known)} [availability=${availability.name}]")
    }

    /**
     * 面向外部脚本网关（`EpiphyNative`）的受控加速域获取入口：
     * - 在 `core-lite` 或显式附带 `-Depiphy.devMode=true` 时允许获取；
     * - 在标准 `core-bus` 受控模式下默认关闭裸实例引用直取，返回 `null` 并记录一次性治理说明。
     */
    fun getExternalAccelerator(domain: AcceleratorDomain): Any? = getExternalAccelerator(domain.domainId)

    fun getExternalAccelerator(domain: String): Any? {
        if (!isDirectExternalAccessPermitted()) {
            val clean = domain.trim()
            runCatching {
                EpiphyRuntime.ensureInitialized()
                EpiphyRuntime.logEngine.warnOnce(
                    "EpiphyBusGate",
                    "blocked_direct_get:$clean",
                    "[EpiphyBus] Direct engine reference getter for '$clean' is disabled by default under governed 'core-bus'. " +
                        "Submit declarative requests via ControlBus/V7 APIs, or pass JVM flag '-D${CoreKernelBridge.DEV_MODE_JVM_PROPERTY}=true' for local debugging."
                )
            }
            return null
        }
        return getAccelerator(domain)
    }

    fun requireExternalAccelerator(domain: AcceleratorDomain): Any = requireExternalAccelerator(domain.domainId)

    fun requireExternalAccelerator(domain: String): Any {
        if (!isDirectExternalAccessPermitted()) {
            throw SecurityException(
                "[EpiphyBus] Direct engine reference '${domain.trim()}' is disabled under governed 'core-bus'. " +
                    "Use governed V7/ControlBus APIs, or pass JVM flag '-D${CoreKernelBridge.DEV_MODE_JVM_PROPERTY}=true' in local dev environments."
            )
        }
        return requireAccelerator(domain)
    }

    fun isDirectExternalAccessPermitted(): Boolean {
        val bus = ControlBusHolder.currentOrNull()
        return bus?.isDirectEngineAccessAllowed ?: CoreKernelBridge.isDevModeJvmFlagEnabled()
    }

    fun hasAccelerator(domain: AcceleratorDomain): Boolean = hasAccelerator(domain.domainId)

    fun hasAccelerator(domain: String): Boolean = accelerators.containsKey(domain.trim())

    fun listAccelerators(): Set<String> = accelerators.keys.toSortedSet()

    fun getModuleDiagnostics(): Map<String, Any> {
        val clientDist = isClientDist()
        val loadedModules = AcceleratorDomain.allKnownOwnerModIds()
            .filter { isModLoaded(it) }
            .sorted()
        val missingDomains = AcceleratorDomain.entries
            .filter { !accelerators.containsKey(it.domainId) }
            .map { d ->
                linkedMapOf<String, Any>(
                    "domain" to d.domainId,
                    "ownerModId" to d.ownerModId,
                    "ownerModLoaded" to isModLoaded(d.ownerModId),
                    "clientOnly" to d.clientOnly,
                    "summary" to d.summary
                )
            }
        return linkedMapOf(
            "coreVersion" to coreVersion,
            "dist" to if (clientDist) "CLIENT" else "DEDICATED_SERVER",
            "loadedEpiphyModules" to loadedModules,
            "activeAccelerators" to listAccelerators().toList(),
            "missingKnownDomains" to missingDomains
        )
    }

    fun buildMissingAcceleratorMessage(domainId: String, known: AcceleratorDomain? = AcceleratorDomain.findById(domainId)): String {
        val active = listAccelerators()
        val clientDist = isClientDist()
        if (known == null) {
            return "[EpiphyNative] Accelerator domain '$domainId' is not registered (unknown domain). " +
                "Check spelling or install the provider module. Active accelerators: $active"
        }
        if (known.clientOnly && !clientDist) {
            return "[EpiphyNative] Accelerator '${known.domainId}' (${known.summary}) is client-only " +
                "and cannot be accessed on Dedicated Server. Guard your script with client-side checks."
        }
        val modLoaded = isModLoaded(known.ownerModId)
        val reason = if (!modLoaded) {
            "required mod '${known.ownerModId}' is NOT installed"
        } else {
            "mod '${known.ownerModId}' is loaded, but its client bootstrap has not registered '${known.domainId}' yet"
        }
        return "[EpiphyNative] Accelerator '${known.domainId}' (${known.summary}) is unavailable: $reason. " +
            "Active accelerators: $active"
    }

    fun snapshotGlobalComponents(): Map<String, Any> = HashMap(globalExports)
}
