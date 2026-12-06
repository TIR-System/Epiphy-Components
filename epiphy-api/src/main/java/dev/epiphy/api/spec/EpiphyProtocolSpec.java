// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.spec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Epiphy 跨端协议核心常量、配额预算与官方双别名归一化契约（V7 原生纯 Java 17 版）。
 *
 * 设计说明与已知边界：
 * - 声明式协议唯一真值源为 `dev.epiphy.api.v7.*`；每个兼容入口字段仅保留「1 个主标准名 + 至多 2 个显式官方别名（合计不超过 3 个名称）」，不含任何废弃别名表或旧协议版本转换器；
 * - 所有官方别名均在纯数据入口单点归一化为主标准名，内部强类型编译与渲染管线仅消费主标准名与强类型枚举；
 * - 已知边界：`normalizeNodeMap` 递归深度上限设为 6 层，超出深度的嵌套节点将原样返回以防异常输入导致调用栈溢出。
 */
public final class EpiphyProtocolSpec {
    public static final int V7_PROTOCOL_VERSION = 7;
    public static final String MAIN_NETWORK_CHANNEL = "epiphy:main";
    public static final String MAIN_NETWORK_PROTOCOL_VERSION = "1";

    // 跨端逻辑信道与扩展桥接通道标识
    public static final String SURFACE_2D_CHANNEL = "epiphy:screen_danmaku";
    public static final String SPATIAL_FX_CHANNEL = "epiphy:spatial_fx";
    public static final String AUDIO_CHANNEL = "epiphy:audio";
    public static final String RENDER_DEBUG_CHANNEL = "epiphy:render_debug";
    public static final int AUDIO_PROTO_VERSION = 5;

    // 绘制开销配额上限（对齐工程宪章与子系统配额预算）
    public static final int PLAYER_SINGLE_OVERLAY_MAX_COST = 24;
    public static final int PLAYER_SCREEN_TOTAL_MAX_COST = 120;
    public static final int SYSTEM_SINGLE_OVERLAY_MAX_COST = 96;
    public static final int SYSTEM_SCREEN_TOTAL_MAX_COST = 600;

    public static final int FX3D_PLAYER_SINGLE_MAX_COST = 16;
    public static final int FX3D_SYSTEM_SINGLE_MAX_COST = 64;
    public static final int FX3D_PLAYER_MAX_PER_NAMESPACE = 8;
    public static final int FX3D_SYSTEM_MAX_TOTAL = 64;

    public static final class NormalizedRect {
        public final float x;
        public final float y;
        public final float w;
        public final float h;

