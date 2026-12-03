// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.core.world;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * 原生服务端世界、实体邻域、方块注册键与聊天/粒子下发工具集（纯 Java 17 实现，零第三方模组依赖）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>玩家邻域查询直接遍历 {@link ServerLevel#players()} 并比较三维平方距离，不构造冗余实体列表；</li>
 *   <li>维度解析统一委托 {@link LevelLookup#resolveServerLevel(MinecraftServer, String)} 执行 Fail-Closed 查找；</li>
 *   <li>方块与粒子注册键通过 {@link ForgeRegistries} 强类型查询，无需字符串切分或运行期反射。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>{@link #getEntitiesNear} 使用轴对齐包围盒（AABB）初筛后再按球面距离过滤，超大半径（{@code > 128} 格）查询会跨越较多区块实体切片，调用方应限制合理查询半径；</li>
 *   <li>{@link #sendParticlesSafe} 仅支持无需额外构造参数的 {@link ParticleOptions}（如 {@code SimpleParticleType}），复杂带参粒子需通过专用协议下发。</li>
 * </ul>
 */
public final class ServerWorldQueries {

    private static final double MAX_QUERY_RADIUS = 512.0;

    private ServerWorldQueries() {}

    public static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }

    public static String dimensionIdOf(Level level) {
        return level != null ? level.dimension().location().toString() : null;
    }

    public static ServerLevel resolveServerLevel(MinecraftServer server, Object rawDimensionOrLevel) {
        if (rawDimensionOrLevel instanceof ServerLevel sl) {
            return sl;
        }
        MinecraftServer effServer = server != null ? server : currentServer();
        if (effServer == null || rawDimensionOrLevel == null) {
            return null;
        }
        String normDim = LevelLookup.normalizeDimensionId(rawDimensionOrLevel);
        if (normDim == null) {
            return null;
        }
        return LevelLookup.resolveServerLevel(effServer, normDim);
    }

    public static String extractBlockId(Block block) {
        if (block == null) {
            return null;
        }
        ResourceLocation key = ForgeRegistries.BLOCKS.getKey(block);
        return key != null ? key.toString() : null;
    }

    public static String extractBlockId(BlockState state) {
        return state != null ? extractBlockId(state.getBlock()) : null;
    }

    public static String extractBlockId(Level level, BlockPos pos) {
        if (level == null || pos == null) {
            return null;
        }
        if (level instanceof ServerLevel sl && !LevelLookup.isChunkLoadedNow(sl, pos.getX() >> 4, pos.getZ() >> 4)) {
            return null;
        }
        return extractBlockId(level.getBlockState(pos));
    }

    public static boolean hasPlayerNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            boolean aliveOnly,
            boolean excludeSpectators
    ) {
        if (level == null || !isValidSphere(x, y, z, radius)) {
            return false;
        }
        double clampedR = Math.min(radius, MAX_QUERY_RADIUS);
        double rSq = clampedR * clampedR;
        for (ServerPlayer p : level.players()) {
            if (p.isRemoved()) {
                continue;
            }
            if (aliveOnly && !p.isAlive()) {
                continue;
            }
            if (excludeSpectators && p.isSpectator()) {
                continue;
            }
            if (p.distanceToSqr(x, y, z) <= rSq) {
                return true;
            }
        }
        return false;
    }

    public static List<ServerPlayer> getPlayersNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            boolean aliveOnly,
            boolean excludeSpectators
    ) {
        if (level == null || !isValidSphere(x, y, z, radius)) {
            return Collections.emptyList();
        }
        double clampedR = Math.min(radius, MAX_QUERY_RADIUS);
        double rSq = clampedR * clampedR;
        List<ServerPlayer> matched = new ArrayList<>();
        for (ServerPlayer p : level.players()) {
            if (p.isRemoved()) {
                continue;
            }
            if (aliveOnly && !p.isAlive()) {
                continue;
            }
            if (excludeSpectators && p.isSpectator()) {
                continue;
            }
            if (p.distanceToSqr(x, y, z) <= rSq) {
                matched.add(p);
            }
        }
        return matched;
    }

    public static int forEachPlayerNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            boolean aliveOnly,
            boolean excludeSpectators,
            Consumer<ServerPlayer> action
    ) {
        if (action == null) {
            return 0;
        }
        List<ServerPlayer> players = getPlayersNear(level, x, y, z, radius, aliveOnly, excludeSpectators);
        for (ServerPlayer p : players) {
            action.accept(p);
        }
        return players.size();
    }

    public static List<Entity> getEntitiesNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            Predicate<Entity> filter
    ) {
        if (level == null || !isValidSphere(x, y, z, radius)) {
            return Collections.emptyList();
        }
        double clampedR = Math.min(radius, MAX_QUERY_RADIUS);
        double rSq = clampedR * clampedR;
        AABB box = new AABB(
                x - clampedR, y - clampedR, z - clampedR,
                x + clampedR, y + clampedR, z + clampedR
        );
        return level.getEntities((Entity) null, box, ent -> {
            if (ent == null || ent.isRemoved()) {
                return false;
            }
            if (ent.distanceToSqr(x, y, z) > rSq) {
                return false;
            }
            return filter == null || filter.test(ent);
        });
    }

    public static int sendParticlesSafe(
            ServerLevel level,
            Object particleOrId,
            double x,
            double y,
            double z,
            int count,
            double dx,
            double dy,
            double dz,
            double speed
    ) {
        if (level == null || particleOrId == null || count <= 0) {
            return 0;
        }
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)
                || !Double.isFinite(speed)) {
            return 0;
        }
        ParticleOptions opts = resolveParticleOptions(particleOrId);
        if (opts == null) {
            return 0;
        }
        int clampedCount = Math.min(count, 2048);
        return level.sendParticles(opts, x, y, z, clampedCount, dx, dy, dz, speed);
    }

    public static ParticleOptions resolveParticleOptions(Object particleOrId) {
        if (particleOrId == null) {
            return null;
        }
        if (particleOrId instanceof ParticleOptions opts) {
            return opts;
        }
        ResourceLocation rl;
        if (particleOrId instanceof ResourceLocation directRl) {
            rl = directRl;
        } else {
            String raw = particleOrId.toString().trim();
            if (raw.isEmpty()) {
                return null;
            }
            String normId = raw.indexOf(':') >= 0 ? raw : ("minecraft:" + raw);
            rl = LevelLookup.parseResourceLocationCached(normId);
        }
        if (rl == null) {
            return null;
        }
        ParticleType<?> pt = ForgeRegistries.PARTICLE_TYPES.getValue(rl);
        return (pt instanceof ParticleOptions opts) ? opts : null;
    }

    public static Component parseChatComponent(String message) {
        if (message == null || message.isEmpty()) {
            return Component.empty();
        }
        String trimmed = message.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                Component parsed = Component.Serializer.fromJson(trimmed);
                if (parsed != null) {
                    return parsed;
                }
            } catch (Throwable ignored) {
            }
        }
        return Component.literal(message);
    }

    public static boolean tellPlayer(Player player, String message) {
        if (player == null || message == null) {
            return false;
        }
        player.displayClientMessage(parseChatComponent(message), false);
        return true;
    }

    public static boolean actionBarPlayer(Player player, String message) {
        if (player == null || message == null) {
            return false;
        }
        player.displayClientMessage(parseChatComponent(message), true);
        return true;
    }

    public static int tellNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            String message
    ) {
        if (message == null) {
            return 0;
        }
        Component comp = parseChatComponent(message);
        List<ServerPlayer> targets = getPlayersNear(level, x, y, z, radius, false, false);
        for (ServerPlayer p : targets) {
            p.displayClientMessage(comp, false);
        }
        return targets.size();
    }

    public static int actionBarNear(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radius,
            String message
    ) {
        if (message == null) {
            return 0;
        }
        Component comp = parseChatComponent(message);
        List<ServerPlayer> targets = getPlayersNear(level, x, y, z, radius, false, false);
        for (ServerPlayer p : targets) {
            p.displayClientMessage(comp, true);
        }
        return targets.size();
    }

    private static boolean isValidSphere(double x, double y, double z, double radius) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Double.isFinite(radius) && radius > 0.0;
    }
}
