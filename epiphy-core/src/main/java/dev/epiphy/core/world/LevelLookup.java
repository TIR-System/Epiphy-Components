// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world;

import dev.epiphy.api.cache.BoundedCache;
import dev.epiphy.api.cache.EvictionPolicy;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.Locale;

/**
 * 跨模块共享的维度标识符归一化、Fail-Closed 服务端世界查找、无阻塞区块就绪探测与有界 {@link ResourceLocation} 缓存（纯 Java 17 实现）。
 *
 * <p>工程约束与已知边界：
 * <ul>
 *   <li>{@link #resolveServerLevel(MinecraftServer, String)} 严格执行 Fail-Closed：当维度标识符非法或对应维度当前未挂载时直接返回 {@code null}，绝不静默回退至主世界（{@code minecraft:overworld}）；</li>
 *   <li>{@link #isChunkLoadedNow(ServerLevel, int, int)} 仅查询内存区块源 {@code getChunkNow}，绝不触发同步区块生成或磁盘读取；</li>
 *   <li>共享 {@link ResourceLocation} 解析缓存容量固定为 {@code 1024} 条（LRU 淘汰），无效标识符不写入缓存以防脏键污染。</li>
 * </ul>
 */
public final class LevelLookup {

    private static final BoundedCache<String, ResourceLocation> RL_CACHE =
        new BoundedCache<>(1024, EvictionPolicy.LRU);

    private LevelLookup() {}

    public static ResourceLocation parseResourceLocationCached(String raw) {
        if (raw == null) return null;
        String clean = raw.trim();
        if (clean.isEmpty() || clean.length() > 256) {
            return null;
        }
        ResourceLocation hit = RL_CACHE.get(clean);
        if (hit != null) {
            return hit;
        }
        ResourceLocation parsed = ResourceLocation.tryParse(clean);
        if (parsed != null) {
            RL_CACHE.set(clean, parsed);
        }
        return parsed;
    }

    /**
     * 将任意维度输入（字符串、{@link ResourceLocation}、{@link ResourceKey} 或 {@link Level}）归一化为 {@code namespace:path} 格式。
     * 非法格式返回 {@code null}。
     */
    public static String normalizeDimensionId(Object raw) {
        if (raw == null) return null;
        if (raw instanceof ResourceLocation rl) {
            return rl.toString();
        }
        if (raw instanceof ResourceKey<?> rk) {
            return rk.location().toString();
        }
        if (raw instanceof Level lv) {
            return lv.dimension().location().toString();
        }
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.contains("serverlevel") || s.contains("clientlevel")) {
            return null;
        }
        if (s.startsWith("resourcekey[")) {
            int slash = s.lastIndexOf('/');
            int close = s.lastIndexOf(']');
            if (slash >= 0 && close > slash) {
                s = s.substring(slash + 1, close).trim();
            } else {
                return null;
            }
        }
        if (s.indexOf(':') < 0) {
            s = "minecraft:" + s;
        }
        ResourceLocation validated = parseResourceLocationCached(s);
        return validated != null ? validated.toString() : null;
    }

    /**
     * 按维度 ID 严格查找已加载的 {@link ServerLevel}；格式非法或维度不存在时返回 {@code null}（Fail-Closed）。
     */
    public static ServerLevel resolveServerLevel(MinecraftServer server, String rawDimension) {
        if (server == null) return null;
        String norm = normalizeDimensionId(rawDimension);
        if (norm == null) return null;
        ResourceLocation rl = parseResourceLocationCached(norm);
        if (rl == null) return null;
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, rl);
        return server.getLevel(key);
    }

    /**
     * 非阻塞检查目标区块当前是否已在内存中完整就绪（零磁盘 IO、零同步区块生成）。
     */
    public static boolean isChunkLoadedNow(ServerLevel level, int chunkX, int chunkZ) {
        if (level == null) return false;
        return level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
    }
}
