// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Map;

/**
 * 非线性 DAG 拓扑执行中用于归约同一 {@code mergeGroup} 多分支结果的函数式汇合器。
 */
@FunctionalInterface
public interface EomMergeCombinator {
    Object merge(String groupName, Map<String, Object> branchResults);
}
