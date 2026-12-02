// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 单个受管对象模型（Epiphy Object Model / EOM）单元规格定义（冷路径纯数据描述 + 可选执行动作句柄）。
 *
 * <p>已知边界：
 * <ul>
 *   <li>当 {@code scope == ISOLATED} 时，构造期强制校验非空最小 {@code isolatedSlots}，避免空隔离集静默失去保护语义；</li>
 *   <li>预设重定向、字段多继承与类间关系改写在加载或重载冷路径求值展平，运行期热调用路径不动态改写 JVM 类继承层次。</li>
 * </ul>
 */
public final class EomUnitSpec {

    private final String unitId;
    private final String owner;
    private final String targetPoint;
    private final EomScope scope;
    private final EomIntrusiveness intrusiveness;
    private final int arbitrationPriority;
    private final Set<String> isolatedSlots;
    private final Set<String> sealedSlots;
    private final Set<String> touchedSlots;
    private final String exportTag;
    private final Set<String> optInTags;
    private final Set<String> targetModules;
    private final Set<String> deniedUnits;
    private final Set<String> deniedOwners;
    private final String exclusiveSlot;
    private final Set<String> replacesUnits;
    private final Set<String> conflictsWith;
    private final Set<String> before;
    private final Set<String> after;
    private final Set<String> around;
    private final String mergeGroup;
    private final EomMissingDepPolicy onMissingDep;
    private final Set<String> sharedStateKeys;
    private final List<String> coldParents;
    private final Map<String, Object> coldFields;
    private final List<EomPresetRedirect> presetRedirects;
    private final Map<String, String> injectionRedirects;
    private final List<EomRelationPatch> relationPatches;
    private final boolean hostBaseline;
    private final EomInvocationHandler handler;

    public EomUnitSpec(String unitId, String owner, String targetPoint) {
        this(builder(unitId, owner, targetPoint));
    }

