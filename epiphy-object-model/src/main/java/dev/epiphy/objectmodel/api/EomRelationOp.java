// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

/**
 * 冷路径类间连接或继承关系改写操作枚举。
 */
public enum EomRelationOp {
    ADD_PARENT,
    REMOVE_PARENT,
    REPLACE_PARENT,
    LINK_EDGE,
    UNLINK_EDGE
}
