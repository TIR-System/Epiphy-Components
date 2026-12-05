// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.inspect;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link EomInspectionSnapshot} 的纯 Java 17 零外部依赖 JSON 导出器（RFC 8259 合规转义）。
 *
 * <p>设计意图与已知边界：
 * <ul>
 *   <li>不引入 Gson / Jackson / kotlinx-serialization 等外部序列化库，使独立 JAR 在游戏内调试导出、命令行工具及 IDE 插件内均可直接产出一致的 {@code eom.inspect@1} JSON 文档；</li>
 *   <li>已知边界：本导出器仅负责单向序列化 {@link EomInspectionSnapshot} 固定结构字段，不提供通用反射式任意 Java 对象序列化。</li>
 * </ul>
 */
public final class EomInspectionJsonExporter {

    private EomInspectionJsonExporter() {}

    public static String toJson(EomInspectionSnapshot snapshot) {
        return toJson(snapshot, true);
    }

    public static String toJson(EomInspectionSnapshot snapshot, boolean prettyPrint) {
        Objects.requireNonNull(snapshot, "snapshot");
        StringBuilder sb = new StringBuilder(2048);
        JsonWriter w = new JsonWriter(sb, prettyPrint);
        w.beginObject();
        w.field("schemaVersion", snapshot.schemaVersion());
        w.field("capturedAtEpochMs", snapshot.capturedAtEpochMs());
        w.field("liveRuntime", snapshot.liveRuntime());
        w.field("boundEngineCount", snapshot.boundEngineCount());
        w.field("totalManagedNodes", snapshot.totalManagedNodes());
        w.field("activeSlotCount", snapshot.activeSlotCount());
        w.field("bypassedOrTrippedCount", snapshot.bypassedOrTrippedCount());

        w.fieldName("targetPoints");
        w.beginArray();
        List<EomInspectionSnapshot.TargetPointReport> tps = snapshot.targetPoints();
        for (int i = 0; i < tps.size(); i++) {
            if (i > 0) w.comma();
            writeTargetPoint(w, tps.get(i));
        }
        w.endArray();

        w.comma();
        w.fieldName("globalPresetRedirects");
        writeNestedStringMap(w, snapshot.globalPresetRedirects());

        w.comma();
        w.fieldName("globalInjectionRedirects");
        writeStringMap(w, snapshot.globalInjectionRedirects());

        w.comma();
        w.fieldName("managedHooks");
        w.beginArray();
        var hooks = snapshot.managedHooks();
        for (int i = 0; i < hooks.size(); i++) {
            if (i > 0) w.comma();
            var hook = hooks.get(i);
            w.beginObject();
            w.field("unitId", hook.unitId());
            w.field("owner", hook.owner());
            w.field("targetPoint", hook.targetPoint());
            w.field("mixinClassName", hook.mixinClassName());
            w.field("sourceMethodName", hook.sourceMethodName());
            w.field("sourceMethodDescriptor", hook.sourceMethodDescriptor());
            w.field("injectorKind", hook.injectorKind());
            w.field("slotId", hook.slotId());
            w.field("slotActive", hook.slotActive());
            w.field("faultCount", hook.faultCount());
            w.lastField("faultThreshold", hook.faultThreshold());
            w.endObject();
        }
        w.endArray();

        w.endObject();
        return sb.toString();
    }

    private static void writeTargetPoint(JsonWriter w, EomInspectionSnapshot.TargetPointReport tp) {
        w.beginObject();
        w.field("targetPoint", tp.targetPoint());
        w.field("epoch", tp.epoch());
        w.field("stateSlotCount", tp.stateSlotCount());

        w.fieldName("admittedNodes");
        w.beginArray();
        List<EomInspectionSnapshot.NodeReport> admitted = tp.admittedNodes();
        for (int i = 0; i < admitted.size(); i++) {
            if (i > 0) w.comma();
            writeNodeReport(w, admitted.get(i));
        }
        w.endArray();

        w.comma();
        w.fieldName("rejectedNodes");
        w.beginArray();
        List<EomInspectionSnapshot.RejectedNodeReport> rejected = tp.rejectedNodes();
        for (int i = 0; i < rejected.size(); i++) {
            if (i > 0) w.comma();
            EomInspectionSnapshot.RejectedNodeReport r = rejected.get(i);
            w.beginObject();
            w.field("unitId", r.unitId());
            w.field("owner", r.owner());
            w.field("stage", r.stage());
            w.field("reasonCode", r.reasonCode());
            w.lastField("detail", r.detail());
            w.endObject();
        }
        w.endArray();

        w.comma();
        w.fieldName("dagEdges");
        w.beginArray();
        List<EomInspectionSnapshot.DagEdge> edges = tp.dagEdges();
        for (int i = 0; i < edges.size(); i++) {
            if (i > 0) w.comma();
            EomInspectionSnapshot.DagEdge edge = edges.get(i);
            w.beginObject();
            w.field("from", edge.fromUnitId());
            w.lastField("to", edge.toUnitId());
            w.endObject();
        }
        w.endArray();

        w.comma();
        w.fieldName("warnings");
        writeStringCollection(w, tp.warnings());

        w.endObject();
    }

