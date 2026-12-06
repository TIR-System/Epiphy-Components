// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMissingDepPolicy;
import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomRelationOp;
import dev.epiphy.objectmodel.api.EomRelationPatch;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 从键值映射或 {@code @EomNode} 注解字符串解析 {@link EomUnitSpec} 与冷模型补丁的纯 Java 17 编解码器。
 *
 * <p>已知边界：
 * <ul>
 *   <li>本编解码器不依赖任何外部模组或上层协议库，仅执行冷路径配置与注解字符串解析；</li>
 *   <li>{@code coldFields} 字符串条目按布尔、整型、浮点与字符串顺序尝试解析，复杂嵌套对象应通过 {@link #parseUnitFromMap} 传入。</li>
 * </ul>
 */
public final class EomV7Codec {

    private EomV7Codec() {}

    public static String normalizeIdentifier(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    public static EomPresetRedirect parsePresetRedirectSpec(String raw) {
        String text = raw.trim();
        int arrowIdx = text.indexOf("->");
        if (arrowIdx <= 0) {
            throw new IllegalArgumentException(
                    "Preset redirect '" + raw + "' must follow format 'domain:fromPresetId->toPresetId'"
            );
        }
        String left = text.substring(0, arrowIdx).trim();
        String toPreset = text.substring(arrowIdx + 2).trim();
        int colonIdx = left.indexOf(':');
        if (colonIdx <= 0 || toPreset.isEmpty()) {
            throw new IllegalArgumentException(
                    "Preset redirect '" + raw + "' must include non-blank domain and target preset (e.g. 'fx3d.material:old->new')"
            );
        }
        String domain = left.substring(0, colonIdx).trim();
        String fromPreset = left.substring(colonIdx + 1).trim();
        return new EomPresetRedirect(domain, fromPreset, toPreset);
    }

    public static Map.Entry<String, String> parseInjectionRedirectEntry(String raw) {
        String text = raw.trim();
        int arrowIdx = text.indexOf("->");
        if (arrowIdx <= 0) {
            throw new IllegalArgumentException(
                    "Injection redirect '" + raw + "' must follow format 'fromTargetPoint->toTargetPoint'"
            );
        }
        String fromTarget = text.substring(0, arrowIdx).trim();
        String toTarget = text.substring(arrowIdx + 2).trim();
        if (fromTarget.isEmpty() || toTarget.isEmpty()) {
            throw new IllegalArgumentException(
                    "Injection redirect '" + raw + "' must have non-blank source and target points"
            );
        }
        return new AbstractMap.SimpleImmutableEntry<>(fromTarget, toTarget);
    }

    public static void putInjectionRedirectEntry(String raw, Map<String, String> out) {
        Map.Entry<String, String> entry = parseInjectionRedirectEntry(raw);
        out.put(entry.getKey(), entry.getValue());
    }

    public static Map.Entry<String, Object> parseColdFieldEntry(String raw) {
        int eqIdx = raw.indexOf('=');
        if (eqIdx <= 0) {
            throw new IllegalArgumentException("Cold field entry '" + raw + "' must follow format 'key=value'");
        }
        String key = raw.substring(0, eqIdx).trim();
        String rawVal = raw.substring(eqIdx + 1).trim();
        Object parsed = parseScalarLiteral(rawVal);
        return new AbstractMap.SimpleImmutableEntry<>(key, parsed);
    }

    public static void putColdFieldEntry(String raw, Map<String, Object> out) {
        Map.Entry<String, Object> entry = parseColdFieldEntry(raw);
        out.put(entry.getKey(), entry.getValue());
    }

    private static Object parseScalarLiteral(String rawVal) {
        if ("null".equals(rawVal)) {
            return null;
        }
        if ("true".equalsIgnoreCase(rawVal)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(rawVal)) {
            return Boolean.FALSE;
        }
        try {
            long l = Long.parseLong(rawVal);
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                return (int) l;
            }
            return l;
        } catch (NumberFormatException ignored) {
        }
        try {
            return Double.parseDouble(rawVal);
        } catch (NumberFormatException ignored) {
        }
        return rawVal;
    }

    public static EomRelationPatch parseRelationPatchSpec(String raw) {
        String text = raw.trim();
        int firstColon = text.indexOf(':');
        if (firstColon <= 0) {
            throw new IllegalArgumentException(
                    "Relation patch '" + raw + "' must start with '<OP>:<spec>' "
                            + "(OP in ADD_PARENT|REMOVE_PARENT|REPLACE_PARENT|LINK_EDGE|UNLINK_EDGE)"
            );
        }
        String opName = text.substring(0, firstColon).trim().toUpperCase(Locale.ROOT);
        final EomRelationOp op;
        try {
            op = EomRelationOp.valueOf(opName);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unknown EomRelationOp '" + opName + "' in '" + raw + "'", ex);
        }
        String rest = text.substring(firstColon + 1).trim();
        int arrowIdx = rest.indexOf("->");
        if (arrowIdx <= 0) {
            throw new IllegalArgumentException("Relation patch '" + raw + "' must contain '->'");
        }

        return switch (op) {
            case ADD_PARENT, REMOVE_PARENT -> {
                String targetObj = rest.substring(0, arrowIdx).trim().toLowerCase(Locale.ROOT);
                String parentRef = rest.substring(arrowIdx + 2).trim().toLowerCase(Locale.ROOT);
                yield new EomRelationPatch(op, targetObj, parentRef);
            }
            case REPLACE_PARENT -> {
                String left = rest.substring(0, arrowIdx).trim();
                String newParent = rest.substring(arrowIdx + 2).trim().toLowerCase(Locale.ROOT);
                int lastSep = left.lastIndexOf(':');
                if (lastSep <= 0) {
                    throw new IllegalArgumentException(
                            "REPLACE_PARENT patch '" + raw + "' must follow 'REPLACE_PARENT:<targetObj>:<oldParent>-><newParent>'"
                    );
                }
                String targetObj = left.substring(0, lastSep).trim().toLowerCase(Locale.ROOT);
                String oldParent = left.substring(lastSep + 1).trim().toLowerCase(Locale.ROOT);
                yield new EomRelationPatch(op, targetObj, oldParent, newParent);
            }
            case LINK_EDGE, UNLINK_EDGE -> {
                String targetObj = rest.substring(0, arrowIdx).trim().toLowerCase(Locale.ROOT);
                String rhs = rest.substring(arrowIdx + 2).trim();
                int atIdx = rhs.lastIndexOf('@');
                String linkedObj = (atIdx > 0 ? rhs.substring(0, atIdx) : rhs).trim().toLowerCase(Locale.ROOT);
                String relTypeRaw = (atIdx > 0 ? rhs.substring(atIdx + 1) : "link").trim().toLowerCase(Locale.ROOT);
                String relType = relTypeRaw.isEmpty() ? "link" : relTypeRaw;
                yield new EomRelationPatch(op, targetObj, linkedObj, null, relType);
            }
        };
    }

    public static EomUnitSpec parseUnitFromMap(String defaultOwner, String rawId, Map<?, ?> raw) {
        Object ownerObj = raw.get("owner");
        String cleanOwner = normalizeIdentifier(ownerObj != null ? ownerObj.toString() : defaultOwner);
        if (cleanOwner.isEmpty()) {
            throw new IllegalArgumentException("EOM unit owner must not be blank");
        }
        String trimmedId = rawId.trim().toLowerCase(Locale.ROOT);
        String unitId = trimmedId.indexOf(':') >= 0 ? trimmedId : (cleanOwner + ":" + trimmedId);
        int colonPos = unitId.indexOf(':');
        String nsPrefix = unitId.substring(0, colonPos);
        if (!nsPrefix.equals(cleanOwner)) {
            throw new IllegalArgumentException(
                    "EOM unit '" + unitId + "' namespace must match owner '" + cleanOwner + "'"
            );
        }

        String targetPoint = stringOrEmpty(raw.get("targetPoint")).trim();
        EomScope scope = EomScope.parse(nullableString(raw.get("scope")));
        EomIntrusiveness intrusiveness = EomIntrusiveness.parse(nullableString(raw.get("intrusiveness")));
        int defaultPrio = (intrusiveness == EomIntrusiveness.REPLACE || intrusiveness == EomIntrusiveness.REWIRE) ? 0 : 10;
        Object rawPrio = raw.get("arbitrationPriority");
        int prio = (rawPrio instanceof Number num) ? num.intValue() : defaultPrio;

        List<String> parents = new ArrayList<>();
        if (raw.get("coldParents") instanceof Iterable<?> iter) {
            for (Object item : iter) {
                if (item != null) {
                    String s = item.toString().trim().toLowerCase(Locale.ROOT);
                    if (!s.isEmpty()) {
                        parents.add(s);
                    }
                }
            }
        }

        Map<String, Object> fieldsMap = new LinkedHashMap<>();
        if (raw.get("coldFields") instanceof Map<?, ?> cfMap) {
            for (Map.Entry<?, ?> e : cfMap.entrySet()) {
                if (e.getKey() != null) {
                    fieldsMap.put(e.getKey().toString(), sanitizePureColdValue(e.getValue(), 0));
                }
            }
        }

        List<EomPresetRedirect> presetRedirects = new ArrayList<>();
        Object rawPr = raw.get("presetRedirects");
        if (rawPr instanceof Iterable<?> prIter) {
            for (Object item : prIter) {
                if (item instanceof String s && !s.isBlank()) {
                    presetRedirects.add(parsePresetRedirectSpec(s));
                } else if (item instanceof Map<?, ?> m) {
                    String d = stringOrEmpty(m.get("domain")).trim();
                    String f = firstNonEmpty(m, "from", "fromPresetId");
                    String t = firstNonEmpty(m, "to", "toPresetId");
                    presetRedirects.add(new EomPresetRedirect(d, f, t));
                }
            }
        } else if (rawPr instanceof Map<?, ?> prMap) {
            for (Map.Entry<?, ?> e : prMap.entrySet()) {
                String left = stringOrEmpty(e.getKey()).trim();
                String to = stringOrEmpty(e.getValue()).trim();
                int cIdx = left.indexOf(':');
                if (cIdx > 0 && !to.isEmpty()) {
                    presetRedirects.add(new EomPresetRedirect(left.substring(0, cIdx), left.substring(cIdx + 1), to));
                }
            }
        }

        Map<String, String> injectionRedirects = new LinkedHashMap<>();
        Object rawIr = raw.get("injectionRedirects");
        if (rawIr instanceof Map<?, ?> irMap) {
            for (Map.Entry<?, ?> e : irMap.entrySet()) {
                String ks = stringOrEmpty(e.getKey()).trim();
                String vs = stringOrEmpty(e.getValue()).trim();
                if (!ks.isEmpty() && !vs.isEmpty()) {
                    injectionRedirects.put(ks, vs);
                }
            }
        } else if (rawIr instanceof Iterable<?> irIter) {
            for (Object item : irIter) {
                if (item instanceof String s && !s.isBlank()) {
                    putInjectionRedirectEntry(s, injectionRedirects);
                }
            }
        }

        List<EomRelationPatch> relationPatches = new ArrayList<>();
        if (raw.get("relationPatches") instanceof Iterable<?> rpIter) {
            for (Object item : rpIter) {
                if (item instanceof String s && !s.isBlank()) {
                    relationPatches.add(parseRelationPatchSpec(s));
                } else if (item instanceof Map<?, ?> m) {
                    String opStr = stringOrEmpty(m.get("op")).trim().toUpperCase(Locale.ROOT);
                    EomRelationOp op = EomRelationOp.valueOf(opStr);
                    String targetObj = firstNonEmpty(m, "targetObjectId", "target").toLowerCase(Locale.ROOT);
                    String primary = firstNonEmpty(m, "primaryRef", "parent", "to").toLowerCase(Locale.ROOT);
                    String secondary = firstNonEmptyOrNull(m, "secondaryRef", "newParent");
                    if (secondary != null) {
                        secondary = secondary.toLowerCase(Locale.ROOT);
                    }
                    String relType = firstNonEmptyOrNull(m, "relationType", "type");
                    relType = (relType == null || relType.isEmpty()) ? "link" : relType.toLowerCase(Locale.ROOT);
                    relationPatches.add(new EomRelationPatch(op, targetObj, primary, secondary, relType));
                }
            }
        }

        // 安全红线：外部不可信 Map 声明严禁伪造 HOST_BASELINE 最高主权层（仅内部 Java 宿主构建器可赋予）
        boolean isHost = false;

        return new EomUnitSpec(
                unitId,
                cleanOwner,
                targetPoint,
                scope,
                intrusiveness,
                prio,
                extractStringSet(raw.get("isolatedSlots"), false),
                extractStringSet(raw.get("sealedSlots"), false),
                extractStringSet(raw.get("touchedSlots"), false),
                nonEmptyOrNull(raw.get("exportTag")),
                extractStringSet(raw.get("optInTags"), false),
                extractStringSet(raw.get("targetModules"), true),
                extractStringSet(raw.get("deniedUnits"), true),
                extractStringSet(raw.get("deniedOwners"), true),
                nonEmptyOrNull(raw.get("exclusiveSlot")),
                extractStringSet(raw.get("replacesUnits"), true),
                extractStringSet(raw.get("conflictsWith"), true),
                extractStringSet(raw.get("before"), true),
                extractStringSet(raw.get("after"), true),
                extractStringSet(raw.get("around"), true),
                nonEmptyOrNull(raw.get("mergeGroup")),
                EomMissingDepPolicy.parse(nullableString(raw.get("onMissingDep"))),
                extractStringSet(raw.get("sharedStateKeys"), false),
                parents,
                fieldsMap,
                presetRedirects,
                injectionRedirects,
                relationPatches,
                isHost,
                null
        );
    }

    private static Set<String> extractStringSet(Object rawObj, boolean lowercase) {
        if (!(rawObj instanceof Iterable<?> iter)) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object item : iter) {
            if (item == null) {
                continue;
            }
            String s = item.toString().trim();
            if (!s.isEmpty()) {
                out.add(lowercase ? s.toLowerCase(Locale.ROOT) : s);
            }
        }
        return out;
    }

    private static Object sanitizePureColdValue(Object value, int depth) {
        if (depth > 8) {
            throw new IllegalArgumentException("EOM coldFields nesting depth exceeds limit (8)");
        }
        if (value == null || value instanceof String || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number num) {
            double d = num.doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite number rejected in EOM coldFields");
            }
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    copy.put(entry.getKey().toString(), sanitizePureColdValue(entry.getValue(), depth + 1));
                }
            }
            return java.util.Collections.unmodifiableMap(copy);
        }
        if (value instanceof Iterable<?> iter) {
            List<Object> copy = new ArrayList<>();
            for (Object elem : iter) {
                copy.add(sanitizePureColdValue(elem, depth + 1));
            }
            return java.util.Collections.unmodifiableList(copy);
        }
        throw new IllegalArgumentException(
                "Untrusted non-pure object '" + value.getClass().getName() + "' rejected in EOM coldFields"
        );
    }

    private static String nullableString(Object obj) {
        return obj != null ? obj.toString() : null;
    }

    private static String stringOrEmpty(Object obj) {
        return obj != null ? obj.toString() : "";
    }

    private static String nonEmptyOrNull(Object obj) {
        if (obj == null) {
            return null;
        }
        String t = obj.toString().trim();
        return t.isEmpty() ? null : t;
    }

    private static String firstNonEmpty(Map<?, ?> map, String... keys) {
        String val = firstNonEmptyOrNull(map, keys);
        return val != null ? val : "";
    }

    private static String firstNonEmptyOrNull(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object v = map.get(key);
            if (v != null) {
                String t = v.toString().trim();
                if (!t.isEmpty()) {
                    return t;
                }
            }
        }
        return null;
    }
}
