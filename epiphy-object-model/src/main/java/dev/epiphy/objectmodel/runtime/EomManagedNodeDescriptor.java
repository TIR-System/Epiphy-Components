// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.runtime;

import dev.epiphy.api.objectmodel.EomFaultPolicy;
import dev.epiphy.api.objectmodel.EomMixinSide;
import dev.epiphy.api.objectmodel.EomUnitSpec;
import java.util.Objects;

/**
 * 编译期由 {@code @V7Envelope} 与方法级 {@code @EomNode} 生成并在极早期类转换阶段加载的单个方法节点描述符。
 */
public final class EomManagedNodeDescriptor {

    public final EomUnitSpec spec;
    public final String programId;
    public final String nodeId;
    public final String enclosingClassName;
    public final String mixinBinaryName;
    public final String sourceMethodName;
    public final String faultGroup;
    public final int faultTripThreshold;
    public final EomMixinSide side;
    public final int slotId;
    public final EomFaultPolicy faultPolicy;
    public final String injectorKind;
    public final String sourceMethodDesc;

    public EomManagedNodeDescriptor(
            EomUnitSpec spec,
            String programId,
            String nodeId,
            String enclosingClassName,
            String mixinBinaryName,
            String sourceMethodName,
            String faultGroup,
            int faultTripThreshold,
            EomMixinSide side,
            int slotId,
            EomFaultPolicy faultPolicy,
            String injectorKind,
            String sourceMethodDesc
    ) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.programId = Objects.requireNonNull(programId, "programId");
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
        this.enclosingClassName = Objects.requireNonNull(enclosingClassName, "enclosingClassName");
        this.mixinBinaryName = Objects.requireNonNull(mixinBinaryName, "mixinBinaryName");
        this.sourceMethodName = Objects.requireNonNull(sourceMethodName, "sourceMethodName");
        this.faultGroup = faultGroup != null ? faultGroup : "";
        this.faultTripThreshold = faultTripThreshold;
        this.side = side != null ? side : EomMixinSide.AUTO;
        this.slotId = slotId;
        this.faultPolicy = faultPolicy != null ? faultPolicy : EomFaultPolicy.SWALLOW_AND_FALLBACK;
        this.injectorKind = (injectorKind != null && !injectorKind.isEmpty()) ? injectorKind : "INJECT";
        this.sourceMethodDesc = sourceMethodDesc != null ? sourceMethodDesc : "";
    }
}
