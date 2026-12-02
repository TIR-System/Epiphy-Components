// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client;

import dev.epiphy.audio.mixin.client.AbstractSoundInstanceAccessor;
import dev.epiphy.audio.mixin.client.GuiAccessor;
import dev.epiphy.audio.mixin.client.SoundEngineAccessor;
import dev.epiphy.audio.mixin.client.SoundManagerAccessor;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.SubtitleOverlay;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;

/**
 * 基于编译期 Mixin {@code @Accessor} 的客户端 OpenAL 3D 音频控制桥接（归属 `epiphy-audio`）。
 *
 * <p>工作机制：
 * <ol>
 *   <li>通过 {@link SoundManagerAccessor}、{@link SoundEngineAccessor} 与 {@link AbstractSoundInstanceAccessor}
 *       读写声源坐标、音量、声道挂起恢复及右下角字幕，无需手写 SRG 字段反射；</li>
 *   <li>在 {@link #applyChannelGainAndPauseState} 中同步检查 {@code ChannelHandle.isStopped} 与跨线程弱键终态集合
 *       {@code observedStoppedHandles}；一旦音频线程观测到 {@code channel.stopped()}，后续轮询保持单调停止终态 {@code -1}；</li>
 *   <li>原版背景音乐避让表采用弱键集合并在客户端登出时主动清理，避免跨世界滞留已销毁的 {@link SoundInstance} 引用。</li>
 * </ol>
 *
 * <p>已知边界：
 * <ul>
 *   <li>{@code ChannelAccess.ChannelHandle.execute} 在独立音频线程异步执行：在声道刚自然播完但 {@code handle.isStopped}
 *       尚未由 {@code SoundEngine} tick 置位的那一次同帧调用中，主线程不阻塞等待音频线程，停止终态 {@code -1}
 *       将从该次异步回调执行后的下一次轮询起持续返回。</li>
 * </ul>
 */
public final class NativeAudioClientAccess {

    public static final NativeAudioClientAccess INSTANCE = new NativeAudioClientAccess();

    @FunctionalInterface
    public interface AudioChannelCallback {
        void onState(boolean isChannelStopped, DoubleConsumer setVolume, Runnable pause, Runnable unpause);
    }

    private final Set<SoundInstance> duckedVanillaMusic =
        Collections.newSetFromMap(new WeakHashMap<>());

    private final Set<Object> observedStoppedHandles =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private NativeAudioClientAccess() {}