    public EomUnitSpec(
            String unitId,
            String owner,
            String targetPoint,
            EomScope scope,
            EomIntrusiveness intrusiveness,
            int arbitrationPriority,
            Set<String> isolatedSlots,
            Set<String> sealedSlots,
            Set<String> touchedSlots,
            String exportTag,
            Set<String> optInTags,
            Set<String> targetModules,
            Set<String> deniedUnits,
            Set<String> deniedOwners,
            String exclusiveSlot,
            Set<String> replacesUnits,
            Set<String> conflictsWith,
            Set<String> before,
            Set<String> after,
            Set<String> around,
            String mergeGroup,
            EomMissingDepPolicy onMissingDep,
            Set<String> sharedStateKeys,
            List<String> coldParents,
            Map<String, Object> coldFields,
            List<EomPresetRedirect> presetRedirects,
            Map<String, String> injectionRedirects,
            List<EomRelationPatch> relationPatches,
            boolean hostBaseline,
            EomInvocationHandler handler
    ) {
        if (unitId == null || unitId.isBlank() || unitId.indexOf(':') < 0) {
            throw new IllegalArgumentException(
                    "EomUnitSpec.unitId must be namespaced as '<owner>:<name>', got '" + unitId + "'"
            );
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("EomUnitSpec.owner must not be blank");
        }
        if (targetPoint == null || targetPoint.isBlank()) {
            throw new IllegalArgumentException("EomUnitSpec.targetPoint must not be blank");
        }
        EomScope effectiveScope = scope != null ? scope : EomScope.COMPOSABLE;
        Set<String> frozenIsolated = freezeSet(isolatedSlots);
        if (effectiveScope == EomScope.ISOLATED && frozenIsolated.isEmpty()) {
            throw new IllegalArgumentException(
                    "EOM unit '" + unitId + "' with ISOLATED scope must declare non-empty minimal isolatedSlots"
            );
        }

        this.unitId = unitId;
        this.owner = owner;
        this.targetPoint = targetPoint;
        this.scope = effectiveScope;
        this.intrusiveness = intrusiveness != null ? intrusiveness : EomIntrusiveness.APPEND;
        this.arbitrationPriority = arbitrationPriority;
        this.isolatedSlots = frozenIsolated;
        this.sealedSlots = freezeSet(sealedSlots);
        this.touchedSlots = freezeSet(touchedSlots);
        this.exportTag = normalizeNullable(exportTag);
        this.optInTags = freezeSet(optInTags);
        this.targetModules = freezeLowerSet(targetModules);
        this.deniedUnits = freezeLowerSet(deniedUnits);
        this.deniedOwners = freezeLowerSet(deniedOwners);
        this.exclusiveSlot = normalizeNullable(exclusiveSlot);
        this.replacesUnits = freezeLowerSet(replacesUnits);
        this.conflictsWith = freezeLowerSet(conflictsWith);
        this.before = freezeLowerSet(before);
        this.after = freezeLowerSet(after);
        this.around = freezeLowerSet(around);
        this.mergeGroup = normalizeNullable(mergeGroup);
        this.onMissingDep = onMissingDep != null ? onMissingDep : EomMissingDepPolicy.DEGRADE;
        this.sharedStateKeys = freezeSet(sharedStateKeys);
        this.coldParents = freezeLowerList(coldParents);
        this.coldFields = coldFields == null || coldFields.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(coldFields));
        this.presetRedirects = presetRedirects == null || presetRedirects.isEmpty()
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(presetRedirects));
        this.injectionRedirects = injectionRedirects == null || injectionRedirects.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(injectionRedirects));
        this.relationPatches = relationPatches == null || relationPatches.isEmpty()
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(relationPatches));
        this.hostBaseline = hostBaseline;
        this.handler = handler;
    }

    private EomUnitSpec(Builder b) {
        this(
                b.unitId,
                b.owner,
                b.targetPoint,
                b.scope,
                b.intrusiveness,
                b.arbitrationPriority,
                b.isolatedSlots,
                b.sealedSlots,
                b.touchedSlots,
                b.exportTag,
                b.optInTags,
                b.targetModules,
                b.deniedUnits,
                b.deniedOwners,
                b.exclusiveSlot,
                b.replacesUnits,
                b.conflictsWith,
                b.before,
                b.after,
                b.around,
                b.mergeGroup,
                b.onMissingDep,
                b.sharedStateKeys,
                b.coldParents,
                b.coldFields,
                b.presetRedirects,
                b.injectionRedirects,
                b.relationPatches,
                b.hostBaseline,
                b.handler
        );
    }

    public static Builder builder(String unitId, String owner, String targetPoint) {
        return new Builder(unitId, owner, targetPoint);
    }

    public Builder toBuilder() {
        return new Builder(unitId, owner, targetPoint)
                .scope(scope)
                .intrusiveness(intrusiveness)
                .arbitrationPriority(arbitrationPriority)
                .isolatedSlots(isolatedSlots)
                .sealedSlots(sealedSlots)
                .touchedSlots(touchedSlots)
                .exportTag(exportTag)
                .optInTags(optInTags)
                .targetModules(targetModules)
                .deniedUnits(deniedUnits)
                .deniedOwners(deniedOwners)
                .exclusiveSlot(exclusiveSlot)
                .replacesUnits(replacesUnits)
                .conflictsWith(conflictsWith)
                .before(before)
                .after(after)
                .around(around)
                .mergeGroup(mergeGroup)
                .onMissingDep(onMissingDep)
                .sharedStateKeys(sharedStateKeys)
                .coldParents(coldParents)
                .coldFields(coldFields)
                .presetRedirects(presetRedirects)
                .injectionRedirects(injectionRedirects)
                .relationPatches(relationPatches)
                .hostBaseline(hostBaseline)
                .handler(handler);
    }

    /**
     * 判断当前单元是否属于目标点的有效宿主：显式声明 {@link #isHostBaseline()}，或 {@link #targetPoint()} 归属于本模块命名空间。
     */
    public boolean isEffectiveHost() {
        if (hostBaseline) {
            return true;
        }
        String normOwner = owner.trim().toLowerCase(Locale.ROOT);
        String normTarget = targetPoint.trim().toLowerCase(Locale.ROOT);
        return normTarget.startsWith(normOwner + ".") || normTarget.startsWith(normOwner + ":");
    }

    public String unitId() { return unitId; }
    public String owner() { return owner; }
    public String targetPoint() { return targetPoint; }
    public EomScope scope() { return scope; }
    public EomIntrusiveness intrusiveness() { return intrusiveness; }
    public int arbitrationPriority() { return arbitrationPriority; }
    public Set<String> isolatedSlots() { return isolatedSlots; }
    public Set<String> sealedSlots() { return sealedSlots; }
    public Set<String> touchedSlots() { return touchedSlots; }
    public String exportTag() { return exportTag; }
    public Set<String> optInTags() { return optInTags; }
    public Set<String> targetModules() { return targetModules; }
    public Set<String> deniedUnits() { return deniedUnits; }
    public Set<String> deniedOwners() { return deniedOwners; }
    public String exclusiveSlot() { return exclusiveSlot; }
    public Set<String> replacesUnits() { return replacesUnits; }
    public Set<String> conflictsWith() { return conflictsWith; }
    public Set<String> before() { return before; }
    public Set<String> after() { return after; }
    public Set<String> around() { return around; }
    public String mergeGroup() { return mergeGroup; }
    public EomMissingDepPolicy onMissingDep() { return onMissingDep; }
    public Set<String> sharedStateKeys() { return sharedStateKeys; }
    public List<String> coldParents() { return coldParents; }
    public Map<String, Object> coldFields() { return coldFields; }
    public List<EomPresetRedirect> presetRedirects() { return presetRedirects; }
    public Map<String, String> injectionRedirects() { return injectionRedirects; }
    public List<EomRelationPatch> relationPatches() { return relationPatches; }
    public boolean isHostBaseline() { return hostBaseline; }
    public EomInvocationHandler handler() { return handler; }

    private static Set<String> freezeSet(Set<String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(new LinkedHashSet<>(src));
    }

    private static Set<String> freezeLowerSet(Set<String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>(src.size());
        for (String item : src) {
            if (item != null) {
                String trimmed = item.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    private static List<String> freezeLowerList(List<String> src) {
        if (src == null || src.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(src.size());
        for (String item : src) {
            if (item != null) {
                String trimmed = item.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        return out.isEmpty() ? List.of() : Collections.unmodifiableList(out);
    }

    private static String normalizeNullable(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    public static final class Builder {
        private final String unitId;
        private final String owner;
        private final String targetPoint;
        private EomScope scope = EomScope.COMPOSABLE;
        private EomIntrusiveness intrusiveness = EomIntrusiveness.APPEND;
        private int arbitrationPriority = 0;
        private Set<String> isolatedSlots = Collections.emptySet();
        private Set<String> sealedSlots = Collections.emptySet();
        private Set<String> touchedSlots = Collections.emptySet();
        private String exportTag;
        private Set<String> optInTags = Collections.emptySet();
        private Set<String> targetModules = Collections.emptySet();
        private Set<String> deniedUnits = Collections.emptySet();
        private Set<String> deniedOwners = Collections.emptySet();
        private String exclusiveSlot;
        private Set<String> replacesUnits = Collections.emptySet();
        private Set<String> conflictsWith = Collections.emptySet();
        private Set<String> before = Collections.emptySet();
        private Set<String> after = Collections.emptySet();
        private Set<String> around = Collections.emptySet();
        private String mergeGroup;
        private EomMissingDepPolicy onMissingDep = EomMissingDepPolicy.DEGRADE;
        private Set<String> sharedStateKeys = Collections.emptySet();
        private List<String> coldParents = List.of();
        private Map<String, Object> coldFields = Collections.emptyMap();
        private List<EomPresetRedirect> presetRedirects = List.of();
        private Map<String, String> injectionRedirects = Collections.emptyMap();
        private List<EomRelationPatch> relationPatches = List.of();
        private boolean hostBaseline;
        private EomInvocationHandler handler;

        private Builder(String unitId, String owner, String targetPoint) {
            this.unitId = Objects.requireNonNull(unitId, "unitId");
            this.owner = Objects.requireNonNull(owner, "owner");
            this.targetPoint = Objects.requireNonNull(targetPoint, "targetPoint");
        }

        public Builder scope(EomScope scope) { this.scope = scope; return this; }
        public Builder intrusiveness(EomIntrusiveness intrusiveness) { this.intrusiveness = intrusiveness; return this; }
        public Builder arbitrationPriority(int arbitrationPriority) { this.arbitrationPriority = arbitrationPriority; return this; }
        public Builder isolatedSlots(Set<String> isolatedSlots) { this.isolatedSlots = isolatedSlots; return this; }
        public Builder sealedSlots(Set<String> sealedSlots) { this.sealedSlots = sealedSlots; return this; }
        public Builder touchedSlots(Set<String> touchedSlots) { this.touchedSlots = touchedSlots; return this; }
        public Builder exportTag(String exportTag) { this.exportTag = exportTag; return this; }
        public Builder optInTags(Set<String> optInTags) { this.optInTags = optInTags; return this; }
        public Builder targetModules(Set<String> targetModules) { this.targetModules = targetModules; return this; }
        public Builder deniedUnits(Set<String> deniedUnits) { this.deniedUnits = deniedUnits; return this; }
        public Builder deniedOwners(Set<String> deniedOwners) { this.deniedOwners = deniedOwners; return this; }
        public Builder exclusiveSlot(String exclusiveSlot) { this.exclusiveSlot = exclusiveSlot; return this; }
        public Builder replacesUnits(Set<String> replacesUnits) { this.replacesUnits = replacesUnits; return this; }
        public Builder conflictsWith(Set<String> conflictsWith) { this.conflictsWith = conflictsWith; return this; }
        public Builder before(Set<String> before) { this.before = before; return this; }
        public Builder after(Set<String> after) { this.after = after; return this; }
        public Builder around(Set<String> around) { this.around = around; return this; }
        public Builder mergeGroup(String mergeGroup) { this.mergeGroup = mergeGroup; return this; }
        public Builder onMissingDep(EomMissingDepPolicy onMissingDep) { this.onMissingDep = onMissingDep; return this; }
        public Builder sharedStateKeys(Set<String> sharedStateKeys) { this.sharedStateKeys = sharedStateKeys; return this; }
        public Builder coldParents(List<String> coldParents) { this.coldParents = coldParents; return this; }
        public Builder coldFields(Map<String, Object> coldFields) { this.coldFields = coldFields; return this; }
        public Builder presetRedirects(List<EomPresetRedirect> presetRedirects) { this.presetRedirects = presetRedirects; return this; }
        public Builder injectionRedirects(Map<String, String> injectionRedirects) { this.injectionRedirects = injectionRedirects; return this; }
        public Builder relationPatches(List<EomRelationPatch> relationPatches) { this.relationPatches = relationPatches; return this; }
        public Builder hostBaseline(boolean hostBaseline) { this.hostBaseline = hostBaseline; return this; }
        public Builder handler(EomInvocationHandler handler) { this.handler = handler; return this; }

        public EomUnitSpec build() {
            return new EomUnitSpec(this);
        }
    }
}
