// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client;

import dev.epiphy.audio.common.AudioAnchorKind;
import dev.epiphy.audio.common.AudioAttenuationMath;
import dev.epiphy.audio.common.AudioBinaryCodec;
import dev.epiphy.audio.common.AudioConstants;
import dev.epiphy.audio.common.AudioFalloff;
import dev.epiphy.audio.common.AudioWireFrame;
import dev.epiphy.audio.config.EpiphyAudioConfig;
import dev.epiphy.core.EpiphyRuntime;
import dev.epiphy.core.network.EpiphyAssetDistributionService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户端原生 3D 空间音频播放引擎（纯 Java 17 实现，替代旧脚本 `Epiphy的-音频播放器.js`）。
 *
 * 工作机制：
 * 1. 直接消费 `epiphy:main` 子通道 `audio/s2c_frame` 的二进制指令帧，通过同模块 {@link NativeAudioClientAccess} 的编译期
 *    `@Accessor` 驱动原版 `SoundManager` / `SoundEngine` / OpenAL 声道，避免旧脚本在 `core-bus` 下回退运行期 SRG 反射；
 * 2. 客户端每 tick 跟踪实体锚点实时坐标、按 {@link AudioAttenuationMath} 计算自定义衰减与平滑淡入淡出、对循环音源执行断流退避重连与字幕保活；
 * 3. 在存在 `duckVanillaMusic == true` 的活跃声源且客户端配置开启时，温和暂停原版 `minecraft:` 背景音乐并在播完后恢复。
 *
 * 已知边界：
 * - 仅限客户端主线程调用；单客户端同时维护上限为 {@link AudioConstants#MAX_CLIENT_ENTRIES}，超出时按 `playerTier < systemTier` 与优先级单向淘汰。
 */
public final class AudioClientPlayerEngine {
    public static final AudioClientPlayerEngine INSTANCE = new AudioClientPlayerEngine();

    private static final int SUBTITLE_REFRESH_TICKS = 24;
    private static final int MUSIC_DUCK_INTERVAL_TICKS = 10;
    private static final int RESUME_MIN_DELAY_TICKS = 10;
    private static final int RESUME_MAX_DELAY_TICKS = 200;

    private static final class ActiveEntry {
        final int handleId;
        final String soundId;
        final SoundSource source;
        final AudioFalloff falloff;
        final AudioAnchorKind anchorKind;
        final String dimension;
        final int followEntityId;
        final boolean loop;
        final int fadeInMs;
        final boolean duckVanillaMusic;
        final int priority;
        final boolean playerTier;
        final long createdMs;
        final long createdTick;

        double x;
        double y;
        double z;
        float volume;
        float pitch;
        float range;
        boolean is2D;
        boolean isExternal;
        SoundInstance instance;
        ExternalOpenAlPlayer.ExternalSourceHandle externalHandle;
        float smoothGain = 0.0f;
        boolean pausedByMute = false;
        long fadeOutStartMs = -1L;
        int fadeOutDurationMs = 0;
        long nextResumeTick = 0L;
        int resumeDelayTicks = RESUME_MIN_DELAY_TICKS;
        long lastSubtitleTick = 0L;

        ActiveEntry(AudioWireFrame f, long nowMs, long nowTick) {
            this.handleId = f.getHandleId();
            this.soundId = f.getSoundId();
            this.source = resolveSoundSource(f.getCategory().getVanillaName());
            this.falloff = f.getFalloff();
            this.anchorKind = f.getAnchorKind();
            this.dimension = f.getDimension();
            this.followEntityId = f.getFollowEntityId();
            this.loop = f.getLoop();
            this.fadeInMs = f.getFadeInMs();
            this.duckVanillaMusic = f.getDuckVanillaMusic();
            this.priority = f.getPriority();
            this.playerTier = f.isPlayerTier();
            this.createdMs = nowMs;
            this.createdTick = nowTick;
            this.x = f.getX();
            this.y = f.getY();
            this.z = f.getZ();
            this.volume = f.getVolume();
            this.pitch = f.getPitch();
            this.range = f.getRange();
        }
    }

    private final Map<Integer, ActiveEntry> entries = new LinkedHashMap<>();
    private final RandomSource random = RandomSource.create();
    private volatile long activeSessionId = 0L;
    private long clientTicks = 0L;
    private boolean vanillaMusicCurrentlyDucked = false;

    private AudioClientPlayerEngine() {}

    public synchronized void onNetworkFrame(byte[] payload) {
        AudioWireFrame frame;
        try {
            frame = AudioBinaryCodec.decode(payload);
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (frame.getSessionId() != 0L && activeSessionId != 0L && frame.getSessionId() != activeSessionId) {
            clearAllInternal();
        }
        if (frame.getSessionId() != 0L) {
            activeSessionId = frame.getSessionId();
        }

        switch (frame.getAction()) {
            case RESET -> clearAllInternal();
            case STOP_ALL -> stopAllWithFade(frame.getFadeOutMs(), frame.getPriority());
            case STOP -> stopHandle(frame.getHandleId(), frame.getFadeOutMs());
            case UPDATE -> updateHandle(frame);
            case START -> startHandle(frame);
        }
    }

    private void startHandle(AudioWireFrame frame) {
        if (!EpiphyAudioConfig.spatialAudioEnabled) {
            return;
        }
        ActiveEntry prev = entries.remove(frame.getHandleId());
        if (prev != null) {
            stopInstanceQuietly(prev);
        }
        while (entries.size() >= AudioConstants.MAX_CLIENT_ENTRIES) {
            if (!evictLowestPriorityEntry(frame.isPlayerTier(), frame.getPriority())) {
                return;
            }
        }
        ActiveEntry entry = new ActiveEntry(frame, System.currentTimeMillis(), clientTicks);
        entries.put(entry.handleId, entry);
        tryStartEntry(entry);
    }

    private void updateHandle(AudioWireFrame frame) {
        ActiveEntry entry = entries.get(frame.getHandleId());
        if (entry == null) return;
        float prevPitch = entry.pitch;
        entry.x = frame.getX();
        entry.y = frame.getY();
        entry.z = frame.getZ();
        entry.volume = frame.getVolume();
        entry.pitch = frame.getPitch();
        entry.range = frame.getRange();
        if (entry.instance != null && Math.abs(entry.pitch - prevPitch) > 1e-4f) {
            NativeAudioClientAccess.INSTANCE.updateChannelPitch(entry.instance, entry.pitch);
        }
    }

    private void stopHandle(int handleId, int fadeOutMs) {
        ActiveEntry entry = entries.get(handleId);
        if (entry == null) return;
        boolean notPlaying = entry.isExternal
            ? (entry.externalHandle == null || !entry.externalHandle.started)
            : (entry.instance == null);
        if (fadeOutMs <= 0 || notPlaying) {
            entries.remove(handleId);
            stopInstanceQuietly(entry);
            return;
        }
        if (entry.fadeOutStartMs < 0L) {
            entry.fadeOutStartMs = System.currentTimeMillis();
            entry.fadeOutDurationMs = fadeOutMs;
        }
    }

    private void stopAllWithFade(int fadeOutMs, int maxPriority) {
        Iterator<Map.Entry<Integer, ActiveEntry>> it = entries.entrySet().iterator();
        long nowMs = System.currentTimeMillis();
        while (it.hasNext()) {
            ActiveEntry e = it.next().getValue();
            if (e.priority > maxPriority) continue;
            boolean notPlaying = e.isExternal
                ? (e.externalHandle == null || !e.externalHandle.started)
                : (e.instance == null);
            if (fadeOutMs <= 0 || notPlaying) {
                stopInstanceQuietly(e);
                it.remove();
            } else if (e.fadeOutStartMs < 0L) {
                e.fadeOutStartMs = nowMs;
                e.fadeOutDurationMs = fadeOutMs;
            }
        }
    }

    private boolean evictLowestPriorityEntry(boolean incomingIsPlayerTier, int incomingPriority) {
        ActiveEntry victim = null;
        long minScore = Long.MAX_VALUE;
        for (ActiveEntry cand : entries.values()) {
            // 玩家层绝不能淘汰系统层句柄
            if (incomingIsPlayerTier && !cand.playerTier) continue;
            long tierWeight = cand.playerTier ? 0L : 1_000_000_000L;
            long score = tierWeight + (long) cand.priority * 1_000_000L + (cand.createdTick % 1_000_000L);
            if (victim == null || score < minScore) {
                minScore = score;
                victim = cand;
            }
        }
        if (victim == null) return false;
        if (incomingIsPlayerTier && victim.priority > incomingPriority) return false;
        entries.remove(victim.handleId);
        stopInstanceQuietly(victim);
        return true;
    }

    public synchronized void onClientTick() {
        clientTicks++;
        if (!EpiphyAudioConfig.spatialAudioEnabled) {
            if (!entries.isEmpty() || vanillaMusicCurrentlyDucked) {
                clearAllInternal();
            }
            return;
        }
        if (entries.isEmpty()) {
            if (vanillaMusicCurrentlyDucked) {
                NativeAudioClientAccess.INSTANCE.setVanillaMusicDucked(false, null);
                vanillaMusicCurrentlyDucked = false;
            }
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        String currentDim = level.dimension().location().toString();
        long nowMs = System.currentTimeMillis();

        boolean anyDuckRequested = false;
        List<SoundInstance> ownInstances = new ArrayList<>(entries.size());

        Iterator<Map.Entry<Integer, ActiveEntry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            ActiveEntry e = it.next().getValue();

            // 淡出结束检查
            if (e.fadeOutStartMs >= 0L && (nowMs - e.fadeOutStartMs) >= e.fadeOutDurationMs) {
                stopInstanceQuietly(e);
                it.remove();
                continue;
            }

            // 跨维度暂停或等待（若跨维度期间已触发淡出且声道未激活，直接清理避免滞留）
            if (!e.dimension.isEmpty() && !e.dimension.equals(currentDim)) {
                if (e.fadeOutStartMs >= 0L && e.instance == null && (e.externalHandle == null || !e.externalHandle.isActive())) {
                    stopInstanceQuietly(e);
                    it.remove();
                    continue;
                }
                if (e.externalHandle != null && e.externalHandle.isActive()) {
                    ExternalOpenAlPlayer.updateOnMainThread(e.externalHandle, e.is2D, e.x, e.y, e.z, 0.0f, e.pitch, true);
                    e.pausedByMute = true;
                } else if (e.instance != null) {
                    NativeAudioClientAccess.INSTANCE.setChannelPaused(e.instance, true);
                    e.pausedByMute = true;
                }
                continue;
            }

            // 实体锚点坐标同步
            if (e.anchorKind == AudioAnchorKind.ENTITY && e.followEntityId >= 0) {
                Entity ent = level.getEntity(e.followEntityId);
                if (ent != null) {
                    e.x = ent.getX();
                    e.y = ent.getY() + ent.getBbHeight() * 0.5;
                    e.z = ent.getZ();
                }
            }

            if (e.isExternal) {
                ExternalOpenAlPlayer.ExternalSourceHandle eh = e.externalHandle;
                if (eh == null || eh.decodeFailed) {
                    stopInstanceQuietly(e);
                    it.remove();
                    continue;
                }
                double dist = e.is2D ? 0.0 : Math.sqrt(
                    (player.getX() - e.x) * (player.getX() - e.x)
                        + (player.getEyeY() - e.y) * (player.getEyeY() - e.y)
                        + (player.getZ() - e.z) * (player.getZ() - e.z)
                );
                long fadeOutRem = e.fadeOutStartMs >= 0L
                    ? Math.max(0L, e.fadeOutDurationMs - (nowMs - e.fadeOutStartMs))
                    : -1L;
                if (e.fadeOutStartMs >= 0L && fadeOutRem == 0L) {
                    stopInstanceQuietly(e);
                    it.remove();
                    continue;
                }
                float fadeFactor = AudioAttenuationMath.computeFadeFactor(
                    nowMs - e.createdMs, e.fadeInMs, fadeOutRem, e.fadeOutDurationMs
                );
                float targetGain = AudioAttenuationMath.computeEffectiveGain(
                    e.volume, dist, e.range, e.falloff.getCode(), fadeFactor
                );
                e.smoothGain = AudioAttenuationMath.smoothApproach(e.smoothGain, targetGain, 0.35f);
                float catMul = NativeAudioClientAccess.INSTANCE.getCategoryGainMultiplier(e.source.name());
                float finalAlGain = e.smoothGain * catMul;
                boolean shouldPauseMute = finalAlGain <= 0.002f;

                if (!eh.started) {
                    if (eh.pendingPcm != null) {
                        boolean uploaded = ExternalOpenAlPlayer.uploadAndPlayOnMainThread(
                            eh, e.is2D, e.loop, e.x, e.y, e.z, finalAlGain, e.pitch
                        );
                        if (!uploaded) {
                            stopInstanceQuietly(e);
                            it.remove();
                        }
                    }
                    continue;
                }
                int extState = ExternalOpenAlPlayer.updateOnMainThread(
                    eh, e.is2D, e.x, e.y, e.z, finalAlGain, e.pitch, shouldPauseMute
                );
                if (extState == -1) {
                    stopInstanceQuietly(e);
                    it.remove();
                    continue;
                }
                e.pausedByMute = (extState == 2);
                if (e.duckVanillaMusic && !shouldPauseMute && e.smoothGain > 0.02f) {
                    anyDuckRequested = true;
                }
                continue;
            }

            if (e.instance == null) {
                if (clientTicks >= e.nextResumeTick) {
                    boolean missingAsset = !tryStartEntry(e);
                    if (missingAsset) {
                        if (!e.loop) {
                            it.remove();
                        } else {
                            e.nextResumeTick = clientTicks + e.resumeDelayTicks;
                            e.resumeDelayTicks = Math.min(RESUME_MAX_DELAY_TICKS, e.resumeDelayTicks * 2);
                        }
                    }
                }
                continue;
            }

            double dist = e.is2D ? 0.0 : Math.sqrt(
                (player.getX() - e.x) * (player.getX() - e.x)
                    + (player.getEyeY() - e.y) * (player.getEyeY() - e.y)
                    + (player.getZ() - e.z) * (player.getZ() - e.z)
            );
            long fadeOutRem = e.fadeOutStartMs >= 0L
                ? Math.max(0L, e.fadeOutDurationMs - (nowMs - e.fadeOutStartMs))
                : -1L;
            float fadeFactor = AudioAttenuationMath.computeFadeFactor(
                nowMs - e.createdMs, e.fadeInMs, fadeOutRem, e.fadeOutDurationMs
            );
            float targetGain = AudioAttenuationMath.computeEffectiveGain(
                e.volume, dist, e.range, e.falloff.getCode(), fadeFactor
            );
            e.smoothGain = AudioAttenuationMath.smoothApproach(e.smoothGain, targetGain, 0.35f);
            float catMul = NativeAudioClientAccess.INSTANCE.getCategoryGainMultiplier(e.source.name());
            float finalAlGain = e.smoothGain * catMul;
            boolean shouldPauseMute = finalAlGain <= 0.002f;
            boolean forceUnpause = !shouldPauseMute && e.pausedByMute;

            if (!e.is2D) {
                NativeAudioClientAccess.INSTANCE.updateChannelPosition(e.instance, e.x, e.y, e.z);
            }
            int state = NativeAudioClientAccess.INSTANCE.applyChannelGainAndPauseState(
                e.instance,
                Math.max(0.001f, e.smoothGain),
                finalAlGain,
                shouldPauseMute,
                forceUnpause
            );

            if (state == -1) {
                // 声道已停止
                e.instance = null;
                e.pausedByMute = false;
                if (e.loop && e.fadeOutStartMs < 0L) {
                    e.nextResumeTick = clientTicks + e.resumeDelayTicks;
                    e.resumeDelayTicks = Math.min(RESUME_MAX_DELAY_TICKS, e.resumeDelayTicks * 2);
                } else {
                    it.remove();
                }
                continue;
            }
            e.pausedByMute = (state == 2);
            ownInstances.add(e.instance);

            if (e.duckVanillaMusic && !shouldPauseMute && e.smoothGain > 0.02f) {
                anyDuckRequested = true;
            }
            if (e.loop && !shouldPauseMute && (clientTicks - e.lastSubtitleTick) >= SUBTITLE_REFRESH_TICKS) {
                e.lastSubtitleTick = clientTicks;
                NativeAudioClientAccess.INSTANCE.refreshSubtitle(e.instance, e.soundId);
            }
        }

        if (clientTicks % MUSIC_DUCK_INTERVAL_TICKS == 0L) {
            boolean wantDuck = anyDuckRequested && EpiphyAudioConfig.vanillaMusicDuckingEnabled;
            if (wantDuck || vanillaMusicCurrentlyDucked) {
                NativeAudioClientAccess.INSTANCE.setVanillaMusicDucked(wantDuck, ownInstances);
                vanillaMusicCurrentlyDucked = wantDuck;
            }
        }
    }

    private boolean tryStartEntry(ActiveEntry entry) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) return false;

        // 跨维度到达的音频推迟至进入匹配维度后再解码或起播，避免未消费的 PCM 长期驻留堆内存
        String currentDim = mc.level.dimension().location().toString();
        if (!entry.dimension.isEmpty() && !entry.dimension.equals(currentDim)) {
            return false;
        }

        boolean isSelfEntity = entry.anchorKind == AudioAnchorKind.ENTITY
            && entry.followEntityId == mc.player.getId();
        entry.is2D = (entry.anchorKind == AudioAnchorKind.NONE || entry.falloff == AudioFalloff.FLAT || isSelfEntity);

        String sid = entry.soundId == null ? "" : entry.soundId.trim();
        String sidLower = sid.toLowerCase(java.util.Locale.ROOT);
        if (sidLower.startsWith("file:") || sidLower.startsWith("server:")) {
            entry.isExternal = true;
            ExternalOpenAlPlayer.ExternalSourceHandle handle = new ExternalOpenAlPlayer.ExternalSourceHandle();
            entry.externalHandle = handle;
            boolean downmixMono = !entry.is2D;
            if (sidLower.startsWith("file:")) {
                String rel = EpiphyAssetDistributionService.INSTANCE.normalizeSafeRelPath(sid.substring(5));
                if (rel == null) {
                    handle.decodeFailed = true;
                    return false;
                }
                int dotIdx = rel.lastIndexOf('.');
                String ext = dotIdx >= 0 ? rel.substring(dotIdx + 1).toLowerCase(java.util.Locale.ROOT) : "";
                if (!("wav".equals(ext) || "ogg".equals(ext) || "mp3".equals(ext) || "flac".equals(ext))) {
                    handle.decodeFailed = true;
                    return false;
                }
                Path localRoot = EpiphyRuntime.INSTANCE.getDataManager().getDataRoot().resolve("local-audio");
                Path target = EpiphyAssetDistributionService.INSTANCE.resolveRealFileUnder(localRoot, rel);
                if (target == null) {
                    handle.decodeFailed = true;
                    return false;
                }
                long fileSize;
                try {
                    fileSize = Files.size(target);
                } catch (Exception ex) {
                    handle.decodeFailed = true;
                    return false;
                }
                if (fileSize <= 0L || fileSize > EpiphyAssetDistributionService.MAX_SHARED_ASSET_BYTES) {
                    handle.decodeFailed = true;
                    return false;
                }
                ExternalOpenAlPlayer.startDecodeAsync(target, downmixMono, handle);
                return true;
            } else {
                String rel = EpiphyAssetDistributionService.INSTANCE.normalizeSafeRelPath(sid.substring(7));
                if (rel == null) {
                    handle.decodeFailed = true;
                    return false;
                }
                long capturedSessionId = activeSessionId;
                Path cached = EpiphyAssetDistributionService.INSTANCE.resolveOrAwaitClientAsset(rel, readyPath -> {
                    if (!handle.disposed && activeSessionId == capturedSessionId) {
                        ExternalOpenAlPlayer.startDecodeAsync(readyPath, downmixMono, handle);
                    }
                    return kotlin.Unit.INSTANCE;
                });
                if (cached != null) {
                    ExternalOpenAlPlayer.startDecodeAsync(cached, downmixMono, handle);
                }
                return true;
            }
        }

        SoundManager sm = mc.getSoundManager();
        ResourceLocation rl = ResourceLocation.tryParse(sid);
        if (rl == null || sm.getSoundEvent(rl) == null) return false;

        double dist = entry.is2D ? 0.0 : Math.sqrt(
            (mc.player.getX() - entry.x) * (mc.player.getX() - entry.x)
                + (mc.player.getEyeY() - entry.y) * (mc.player.getEyeY() - entry.y)
                + (mc.player.getZ() - entry.z) * (mc.player.getZ() - entry.z)
        );
        float initGain = AudioAttenuationMath.computeEffectiveGain(entry.volume, dist, entry.range, entry.falloff.getCode(), entry.fadeInMs > 0 ? 0.05f : 1.0f);
        entry.smoothGain = initGain;
        float initVol = Math.max(0.001f, Math.min(2.0f, initGain));

        SimpleSoundInstance inst = new SimpleSoundInstance(
            rl,
            entry.source,
            initVol,
            Math.max(0.5f, Math.min(2.0f, entry.pitch)),
            random,
            entry.loop,
            0,
            SoundInstance.Attenuation.NONE,
            entry.is2D ? 0.0 : entry.x,
            entry.is2D ? 0.0 : entry.y,
            entry.is2D ? 0.0 : entry.z,
            entry.is2D
        );
        entry.instance = inst;
        entry.lastSubtitleTick = clientTicks;
        entry.resumeDelayTicks = RESUME_MIN_DELAY_TICKS;
        sm.play(inst);
        return true;
    }

    private void stopInstanceQuietly(ActiveEntry entry) {
        if (entry.externalHandle != null) {
            ExternalOpenAlPlayer.disposeOnMainThread(entry.externalHandle);
            entry.externalHandle = null;
        }
        SoundInstance inst = entry.instance;
        entry.instance = null;
        if (inst == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().stop(inst);
        }
    }

    public synchronized void onSoundEngineReloaded() {
        Iterator<Map.Entry<Integer, ActiveEntry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            ActiveEntry e = it.next().getValue();
            if (e.externalHandle != null) {
                ExternalOpenAlPlayer.invalidateWithoutDeleteOnContextReset(e.externalHandle);
                e.externalHandle = null;
            }
            e.instance = null;
            e.pausedByMute = false;
            if (e.loop && e.fadeOutStartMs < 0L) {
                e.isExternal = false;
                e.nextResumeTick = clientTicks + 5L;
                e.resumeDelayTicks = RESUME_MIN_DELAY_TICKS;
            } else {
                it.remove();
            }
        }
        NativeAudioClientAccess.INSTANCE.resetSessionState();
        vanillaMusicCurrentlyDucked = false;
    }

    public synchronized void resetSession() {
        clearAllInternal();
        activeSessionId = 0L;
    }

    private void clearAllInternal() {
        for (ActiveEntry e : entries.values()) {
            stopInstanceQuietly(e);
        }
        entries.clear();
        NativeAudioClientAccess.INSTANCE.resetSessionState();
        vanillaMusicCurrentlyDucked = false;
    }

    public synchronized int activeEntryCount() {
        return entries.size();
    }

    private static SoundSource resolveSoundSource(String name) {
        if (name == null || name.isBlank()) return SoundSource.RECORDS;
        try {
            return SoundSource.valueOf(name);
        } catch (IllegalArgumentException ignored) {
            return SoundSource.RECORDS;
        }
    }
}