    private static Map<SoundInstance, ChannelAccess.ChannelHandle> resolveChannelMap() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !(mc.getSoundManager() instanceof SoundManagerAccessor sm)) {
            return null;
        }
        if (!(sm.epiphyAudio$getSoundEngine() instanceof SoundEngineAccessor se)) {
            return null;
        }
        return se.epiphyAudio$getInstanceToChannel();
    }

    public int coordinateChannelState(
        Object handleIdentity,
        boolean syncStoppedFlag,
        float clampedAlGain,
        boolean shouldPauseMute,
        boolean forceUnpause,
        Consumer<AudioChannelCallback> dispatchToAudioThread
    ) {
        if (syncStoppedFlag || observedStoppedHandles.contains(handleIdentity)) {
            if (syncStoppedFlag) {
                observedStoppedHandles.add(handleIdentity);
            }
            return -1;
        }
        dispatchToAudioThread.accept((isChannelStopped, setVolume, pause, unpause) -> {
            if (isChannelStopped) {
                observedStoppedHandles.add(handleIdentity);
                return;
            }
            setVolume.accept(clampedAlGain);
            if (shouldPauseMute) {
                pause.run();
            } else if (forceUnpause) {
                unpause.run();
            }
        });
        if (syncStoppedFlag || observedStoppedHandles.contains(handleIdentity)) {
            return -1;
        }
        return shouldPauseMute ? 2 : 1;
    }

    int applyToChannelHandle(
        ChannelAccess.ChannelHandle handle,
        float clampedAlGain,
        boolean shouldPauseMute,
        boolean forceUnpause
    ) {
        if (handle == null) {
            return 0;
        }
        return coordinateChannelState(
            handle,
            handle.isStopped(),
            clampedAlGain,
            shouldPauseMute,
            forceUnpause,
            callback -> handle.execute(channel -> callback.onState(
                channel.stopped(),
                vol -> channel.setVolume((float) vol),
                channel::pause,
                channel::unpause
            ))
        );
    }

    public boolean syncInstanceVolume(SoundInstance instance, float volume) {
        if (!(instance instanceof AbstractSoundInstanceAccessor acc)) {
            return false;
        }
        float clamped = Math.max(0.0001f, Math.min(2.0f, volume));
        acc.epiphyAudio$setVolume(clamped);
        return true;
    }

    public boolean syncInstancePosition(SoundInstance instance, double x, double y, double z) {
        if (!(instance instanceof AbstractSoundInstanceAccessor acc)) {
            return false;
        }
        acc.epiphyAudio$setX(x);
        acc.epiphyAudio$setY(y);
        acc.epiphyAudio$setZ(z);
        return true;
    }

    public int applyChannelGainAndPauseState(
        SoundInstance instance,
        float instanceVol,
        float finalAlGain,
        boolean shouldPauseMute,
        boolean forceUnpause
    ) {
        if (instance == null) {
            return 0;
        }
        syncInstanceVolume(instance, instanceVol);
        Map<SoundInstance, ChannelAccess.ChannelHandle> map = resolveChannelMap();
        if (map == null) {
            return 0;
        }
        ChannelAccess.ChannelHandle handle = map.get(instance);
        if (handle == null) {
            return 0;
        }
        float clampedGain = Math.max(0.0f, Math.min(2.0f, finalAlGain));
        return applyToChannelHandle(handle, clampedGain, shouldPauseMute, forceUnpause);
    }

    public boolean updateChannelPosition(SoundInstance instance, double x, double y, double z) {
        if (instance == null) {
            return false;
        }
        syncInstancePosition(instance, x, y, z);
        Map<SoundInstance, ChannelAccess.ChannelHandle> map = resolveChannelMap();
        if (map == null) {
            return false;
        }
        ChannelAccess.ChannelHandle handle = map.get(instance);
        if (handle == null || handle.isStopped() || observedStoppedHandles.contains(handle)) {
            return false;
        }
        Vec3 pos = new Vec3(x, y, z);
        handle.execute(channel -> {
            if (!channel.stopped()) {
                channel.setSelfPosition(pos);
            } else {
                observedStoppedHandles.add(handle);
            }
        });
        return true;
    }

    public boolean updateChannelPitch(SoundInstance instance, float pitch) {
        if (instance == null || !Float.isFinite(pitch)) {
            return false;
        }
        float clamped = Math.max(0.5f, Math.min(2.0f, pitch));
        if (instance instanceof AbstractSoundInstanceAccessor acc) {
            acc.epiphyAudio$setPitch(clamped);
        }
        Map<SoundInstance, ChannelAccess.ChannelHandle> map = resolveChannelMap();
        if (map == null) {
            return false;
        }
        ChannelAccess.ChannelHandle handle = map.get(instance);
        if (handle == null || handle.isStopped() || observedStoppedHandles.contains(handle)) {
            return false;
        }
        handle.execute(channel -> {
            if (!channel.stopped()) {
                channel.setPitch(clamped);
            } else {
                observedStoppedHandles.add(handle);
            }
        });
        return true;
    }

    public boolean setChannelPaused(SoundInstance instance, boolean paused) {
        if (instance == null) {
            return false;
        }
        Map<SoundInstance, ChannelAccess.ChannelHandle> map = resolveChannelMap();
        if (map == null) {
            return false;
        }
        ChannelAccess.ChannelHandle handle = map.get(instance);
        if (handle == null || handle.isStopped() || observedStoppedHandles.contains(handle)) {
            return false;
        }
        handle.execute(channel -> {
            if (channel.stopped()) {
                observedStoppedHandles.add(handle);
                return;
            }
            if (paused) {
                channel.pause();
            } else {
                channel.unpause();
            }
        });
        return true;
    }

    public boolean refreshSubtitle(SoundInstance instance, String soundId) {
        if (instance == null || soundId == null || soundId.isBlank()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return false;
        }
        ResourceLocation rl = ResourceLocation.tryParse(soundId.trim());
        if (rl == null) {
            return false;
        }
        WeighedSoundEvents weighed = mc.getSoundManager().getSoundEvent(rl);
        if (weighed == null || !(mc.gui instanceof GuiAccessor guiAcc)) {
            return false;
        }
        SubtitleOverlay subtitleOverlay = guiAcc.epiphyAudio$getSubtitleOverlay();
        if (subtitleOverlay == null) {
            return false;
        }
        subtitleOverlay.onPlaySound(instance, weighed);
        return true;
    }

    public float getCategoryGainMultiplier(String categoryName) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null) {
            return 1.0f;
        }
        SoundSource cat = SoundSource.RECORDS;
        if (categoryName != null && !categoryName.isBlank()) {
            try {
                cat = SoundSource.valueOf(categoryName.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
            }
        }
        // 原版 SoundEngine / OpenAL Listener 已对全局应用 SoundSource.MASTER，此处不再重复叠乘 MASTER
        if (cat == SoundSource.MASTER) {
            return 1.0f;
        }
        float catVol = mc.options.getSoundSourceVolume(cat);
        return Math.max(0.0f, Math.min(1.0f, catVol));
    }

    public synchronized int setVanillaMusicDucked(boolean duckActive) {
        return setVanillaMusicDucked(duckActive, null);
    }

    public synchronized int setVanillaMusicDucked(boolean duckActive, Collection<SoundInstance> excludedInstances) {
        Map<SoundInstance, ChannelAccess.ChannelHandle> map = resolveChannelMap();
        if (map == null) {
            if (!duckActive) {
                duckedVanillaMusic.clear();
            }
            return 0;
        }
        int affected = 0;
        if (duckActive) {
            for (Map.Entry<SoundInstance, ChannelAccess.ChannelHandle> entry : map.entrySet()) {
                SoundInstance inst = entry.getKey();
                if (excludedInstances != null && excludedInstances.contains(inst)) {
                    continue;
                }
                if (inst.getSource() == SoundSource.MUSIC && "minecraft".equals(inst.getLocation().getNamespace())) {
                    if (duckedVanillaMusic.add(inst)) {
                        ChannelAccess.ChannelHandle handle = entry.getValue();
                        handle.execute(ch -> {
                            if (!ch.stopped()) {
                                ch.pause();
                            }
                        });
                        affected++;
                    }
                }
            }
            if (duckedVanillaMusic.isEmpty()) {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.getMusicManager() != null) {
                    mc.getMusicManager().stopPlaying();
                }
            }
        } else {
            Iterator<SoundInstance> iter = duckedVanillaMusic.iterator();
            while (iter.hasNext()) {
                SoundInstance inst = iter.next();
                ChannelAccess.ChannelHandle handle = map.get(inst);
                if (handle != null && !handle.isStopped()) {
                    handle.execute(ch -> {
                        if (!ch.stopped()) {
                            ch.unpause();
                        }
                    });
                    affected++;
                }
                iter.remove();
            }
        }
        return affected;
    }

    public synchronized void resetSessionState() {
        setVanillaMusicDucked(false, null);
        duckedVanillaMusic.clear();
        observedStoppedHandles.clear();
    }
}
