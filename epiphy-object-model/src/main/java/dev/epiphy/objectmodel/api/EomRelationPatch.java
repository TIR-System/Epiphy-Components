// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.Objects;

/**
 * 冷路径类间连接或继承关系补丁指令。
 */
public record EomRelationPatch(
        EomRelationOp op,
        String targetObjectId,
        String primaryRef,
        String secondaryRef,
        String relationType
) {

    public EomRelationPatch {
        Objects.requireNonNull(op, "EomRelationPatch.op must not be null");
        if (targetObjectId == null || targetObjectId.isBlank()) {
            throw new IllegalArgumentException("EomRelationPatch.targetObjectId must not be blank");
        }
        if (primaryRef == null || primaryRef.isBlank()) {
            throw new IllegalArgumentException("EomRelationPatch.primaryRef must not be blank");
        }
        if (op == EomRelationOp.REPLACE_PARENT && (secondaryRef == null || secondaryRef.isBlank())) {
            throw new IllegalArgumentException(
                    "EomRelationPatch with REPLACE_PARENT must provide non-blank secondaryRef"
            );
        }
        relationType = (relationType == null || relationType.isBlank()) ? "link" : relationType;
    }

    public EomRelationPatch(EomRelationOp op, String targetObjectId, String primaryRef) {
        this(op, targetObjectId, primaryRef, null, "link");
    }

    public EomRelationPatch(EomRelationOp op, String targetObjectId, String primaryRef, String secondaryRef) {
        this(op, targetObjectId, primaryRef, secondaryRef, "link");
    }
}
