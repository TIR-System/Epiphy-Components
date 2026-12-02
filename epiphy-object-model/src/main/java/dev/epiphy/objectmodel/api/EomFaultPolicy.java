// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

/**
 * 受管 {@link EomNode} 方法在运行期抛出未捕获异常时的节点级故障处置策略。
 */
public enum EomFaultPolicy {
    /** 捕获并记录异常，达到熔断阈值后关闭槽位并回退返回安全默认值（适用于独立副作用/修改器钩子）。 */
    SWALLOW_AND_FALLBACK,

    /** 递增节点异常计数（达阈值仍熔断后续调用），同时将本次异常原样向上抛出，避免掩盖破坏栈平衡的内部故障。 */
    RECORD_AND_RETHROW
}