        public NormalizedRect(float x, float y, float w, float h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    public static final Map<String, Integer> PRIORITY_MAP;
    public static final Map<String, NormalizedRect> HUD_FORBIDDEN_PRESETS;
    public static final Map<String, String> OFFICIAL_ENVELOPE_ALIASES;
    public static final Map<String, String> OFFICIAL_NODE_ALIASES;

    public static final Set<String> VALID_ACTIONS = Set.of("push", "patch", "deactivate", "clear");
    public static final Set<String> VALID_SURFACES = Set.of("screen", "gui", "slot", "world_plane");
    public static final Set<String> VALID_TIERS = Set.of("system", "player");
    public static final Set<String> VALID_LIFE_MODES = Set.of("once", "timed", "active", "persistent", "screen_session", "manual", "channel");
    public static final Set<String> VALID_NODE_TYPES = Set.of("rect", "sprite", "nine_slice", "item", "text", "group");
    public static final Set<String> VALID_FILL_MODES = Set.of("solid", "outline", "gradient", "parallax", "shader", "mask");
    public static final Set<String> VALID_CLIP_MODES = Set.of("local", "scissor");
    public static final Set<String> VALID_TRACK_MODES = Set.of("lerp", "trail", "impulse");

    static {
        Map<String, Integer> prio = new LinkedHashMap<>();
        prio.put("low", 1);
        prio.put("normal", 2);
        prio.put("high", 3);
        prio.put("critical", 4);
        prio.put("active", 5);
        PRIORITY_MAP = Collections.unmodifiableMap(prio);

        Map<String, NormalizedRect> forbidden = new LinkedHashMap<>();
        forbidden.put("minimap", new NormalizedRect(0.74f, 0.00f, 0.26f, 0.28f));
        forbidden.put("hotbar", new NormalizedRect(0.22f, 0.80f, 0.56f, 0.20f));
        forbidden.put("crosshair", new NormalizedRect(0.40f, 0.38f, 0.20f, 0.22f));
        forbidden.put("bossbar", new NormalizedRect(0.25f, 0.00f, 0.50f, 0.09f));
        HUD_FORBIDDEN_PRESETS = Collections.unmodifiableMap(forbidden);

        Map<String, String> envAliases = new LinkedHashMap<>();
        envAliases.put("act", "action");
        envAliases.put("carrier", "surface");
        envAliases.put("layers", "nodes");
        envAliases.put("texMap", "replaceTextures");
        envAliases.put("bg", "bgNodes");
        envAliases.put("fg", "fgNodes");
        envAliases.put("at", "worldPos");
        envAliases.put("facing", "billboard");
        envAliases.put("xray", "seeThrough");
        envAliases.put("shake", "shakeMode");
        envAliases.put("zIndex", "renderPriority");
        envAliases.put("text", "title");
        envAliases.put("subtitle", "sub");
        envAliases.put("id", "slotId");
        envAliases.put("size", "scale");
        envAliases.put("tilt", "angle");
        envAliases.put("duration", "stay");
        envAliases.put("hold", "activeHold");
        envAliases.put("fade", "fadeStyle");
        envAliases.put("fadeTicks", "fadeOut");
        envAliases.put("outline", "outlineMode");
        envAliases.put("ns", "namespace");
        OFFICIAL_ENVELOPE_ALIASES = Collections.unmodifiableMap(envAliases);

        Map<String, String> nodeAliases = new LinkedHashMap<>();
        nodeAliases.put("kind", "type");
        nodeAliases.put("tint", "color");
        nodeAliases.put("tex", "texture");
        nodeAliases.put("items", "children");
        OFFICIAL_NODE_ALIASES = Collections.unmodifiableMap(nodeAliases);
    }

    private EpiphyProtocolSpec() {}

    public static int resolvePriorityLevel(Object raw) {
        return resolvePriorityLevel(raw, 2);
    }

    public static int resolvePriorityLevel(Object raw, int defaultLevel) {
        if (raw == null) return defaultLevel;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) return defaultLevel;
            return Math.max(0, Math.min(10, (int) d));
        }
        if (raw instanceof String s) {
            String key = s.trim().toLowerCase(Locale.ROOT);
            if (key.isEmpty()) return defaultLevel;
            Integer mapped = PRIORITY_MAP.get(key);
            if (mapped != null) return mapped;
            try {
                int parsed = Integer.parseInt(key);
                return Math.max(0, Math.min(10, parsed));
            } catch (NumberFormatException ignored) {
                return defaultLevel;
            }
        }
        return defaultLevel;
    }

    /**
     * 入口单点归一化：将顶层信封中的官方别名映射为主标准名（主标准名已存在时优先保留主标准名，并剔除别名键实现内部零别名）。
     */
    public static Map<String, Object> normalizeEnvelopeMap(Map<String, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, ?> e : raw.entrySet()) {
            if (!OFFICIAL_ENVELOPE_ALIASES.containsKey(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<String, String> entry : OFFICIAL_ENVELOPE_ALIASES.entrySet()) {
            String alias = entry.getKey();
            String canonical = entry.getValue();
            if (raw.containsKey(alias) && !out.containsKey(canonical)) {
                Object aliasVal = raw.get(alias);
                if (aliasVal != null) {
                    out.put(canonical, aliasVal);
                }
            }
        }
        return out;
    }

    public static Map<String, Object> normalizeNodeMap(Map<String, ?> raw) {
        return normalizeNodeMap(raw, 0);
    }

    /**
     * 入口单点归一化：将图元节点中的官方别名递归映射为主标准名（内部零别名）。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeNodeMap(Map<String, ?> raw, int depth) {
        if (depth > 6) {
            return new LinkedHashMap<>(raw);
        }
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, ?> e : raw.entrySet()) {
            if (!OFFICIAL_NODE_ALIASES.containsKey(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<String, String> entry : OFFICIAL_NODE_ALIASES.entrySet()) {
            String alias = entry.getKey();
            String canonical = entry.getValue();
            if (raw.containsKey(alias) && !out.containsKey(canonical)) {
                Object aliasVal = raw.get(alias);
                if (aliasVal != null) {
                    out.put(canonical, aliasVal);
                }
            }
        }
        Object rawChildren = out.get("children");
        if (rawChildren instanceof List<?> list) {
            List<Object> normalizedChildren = new ArrayList<>(list.size());
            for (Object child : list) {
                if (child instanceof Map<?, ?> childMap) {
                    normalizedChildren.add(normalizeNodeMap((Map<String, ?>) childMap, depth + 1));
                } else {
                    normalizedChildren.add(child);
                }
            }
            out.put("children", normalizedChildren);
        }
        return out;
    }
}
