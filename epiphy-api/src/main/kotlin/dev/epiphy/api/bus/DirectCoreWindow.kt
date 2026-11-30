// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.bus

import java.util.concurrent.atomic.AtomicInteger

/**
 * 允许通过跨阶层特权直连窗口（[DirectCoreWindow]）受控访问的核心底层原语类别。
 */
enum class CorePrimitiveTarget(val id: String, val clientOnly: Boolean) {
    /** 客户端核心着色器与 Uniform 只读查询视图。 */
    SHADER_READ("core.shader_read", clientOnly = true),

    /** 统一单调帧同步时钟只读视图。 */
    FRAME_CLOCK("core.frame_clock", clientOnly = false),

    /** 五元组遥测环形槽纳秒样本写入视图。 */
    TELEMETRY_WRITE("core.telemetry_write", clientOnly = false)
}

/**
 * 所有跨阶层特权窄视图的非泛型密封基接口。
 *
 * 设计目的：禁止在窗口窄视图接口上再声明二阶类型参数，避免 JVM 泛型桥接方法将参数或基本类型返回值退化擦除为 `Object`。
 */
sealed interface CoreWindowFacet

interface CoreShaderReadView : CoreWindowFacet {
    fun hasShader(shaderId: String): Boolean
    fun resolveShaderHandle(shaderId: String): Any?
    fun registeredShaderIds(): Set<String>
}

interface CoreFrameClockView : CoreWindowFacet {
    fun nowNano(): Long
    fun elapsedMillis(): Double
}

interface CoreTelemetryWriteView : CoreWindowFacet {
    fun recordSampleNanos(channelId: String, durationNanos: Long)
}

/**
 * 按「具体功能需求」提交的跨阶层特权窗口申请单。
 *
 * 准入约束：
 * - [featureId]、[ownerModuleId] 与 [reason] 均必填非空（缺少显式原因说明时直接抛异常拒绝）；
 * - 控制总线在签发窗口时强制将上述字段与分配的 `epoch` 写入正式审计日志。
 */
data class WindowRequest(
    val featureId: String,
    val ownerModuleId: String,
    val targetPrimitive: CorePrimitiveTarget,
    val reason: String
) {
    init {
        require(featureId.isNotBlank()) { "WindowRequest.featureId must not be blank" }
        require(ownerModuleId.isNotBlank()) { "WindowRequest.ownerModuleId must not be blank" }
        require(reason.trim().length >= 4) {
            "WindowRequest.reason for feature '$featureId' must provide a non-blank explicit justification"
        }
    }
}

class RevokedCoreWindowException(message: String) : IllegalStateException(message)

/**
 * 跨阶层特权直连窗口封装器（带单调世代号即时夺权保护与无装箱内联热路径）。
 *
 * 防绕过机制与已知边界：
 * - 内部持有的窄视图引用 `rawFacet` 为 `private` 且受限于非泛型 [CoreWindowFacet] 子接口，不提供任何返回底层裸对象的公开 getter，防止调用方把底层视图缓存在外部字段中逃逸校验；
 * - [access] 与顶层扩展 `ControlBusSpi.withDirectCore` 均为真 `inline` 方法，编译期直接展开为一次无锁整型比对（`grantedEpoch == epochSlot.get()`）与窄视图直调，避免 `Function1` 闭包分配与基本类型返回值装箱退化；
 * - 已知边界：若调用方在单次 [access] 闭包执行中途阻塞等待，世代号递增仅能阻断下一次进入 [access]，不会强行中断已在栈上执行中的当前方法帧。
 */
class DirectCoreWindow<F : CoreWindowFacet>(
    val featureId: String,
    val ownerModuleId: String,
    val targetPrimitive: CorePrimitiveTarget,
    val reason: String,
    val grantedEpoch: Int,
    private val epochSlot: AtomicInteger,
    private val rawFacet: F
) {
    val isActive: Boolean
        get() = grantedEpoch == epochSlot.get()

    /**
     * 在核验当前世代号有效的前提下内联执行受限窄视图操作；若已被总线吊销则立即抛出 [RevokedCoreWindowException]。
     */
    inline fun <R> access(block: (F) -> R): R {
        val facade = verifyAndAcquireInternal()
        return block(facade)
    }

    /**
     * 在核验当前世代号有效的前提下内联执行受限窄视图操作；若已被总线吊销则安全返回 `null`。
     */
    inline fun <R> accessOrNull(block: (F) -> R): R? {
        val facade = tryAcquireInternal() ?: return null
        return block(facade)
    }

    @PublishedApi
    internal fun verifyAndAcquireInternal(): F {
        val current = epochSlot.get()
        if (grantedEpoch != current) {
            throw RevokedCoreWindowException(
                "DirectCoreWindow for feature '$featureId' (owner='$ownerModuleId', target='${targetPrimitive.id}') " +
                    "was revoked: grantedEpoch=$grantedEpoch, currentEpoch=$current"
            )
        }
        return rawFacet
    }

    @PublishedApi
    internal fun tryAcquireInternal(): F? =
        if (grantedEpoch == epochSlot.get()) rawFacet else null
}
