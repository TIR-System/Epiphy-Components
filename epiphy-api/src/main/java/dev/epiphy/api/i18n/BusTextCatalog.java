// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.i18n;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IllegalFormatException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 控制总线跨模块文本拼合与多语言查询目录（纯 Java 17 实现，零游戏与第三方序列化库依赖）。
 *
 * <p>设计目标：
 * <ol>
 *   <li>各模块（{@code epiphy-core}、{@code epiphy-bus}、{@code epiphy-surface2d}、{@code epiphy-fx3d} 等）在各自的
 *       {@code assets/<namespace>/lang/{en_us,zh_cn}.json} 中独立维护自身文本，消除将下游文案集中堆砌在上游核心模块造成的耦合；</li>
 *   <li>各模块初始化时向本目录登记自身的资源命名空间与类加载器，由控制总线统一拼合为跨模块查询表，支持按需懒加载其他语种、跨模块键冲突检测、按 {@code ownerModuleId} 原子卸载及基准缺键审计；</li>
 *   <li>同时服务于服务端按玩家客户端语种下发带回退文本的 {@code Component}、服务端控制台/日志格式化及无头单元测试。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>内置 JSON 解析器仅面向标准 Minecraft 语言文件（顶层为 {@code String -> String} 扁平键值对象），忽略非字符串嵌套值；</li>
 *   <li>当两个不同模块声明完全相同的翻译键时，保留先注册方的词条并将冲突记录至 {@link #conflictsSnapshot()}，不静默覆盖。</li>
 * </ul>
 */
public final class BusTextCatalog {

    public static final String BASELINE_LOCALE = "en_us";
    public static final String SIMPLIFIED_CHINESE_LOCALE = "zh_cn";

    private static final BusTextCatalog BOOTSTRAP_SHARED = new BusTextCatalog();

    public record RegisteredSource(String ownerModuleId, String resourceNamespace, ClassLoader classLoader) {}

    public record MergedEntry(String ownerModuleId, String template) {}

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<RegisteredSource>> sourcesByOwner = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, String>>> moduleLocaleTables = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, MergedEntry>> mergedByLocale = new ConcurrentHashMap<>();
    private final Set<String> loadedLocales = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<String> keyConflicts = new CopyOnWriteArrayList<>();

    public BusTextCatalog() {
        loadedLocales.add(BASELINE_LOCALE);
        loadedLocales.add(SIMPLIFIED_CHINESE_LOCALE);
    }

    /**
     * 返回进程级共享引导拼合表，确保在控制总线完成认领前后各模块注册的语言包处于同一拼合视图内。
     */
    public static BusTextCatalog sharedBootstrapCatalog() {
        return BOOTSTRAP_SHARED;
    }

    public static String normalizeLocale(String rawLocale) {
        if (rawLocale == null || rawLocale.isBlank()) {
            return systemLocaleCode();
        }
        String clean = rawLocale.trim().replace('-', '_').toLowerCase(Locale.ROOT);
        if (clean.startsWith("zh_hans")) {
            return SIMPLIFIED_CHINESE_LOCALE;
        }
        return clean;
    }

    public static String systemLocaleCode() {
        Locale def = Locale.getDefault();
        String lang = def.getLanguage().toLowerCase(Locale.ROOT);
        if ("zh".equals(lang)) {
            String country = def.getCountry().toLowerCase(Locale.ROOT);
            return ("tw".equals(country) || "hk".equals(country) || "mo".equals(country)) ? "zh_tw" : SIMPLIFIED_CHINESE_LOCALE;
        }
        return BASELINE_LOCALE;
    }

    /**
     * 注册单个模块自有的语言资源命名空间（自动拼合 {@code en_us} 与 {@code zh_cn}，并登记供其他语种按需加载）。
     */
    public int registerModuleResources(String ownerModuleId, String resourceNamespace, ClassLoader classLoader) {
        String owner = normalizeOwner(ownerModuleId);
        String ns = (resourceNamespace == null) ? "" : resourceNamespace.trim().toLowerCase(Locale.ROOT);
        if (owner.isEmpty() || ns.isEmpty() || classLoader == null) {
            throw new IllegalArgumentException("ownerModuleId, resourceNamespace, and classLoader must be non-empty");
        }
        RegisteredSource src = new RegisteredSource(owner, ns, classLoader);
        CopyOnWriteArrayList<RegisteredSource> list = sourcesByOwner.computeIfAbsent(owner, k -> new CopyOnWriteArrayList<>());
        boolean exists = false;
        for (RegisteredSource s : list) {
            if (s.resourceNamespace().equals(ns) && s.classLoader() == classLoader) {
                exists = true;
                break;
            }
        }
        if (!exists) {
            list.add(src);
        }

        int totalLoaded = 0;
        for (String loc : loadedLocales) {
            totalLoaded += loadAndMergeSourceForLocale(src, loc);
        }
        return totalLoaded;
    }

    /**
     * 直接向拼合表注入内存词条（供动态扩展组件或无头测试使用）。
     */
    public int registerDirectEntries(String ownerModuleId, String locale, Map<String, String> entries) {
        String owner = normalizeOwner(ownerModuleId);
        String loc = normalizeLocale(locale);
        if (owner.isEmpty() || entries == null || entries.isEmpty()) return 0;
        loadedLocales.add(loc);
        return mergeIntoCatalog(owner, loc, entries);
    }

    /**
     * 卸载指定模块贡献的全部本地化词条。
     */
    public int revokeOwner(String ownerModuleId) {
        String owner = normalizeOwner(ownerModuleId);
        if (owner.isEmpty()) return 0;
        sourcesByOwner.remove(owner);
        moduleLocaleTables.remove(owner);
        int removed = 0;
        for (ConcurrentHashMap<String, MergedEntry> table : mergedByLocale.values()) {
            var it = table.entrySet().iterator();
            while (it.hasNext()) {
                if (owner.equals(it.next().getValue().ownerModuleId())) {
                    it.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    public boolean hasKey(String key) {
        if (key == null || key.isEmpty()) return false;
        ConcurrentHashMap<String, MergedEntry> base = mergedByLocale.get(BASELINE_LOCALE);
        return base != null && base.containsKey(key);
    }

    public String translate(String locale, String key, Object... args) {
        if (key == null || key.isEmpty()) return "";
        String normLoc = normalizeLocale(locale);
        ensureLocaleLoaded(normLoc);

        String template = lookupRawTemplate(normLoc, key);
        if (template == null && !BASELINE_LOCALE.equals(normLoc)) {
            template = lookupRawTemplate(BASELINE_LOCALE, key);
        }
        if (template == null) {
            return key;
        }
        if (args == null || args.length == 0) {
            return template;
        }
        try {
            return String.format(Locale.ROOT, template, args);
        } catch (IllegalFormatException ex) {
            StringBuilder fb = new StringBuilder(template).append(' ');
            for (int i = 0; i < args.length; i++) {
                if (i > 0) fb.append(", ");
                fb.append(args[i]);
            }
            return fb.toString();
        }
    }

    public String translateSystem(String key, Object... args) {
        return translate(systemLocaleCode(), key, args);
    }

    public Set<String> registeredOwners() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(moduleLocaleTables.keySet()));
    }

    public List<String> conflictsSnapshot() {
        return List.copyOf(keyConflicts);
    }

    public Map<String, String> moduleTableSnapshot(String ownerModuleId, String locale) {
        String owner = normalizeOwner(ownerModuleId);
        String loc = normalizeLocale(locale);
        var byLoc = moduleLocaleTables.get(owner);
        if (byLoc == null) return Collections.emptyMap();
        Map<String, String> t = byLoc.get(loc);
        return t == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(t));
    }

    /**
     * 对比指定模块在 {@code en_us} 与目标语种（如 {@code zh_cn}）之间的键对称性，返回双向缺失键列表。
     */
    public List<String> auditLocaleSymmetry(String ownerModuleId, String targetLocale) {
        Map<String, String> en = moduleTableSnapshot(ownerModuleId, BASELINE_LOCALE);
        Map<String, String> target = moduleTableSnapshot(ownerModuleId, targetLocale);
        List<String> diffs = new ArrayList<>();
        for (String k : en.keySet()) {
            if (!target.containsKey(k)) {
                diffs.add("missing_in_" + targetLocale + ":" + k);
            }
        }
        for (String k : target.keySet()) {
            if (!en.containsKey(k)) {
                diffs.add("missing_in_" + BASELINE_LOCALE + ":" + k);
            }
        }
        return diffs;
    }

    public Map<String, Object> diagnosticsSnapshot() {
        Map<String, Object> perOwner = new LinkedHashMap<>();
        for (var e : moduleLocaleTables.entrySet()) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (var le : e.getValue().entrySet()) {
                counts.put(le.getKey(), le.getValue().size());
            }
            perOwner.put(e.getKey(), counts);
        }
        ConcurrentHashMap<String, MergedEntry> enMerged = mergedByLocale.get(BASELINE_LOCALE);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mergedBaselineKeys", enMerged != null ? enMerged.size() : 0);
        out.put("loadedLocales", new ArrayList<>(loadedLocales));
        out.put("modules", perOwner);
        out.put("keyConflicts", List.copyOf(keyConflicts));
        return out;
    }

    private String lookupRawTemplate(String locale, String key) {
        ConcurrentHashMap<String, MergedEntry> table = mergedByLocale.get(locale);
        if (table == null) return null;
        MergedEntry entry = table.get(key);
        return entry != null ? entry.template() : null;
    }

    private void ensureLocaleLoaded(String normLoc) {
        if (loadedLocales.add(normLoc)) {
            for (var list : sourcesByOwner.values()) {
                for (RegisteredSource src : list) {
                    loadAndMergeSourceForLocale(src, normLoc);
                }
            }
        }
    }

    private int loadAndMergeSourceForLocale(RegisteredSource src, String locale) {
        String path = "assets/" + src.resourceNamespace() + "/lang/" + locale + ".json";
        try (InputStream ins = src.classLoader().getResourceAsStream(path)) {
            if (ins == null) return 0;
            String rawJson = new String(ins.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> parsed = parseFlatLangJson(rawJson);
            return mergeIntoCatalog(src.ownerModuleId(), locale, parsed);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private int mergeIntoCatalog(String owner, String locale, Map<String, String> incoming) {
        var ownerLocales = moduleLocaleTables.computeIfAbsent(owner, k -> new ConcurrentHashMap<>());
        Map<String, String> ownerMap = ownerLocales.computeIfAbsent(locale, k -> new ConcurrentHashMap<>());
        ConcurrentHashMap<String, MergedEntry> merged = mergedByLocale.computeIfAbsent(locale, k -> new ConcurrentHashMap<>());

        int accepted = 0;
        for (Map.Entry<String, String> e : incoming.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || k.isBlank() || v == null) continue;
            ownerMap.put(k, v);
            MergedEntry existing = merged.get(k);
            if (existing != null && !existing.ownerModuleId().equals(owner)) {
                String conflictMsg = locale + ":" + k + " (kept=" + existing.ownerModuleId() + ", rejected=" + owner + ")";
                if (!keyConflicts.contains(conflictMsg)) {
                    keyConflicts.add(conflictMsg);
                }
                continue;
            }
            merged.put(k, new MergedEntry(owner, v));
            accepted++;
        }
        return accepted;
    }

    private static String normalizeOwner(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 轻量无依赖平面 JSON {@code {"key": "value"}} 解析器（支持完整标准转义与十六进制 Unicode 码位转义序列）。
     */
    public static Map<String, String> parseFlatLangJson(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null) return out;
        final int n = json.length();
        int i = skipWs(json, 0, n);
        if (i >= n || json.charAt(i) != '{') return out;
        i++;

        StringBuilder sb = new StringBuilder(128);
        while (i < n) {
            i = skipWs(json, i, n);
            if (i >= n || json.charAt(i) == '}') break;
            if (json.charAt(i) == ',') {
                i++;
                continue;
            }
            if (json.charAt(i) != '"') break;
            int nextAfterKey = readJsonString(json, i, n, sb);
            if (nextAfterKey < 0) break;
            String key = sb.toString();
            i = skipWs(json, nextAfterKey, n);
            if (i >= n || json.charAt(i) != ':') break;
            i = skipWs(json, i + 1, n);
            if (i >= n) break;
            if (json.charAt(i) == '"') {
                int nextAfterVal = readJsonString(json, i, n, sb);
                if (nextAfterVal < 0) break;
                out.put(key, sb.toString());
                i = nextAfterVal;
            } else {
                // 跳过非字符串值
                i = skipJsonValue(json, i, n);
            }
        }
        return out;
    }

    private static int skipWs(String s, int idx, int len) {
        while (idx < len) {
            char c = s.charAt(idx);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\uFEFF') {
                idx++;
            } else {
                break;
            }
        }
        return idx;
    }

    private static int readJsonString(String s, int quoteIdx, int len, StringBuilder out) {
        out.setLength(0);
        int i = quoteIdx + 1;
        while (i < len) {
            char c = s.charAt(i++);
            if (c == '"') {
                return i;
            }
            if (c == '\\') {
                if (i >= len) return -1;
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> out.append(esc);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (i + 4 > len) return -1;
                        int code = Integer.parseInt(s.substring(i, i + 4), 16);
                        out.append((char) code);
                        i += 4;
                    }
                    default -> out.append(esc);
                }
            } else {
                out.append(c);
            }
        }
        return -1;
    }

    private static int skipJsonValue(String s, int idx, int len) {
        int depth = 0;
        boolean inStr = false;
        int i = idx;
        while (i < len) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') i += 2;
                else {
                    if (c == '"') inStr = false;
                    i++;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                if (depth == 0) return i;
                depth--;
            } else if (c == ',' && depth == 0) {
                return i;
            }
            i++;
        }
        return i;
    }
}
