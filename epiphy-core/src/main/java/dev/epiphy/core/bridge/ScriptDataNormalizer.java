// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.bridge;

import dev.epiphy.api.v7.PureDataGuard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 脚本跨界数据物化工具（归属 `epiphy-core` 桥接层，仅在脚本门面边界使用，保持上游 `:epiphy-api` 的 `PureDataGuard` 零脚本引擎感知）。
 *
 * <p>工作机制：
 * - 在脚本（如 KubeJS / Rhino）向原生门面传入纯数据 `Map` / `List` 时，仅将脚本引擎惰性字符串拼接类型（如 `*.ConsString`）
 *   物化为不可变 {@link String}；其余任意非原语或活体对象原样保留，交由上游 {@link PureDataGuard#assertPureDataTree} 严格拦截。
 *
 * <p>已知边界：
 * - 递归深度与 {@link PureDataGuard#MAX_TREE_DEPTH} 对齐（超过上限时原样返回，由下游校验抛出异常）；
 * - 仅用于跨脚本门面边界，原生 Java/Kotlin 内部路径不应调用本类。
 */
public final class ScriptDataNormalizer {

    private ScriptDataNormalizer() {}

    public static boolean isLazyScriptString(Object value) {
        if (value == null || value instanceof String) return false;
        if (!(value instanceof CharSequence)) return false;
        String cls = value.getClass().getName();
        return cls.endsWith(".ConsString");
    }

    public static Object materializeValue(Object node) {
        return materializeValue(node, 0);
    }

    public static Map<Object, Object> materializeMap(Map<?, ?> raw) {
        if (raw == null) return null;
        return materializeMapInternal(raw, 0);
    }

    public static Map<String, Object> materializeStringMap(Map<?, ?> raw) {
        if (raw == null) return null;
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() == null) continue;
            String k = e.getKey() instanceof String s ? s : e.getKey().toString();
            out.put(k, materializeValue(e.getValue(), 1));
        }
        return out;
    }

    public static List<Object> materializeList(List<?> raw) {
        if (raw == null) return null;
        List<Object> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            out.add(materializeValue(item, 1));
        }
        return out;
    }

    private static Map<Object, Object> materializeMapInternal(Map<?, ?> raw, int depth) {
        if (depth > PureDataGuard.MAX_TREE_DEPTH) {
            Map<Object, Object> passthrough = new LinkedHashMap<>(raw.size());
            passthrough.putAll(raw);
            return passthrough;
        }
        Map<Object, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            Object k = isLazyScriptString(e.getKey()) ? e.getKey().toString() : e.getKey();
            Object v = materializeValue(e.getValue(), depth + 1);
            out.put(k, v);
        }
        return out;
    }

    private static Object materializeValue(Object node, int depth) {
        if (node == null || depth > PureDataGuard.MAX_TREE_DEPTH) {
            return node;
        }
        if (isLazyScriptString(node)) {
            return node.toString();
        }
        if (node instanceof Map<?, ?> map) {
            return materializeMapInternal(map, depth + 1);
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(materializeValue(item, depth + 1));
            }
            return out;
        }
        if (node instanceof Object[] arr) {
            Object[] out = new Object[arr.length];
            for (int i = 0; i < arr.length; i++) {
                out[i] = materializeValue(arr[i], depth + 1);
            }
            return out;
        }
        return node;
    }
}
