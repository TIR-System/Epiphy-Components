// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.v7;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 通用无包裹 V7 扁平命令行词条词法解析器与补全推导底座（纯 Java 17，零 Minecraft 依赖）。
 *
 * <p>工作机制：
 * 1. 通过单遍字符状态机将命令行尾部自由字符串拆分为「自由文本段」与「V7 键值词条 / 布尔裸词」，
 *    支持单双引号包裹、反斜杠转义、点分嵌套路径（如 {@code life.mode=active}）、别名归一与区间数值（如 {@code -40~40}）；
 * 2. 同一份 {@link Schema} 同时驱动解析校验与上下文 Tab 补全候选生成，避免各功能模块重复手写正则分词器或补全逻辑；
 * 3. 时长词条统一交由 {@link V7Units} 归一化，颜色码（{@code &c} / {@code #RRGGBB}）按需转换，保持与 V7 强类型协议对齐。
 *
 * <p>已知边界：
 * - 本类仅负责词法拆解、键名归一化与补全候选推导，不直接持有 Minecraft 运行时对象或执行权限核验；
 * - 未闭合引号在末尾自动收口为当前词条的值，不抛出未捕获异常。
 */
public final class V7FlatSpecParser {

    private V7FlatSpecParser() {}

    public enum FieldType {
        STRING,
        BOOLEAN,
        DOUBLE,
        INT,
        DURATION_MS,
        COLOR_RGB,
        RANGE_OR_DOUBLE,
        ENUM
    }

    public static final class FieldDef {
        public final String canonicalKey;
        public final FieldType type;
        public final List<String> enumValues;
        public final String descKey;

        public FieldDef(String canonicalKey, FieldType type, List<String> enumValues, String descKey) {
            this.canonicalKey = canonicalKey;
            this.type = type;
            this.enumValues = enumValues == null ? Collections.emptyList() : List.copyOf(enumValues);
            this.descKey = descKey == null ? "" : descKey;
        }
    }

    public static final class BareWordMapping {
        public final String targetKey;
        public final String targetValue;

        public BareWordMapping(String targetKey, String targetValue) {
            this.targetKey = targetKey;
            this.targetValue = targetValue;
        }
    }

    public static final class Schema {
        private final Map<String, FieldDef> fieldsByLower = new LinkedHashMap<>();
        private final Map<String, String> aliasesByLower = new LinkedHashMap<>();
        private final Map<String, BareWordMapping> bareWordsByLower = new LinkedHashMap<>();
        private final boolean collectUnknownTokensAsFreeText;

        private Schema(
            Map<String, FieldDef> fieldsByLower,
            Map<String, String> aliasesByLower,
            Map<String, BareWordMapping> bareWordsByLower,
            boolean collectUnknownTokensAsFreeText
        ) {
            this.fieldsByLower.putAll(fieldsByLower);
            this.aliasesByLower.putAll(aliasesByLower);
            this.bareWordsByLower.putAll(bareWordsByLower);
            this.collectUnknownTokensAsFreeText = collectUnknownTokensAsFreeText;
        }

        public FieldDef resolveField(String rawKey) {
            if (rawKey == null || rawKey.isEmpty()) return null;
            String lower = rawKey.trim().toLowerCase(Locale.ROOT);
            String aliased = aliasesByLower.get(lower);
            String lookup = aliased != null ? aliased.toLowerCase(Locale.ROOT) : lower;
            return fieldsByLower.get(lookup);
        }

        public BareWordMapping resolveBareWord(String rawToken) {
            if (rawToken == null || rawToken.isEmpty()) return null;
            return bareWordsByLower.get(rawToken.trim().toLowerCase(Locale.ROOT));
        }

        public List<FieldDef> allFields() {
            return List.copyOf(fieldsByLower.values());
        }

        public Set<String> allBareWords() {
            return Collections.unmodifiableSet(bareWordsByLower.keySet());
        }

        public boolean collectUnknownTokensAsFreeText() {
            return collectUnknownTokensAsFreeText;
        }

        public static Builder builder(boolean collectUnknownTokensAsFreeText) {
            return new Builder(collectUnknownTokensAsFreeText);
        }

        public static final class Builder {
            private final Map<String, FieldDef> fields = new LinkedHashMap<>();
            private final Map<String, String> aliases = new LinkedHashMap<>();
            private final Map<String, BareWordMapping> bareWords = new LinkedHashMap<>();
            private final boolean collectUnknown;

            private Builder(boolean collectUnknown) {
                this.collectUnknown = collectUnknown;
            }

            public Builder field(String canonicalKey, FieldType type, String descKey, String... enumValues) {
                List<String> vals = enumValues == null ? Collections.emptyList() : List.of(enumValues);
                fields.put(canonicalKey.toLowerCase(Locale.ROOT), new FieldDef(canonicalKey, type, vals, descKey));
                return this;
            }

            public Builder alias(String aliasKey, String canonicalKey) {
                aliases.put(aliasKey.toLowerCase(Locale.ROOT), canonicalKey);
                return this;
            }

            public Builder bareWord(String word, String canonicalKey, String value) {
                bareWords.put(word.toLowerCase(Locale.ROOT), new BareWordMapping(canonicalKey, value));
                return this;
            }

            public Schema build() {
                return new Schema(fields, aliases, bareWords, collectUnknown);
            }
        }
    }

    public static final class ParsedSpec {
        private final String freeText;
        private final Map<String, String> values;
        private final List<String> unknownKeys;

        public ParsedSpec(String freeText, Map<String, String> values, List<String> unknownKeys) {
            this.freeText = freeText;
            this.values = Collections.unmodifiableMap(values);
            this.unknownKeys = Collections.unmodifiableList(unknownKeys);
        }

        public String freeText() {
            return freeText;
        }

        public Map<String, String> rawValues() {
            return values;
        }

        public List<String> unknownKeys() {
            return unknownKeys;
        }

        public boolean has(String canonicalKey) {
            return values.containsKey(canonicalKey);
        }

        public String getString(String canonicalKey, String fallback) {
            String v = values.get(canonicalKey);
            return (v == null || v.isEmpty()) ? fallback : v;
        }

        public boolean getBoolean(String canonicalKey, boolean fallback) {
            String v = values.get(canonicalKey);
            if (v == null) return fallback;
            String lower = v.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(lower) || "1".equals(lower) || "yes".equals(lower) || "on".equals(lower)) return true;
            if ("false".equals(lower) || "0".equals(lower) || "no".equals(lower) || "off".equals(lower)) return false;
            return fallback;
        }

        public double getDouble(String canonicalKey, double fallback) {
            String v = values.get(canonicalKey);
            if (v == null) return fallback;
            try {
                double d = Double.parseDouble(v.trim());
                return Double.isFinite(d) ? d : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        public double getRangeOrDouble(String canonicalKey, double fallback) {
            String v = values.get(canonicalKey);
            if (v == null) return fallback;
            String s = v.trim();
            int tilde = s.indexOf('~');
            if (tilde > 0 && tilde < s.length() - 1) {
                try {
                    double lo = Double.parseDouble(s.substring(0, tilde).trim());
                    double hi = Double.parseDouble(s.substring(tilde + 1).trim());
                    if (Double.isFinite(lo) && Double.isFinite(hi)) {
                        double min = Math.min(lo, hi);
                        double max = Math.max(lo, hi);
                        if (Math.abs(max - min) < 1e-9) return min;
                        return ThreadLocalRandom.current().nextDouble(min, max);
                    }
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
            return getDouble(canonicalKey, fallback);
        }

        public int getInt(String canonicalKey, int fallback) {
            String v = values.get(canonicalKey);
            if (v == null) return fallback;
            try {
                return Integer.parseInt(v.trim());
            } catch (NumberFormatException ignored) {
                double d = getDouble(canonicalKey, Double.NaN);
                return Double.isFinite(d) ? (int) Math.round(d) : fallback;
            }
        }

        public int getDurationMs(String canonicalKey, int fallbackMs) {
            String v = values.get(canonicalKey);
            if (v == null || v.isBlank()) return fallbackMs;
            String s = v.trim().toLowerCase(Locale.ROOT);
            try {
                if (s.endsWith("ms")) {
                    double n = Double.parseDouble(s.substring(0, s.length() - 2).trim());
                    return Double.isFinite(n) ? (int) Math.max(0.0, Math.round(n)) : fallbackMs;
                }
                if (s.endsWith("s")) {
                    double n = Double.parseDouble(s.substring(0, s.length() - 1).trim());
                    return Double.isFinite(n) ? (int) Math.max(0.0, Math.round(n * 1000.0)) : fallbackMs;
                }
                if (s.endsWith("m")) {
                    double n = Double.parseDouble(s.substring(0, s.length() - 1).trim());
                    return Double.isFinite(n) ? (int) Math.max(0.0, Math.round(n * 60_000.0)) : fallbackMs;
                }
                if (s.endsWith("t")) {
                    double n = Double.parseDouble(s.substring(0, s.length() - 1).trim());
                    return Double.isFinite(n) ? (int) Math.max(0.0, Math.round(n * 50.0)) : fallbackMs;
                }
                // 纯数字默认按 Minecraft tick (50ms) 处理，与 V7 TICK 语境一致
                double ticks = Double.parseDouble(s);
                return Double.isFinite(ticks) ? (int) Math.max(0.0, Math.round(ticks * 50.0)) : fallbackMs;
            } catch (NumberFormatException ignored) {
                return fallbackMs;
            }
        }

        public int getColorRgb(String canonicalKey, int fallbackRgb) {
            String v = values.get(canonicalKey);
            if (v == null || v.isBlank()) return fallbackRgb;
            String s = v.trim();
            if (s.startsWith("#")) s = s.substring(1);
            else if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
            try {
                return Integer.parseInt(s, 16) & 0xFFFFFF;
            } catch (NumberFormatException ignored) {
                return fallbackRgb;
            }
        }
    }

    /**
     * 将 `&c`、`&l`、`&r` 等常见颜色码转换为 `§` 前缀，并展开字面量 `\n` 换行。
     */
    public static String translateColorCodesAndNewlines(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        int n = raw.length();
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '&' && i + 1 < n) {
                char next = raw.charAt(i + 1);
                if ((next >= '0' && next <= '9')
                    || (next >= 'a' && next <= 'f')
                    || (next >= 'A' && next <= 'F')
                    || (next >= 'k' && next <= 'o')
                    || (next >= 'K' && next <= 'O')
                    || next == 'r' || next == 'R') {
                    sb.append('\u00A7').append(Character.toLowerCase(next));
                    i++;
                    continue;
                }
            }
            if (c == '\\' && i + 1 < n && raw.charAt(i + 1) == 'n') {
                sb.append('\n');
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 单遍状态机词法切分并按 Schema 归类为自由文本 + 规范键值表。
     */
    public static ParsedSpec parse(String input, Schema schema) {
        if (input == null || input.isBlank()) {
            return new ParsedSpec("", Collections.emptyMap(), Collections.emptyList());
        }
        List<RawToken> tokens = tokenize(input);
        StringBuilder free = new StringBuilder();
        Map<String, String> values = new LinkedHashMap<>();
        List<String> unknownKeys = new ArrayList<>();

        for (RawToken tok : tokens) {
            if (!tok.wasQuoted && tok.eqIndex > 0) {
                String rawKey = tok.text.substring(0, tok.eqIndex).trim();
                String rawVal = tok.text.substring(tok.eqIndex + 1);
                FieldDef def = schema.resolveField(rawKey);
                if (def != null) {
                    values.put(def.canonicalKey, rawVal);
                    continue;
                }
                if (schema.collectUnknownTokensAsFreeText()) {
                    appendFree(free, tok.text);
                } else {
                    unknownKeys.add(rawKey);
                }
                continue;
            }
            if (!tok.wasQuoted) {
                BareWordMapping bw = schema.resolveBareWord(tok.text);
                if (bw != null) {
                    values.put(bw.targetKey, bw.targetValue);
                    continue;
                }
            }
            if (schema.collectUnknownTokensAsFreeText()) {
                appendFree(free, tok.text);
            } else {
                unknownKeys.add(tok.text);
            }
        }
        return new ParsedSpec(free.toString().trim(), values, unknownKeys);
    }

    /**
     * 基于当前输入尾部词条与 Schema，推导 Brigadier Tab 补全候选项（返回完整尾部替换词）。
     */
    public static List<String> suggestCompletions(String remainingInput, Schema schema, List<String> extraDynamicCandidates) {
        String raw = remainingInput == null ? "" : remainingInput;
        int lastSpace = raw.lastIndexOf(' ');
        String prefix = lastSpace >= 0 ? raw.substring(0, lastSpace + 1) : "";
        String currentToken = lastSpace >= 0 ? raw.substring(lastSpace + 1) : raw;
        String currentLower = currentToken.toLowerCase(Locale.ROOT);

        Set<String> out = new LinkedHashSet<>();
        int eq = currentToken.indexOf('=');
        if (eq > 0) {
            String keyPart = currentToken.substring(0, eq);
            String valPart = currentToken.substring(eq + 1).toLowerCase(Locale.ROOT);
            FieldDef def = schema.resolveField(keyPart);
            if (def != null) {
                if (!def.enumValues.isEmpty()) {
                    for (String ev : def.enumValues) {
                        if (ev.toLowerCase(Locale.ROOT).startsWith(valPart)) {
                            out.add(prefix + keyPart + "=" + ev);
                        }
                    }
                } else if (def.type == FieldType.BOOLEAN) {
                    if ("true".startsWith(valPart)) out.add(prefix + keyPart + "=true");
                    if ("false".startsWith(valPart)) out.add(prefix + keyPart + "=false");
                }
                if (extraDynamicCandidates != null) {
                    for (String cand : extraDynamicCandidates) {
                        if (cand != null && cand.toLowerCase(Locale.ROOT).startsWith(valPart)) {
                            out.add(prefix + keyPart + "=" + cand);
                        }
                    }
                }
            }
            return new ArrayList<>(out);
        }

        // 未输入 '='：补全所有合法 key= 与裸词
        for (FieldDef def : schema.allFields()) {
            String cand = def.canonicalKey + "=";
            if (cand.toLowerCase(Locale.ROOT).startsWith(currentLower)) {
                out.add(prefix + cand);
            }
        }
        for (String bw : schema.allBareWords()) {
            if (bw.toLowerCase(Locale.ROOT).startsWith(currentLower)) {
                out.add(prefix + bw);
            }
        }
        return new ArrayList<>(out);
    }

    private static void appendFree(StringBuilder sb, String text) {
        if (sb.length() > 0) sb.append(' ');
        sb.append(text);
    }

    private static final class RawToken {
        final String text;
        final boolean wasQuoted;
        final int eqIndex;

        RawToken(String text, boolean wasQuoted, int eqIndex) {
            this.text = text;
            this.wasQuoted = wasQuoted;
            this.eqIndex = eqIndex;
        }
    }

    private static List<RawToken> tokenize(String input) {
        List<RawToken> out = new ArrayList<>();
        int n = input.length();
        int i = 0;
        while (i < n) {
            while (i < n && Character.isWhitespace(input.charAt(i))) i++;
            if (i >= n) break;

            StringBuilder cur = new StringBuilder();
            boolean startsWithQuote = (input.charAt(i) == '"' || input.charAt(i) == '\'');
            int eqIdx = -1;
            char activeQuote = 0;

            while (i < n) {
                char c = input.charAt(i);
                if (activeQuote != 0) {
                    if (c == '\\' && i + 1 < n) {
                        char next = input.charAt(i + 1);
                        if (next == activeQuote || next == '\\') {
                            cur.append(next);
                            i += 2;
                            continue;
                        }
                    }
                    if (c == activeQuote) {
                        activeQuote = 0;
                        i++;
                        continue;
                    }
                    cur.append(c);
                    i++;
                } else {
                    if (Character.isWhitespace(c)) {
                        break;
                    }
                    if ((c == '"' || c == '\'') && (cur.length() == 0 || (eqIdx >= 0 && cur.length() == eqIdx + 1))) {
                        activeQuote = c;
                        i++;
                        continue;
                    }
                    if (c == '=' && eqIdx < 0 && !startsWithQuote) {
                        eqIdx = cur.length();
                    }
                    cur.append(c);
                    i++;
                }
            }
            if (cur.length() > 0) {
                out.add(new RawToken(cur.toString(), startsWithQuote, eqIdx));
            }
        }
        return out;
    }
}
