// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.cache;

/**
 * 有界键值缓存淘汰策略（FIFO 按插入顺序淘汰，LRU 按最近访问顺序淘汰）。
 */
public enum EvictionPolicy {
    FIFO,
    LRU
}