    private static void writeNodeReport(JsonWriter w, EomInspectionSnapshot.NodeReport n) {
        w.beginObject();
        w.field("unitId", n.unitId());
        w.field("owner", n.owner());
        w.field("programId", n.programId());
        w.field("nodeId", n.nodeId());
        w.field("scope", n.scope());
        w.field("intrusiveness", n.intrusiveness());
        w.field("arbitrationPriority", n.arbitrationPriority());
        w.field("hostBaseline", n.hostBaseline());
        w.field("mergeGroup", n.mergeGroup());

        w.fieldName("isolatedSlots");
        writeStringCollection(w, n.isolatedSlots());
        w.comma();

        w.fieldName("sealedSlots");
        writeStringCollection(w, n.sealedSlots());
        w.comma();

        w.fieldName("touchedSlots");
        writeStringCollection(w, n.touchedSlots());
        w.comma();

        w.field("bytecodeWoven", n.bytecodeWoven());
        w.field("enclosingEnvelopeClass", n.enclosingEnvelopeClass());
        w.field("mixinClassName", n.mixinClassName());
        w.field("methodName", n.methodName());
        w.field("injectorKind", n.injectorKind());
        w.field("side", n.side());
        w.field("faultPolicy", n.faultPolicy());
        w.field("faultGroup", n.faultGroup());
        w.field("fastGateSlotId", n.fastGateSlotId());
        w.field("slotActive", n.slotActive());
        w.field("faultCount", n.faultCount());
        w.lastField("faultThreshold", n.faultThreshold());
        w.endObject();
    }

    private static void writeStringCollection(JsonWriter w, Collection<String> items) {
        w.beginArray();
        Iterator<String> it = items.iterator();
        boolean first = true;
        while (it.hasNext()) {
            if (!first) w.comma();
            first = false;
            w.indentIfPretty();
            w.stringLiteral(it.next());
        }
        w.endArray();
    }

    private static void writeStringMap(JsonWriter w, Map<String, String> map) {
        w.beginObject();
        Iterator<Map.Entry<String, String>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            if (it.hasNext()) {
                w.field(e.getKey(), e.getValue());
            } else {
                w.lastField(e.getKey(), e.getValue());
            }
        }
        w.endObject();
    }

    private static void writeNestedStringMap(JsonWriter w, Map<String, Map<String, String>> map) {
        w.beginObject();
        Iterator<Map.Entry<String, Map<String, String>>> it = map.entrySet().iterator();
        boolean first = true;
        while (it.hasNext()) {
            if (!first) w.comma();
            first = false;
            Map.Entry<String, Map<String, String>> e = it.next();
            w.fieldName(e.getKey());
            writeStringMap(w, e.getValue());
        }
        w.endObject();
    }

    private static final class JsonWriter {
        private final StringBuilder sb;
        private final boolean pretty;
        private int depth = 0;

        JsonWriter(StringBuilder sb, boolean pretty) {
            this.sb = sb;
            this.pretty = pretty;
        }

        void beginObject() {
            sb.append('{');
            depth++;
            if (pretty) sb.append('\n');
        }

        void endObject() {
            depth--;
            if (pretty) {
                sb.append('\n');
                appendIndent();
            }
            sb.append('}');
        }

        void beginArray() {
            sb.append('[');
            depth++;
            if (pretty) sb.append('\n');
        }

        void endArray() {
            depth--;
            if (pretty) {
                sb.append('\n');
                appendIndent();
            }
            sb.append(']');
        }

        void comma() {
            sb.append(',');
            if (pretty) sb.append('\n');
        }

        void indentIfPretty() {
            if (pretty) appendIndent();
        }

        void fieldName(String name) {
            if (pretty) appendIndent();
            stringLiteral(name);
            sb.append(pretty ? ": " : ":");
        }

        void field(String name, String value) {
            fieldName(name);
            stringLiteral(value);
            comma();
        }

        void lastField(String name, String value) {
            fieldName(name);
            stringLiteral(value);
        }

        void field(String name, long value) {
            fieldName(name);
            sb.append(value);
            comma();
        }

        void lastField(String name, int value) {
            fieldName(name);
            sb.append(value);
        }

        void field(String name, int value) {
            fieldName(name);
            sb.append(value);
            comma();
        }

        void field(String name, boolean value) {
            fieldName(name);
            sb.append(value);
            comma();
        }

        void stringLiteral(String raw) {
            if (raw == null) {
                sb.append("null");
                return;
            }
            sb.append('"');
            int len = raw.length();
            for (int i = 0; i < len; i++) {
                char c = raw.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        }

        private void appendIndent() {
            for (int i = 0; i < depth; i++) {
                sb.append("  ");
            }
        }
    }
}
