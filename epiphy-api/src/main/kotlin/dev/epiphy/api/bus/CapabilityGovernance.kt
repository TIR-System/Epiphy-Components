// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.bus

/**
 * 能力与加速域的六态可用性探针结果（单一真值源，供 `epiphy-core`、`epiphy-bus` 与下游调用方统一消费）。
 *
 * 已知边界：
 * - 状态反映查询时刻当前 JVM 运行端与注册表的即时快照；在模块异步引导尚未结束时可能返回 [NOT_BOOTSTRAPPED] 或 [EXECUTOR_NOT_REGISTERED]。
 */
enum class CapabilityAvailability {
    /** 模块已加载、主版本匹配且执行器或加速后端已就绪。 */
    AVAILABLE,

    /** 提供该能力的子模组未安装。 */
    MODULE_MISSING,

    /** 在专用服务端（Dedicated Server）上触达了客户端专属视听能力。 */
    CLIENT_ONLY_ON_SERVER,

    /** 所属子模组已加载，但其运行期引导尚未注册底层加速后端。 */
    NOT_BOOTSTRAPPED,

    /** 所属子模组已加载，但尚未向总线/运行时注册对应的 V7 能力执行器。 */
    EXECUTOR_NOT_REGISTERED,

    /** 请求的契约主版本 `@major` 不在当前已安装模块声明支持的主版本集合内。 */
    VERSION_MISMATCH
}

/**
 * 调用方针对 [CapabilityAvailability] 六态的标准处置行为（对应架构推荐书 §4.2 第 3 节）。
 */
enum class CapabilityAction {
    /** 校验通过，向下正常放行派发。 */
    PROCEED,

    /** 因运行端不匹配（如双端共用清单在服务端遇到客户端专属步骤）而安全跳过本步。 */
    SKIP_SIDE,

    /** 可选能力未安装或尚未就绪，走调用方降级回退分支并输出一次性提示。 */
    DEGRADE,

    /** 强依赖缺失、主版本不兼容或执行器未挂载，立即拒绝并输出可读错误。 */
    FAIL
}

/**
 * 「六态 ➔ 调用方行为」确定性处置决策器，消除各调用点手写零散分支。
 */
object CapabilityAvailabilityPolicy {

    /**
     * 根据探测出的 [availability]、是否为强依赖路径（[strictRequired]）以及是否为双端共享清单（[crossDistSharedManifest]），
     * 计算调用点应当执行的标准处置行为。
     */
    @JvmStatic
    @JvmOverloads
    fun resolveAction(
        availability: CapabilityAvailability,
        strictRequired: Boolean,
        crossDistSharedManifest: Boolean = false
    ): CapabilityAction = when (availability) {
        CapabilityAvailability.AVAILABLE -> CapabilityAction.PROCEED

        CapabilityAvailability.CLIENT_ONLY_ON_SERVER -> {
            if (!strictRequired || crossDistSharedManifest) {
                CapabilityAction.SKIP_SIDE
            } else {
                CapabilityAction.FAIL
            }
        }

        CapabilityAvailability.MODULE_MISSING -> {
            if (strictRequired) CapabilityAction.FAIL else CapabilityAction.DEGRADE
        }

        CapabilityAvailability.NOT_BOOTSTRAPPED -> {
            if (strictRequired) CapabilityAction.FAIL else CapabilityAction.DEGRADE
        }

        CapabilityAvailability.VERSION_MISMATCH -> CapabilityAction.FAIL

        CapabilityAvailability.EXECUTOR_NOT_REGISTERED -> CapabilityAction.FAIL
    }
}
