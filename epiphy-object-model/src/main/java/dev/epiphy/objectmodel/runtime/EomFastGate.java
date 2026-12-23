// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.runtime;

import dev.epiphy.objectmodel.DefaultEomEngine;
import dev.epiphy.objectmodel.EomPublication;
import dev.epiphy.objectmodel.EomPlanCompiler;
import dev.epiphy.objectmodel.EomV7Codec;
import dev.epiphy.objectmodel.api.CompiledDispatchPlan;
import dev.epiphy.objectmodel.api.EomEngineSpi;
import dev.epiphy.objectmodel.api.EomFaultPolicy;
import dev.epiphy.objectmodel.api.EomIntrusiveness;
import dev.epiphy.objectmodel.api.EomMissingDepPolicy;
import dev.epiphy.objectmodel.api.EomMixinSide;
import dev.epiphy.objectmodel.api.EomPresetRedirect;
import dev.epiphy.objectmodel.api.EomRelationPatch;
import dev.epiphy.objectmodel.api.EomScope;
import dev.epiphy.objectmodel.api.EomTieBreakPolicy;
import dev.epiphy.objectmodel.api.EomUnitSpec;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 面向方法级 {@code @EomNode} 织入字节码的整数下标快速门禁与分组异常熔断表（{@code EomFastGate}）。
 *
 * <p>工作机制与已知边界：
 * <ul>
 *   <li>每个 {@code @EomNode} 注入方法默认拥有独立的整数 {@code slotId} 与独立故障计数器，单个非关键节点抛错熔断不会连坐同信封或同 {@code @Mixin} 类下的其他健康方法；</li>
 *   <li>当同一 {@code @V7Envelope} 下的成对方法（如 {@code HEAD} 压栈与 {@code RETURN} 弹栈）显式声明相同的非空 {@code faultGroup} 时，它们共享同一 {@code slotId}；槽位有效激活态由组内全部成员激活状态的逻辑与决定；</li>
 *   <li>对于 {@link VirtualMachineError} 与 {@link LinkageError} 等致命 JVM 错误，{@link #onMethodFault(int, Throwable)} 直接原样重抛而不吞没，其余运行时异常记录首条诊断与熔断摘要日志；</li>
 *   <li>热路径 {@link #isSlotActive(int)} 读取一次 volatile 快照，执行数组边界检查与下标读取；</li>
 *   <li>已知边界：本类作为纯 Java 17 通用前置组件运行，不直接引用上层 {@code epiphy-core} 或 {@code epiphy-bus}；类加载早期通过 {@code META-INF/epiphy/eom-nodes.index} 独立完成静态预加载与仲裁，外部宿主或控制总线在场时可通过 {@link #setPrimaryEngine(EomEngineSpi)} 与 {@link #setPresetRedirectBridge(Consumer)} 可选接入协同治理。</li>
 * </ul>
 */
public final class EomFastGate {

    public static final String INDEX_RESOURCE_PATH = "META-INF/epiphy/eom-nodes.index";
    private static final int INITIAL_CAPACITY = 256;
    private static final Logger FALLBACK_LOGGER = Logger.getLogger("EpiphyEOM");

    private static final Object REGISTRY_LOCK = new Object();
    private static final Object LIFECYCLE_LOCK = new Object();
    private static final AtomicInteger NEXT_SLOT_COUNTER = new AtomicInteger(1); // 0 号槽保留为默认开启安全槽

    private record GatePublishedSnapshot(
            long version,
            boolean[] activeFlags,
            Map<String, Integer> unitOrderRanks,
            Map<String, String> injectionRedirects,
            BiFunction<String, String, String> presets,
            EomEngineSpi publisher
    ) {}

    private static volatile GatePublishedSnapshot publishedSnapshot = new GatePublishedSnapshot(
            0L,
            createTrueFilledArray(INITIAL_CAPACITY),
            Collections.emptyMap(),
            Collections.emptyMap(), null, null
    );
    private static volatile EomEngineSpi primaryPublisher;
    private static long publicationGeneration = 0L;
    private static volatile Consumer<String> diagnosticSink = msg -> FALLBACK_LOGGER.log(Level.WARNING, msg);
    private static volatile Consumer<BiFunction<String, String, String>> presetRedirectBridge;
    // A previously installed bridge always follows the current snapshot, even during a handover.
    private static final BiFunction<String, String, String> LIVE_PRESETS = (domain, id) -> {
        String resolved = resolveActivePresetRedirect(domain, id);
        return id.equals(resolved) ? null : resolved;
    };

    private static final ConcurrentHashMap<Integer, Integer> faultThresholds = new ConcurrentHashMap<>();
    private static final Set<Integer> manuallyBypassedSlots = new java.util.HashSet<>();
    private static volatile ConcurrentHashMap<Integer, AtomicInteger> faultCounters = new ConcurrentHashMap<>();
    // Only bound standby publishers retain counters. Removing a publisher releases its history.
    private static final Map<EomEngineSpi, ConcurrentHashMap<Integer, AtomicInteger>> standbyFaults =
            new java.util.IdentityHashMap<>();
    private static final ConcurrentHashMap<String, Integer> slotByKey = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, CopyOnWriteArrayList<String>> unitIdsBySlot = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> slotByUnitId = new ConcurrentHashMap<>();
    // Registry lock only. During engine publication the rank keys are the complete admission set.
    // Bootstrap and legacy SPI writes have explicit flags which can exist before a slot is allocated.
    private static Set<String> admittedUnits;
    private static final Map<String, Boolean> standaloneActivation = new LinkedHashMap<>();
    private static final ThreadLocal<Map<String, Object>> threadSharedState = ThreadLocal.withInitial(LinkedHashMap::new);
    private static final ConcurrentHashMap<String, CopyOnWriteArrayList<EomManagedNodeDescriptor>> nodesByMixinBinaryName = new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<EomManagedNodeDescriptor> allNodes = new CopyOnWriteArrayList<>();
    private static volatile List<EomEngineSpi> boundEngines = List.of();
    private static final Set<Integer> scannedLoaders = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Set<Integer>> activeFaultSlotsInThread = ThreadLocal.withInitial(HashSet::new);

    private EomFastGate() {}

    public static void setDiagnosticSink(Consumer<String> sink) {
        diagnosticSink = sink != null ? sink : (msg -> FALLBACK_LOGGER.log(Level.WARNING, msg));
    }

    /**
     * 注册可选的外部预设重定向同步钩子（例如当 {@code epiphy-core} 在场时桥接至 {@code PresetRegistry}；未安装时保持 {@code null} 独立运行）。
     */
    public static void setPresetRedirectBridge(Consumer<BiFunction<String, String, String>> bridge) {
        synchronized (LIFECYCLE_LOCK) {
            presetRedirectBridge = bridge;
            notifyPresetBridge();
        }
    }

    /**
     * 供无外部预设中心的纯 Java 调用方直接查询当前活跃 EOM 引擎的预设重定向结果。
     */
    public static String resolveActivePresetRedirect(String domain, String presetId) {
        BiFunction<String, String, String> resolver = publishedSnapshot.presets();
        if (resolver == null) {
            return presetId;
        }
        String redirected = resolver.apply(domain, presetId);
        return redirected != null ? redirected : presetId;
    }

    /**
     * 供 ASM 织入字节码在每次进入受管方法首部直接调用的快速布尔门禁。
     */
    public static boolean isSlotActive(int slotId) {
        boolean[] arr = publishedSnapshot.activeFlags();
        return (slotId >= 0 && slotId < arr.length) ? arr[slotId] : true;
    }

    /**
     * 供 ASM 织入字节码在捕获受管方法未处理异常时调用的原子熔断入口。
     * 若捕获到 {@link VirtualMachineError} 或 {@link LinkageError}，立即原样向上抛出而不吞没。
     */
    public static void onMethodFault(int slotId, Throwable error) {
        if (error instanceof VirtualMachineError vmErr) {
            throw vmErr;
        }
        if (error instanceof LinkageError linkErr) {
            throw linkErr;
        }
        synchronized (LIFECYCLE_LOCK) {
            recordSlotFault(slotId, error);
        }
    }

    private static void recordSlotFault(int slotId, Throwable error) {
        Integer thresholdObj = faultThresholds.get(slotId);
        int threshold = thresholdObj != null ? thresholdObj : 3;
        if (threshold <= 0) {
            return;
        }
        int count = faultCounters.computeIfAbsent(slotId, k -> new AtomicInteger(0)).incrementAndGet();
        String errSummary = (error != null)
                ? (error.getClass().getSimpleName() + ": " + (error.getMessage() != null ? error.getMessage() : "no message"))
                : "unknown fault";

        if (count == 1 && count < threshold) {
            List<String> units = snapshotUnitsForSlot(slotId);
            emitDiagnostic("[EOM] Managed node fault on slot=" + slotId + " units=" + units
                    + " (" + count + "/" + threshold + "): " + errSummary);
        }

        if (count < threshold) return;
        if (!isSlotFaultTripped(slotId)) return;
        List<String> boundUnits;
        boolean newlyTripped;
        synchronized (REGISTRY_LOCK) {
            CopyOnWriteArrayList<String> list = unitIdsBySlot.get(slotId);
            boundUnits = (list != null && !list.isEmpty()) ? new ArrayList<>(list) : Collections.emptyList();
            newlyTripped = isSlotActive(slotId);
            setSlotActiveInternalLocked(slotId, false);
        }
        if (newlyTripped) {
            emitDiagnostic("[EOM] Circuit breaker tripped on slot=" + slotId + " units=" + boundUnits
                    + " after " + count + " faults; latest=" + errSummary);
        }
        Set<Integer> inFlight = activeFaultSlotsInThread.get();
        if (newlyTripped && !boundUnits.isEmpty() && inFlight.add(slotId)) {
            try {
                if (primaryPublisher != null) {
                    EomEngineSpi engine = primaryPublisher;
                    for (String uid : boundUnits) {
                        try {
                            engine.tripUnit(uid);
                        } catch (RuntimeException ex) {
                            emitDiagnostic("[EOM] Failed to trip " + uid + ": " + ex);
                        }
                    }
                }
            } finally {
                inFlight.remove(slotId);
            }
        }
    }

    public static int allocateOrGetSlot(String unitId) {
        return allocateOrGetSlot(unitId, unitId, 3, true);
    }

    public static int allocateOrGetSlot(
            String unitId,
            String slotShareKey,
            int faultTripThreshold,
            boolean initialActive
    ) {
        String normUid = unitId.trim().toLowerCase(Locale.ROOT);
        String trimmedKey = slotShareKey != null ? slotShareKey.trim().toLowerCase(Locale.ROOT) : "";
        String normKey = trimmedKey.isEmpty() ? normUid : trimmedKey;
        synchronized (REGISTRY_LOCK) {
            Integer existing = slotByKey.get(normKey);
            int resolved;
            if (existing != null) {
                resolved = existing;
            } else {
                resolved = NEXT_SLOT_COUNTER.getAndIncrement();
                slotByKey.put(normKey, resolved);
                faultThresholds.put(resolved, faultTripThreshold);
            }
            slotByUnitId.put(normUid, resolved);
            CopyOnWriteArrayList<String> list = unitIdsBySlot.computeIfAbsent(resolved, k -> new CopyOnWriteArrayList<>());
            if (!list.contains(normUid)) {
                list.add(normUid);
            }
            if (admittedUnits == null) standaloneActivation.putIfAbsent(normUid, primaryPublisher == null && initialActive);
            if (faultTripThreshold >= 0) {
                Integer cur = faultThresholds.get(resolved);
                if (cur == null) {
                    faultThresholds.put(resolved, faultTripThreshold);
                } else if (cur <= 0 && faultTripThreshold > 0) {
                    faultThresholds.put(resolved, faultTripThreshold);
                } else if (cur > 0 && faultTripThreshold > 0) {
                    faultThresholds.put(resolved, Math.min(cur, faultTripThreshold));
                }
            }
            boolean groupActive = areAllUnitsActive(list);
            refreshSlotLocked(resolved, groupActive);
            return resolved;
        }
    }

    public static void syncUnitActiveState(String unitId, boolean active) {
        String normUid = unitId.trim().toLowerCase(Locale.ROOT);
        synchronized (REGISTRY_LOCK) {
            if (primaryPublisher != null) return;
            standaloneActivation.put(normUid, active);
            Integer slotObj = slotByUnitId.get(normUid);
            if (slotObj == null) {
                // 尚未由描述符或显式 allocateOrGetSlot 建槽时仅缓存激活态，避免误用默认键与默认阈值抢先建槽
                return;
            }
            int slot = slotObj;
            CopyOnWriteArrayList<String> members = unitIdsBySlot.get(slot);
            boolean groupActive = (members == null || members.isEmpty()) ? active : areAllUnitsActive(members);
            refreshSlotLocked(slot, groupActive);
        }
    }

    /**
     * 批量原子同步引擎编译结果至 FastGate（兼容无显式发布者身份的直接测试调用）。
     */
    public static void syncBatch(
            Map<String, Boolean> unitActive,
            Map<String, Integer> unitRanks,
            Map<String, String> injectionRedirects,
            Set<String> resetFaultUnitIds
    ) {
        syncBatchInternal(null, false, unitActive, unitRanks, injectionRedirects, resetFaultUnitIds);
    }

    /**
     * 带发布权归属校验的批量原子同步：仅当前主发布引擎 {@code primaryPublisher} 允许更新全局 FastGate 快照；
     * 失去发布权的旧引擎调用时直接返回 {@code false}，不污染当前主引擎的活跃槽位、顺序秩与重定向表。
     */
    public static boolean syncBatchForEngine(
            EomEngineSpi publisher,
            Map<String, Boolean> unitActive,
            Map<String, Integer> unitRanks,
            Map<String, String> injectionRedirects,
            Set<String> resetFaultUnitIds
    ) {
        if (publisher == null) {
            return false;
        }
        return syncBatchInternal(publisher, true, unitActive, unitRanks, injectionRedirects, resetFaultUnitIds);
    }

    /** Read only the staged immutable publication while holding the gate lock, never the engine lock. */
    public static void publishCompiled(DefaultEomEngine engine, Set<String> resets) {
        synchronized (REGISTRY_LOCK) {
            if (engine == primaryPublisher) {
                installLocked(engine.gatePublication(), resets);
            } else {
                var parked = standbyFaults.get(engine);
                if (parked != null) resetCounters(parked, resets);
            }
        }
    }

    private static void installLocked(EomPublication publication, Set<String> resets) {
        standaloneActivation.clear();
        admittedUnits = primaryPublisher == null ? null : publication.ranks().keySet();
        if (primaryPublisher == null) for (String uid : slotByUnitId.keySet()) standaloneActivation.put(uid, false);
        BiFunction<String, String, String> presets = null;
        if (primaryPublisher instanceof DefaultEomEngine) presets = publication::resolvePreset;
        else if (primaryPublisher != null) {
            var external = primaryPublisher;
            presets = (domain, id) -> {
                String resolved = publication.resolvePreset(domain, id);
                return id.equals(resolved) ? external.resolvePresetRedirect(domain, id) : resolved;
            };
        }
        publishFlagsLocked(publication.ranks(), publication.injections(), presets, resets);
    }

    // Legacy incremental helpers are for standalone bootstrap. They cannot overwrite a live engine.
    private static boolean syncBatchInternal(EomEngineSpi publisher, boolean replace,
            Map<String, Boolean> unitActive, Map<String, Integer> unitRanks,
            Map<String, String> injectionRedirects, Set<String> resetFaultUnitIds) {
        synchronized (REGISTRY_LOCK) {
            if (publisher != primaryPublisher) return false;
            if (publisher instanceof DefaultEomEngine local) {
                // Legacy callers may request a refresh, but stale maps cannot override the compiler.
                installLocked(local.gatePublication(), Set.of());
                return true;
            }
            if (replace) {
                admittedUnits = null;
                standaloneActivation.clear();
                for (String uid : slotByUnitId.keySet()) standaloneActivation.put(uid, false);
            }
            if (unitActive != null) unitActive.forEach((id, active) -> {
                if (id != null && !id.isBlank()) standaloneActivation.put(id.trim().toLowerCase(Locale.ROOT), Boolean.TRUE.equals(active));
            });
            var ranks = new LinkedHashMap<String, Integer>();
            if (!replace) ranks.putAll(publishedSnapshot.unitOrderRanks());
            if (unitRanks != null) unitRanks.forEach((id, rank) -> {
                if (id != null && !id.isBlank()) ranks.put(id.trim().toLowerCase(Locale.ROOT), rank == null ? -1 : rank);
            });
            publishFlagsLocked(Map.copyOf(ranks), injectionRedirects == null ? Map.of() : Map.copyOf(injectionRedirects),
                    publishedSnapshot.presets(), resetFaultUnitIds);
            return true;
        }
    }

    private static void resetCounters(Map<Integer, AtomicInteger> counters, Set<String> resets) {
        if (resets != null) for (String id : resets) {
            if (id == null || id.isBlank()) continue;
            Integer slot = slotByUnitId.get(id.trim().toLowerCase(Locale.ROOT));
            if (slot != null) counters.remove(slot);
        }
    }

    private static void publishFlagsLocked(Map<String, Integer> ranks, Map<String, String> redirects,
            BiFunction<String, String, String> presets, Set<String> resets) {
        resetCounters(faultCounters, resets);
        boolean[] flags = publishedSnapshot.activeFlags().clone();
        for (var entry : unitIdsBySlot.entrySet()) {
            int slot = entry.getKey();
            if (slot >= flags.length) {
                boolean[] bigger = createTrueFilledArray(Math.max(flags.length * 2, slot + 1));
                System.arraycopy(flags, 0, bigger, 0, flags.length);
                flags = bigger;
            }
            flags[slot] = areAllUnitsActive(entry.getValue()) && !manuallyBypassedSlots.contains(slot)
                    && !isSlotFaultTripped(slot);
        }
        publishedSnapshot = new GatePublishedSnapshot(++publicationGeneration, flags, ranks, redirects, presets, primaryPublisher);
    }

    public static Integer slotIdForUnit(String unitId) {
        return slotByUnitId.get(unitId.trim().toLowerCase(Locale.ROOT));
    }

    public static int faultCountForSlot(int slotId) {
        AtomicInteger counter = faultCounters.get(slotId);
        return counter != null ? counter.get() : 0;
    }

    /**
     * 同步指定 EOM 单元经 Stage B 拓扑编译后的顺序秩（-1 表示未准入）。
     */
    public static void syncUnitOrderRank(String unitId, int rank) {
        if (unitId == null || unitId.isBlank()) return;
        String clean = unitId.trim().toLowerCase(Locale.ROOT);
        synchronized (REGISTRY_LOCK) {
            if (primaryPublisher != null) return;
            GatePublishedSnapshot prev = publishedSnapshot;
            Map<String, Integer> nextRanks = new LinkedHashMap<>(prev.unitOrderRanks());
            if (rank < 0) {
                nextRanks.remove(clean);
            } else {
                nextRanks.put(clean, rank);
            }
            publishedSnapshot = new GatePublishedSnapshot(
                    ++publicationGeneration,
                    prev.activeFlags(),
                    nextRanks.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(nextRanks),
                    prev.injectionRedirects(), prev.presets(), prev.publisher()
            );
        }
    }

    public static int getUnitOrderRank(String unitId) {
        if (unitId == null || unitId.isBlank()) return -1;
        return publishedSnapshot.unitOrderRanks().getOrDefault(unitId.trim().toLowerCase(Locale.ROOT), -1);
    }

    /**
     * 同步运行期活跃的宿主目标点重定向表（由引擎重编译后以不可变快照整体替换）。
     */
    public static void syncInjectionRedirects(Map<String, String> redirects) {
        synchronized (REGISTRY_LOCK) {
            if (primaryPublisher != null) return;
            GatePublishedSnapshot prev = publishedSnapshot;
            Map<String, String> nextRedirects = (redirects == null || redirects.isEmpty())
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(redirects));
            publishedSnapshot = new GatePublishedSnapshot(
                    ++publicationGeneration,
                    prev.activeFlags(),
                    prev.unitOrderRanks(),
                    nextRedirects, prev.presets(), prev.publisher()
            );
        }
    }

    public static String resolveActiveInjectionRedirect(String targetPoint) {
        if (targetPoint == null || targetPoint.isBlank()) return targetPoint;
        String clean = targetPoint.trim();
        return publishedSnapshot.injectionRedirects().getOrDefault(clean, clean);
    }

    /**
     * 面向 `@EomNode(sharedStateKeys = ...)` 的线程隔离运行期共享状态槽读写接口。
     */
    public static void putSharedState(String key, Object value) {
        if (key == null || key.isBlank()) return;
        Map<String, Object> map = threadSharedState.get();
        if (value == null) {
            map.remove(key);
        } else if (map.size() < 256 || map.containsKey(key)) {
            map.put(key, value);
        }
    }

    public static Object getSharedState(String key) {
        if (key == null || key.isBlank()) return null;
        return threadSharedState.get().get(key);
    }

    public static void clearSharedState() {
        threadSharedState.remove();
    }

    public static int faultThresholdForSlot(int slotId) {
        Integer threshold = faultThresholds.get(slotId);
        return threshold != null ? threshold : 3;
    }

    /**
     * 清零指定整数槽的累计异常计数并显式设置运行期开关态（供调试面板复位熔断槽位或临时旁路非关键节点）。
     */
    public static boolean resetSlotFaultAndSetActive(int slotId, boolean active) {
        if (slotId <= 0) {
            return false;
        }
        synchronized (LIFECYCLE_LOCK) {
            List<String> members;
            synchronized (REGISTRY_LOCK) {
                List<String> bound = unitIdsBySlot.get(slotId);
                if (bound == null || bound.isEmpty()) return false;
                members = List.copyOf(bound);
                if (!active) {
                    manuallyBypassedSlots.add(slotId);
                    setSlotActiveInternalLocked(slotId, false);
                    return true;
                }
            }
            if (primaryPublisher != null) {
                for (String uid : members) primaryPublisher.resetUnitFault(uid);
            }
            synchronized (REGISTRY_LOCK) {
                AtomicInteger counter = faultCounters.get(slotId);
                if (counter != null) counter.set(0);
                manuallyBypassedSlots.remove(slotId);
                refreshSlotLocked(slotId, areAllUnitsActive(members));
                return isSlotActive(slotId);
            }
        }
    }

    public static boolean isSlotFaultTripped(int slotId) {
        int threshold = faultThresholdForSlot(slotId);
        return threshold > 0 && faultCountForSlot(slotId) >= threshold;
    }

    private static void refreshSlotLocked(int slotId, boolean admitted) {
        setSlotActiveInternalLocked(slotId, admitted && !manuallyBypassedSlots.contains(slotId) && !isSlotFaultTripped(slotId));
    }

    public static EomEngineSpi primaryOrLatestEngine() {
        // The registry can already contain the successor while its gates are being prepared.
        return publishedSnapshot.publisher();
    }

    /**
     * 无全局副作用的离线描述符扫描器：解析给定 {@link ClassLoader} 下的全部 {@code META-INF/epiphy/eom-nodes.index}，
     * 不修改当前 JVM 的全局 {@code activeFlags} 或已绑定引擎，供外部 CLI / IDE 检视工具直接调用。
     */
    public static List<EomManagedNodeDescriptor> scanDescriptorsOffline(ClassLoader classLoader) {
        if (classLoader == null) {
            return Collections.emptyList();
        }
        List<EomManagedNodeDescriptor> out = new ArrayList<>();
        try {
            Enumeration<URL> urls = classLoader.getResources(INDEX_RESOURCE_PATH);
            Set<String> seenPaths = new LinkedHashSet<>();
            while (urls.hasMoreElements()) {
                URL url = urls.nextElement();
                try (InputStream ins = url.openStream();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(ins, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                            seenPaths.add(trimmed);
                        }
                    }
                }
            }
            int syntheticSlot = 1;
            for (String resPath : seenPaths) {
                URL resUrl = classLoader.getResource(resPath);
                if (resUrl == null) {
                    continue;
                }
                Properties props = new Properties();
                try (InputStream ins = resUrl.openStream();
                     InputStreamReader reader = new InputStreamReader(ins, StandardCharsets.UTF_8)) {
                    props.load(reader);
                }
                out.add(parseNodeDescriptorDetached(props, syntheticSlot++));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static List<EomManagedNodeDescriptor> nodesForMixinClass(String mixinClassName) {
        CopyOnWriteArrayList<EomManagedNodeDescriptor> list =
                nodesByMixinBinaryName.get(mixinClassName.replace('/', '.'));
        return list != null ? new ArrayList<>(list) : Collections.emptyList();
    }

    public static List<EomManagedNodeDescriptor> allLoadedNodes() {
        return new ArrayList<>(allNodes);
    }

    public static List<String> discoverRelativeMixinClasses(String mixinPackage, boolean isClientEnvironment) {
        String prefix = mixinPackage.endsWith(".") ? mixinPackage : (mixinPackage + ".");
        Set<String> matched = new LinkedHashSet<>();
        for (EomManagedNodeDescriptor node : allNodes) {
            String bin = node.mixinBinaryName.replace('/', '.');
            if (!bin.startsWith(prefix)) {
                continue;
            }
            EomMixinSide effectiveSide = resolveEffectiveSide(node.side, bin);
            boolean sideAllowed = switch (effectiveSide) {
                case COMMON, AUTO -> true;
                case CLIENT -> isClientEnvironment;
                case SERVER -> !isClientEnvironment;
            };
            if (sideAllowed) {
                matched.add(bin.substring(prefix.length()));
            }
        }
        return new ArrayList<>(matched);
    }

    private static EomMixinSide resolveEffectiveSide(EomMixinSide declared, String binaryName) {
        if (declared != EomMixinSide.AUTO) {
            return declared;
        }
        if (binaryName.contains(".client.")) {
            return EomMixinSide.CLIENT;
        }
        if (binaryName.contains(".server.")) {
            return EomMixinSide.SERVER;
        }
        return EomMixinSide.COMMON;
    }

    public static void registerNodeDescriptor(EomManagedNodeDescriptor descriptor) {
        synchronized (LIFECYCLE_LOCK) {
            registerDescriptorLocked(descriptor);
        }
    }

    private static void registerDescriptorLocked(EomManagedNodeDescriptor descriptor) {
        synchronized (REGISTRY_LOCK) {
            String normUid = descriptor.spec.unitId().toLowerCase(Locale.ROOT);
            if (!containsUnitId(allNodes, normUid)) {
                allNodes.add(descriptor);
            }
            String dotMixin = descriptor.mixinBinaryName.replace('/', '.');
            CopyOnWriteArrayList<EomManagedNodeDescriptor> bucket =
                    nodesByMixinBinaryName.computeIfAbsent(dotMixin, k -> new CopyOnWriteArrayList<>());
            if (!containsUnitId(bucket, normUid)) {
                bucket.add(descriptor);
            }
        }
        for (EomEngineSpi engine : boundEngines) {
            try {
                if (engine instanceof DefaultEomEngine local) local.attachDescriptors(List.of(descriptor.spec));
                else engine.registerUnit(descriptor.spec);
            } catch (RuntimeException ex) {
                emitDiagnostic("[EOM] Descriptor registration failed for " + descriptor.spec.unitId() + ": " + ex);
            }
        }
    }

    public static void bindEngine(EomEngineSpi engine) {
        transfer(engine, false, null);
    }

    public static void setPrimaryEngine(EomEngineSpi engine) {
        transfer(engine, true, null);
    }

    public static void unbindEngine(EomEngineSpi engine) {
        if (engine != null) transfer(null, false, engine);
    }

    // Serialize lifecycle transitions and fault delivery. Never call into an engine under REGISTRY_LOCK.
    private static void transfer(EomEngineSpi next, boolean exclusive, EomEngineSpi retiring) {
        synchronized (LIFECYCLE_LOCK) {
            if (retiring != null) {
                if (retiring != primaryPublisher) {
                    synchronized (REGISTRY_LOCK) {
                        List<EomEngineSpi> nextEngines = new ArrayList<>(boundEngines);
                        nextEngines.remove(retiring);
                        boundEngines = List.copyOf(nextEngines);
                        standbyFaults.remove(retiring);
                    }
                    return;
                }
                List<EomEngineSpi> snap = boundEngines;
                int size = snap.size();
                next = size > 1 ? snap.get(size - 2) : null;
            } else if (next == null) return;

            if (next == primaryPublisher && !exclusive) return;
            if (next != null && !boundEngines.contains(next) && !allNodes.isEmpty()) {
                // Registration is transactional. Failure must leave authority, bridge and slots untouched.
                var specs = allNodes.stream().map(node -> node.spec).toList();
                if (next instanceof DefaultEomEngine local) local.attachDescriptors(specs);
                else next.registerUnitsBatch(specs);
            }
            EomPublication external = next != null && !(next instanceof DefaultEomEngine) ? EomPublication.fromPlans(next.exportAllPlans()) : null;
            synchronized (REGISTRY_LOCK) {
                EomPublication ready = next instanceof DefaultEomEngine local ? local.gatePublication() : external;
                List<EomEngineSpi> nextEngines = exclusive ? new ArrayList<>() : new ArrayList<>(boundEngines);
                if (retiring != null) nextEngines.remove(retiring);
                if (next != null) {
                    nextEngines.remove(next);
                    nextEngines.add(next);
                }
                boundEngines = List.copyOf(nextEngines);
                if (next != primaryPublisher) {
                    if (!exclusive && primaryPublisher != null && retiring == null)
                        standbyFaults.put(primaryPublisher, faultCounters);
                    var restored = standbyFaults.remove(next);
                    faultCounters = restored != null ? restored : new ConcurrentHashMap<>();
                }
                if (exclusive) standbyFaults.clear();
                primaryPublisher = next;
                installLocked(ready == null ? EomPublication.EMPTY : ready, Set.of());
            }
            notifyPresetBridge();
        }
    }

    private static void notifyPresetBridge() {
        var bridge = presetRedirectBridge;
        if (bridge != null) {
            try {
                bridge.accept(primaryPublisher == null ? null : LIVE_PRESETS);
            } catch (RuntimeException ex) {
                emitDiagnostic("[EOM] Preset bridge update failed: " + ex);
            }
        }
    }

    public static int activeEngineCount() {
        synchronized (REGISTRY_LOCK) { return boundEngines.size(); }
    }

    public static void ensureClasspathDescriptorsLoaded() {
        ensureClasspathDescriptorsLoaded(EomFastGate.class.getClassLoader());
    }

    public static void ensureClasspathDescriptorsLoaded(ClassLoader classLoader) {
        if (classLoader == null) {
            return;
        }
        int loaderKey = System.identityHashCode(classLoader);
        if (!scannedLoaders.add(loaderKey)) {
            return;
        }

        List<EomManagedNodeDescriptor> loadedBatch = new ArrayList<>();
        try {
            Enumeration<URL> urls = classLoader.getResources(INDEX_RESOURCE_PATH);
            Set<String> seenPaths = new LinkedHashSet<>();
            while (urls.hasMoreElements()) {
                URL url = urls.nextElement();
                try (InputStream ins = url.openStream();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(ins, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                            seenPaths.add(trimmed);
                        }
                    }
                }
            }
            for (String resPath : seenPaths) {
                URL resUrl = classLoader.getResource(resPath);
                if (resUrl == null) {
                    continue;
                }
                Properties props = new Properties();
                try (InputStream ins = resUrl.openStream();
                     InputStreamReader reader = new InputStreamReader(ins, StandardCharsets.UTF_8)) {
                    props.load(reader);
                }
                loadedBatch.add(parseNodeDescriptorFromProperties(props));
            }
        } catch (Throwable ex) {
            emitDiagnostic("[EOM] Failed to scan classpath descriptors: " + ex.getMessage());
        }

        if (loadedBatch.isEmpty()) {
            return;
        }

        Map<String, EomUnitSpec> globalCatalog = new LinkedHashMap<>(loadedBatch.size());
        Map<String, List<EomManagedNodeDescriptor>> byTarget = new LinkedHashMap<>();
        for (EomManagedNodeDescriptor desc : loadedBatch) {
            globalCatalog.put(desc.spec.unitId().toLowerCase(Locale.ROOT), desc.spec);
            byTarget.computeIfAbsent(desc.spec.targetPoint(), k -> new ArrayList<>()).add(desc);
        }

        for (Map.Entry<String, List<EomManagedNodeDescriptor>> entry : byTarget.entrySet()) {
            String tp = entry.getKey();
            List<EomManagedNodeDescriptor> group = entry.getValue();
            List<EomUnitSpec> groupSpecs = new ArrayList<>(group.size());
            for (EomManagedNodeDescriptor d : group) {
                groupSpecs.add(d.spec);
            }
            CompiledDispatchPlan plan = null;
            try {
                plan = EomPlanCompiler.compile(
                        tp,
                        groupSpecs,
                        1,
                        Collections.emptySet(),
                        Collections.emptySet(),
                        EomTieBreakPolicy.DETERMINISTIC_LEXICAL,
                        globalCatalog
                );
            } catch (Throwable ex) {
                emitDiagnostic("[EOM] Initial Stage A/B plan compile warning on '" + tp + "': " + ex.getMessage());
            }
            for (EomManagedNodeDescriptor desc : group) {
                boolean admitted = plan == null || plan.containsAdmittedUnit(desc.spec.unitId());
                syncUnitActiveState(desc.spec.unitId(), admitted);
                registerNodeDescriptor(desc);
            }
        }
    }

    public static EomManagedNodeDescriptor parseNodeDescriptorFromProperties(Properties props) {
        return parseNodeDescriptorInternal(props, true, -1);
    }

    public static EomManagedNodeDescriptor parseNodeDescriptorDetached(Properties props, int syntheticSlotId) {
        return parseNodeDescriptorInternal(props, false, syntheticSlotId);
    }

    private static EomManagedNodeDescriptor parseNodeDescriptorInternal(
            Properties props,
            boolean allocateLiveSlot,
            int syntheticSlotId
    ) {
        String owner = props.getProperty("owner", "").trim().toLowerCase(Locale.ROOT);
        String programId = props.getProperty("programId", "").trim().toLowerCase(Locale.ROOT);
        String nodeId = props.getProperty("nodeId", "").trim().toLowerCase(Locale.ROOT);
        String unitId = props.getProperty("unitId", owner + ":" + programId + "/" + nodeId).trim().toLowerCase(Locale.ROOT);
        String rawTp = props.getProperty("targetPoint", "").trim();
        String targetPoint = rawTp.isEmpty() ? unitId : rawTp;
        EomScope scope = EomScope.parse(props.getProperty("scope"));
        EomIntrusiveness intrusiveness = EomIntrusiveness.parse(props.getProperty("intrusiveness"));
        int prio = parseIntOrDefault(props.getProperty("arbitrationPriority"), 10);
        int tripThreshold = parseIntOrDefault(props.getProperty("faultTripThreshold"), 3);
        String faultGroup = props.getProperty("faultGroup", "").trim().toLowerCase(Locale.ROOT);
        EomFaultPolicy faultPolicy = parseEnumOrDefault(
                EomFaultPolicy.class,
                props.getProperty("faultPolicy"),
                EomFaultPolicy.SWALLOW_AND_FALLBACK
        );
        String rawInj = props.getProperty("injectorKind", "INJECT").trim().toUpperCase(Locale.ROOT);
        String injectorKind = rawInj.isEmpty() ? "INJECT" : rawInj;
        String sourceMethodDesc = props.getProperty("sourceMethodDesc", "").trim();
        EomMixinSide side = parseEnumOrDefault(EomMixinSide.class, props.getProperty("side"), EomMixinSide.AUTO);
        String enclosing = props.getProperty("enclosingClass", "").trim();
        String mixinClass = props.getProperty("mixinClass", "").trim();
        String sourceMethodName = props.getProperty("sourceMethodName", "").trim();

        Map<String, Object> coldFields = new LinkedHashMap<>();
        for (String entry : splitDelimited(props.getProperty("coldFields"), '|')) {
            EomV7Codec.putColdFieldEntry(entry, coldFields);
        }
        List<EomPresetRedirect> presetRedirects = new ArrayList<>();
        for (String entry : splitDelimited(props.getProperty("presetRedirects"), '|')) {
            presetRedirects.add(EomV7Codec.parsePresetRedirectSpec(entry));
        }
        Map<String, String> injectionRedirects = new LinkedHashMap<>();
        for (String entry : splitDelimited(props.getProperty("injectionRedirects"), '|')) {
            EomV7Codec.putInjectionRedirectEntry(entry, injectionRedirects);
        }
        List<EomRelationPatch> relationPatches = new ArrayList<>();
        for (String entry : splitDelimited(props.getProperty("relationPatches"), '|')) {
            relationPatches.add(EomV7Codec.parseRelationPatchSpec(entry));
        }

        List<String> coldParents = new ArrayList<>();
        for (String p : splitDelimited(props.getProperty("coldParents"), ',')) {
            coldParents.add(p.toLowerCase(Locale.ROOT));
        }

        EomUnitSpec spec = new EomUnitSpec(
                unitId,
                owner,
                targetPoint,
                scope,
                intrusiveness,
                prio,
                toOrderedSet(splitDelimited(props.getProperty("isolatedSlots"), ','), false),
                toOrderedSet(splitDelimited(props.getProperty("sealedSlots"), ','), false),
                toOrderedSet(splitDelimited(props.getProperty("touchedSlots"), ','), false),
                emptyToNull(props.getProperty("exportTag")),
                toOrderedSet(splitDelimited(props.getProperty("optInTags"), ','), false),
                toOrderedSet(splitDelimited(props.getProperty("targetModules"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("deniedUnits"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("deniedOwners"), ','), true),
                emptyToNull(props.getProperty("exclusiveSlot")),
                toOrderedSet(splitDelimited(props.getProperty("replacesUnits"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("conflictsWith"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("before"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("after"), ','), true),
                toOrderedSet(splitDelimited(props.getProperty("around"), ','), true),
                emptyToNull(props.getProperty("mergeGroup")),
                EomMissingDepPolicy.parse(props.getProperty("onMissingDep")),
                toOrderedSet(splitDelimited(props.getProperty("sharedStateKeys"), ','), false),
                coldParents,
                coldFields,
                presetRedirects,
                injectionRedirects,
                relationPatches,
                Boolean.parseBoolean(props.getProperty("isHostBaseline", "false").trim()),
                null
        );

        String shareKey = !faultGroup.isEmpty() ? (owner + ":" + programId + "#group:" + faultGroup) : unitId;
        int slotId = allocateLiveSlot ? allocateOrGetSlot(unitId, shareKey, tripThreshold, true) : syntheticSlotId;
        return new EomManagedNodeDescriptor(
                spec,
                programId,
                nodeId,
                enclosing,
                mixinClass,
                sourceMethodName,
                faultGroup,
                tripThreshold,
                side,
                slotId,
                faultPolicy,
                injectorKind,
                sourceMethodDesc
        );
    }

    public static void resetForTestOnly() {
        synchronized (LIFECYCLE_LOCK) {
            clearRegistryForTest();
            notifyPresetBridge();
        }
    }

    private static void clearRegistryForTest() {
        synchronized (REGISTRY_LOCK) {
            NEXT_SLOT_COUNTER.set(1);
            primaryPublisher = null;
            publicationGeneration = 0L;
            publishedSnapshot = new GatePublishedSnapshot(
                    0L,
                    createTrueFilledArray(INITIAL_CAPACITY),
                    Collections.emptyMap(),
                    Collections.emptyMap(), null, null
            );
            faultThresholds.clear();
            faultCounters.clear();
            standbyFaults.clear();
            manuallyBypassedSlots.clear();
            slotByKey.clear();
            unitIdsBySlot.clear();
            slotByUnitId.clear();
            admittedUnits = null;
            standaloneActivation.clear();
            threadSharedState.remove();
            nodesByMixinBinaryName.clear();
            allNodes.clear();
            boundEngines = List.of();
            scannedLoaders.clear();
        }
    }

    private static boolean areAllUnitsActive(List<String> unitIds) {
        for (String uid : unitIds) {
            if (admittedUnits != null ? !admittedUnits.contains(uid) : Boolean.FALSE.equals(standaloneActivation.get(uid))) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsUnitId(List<EomManagedNodeDescriptor> list, String lowerUnitId) {
        for (EomManagedNodeDescriptor d : list) {
            if (d.spec.unitId().toLowerCase(Locale.ROOT).equals(lowerUnitId)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> snapshotUnitsForSlot(int slotId) {
        CopyOnWriteArrayList<String> list = unitIdsBySlot.get(slotId);
        return list != null ? new ArrayList<>(list) : Collections.emptyList();
    }

    public static void emitDiagnostic(String message) {
        Consumer<String> sink = diagnosticSink;
        if (sink != null) {
            try {
                sink.accept(message);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void setSlotActiveInternalLocked(int slotId, boolean active) {
        GatePublishedSnapshot prev = publishedSnapshot;
        boolean[] prevFlags = prev.activeFlags();
        int newCap = prevFlags.length;
        while (newCap <= slotId) {
            newCap *= 2;
        }
        if (newCap == prevFlags.length && prevFlags[slotId] == active) {
            return;
        }
        boolean[] next = (newCap == prevFlags.length)
                ? Arrays.copyOf(prevFlags, prevFlags.length)
                : createTrueFilledArray(newCap);
        if (newCap > prevFlags.length) {
            System.arraycopy(prevFlags, 0, next, 0, prevFlags.length);
        }
        next[slotId] = active;
        publishedSnapshot = new GatePublishedSnapshot(
                ++publicationGeneration,
                next,
                prev.unitOrderRanks(),
                prev.injectionRedirects(), prev.presets(), prev.publisher()
        );
    }

    private static boolean[] createTrueFilledArray(int length) {
        boolean[] arr = new boolean[length];
        Arrays.fill(arr, true);
        return arr;
    }

    private static List<String> splitDelimited(String raw, char sep) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        int len = raw.length();
        for (int i = 0; i <= len; i++) {
            if (i == len || raw.charAt(i) == sep) {
                String token = raw.substring(start, i).trim();
                if (!token.isEmpty()) {
                    out.add(token);
                }
                start = i + 1;
            }
        }
        return out;
    }

    private static Set<String> toOrderedSet(List<String> items, boolean lowercase) {
        if (items.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>(items.size());
        for (String item : items) {
            out.add(lowercase ? item.toLowerCase(Locale.ROOT) : item);
        }
        return out;
    }

    private static String emptyToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    private static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static <E extends Enum<E>> E parseEnumOrDefault(Class<E> enumType, String raw, E fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(enumType, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}
