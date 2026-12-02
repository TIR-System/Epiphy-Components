// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

/**
 * 阶段 A 前四级规则仍打平时的决胜策略。
 */
public enum EomTieBreakPolicy {
    DETERMINISTIC_LEXICAL,
    FAIL_ON_TIE
}
