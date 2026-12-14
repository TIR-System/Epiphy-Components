// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.inspect;

import dev.epiphy.objectmodel.EomPlanCompiler;
import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.EomEngineSpi;
import dev.epiphy.objectmodel.api.EomRejectionRecord;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import dev.epiphy.objectmodel.runtime.EomFastGate;
import dev.epiphy.objectmodel.runtime.EomManagedNodeDescriptor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 面向游戏内控制面板与未来外部 CLI / IDE 工具共用的纯 Java 17 注入点与拓扑检视快照模型。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>本类仅依赖 JDK 17 标准库与 {@code epiphy-object-model} 自身模型，零外部子模块依赖、零游戏或渲染库依赖；</li>
 *   <li>支持两种确定性采集入口：{@link #captureLive()} 汇总当前进程内已加载的 {@code @V7Envelope}/{@code @EomNode} 字节码槽状态与绑定引擎的动态 {@link CompiledDispatchPlan}；
 *       {@link #captureOffline(ClassLoader)} 在不修改全局 {@link EomFastGate} 状态的隔离上下文中静态扫描给定 {@link ClassLoader} 的 {@code META-INF/epiphy/eom-nodes.index} 并模拟执行阶段 A/B 仲裁拓扑；</li>
 *   <li>已知边界：静态 Mixin 物理织入发生在类加载阶段，快照中的 {@code bytecodeWoven} 字段仅依据受管索引（{@code META-INF/epiphy/eom-nodes.index}）是否存在对应节点描述符做静态/索引期推断（{@code desc != null}），并不代表已通过 JVM Instrumentation 实测目标类字节码完成织入；受管节点在运行期仅能通过 {@code fastGateSlotId} 控制整数槽开关或复位异常计数，不能对已加载 JVM 类执行字节码重转换或动态行为链分叉。</li>
 * </ul>
 */
public record EomInspectionSnapshot(
        String schemaVersion,
        long capturedAtEpochMs,
        boolean liveRuntime,
        int boundEngineCount,
        int totalManagedNodes,
        int activeSlotCount,
        int bypassedOrTrippedCount,
        List<TargetPointReport> targetPoints,
        Map<String, Map<String, String>> globalPresetRedirects,
        Map<String, String> globalInjectionRedirects,
        List<ManagedHookReport> managedHooks
) {

    public static final String SCHEMA_VERSION = "eom.inspect@1";

    public EomInspectionSnapshot {
        Objects.requireNonNull(schemaVersion, "schemaVersion");
        targetPoints = targetPoints == null ? List.of() : List.copyOf(targetPoints);
        managedHooks = List.copyOf(managedHooks);
        globalPresetRedirects = freezeNestedStringMap(globalPresetRedirects);
        globalInjectionRedirects = globalInjectionRedirects == null || globalInjectionRedirects.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(globalInjectionRedirects));
    }

    public record ManagedHookReport(
            String unitId, String owner, String targetPoint, String mixinClassName,
            String sourceMethodName, String sourceMethodDescriptor, String injectorKind,
            int slotId, boolean slotActive, int faultCount, int faultThreshold
    ) {}

    private static List<ManagedHookReport> describeHooks(List<EomManagedNodeDescriptor> descriptors, boolean live) {
        List<ManagedHookReport> hooks = new ArrayList<>(descriptors.size());
        for (EomManagedNodeDescriptor desc : descriptors) {
            int slot = desc.slotId;
            boolean hasLiveSlot = live && slot > 0;
            hooks.add(new ManagedHookReport(
                    desc.spec.unitId(), desc.spec.owner(), desc.spec.targetPoint(), desc.mixinBinaryName,
                    desc.sourceMethodName, desc.sourceMethodDesc, desc.injectorKind, slot,
                    hasLiveSlot && EomFastGate.isSlotActive(slot),
                    hasLiveSlot ? EomFastGate.faultCountForSlot(slot) : 0,
                    hasLiveSlot ? EomFastGate.faultThresholdForSlot(slot) : desc.faultTripThreshold
            ));
        }
        hooks.sort(Comparator.comparing(ManagedHookReport::unitId));
        return hooks;
    }

    public record DagEdge(String fromUnitId, String toUnitId) {
        public DagEdge {
            Objects.requireNonNull(fromUnitId, "fromUnitId");
            Objects.requireNonNull(toUnitId, "toUnitId");
        }
    }

    public record RejectedNodeReport(
            String unitId,
            String owner,
            String stage,
            String reasonCode,
            String detail
    ) {
        public RejectedNodeReport {
            Objects.requireNonNull(unitId, "unitId");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(reasonCode, "reasonCode");
            Objects.requireNonNull(detail, "detail");
        }
    }

    public record NodeReport(
            String unitId,
            String owner,
            String programId,
            String nodeId,
            String scope,
            String intrusiveness,
            int arbitrationPriority,
            boolean hostBaseline,
            String mergeGroup,
            Set<String> isolatedSlots,
            Set<String> sealedSlots,
            Set<String> touchedSlots,
            boolean bytecodeWoven,
            String enclosingEnvelopeClass,
            String mixinClassName,
            String methodName,
            String injectorKind,
            String side,
            String faultPolicy,
            String faultGroup,
            int fastGateSlotId,
            boolean slotActive,
            int faultCount,
            int faultThreshold
    ) {
        public NodeReport {
            Objects.requireNonNull(unitId, "unitId");
            Objects.requireNonNull(owner, "owner");
            programId = programId != null ? programId : "";
            nodeId = nodeId != null ? nodeId : "";
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(intrusiveness, "intrusiveness");
            mergeGroup = mergeGroup != null ? mergeGroup : "";
            isolatedSlots = isolatedSlots == null ? Set.of() : Set.copyOf(isolatedSlots);
            sealedSlots = sealedSlots == null ? Set.of() : Set.copyOf(sealedSlots);
            touchedSlots = touchedSlots == null ? Set.of() : Set.copyOf(touchedSlots);
            enclosingEnvelopeClass = enclosingEnvelopeClass != null ? enclosingEnvelopeClass : "";
            mixinClassName = mixinClassName != null ? mixinClassName : "";
            methodName = methodName != null ? methodName : "";
            injectorKind = injectorKind != null ? injectorKind : "";
            side = side != null ? side : "";
            faultPolicy = faultPolicy != null ? faultPolicy : "";
            faultGroup = faultGroup != null ? faultGroup : "";
        }

        public boolean isFaultTripped() {
            return !slotActive && faultThreshold > 0 && faultCount >= faultThreshold;
        }
    }

    public record TargetPointReport(
            String targetPoint,
            int epoch,
            int stateSlotCount,
            List<NodeReport> admittedNodes,
            List<RejectedNodeReport> rejectedNodes,
            List<DagEdge> dagEdges,
            List<String> warnings
    ) {
        public TargetPointReport {
            Objects.requireNonNull(targetPoint, "targetPoint");
            admittedNodes = admittedNodes == null ? List.of() : List.copyOf(admittedNodes);
            rejectedNodes = rejectedNodes == null ? List.of() : List.copyOf(rejectedNodes);
            dagEdges = dagEdges == null ? List.of() : List.copyOf(dagEdges);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /**
     * 采集当前进程内实时 EOM 注入点、整数槽状态与动态分派计划快照。
     */
    public static EomInspectionSnapshot captureLive() {
        EomFastGate.ensureClasspathDescriptorsLoaded();
        EomEngineSpi engine = EomFastGate.primaryOrLatestEngine();
        return captureLive(engine);
    }

    /**
     * 基于指定的受管引擎实例（可为 {@code null}）与 {@link EomFastGate} 实时状态生成检视快照。
     */
    public static EomInspectionSnapshot captureLive(EomEngineSpi engine) {
        EomFastGate.ensureClasspathDescriptorsLoaded();
        List<EomManagedNodeDescriptor> loadedNodes = EomFastGate.allLoadedNodes();
        Map<String, EomManagedNodeDescriptor> descByUnit = new LinkedHashMap<>(loadedNodes.size() * 2 + 1);
        Map<String, List<EomManagedNodeDescriptor>> descByTarget = new LinkedHashMap<>();
        Map<String, EomUnitSpec> fallbackCatalog = new LinkedHashMap<>(loadedNodes.size() * 2 + 1);

        for (EomManagedNodeDescriptor desc : loadedNodes) {
            String uidLower = desc.spec.unitId().toLowerCase(Locale.ROOT);
            descByUnit.put(uidLower, desc);
            fallbackCatalog.put(uidLower, desc.spec);
            descByTarget.computeIfAbsent(desc.spec.targetPoint(), k -> new ArrayList<>()).add(desc);
        }

        Map<String, CompiledDispatchPlan> enginePlans = engine != null ? engine.exportAllPlans() : Collections.emptyMap();
        Set<String> allTargets = new LinkedHashSet<>(enginePlans.keySet());
        allTargets.addAll(descByTarget.keySet());

        List<String> sortedTargets = new ArrayList<>(allTargets);
        Collections.sort(sortedTargets);

        List<TargetPointReport> reports = new ArrayList<>(sortedTargets.size());
        Map<String, Map<String, String>> mergedPresetRedirects = new LinkedHashMap<>();
        Map<String, String> mergedInjectionRedirects = new LinkedHashMap<>();

        int totalNodes = 0;
        int activeCount = 0;
        int bypassedCount = 0;

        for (String tp : sortedTargets) {
            CompiledDispatchPlan plan = enginePlans.get(tp);
            if (plan == null) {
                List<EomManagedNodeDescriptor> localGroup = descByTarget.getOrDefault(tp, Collections.emptyList());
                List<EomUnitSpec> specs = new ArrayList<>(localGroup.size());
                for (EomManagedNodeDescriptor d : localGroup) {
                    specs.add(d.spec);
                }
                plan = EomPlanCompiler.compile(
                        tp,
                        specs,
                        1,
                        Collections.emptySet(),
                        Collections.emptySet(),
                        EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
                        fallbackCatalog
                );
            }

            List<NodeReport> admittedReports = new ArrayList<>(plan.orderedUnits().size());
            for (EomUnitSpec spec : plan.orderedUnits()) {
                EomManagedNodeDescriptor desc = descByUnit.get(spec.unitId().toLowerCase(Locale.ROOT));
                NodeReport nr = buildNodeReport(spec, desc, true);
                admittedReports.add(nr);
                totalNodes++;
                if (nr.slotActive()) {
                    activeCount++;
                } else {
                    bypassedCount++;
                }
            }

            List<RejectedNodeReport> rejectedReports = new ArrayList<>(plan.rejectedUnits().size());
            for (EomRejectionRecord rej : plan.rejectedUnits()) {
                rejectedReports.add(new RejectedNodeReport(
                        rej.unitId(),
                        rej.owner(),
                        rej.stage(),
                        rej.reasonCode(),
                        rej.detail()
                ));
                totalNodes++;
                bypassedCount++;
            }

            List<DagEdge> edges = new ArrayList<>();
            for (Map.Entry<String, Set<String>> e : plan.dagSuccessors().entrySet()) {
                String from = e.getKey();
                for (String to : e.getValue()) {
                    edges.add(new DagEdge(from, to));
                }
            }

            for (Map.Entry<String, Map<String, String>> pe : plan.presetRedirects().entrySet()) {
                mergedPresetRedirects.computeIfAbsent(pe.getKey(), k -> new LinkedHashMap<>()).putAll(pe.getValue());
            }
            mergedInjectionRedirects.putAll(plan.injectionRedirects());

            reports.add(new TargetPointReport(
                    tp,
                    plan.epoch(),
                    plan.stateLayout().slotCount(),
                    admittedReports,
                    rejectedReports,
                    edges,
                    plan.warnings()
            ));
        }

        return new EomInspectionSnapshot(
                SCHEMA_VERSION,
                System.currentTimeMillis(),
                true,
                EomFastGate.activeEngineCount(),
                totalNodes,
                activeCount,
                bypassedCount,
                reports,
                mergedPresetRedirects,
                mergedInjectionRedirects,
                describeHooks(loadedNodes, true)
        );
    }

    /**
     * 离线无副作用采集：扫描外部 {@link ClassLoader}（如模组 JAR 集合或 IDE 编译输出目录）中的受管描述符并静态编译全部目标点。
     */
    public static EomInspectionSnapshot captureOffline(ClassLoader targetClassLoader) {
        List<EomManagedNodeDescriptor> offlineNodes = EomFastGate.scanDescriptorsOffline(targetClassLoader);
        return captureFromOfflineDescriptors(offlineNodes);
    }

    /**
     * 从给定的描述符集合静态编译生成离线检视快照（供 IDE 插件或单测直接传入内存描述符）。
     */
    public static EomInspectionSnapshot captureFromOfflineDescriptors(List<EomManagedNodeDescriptor> descriptors) {
        if (descriptors == null || descriptors.isEmpty()) {
            return new EomInspectionSnapshot(
                    SCHEMA_VERSION,
                    System.currentTimeMillis(),
                    false,
                    0,
                    0,
                    0,
                    0,
                    List.of(),
                    Collections.emptyMap(),
                    Collections.emptyMap(),
                    List.of()
            );
        }
        Map<String, EomManagedNodeDescriptor> descByUnit = new LinkedHashMap<>(descriptors.size() * 2 + 1);
        Map<String, List<EomManagedNodeDescriptor>> byTarget = new LinkedHashMap<>();
        Map<String, EomUnitSpec> globalCatalog = new LinkedHashMap<>(descriptors.size() * 2 + 1);

        for (EomManagedNodeDescriptor desc : descriptors) {
            String uidLower = desc.spec.unitId().toLowerCase(Locale.ROOT);
            descByUnit.put(uidLower, desc);
            globalCatalog.put(uidLower, desc.spec);
            byTarget.computeIfAbsent(desc.spec.targetPoint(), k -> new ArrayList<>()).add(desc);
        }

        List<String> sortedTargets = new ArrayList<>(byTarget.keySet());
        Collections.sort(sortedTargets);

        List<TargetPointReport> reports = new ArrayList<>(sortedTargets.size());
        Map<String, Map<String, String>> mergedPresets = new LinkedHashMap<>();
        Map<String, String> mergedInjections = new LinkedHashMap<>();
        int totalNodes = 0;
        int activeCount = 0;
        int bypassedCount = 0;

        for (String tp : sortedTargets) {
            List<EomManagedNodeDescriptor> group = byTarget.get(tp);
            List<EomUnitSpec> specs = new ArrayList<>(group.size());
            for (EomManagedNodeDescriptor d : group) {
                specs.add(d.spec);
            }
            CompiledDispatchPlan plan = EomPlanCompiler.compile(
                    tp,
                    specs,
                    1,
                    Collections.emptySet(),
                    Collections.emptySet(),
                    EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
                    globalCatalog
            );

            List<NodeReport> admittedReports = new ArrayList<>(plan.orderedUnits().size());
            for (EomUnitSpec spec : plan.orderedUnits()) {
                EomManagedNodeDescriptor desc = descByUnit.get(spec.unitId().toLowerCase(Locale.ROOT));
                admittedReports.add(buildNodeReport(spec, desc, false));
                totalNodes++;
                activeCount++;
            }

            List<RejectedNodeReport> rejectedReports = new ArrayList<>(plan.rejectedUnits().size());
            for (EomRejectionRecord rej : plan.rejectedUnits()) {
                rejectedReports.add(new RejectedNodeReport(
                        rej.unitId(),
                        rej.owner(),
                        rej.stage(),
                        rej.reasonCode(),
                        rej.detail()
                ));
                totalNodes++;
                bypassedCount++;
            }

            List<DagEdge> edges = new ArrayList<>();
            for (Map.Entry<String, Set<String>> e : plan.dagSuccessors().entrySet()) {
                for (String to : e.getValue()) {
                    edges.add(new DagEdge(e.getKey(), to));
                }
            }

            for (Map.Entry<String, Map<String, String>> pe : plan.presetRedirects().entrySet()) {
                mergedPresets.computeIfAbsent(pe.getKey(), k -> new LinkedHashMap<>()).putAll(pe.getValue());
            }
            mergedInjections.putAll(plan.injectionRedirects());

            reports.add(new TargetPointReport(
                    tp,
                    plan.epoch(),
                    plan.stateLayout().slotCount(),
                    admittedReports,
                    rejectedReports,
                    edges,
                    plan.warnings()
            ));
        }

        return new EomInspectionSnapshot(
                SCHEMA_VERSION,
                System.currentTimeMillis(),
                false,
                0,
                totalNodes,
                activeCount,
                bypassedCount,
                reports,
                mergedPresets,
                mergedInjections,
                describeHooks(descriptors, false)
        );
    }

    private static NodeReport buildNodeReport(
            EomUnitSpec spec,
            EomManagedNodeDescriptor desc,
            boolean liveMode
    ) {
        String programId = "";
        String nodeId = "";
        if (desc != null) {
            programId = desc.programId;
            nodeId = desc.nodeId;
        } else {
            int colonIdx = spec.unitId().indexOf(':');
            String rest = colonIdx >= 0 ? spec.unitId().substring(colonIdx + 1) : spec.unitId();
            int slashIdx = rest.indexOf('/');
            if (slashIdx >= 0) {
                programId = rest.substring(0, slashIdx);
                nodeId = rest.substring(slashIdx + 1);
            } else {
                nodeId = rest;
            }
        }

        int slotId = -1;
        boolean slotActive = true;
        int faultCount = 0;
        int faultThreshold = 0;

        if (desc != null) {
            slotId = desc.slotId;
            faultThreshold = desc.faultTripThreshold;
            if (liveMode && slotId > 0) {
                slotActive = EomFastGate.isSlotActive(slotId);
                faultCount = EomFastGate.faultCountForSlot(slotId);
                faultThreshold = EomFastGate.faultThresholdForSlot(slotId);
            }
        } else if (liveMode) {
            Integer boundSlot = EomFastGate.slotIdForUnit(spec.unitId());
            if (boundSlot != null && boundSlot > 0) {
                slotId = boundSlot;
                slotActive = EomFastGate.isSlotActive(slotId);
                faultCount = EomFastGate.faultCountForSlot(slotId);
                faultThreshold = EomFastGate.faultThresholdForSlot(slotId);
            }
        }

        return new NodeReport(
                spec.unitId(),
                spec.owner(),
                programId,
                nodeId,
                spec.scope().name(),
                spec.intrusiveness().name(),
                spec.arbitrationPriority(),
                spec.isHostBaseline(),
                spec.mergeGroup() != null ? spec.mergeGroup() : "",
                spec.isolatedSlots(),
                spec.sealedSlots(),
                spec.touchedSlots(),
                desc != null,
                desc != null ? desc.enclosingClassName : "",
                desc != null ? desc.mixinBinaryName : "",
                desc != null ? desc.sourceMethodName : "",
                desc != null ? desc.injectorKind : "DYNAMIC_V7",
                desc != null ? desc.side.name() : "COMMON",
                desc != null ? desc.faultPolicy.name() : "ENGINE_MANAGED",
                desc != null ? desc.faultGroup : "",
                slotId,
                slotActive,
                faultCount,
                faultThreshold
        );
    }

    private static Map<String, Map<String, String>> freezeNestedStringMap(Map<String, Map<String, String>> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, String>> out = new LinkedHashMap<>(src.size());
        for (Map.Entry<String, Map<String, String>> e : src.entrySet()) {
            Map<String, String> inner = e.getValue();
            out.put(
                    e.getKey(),
                    inner == null || inner.isEmpty()
                            ? Collections.emptyMap()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(inner))
            );
        }
        return Collections.unmodifiableMap(out);
    }
}
