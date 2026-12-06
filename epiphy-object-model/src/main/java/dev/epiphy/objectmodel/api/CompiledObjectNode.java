// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 冷路径对象关系图编译产出的单节点静态快照。
 *
 * <p>已知边界：所有集合字段在构造时完成防御性不可变复制；字段值仅保留编译期声明的纯数据视图，不支持运行期原地修改。</p>
 */
public record CompiledObjectNode(
        String objectId,
        List<String> resolvedParents,
        List<String> linearizedAncestors,
        Map<String, Object> flattenedFields,
        Map<String, Set<String>> outgoingLinks
) {
    public CompiledObjectNode {
        Objects.requireNonNull(objectId, "objectId");
        resolvedParents = resolvedParents == null ? List.of() : List.copyOf(resolvedParents);
        linearizedAncestors = linearizedAncestors == null ? List.of() : List.copyOf(linearizedAncestors);
        flattenedFields = flattenedFields == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(flattenedFields));
        if (outgoingLinks == null || outgoingLinks.isEmpty()) {
            outgoingLinks = Collections.emptyMap();
        } else {
            Map<String, Set<String>> copy = new LinkedHashMap<>(outgoingLinks.size());
            for (Map.Entry<String, Set<String>> e : outgoingLinks.entrySet()) {
                Set<String> targets = e.getValue();
                copy.put(
                        e.getKey(),
                        targets == null || targets.isEmpty()
                                ? Collections.emptySet()
                                : Collections.unmodifiableSet(new LinkedHashSet<>(targets))
                );
            }
            outgoingLinks = Collections.unmodifiableMap(copy);
        }
    }
}
