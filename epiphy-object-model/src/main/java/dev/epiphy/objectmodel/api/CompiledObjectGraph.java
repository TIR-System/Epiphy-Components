// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 冷路径类间继承与连接关系图编译结果快照。
 *
 * <p>已知边界：为不可变冷路径编译快照，供诊断导出、拓扑检视与外围查询使用，不包含热路径字节码槽位引用。</p>
 */
public final class CompiledObjectGraph {

    public static final CompiledObjectGraph EMPTY = new CompiledObjectGraph(Collections.emptyMap());

    private final Map<String, CompiledObjectNode> nodes;
    private final Map<String, CompiledObjectNode> normalizedLookup;

    public CompiledObjectGraph() {
        this(Collections.emptyMap());
    }

    public CompiledObjectGraph(Map<String, CompiledObjectNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            this.nodes = Collections.emptyMap();
            this.normalizedLookup = Collections.emptyMap();
        } else {
            Map<String, CompiledObjectNode> rawCopy = new LinkedHashMap<>(nodes.size());
            Map<String, CompiledObjectNode> normCopy = new LinkedHashMap<>(nodes.size());
            for (Map.Entry<String, CompiledObjectNode> e : nodes.entrySet()) {
                rawCopy.put(e.getKey(), e.getValue());
                normCopy.put(e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue());
            }
            this.nodes = Collections.unmodifiableMap(rawCopy);
            this.normalizedLookup = Collections.unmodifiableMap(normCopy);
        }
    }

    public Map<String, CompiledObjectNode> nodes() {
        return nodes;
    }

    public CompiledObjectNode nodeOf(String objectId) {
        if (objectId == null) {
            return null;
        }
        return normalizedLookup.get(objectId.trim().toLowerCase(Locale.ROOT));
    }

    public List<String> parentsOf(String objectId) {
        CompiledObjectNode node = nodeOf(objectId);
        return node != null ? node.resolvedParents() : List.of();
    }

    public List<String> ancestorsOf(String objectId) {
        CompiledObjectNode node = nodeOf(objectId);
        return node != null ? node.linearizedAncestors() : List.of();
    }

    public Map<String, Object> fieldsOf(String objectId) {
        CompiledObjectNode node = nodeOf(objectId);
        return node != null ? node.flattenedFields() : Collections.emptyMap();
    }

    public Set<String> linksOf(String objectId, String relationType) {
        CompiledObjectNode node = nodeOf(objectId);
        if (node == null) {
            return Collections.emptySet();
        }
        String normRel = (relationType == null || relationType.isBlank())
                ? "link"
                : relationType.trim().toLowerCase(Locale.ROOT);
        Set<String> set = node.outgoingLinks().get(normRel);
        return set != null ? set : Collections.emptySet();
    }

    public Set<String> linksOf(String objectId) {
        return linksOf(objectId, "link");
    }
}
