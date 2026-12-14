// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Map;

/**
 * 非线性 DAG 拓扑执行中用于归约同一 {@code mergeGroup} 多分支结果的函数式汇合器。
 *
 * <p>契约说明：{@code branchResults} 为当前汇合组各成员分支结果的只读不可变视图
 * （{@link java.util.Collections#unmodifiableMap(Map)}），直接调用 {@code put}/{@code remove}/{@code clear}
 * 会抛出 {@link UnsupportedOperationException}。若归约逻辑需要增删改键值，请先复制到可变映射
 * （例如 {@code new LinkedHashMap<>(branchResults)}）再操作。
 */
@FunctionalInterface
public interface EomMergeCombinator {
    Object merge(String groupName, Map<String, Object> branchResults);
}
