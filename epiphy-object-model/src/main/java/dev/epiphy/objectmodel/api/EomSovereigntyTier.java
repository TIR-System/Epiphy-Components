// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

/**
 * 声明主权等级（用于阶段 A 第二优先级：宿主基线 &gt; 主动拉取 &gt; 定向推送 &gt; 同级单元 &gt; 受管全局）。
 */
public enum EomSovereigntyTier {
    HOST_BASELINE(5),
    OPT_IN(4),
    TARGETED(3),
    PEER(2),
    GLOBAL(1);

    private final int weight;

    EomSovereigntyTier(int weight) {
        this.weight = weight;
    }

    public int weight() {
        return weight;
    }
}
