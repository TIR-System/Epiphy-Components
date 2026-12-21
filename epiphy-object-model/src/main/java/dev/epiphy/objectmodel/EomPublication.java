// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel;

import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * One immutable cold-path publication for both native commits and imported SPI plans.
 * Only admitted units have ranks. All maps originate inside the factory and never escape mutable.
 */
public final class EomPublication {
    public static final EomPublication EMPTY = new EomPublication(Map.of(), Map.of(), Map.of());
    private final Map<String, Integer> ranks;
    private final Map<String, String> injections;
    private final Map<String, Map<String, String>> presets;

    private EomPublication(Map<String, Integer> ranks, Map<String, String> injections,
                           Map<String, Map<String, String>> presets) {
        this.ranks = Collections.unmodifiableMap(ranks);
        this.injections = injections;
        this.presets = Collections.unmodifiableMap(presets);
    }

    public Map<String, Integer> ranks() { return ranks; }
    public Map<String, String> injections() { return injections; }

    public String resolvePreset(String domain, String id) {
        var entries = presets.get(domain.trim().toLowerCase(Locale.ROOT));
        return entries == null ? id : entries.getOrDefault(id.trim(), id);
    }

    public static EomPublication fromPlans(Map<String, CompiledDispatchPlan> frozenPlans) {
        if (frozenPlans.isEmpty()) return EMPTY;
        Map<String, Map<String, String>> rawPresetsByDomain = new LinkedHashMap<>();
        Map<String, String> rawInjections = new LinkedHashMap<>();
        Map<String, Integer> ranks = new LinkedHashMap<>();
        // 基于各目标点已准入单元的原始声明执行全局冲突检测，避免局部提前展平导致相同原始声明误判冲突
        for (CompiledDispatchPlan plan : frozenPlans.values()) {
            int rank = 0;
            for (EomUnitSpec unit : plan.orderedUnits()) {
                ranks.put(unit.unitId().toLowerCase(Locale.ROOT), rank++);
                for (dev.epiphy.objectmodel.api.EomPresetRedirect r : unit.presetRedirects()) {
                    String domain = r.normalizedDomain();
                    Map<String, String> domainMap = rawPresetsByDomain.computeIfAbsent(domain, k -> new LinkedHashMap<>());
                    String from = r.cleanFrom();
                    String to = r.cleanTo();
                    String prev = domainMap.putIfAbsent(from, to);
                    if (prev != null && !prev.equals(to)) {
                        throw new IllegalStateException(
                                "Conflicting cross-target EOM preset redirect in domain '" + domain
                                        + "' for '" + from + "': '" + prev + "' vs '" + to + "'"
                        );
                    }
                }
                for (Map.Entry<String, String> ie : unit.injectionRedirects().entrySet()) {
                    String from = ie.getKey().trim();
                    String to = ie.getValue().trim();
                    String prev = rawInjections.putIfAbsent(from, to);
                    if (prev != null && !prev.equals(to)) {
                        throw new IllegalStateException(
                                "Conflicting cross-target EOM injection redirect for '" + from
                                        + "': '" + prev + "' vs '" + to + "'"
                        );
                    }
                }
            }
        }
        Map<String, Map<String, String>> frozenPresets = new LinkedHashMap<>(rawPresetsByDomain.size());
        for (Map.Entry<String, Map<String, String>> e : rawPresetsByDomain.entrySet()) {
            String domain = e.getKey();
            Map<String, String> flattenedDomain = EomPlanCompiler.flattenRedirectMap(
                    e.getValue(),
                    "Cyclic cross-target EOM preset redirect in domain '" + domain + "': "
            );
            frozenPresets.put(domain, Collections.unmodifiableMap(flattenedDomain));
        }
        Map<String, String> flattenedInjections = Collections.unmodifiableMap(
                EomPlanCompiler.flattenRedirectMap(
                        rawInjections,
                        "Cyclic cross-target EOM injection redirect: "
                )
        );
        return new EomPublication(ranks, flattenedInjections, frozenPresets);
    }
}
