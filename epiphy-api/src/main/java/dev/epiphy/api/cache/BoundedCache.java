// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.cache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 基于 JDK {@link LinkedHashMap} 的有界键值缓存容器，支持 FIFO 与 LRU 两种淘汰策略。
 *
 * <p>已知边界：
 * <ul>
 *   <li>{@code get}、{@code set}、{@code has}、{@code delete} 的均摊时间复杂度为 {@code O(1)}；但在 {@code LRU} 策略下，
 *       {@code peek} 为避免触发访问顺序重排而遍历 {@code entrySet()}，复杂度为 {@code O(N)}；</li>
 *   <li>线程安全通过实例级 {@code synchronized} 锁保证，适用于预设、布局模板与句柄缓存，不适用于多线程高争用热路径。</li>
 * </ul>
 */
public final class BoundedCache<K, V> {

    private final int maxSize;
    private final EvictionPolicy policy;
    private final LinkedHashMap<K, V> backing;

    private long hits;
    private long misses;
    private long evictions;

    public BoundedCache(int maxSize) {
        this(maxSize, EvictionPolicy.LRU);
    }

    public BoundedCache(int maxSize, EvictionPolicy policy) {
        if (maxSize < 1) {
            throw new IllegalArgumentException("BoundedCache maxSize must be >= 1, got " + maxSize);
        }
        this.maxSize = maxSize;
        this.policy = Objects.requireNonNull(policy, "policy");
        int initialCap = Math.min(maxSize + 1, 64);
        this.backing = new LinkedHashMap<>(initialCap, 0.75f, policy == EvictionPolicy.LRU) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > BoundedCache.this.maxSize;
            }
        };
    }

    public int getMaxSize() {
        return maxSize;
    }

    public EvictionPolicy getPolicy() {
        return policy;
    }

    public synchronized long getHits() {
        return hits;
    }

    public synchronized long getMisses() {
        return misses;
    }

    public synchronized long getEvictions() {
        return evictions;
    }

    public synchronized int getSize() {
        return backing.size();
    }

    public synchronized V get(K key) {
        V v = backing.get(key);
        if (v != null) {
            hits++;
        } else {
            misses++;
        }
        return v;
    }

    public synchronized V peek(K key) {
        if (policy == EvictionPolicy.FIFO) {
            return backing.get(key);
        }
        for (Map.Entry<K, V> entry : backing.entrySet()) {
            if (Objects.equals(entry.getKey(), key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    public synchronized V set(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        boolean existed = backing.containsKey(key);
        int before = backing.size();
        V prev = backing.put(key, value);
        if (!existed && before >= maxSize && backing.size() == maxSize) {
            evictions++;
        }
        return prev;
    }

    public synchronized boolean has(K key) {
        return backing.containsKey(key);
    }

    public synchronized boolean delete(K key) {
        return backing.remove(key) != null;
    }

    public synchronized void clear() {
        backing.clear();
    }

    public synchronized List<K> keysSnapshot() {
        if (backing.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(backing.keySet()));
    }
}
