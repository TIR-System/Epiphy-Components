// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client;

import com.mojang.logging.LogUtils;
import org.lwjgl.openal.AL10;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 客户端外置音频（`file:` / `server:`）异步解码与 OpenAL 3D 声源播放管理。
 *
 * <p>工作机制：
 * 1. 在独立有界守护线程池中调用 {@link ExternalAudioDecoder} 将 WAV/OGG/MP3/FLAC 解码为 16-bit PCM，不阻塞客户端渲染或游戏主线程；
 * 2. 解码完成后在客户端主线程经 LWJGL {@link AL10} 上传至 OpenAL 缓冲并创建声源，完整接入增益、音高、循环、3D 位置、暂停与释放。
 *
 * <p>已知边界：
 * - OpenAL 操作（{@link #uploadAndPlayOnMainThread}、{@link #updateOnMainThread}、{@link #disposeOnMainThread}）仅限客户端主线程调用；
 * - 依赖 Minecraft 原生已初始化的 OpenAL 上下文；上下文重载时必须走 {@link #invalidateWithoutDeleteOnContextReset} 而非在新上下文中删除旧句柄。
 */
public final class ExternalOpenAlPlayer {
    private static final Logger LOGGER = LogUtils.getLogger();

    private static final int MAX_PENDING_DECODE_TASKS = 32;

    private static final ExecutorService DECODE_POOL = new ThreadPoolExecutor(
        2,
        2,
        30L,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(MAX_PENDING_DECODE_TASKS),
        r -> {
            Thread t = new Thread(r, "Epiphy-Audio-Decoder");
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.AbortPolicy()
    );

    static {
        ((ThreadPoolExecutor) DECODE_POOL).allowCoreThreadTimeOut(true);
    }

    private ExternalOpenAlPlayer() {}

    public static final class ExternalSourceHandle {
        public volatile ExternalAudioDecoder.DecodedPcm pendingPcm;
        public volatile boolean decodeFailed;
        public volatile boolean decoding;
        public int alBufferId = 0;
        public int alSourceId = 0;
        public boolean started = false;
        public final AtomicBoolean disposed = new AtomicBoolean(false);

        public boolean isActive() {
            return !disposed.get() && alSourceId != 0;
        }
    }

    public static void startDecodeAsync(Path file, boolean downmixToMono, ExternalSourceHandle handle) {
        synchronized (handle) {
            if (handle.decoding || handle.disposed.get()) return;
            handle.decoding = true;
        }
        try {
            DECODE_POOL.submit(() -> {
                try {
                    if (handle.disposed.get()) return;
                    ExternalAudioDecoder.DecodedPcm pcm = ExternalAudioDecoder.decodeFile(file, downmixToMono);
                    synchronized (handle) {
                        if (!handle.disposed.get()) {
                            handle.pendingPcm = pcm;
                        }
                    }
                } catch (Throwable t) {
                    synchronized (handle) {
                        if (!handle.disposed.get()) {
                            handle.decodeFailed = true;
                        }
                    }
                    LOGGER.warn("[EpiphyAudio] Failed to decode external audio '{}': {}", file.getFileName(), t.getMessage());
                } finally {
                    synchronized (handle) {
                        handle.decoding = false;
                    }
                }
            });
        } catch (RejectedExecutionException rex) {
            synchronized (handle) {
                handle.decoding = false;
                handle.decodeFailed = true;
            }
            LOGGER.warn("[EpiphyAudio] Decode queue saturated ({}), skipped '{}'", MAX_PENDING_DECODE_TASKS, file.getFileName());
        }
    }

    public static boolean uploadAndPlayOnMainThread(
        ExternalSourceHandle handle,
        boolean is2D,
        boolean loop,
        double x,
        double y,
        double z,
        float gain,
        float pitch
    ) {
        final ExternalAudioDecoder.DecodedPcm pcm;
        synchronized (handle) {
            if (handle.disposed.get()) return false;
            pcm = handle.pendingPcm;
            if (pcm == null) return false;
            handle.pendingPcm = null;
        }

        int format = pcm.channels == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
        // 清除旧的 OpenAL 错误标志以检测本次分配是否成功
        AL10.alGetError();
        int buffer = AL10.alGenBuffers();
        if (buffer == 0 || AL10.alGetError() != AL10.AL_NO_ERROR) {
            handle.decodeFailed = true;
            if (buffer != 0) AL10.alDeleteBuffers(buffer);
            return false;
        }
        ByteBuffer nativePcm = MemoryUtil.memAlloc(pcm.pcmBytes.length);
        try {
            nativePcm.put(pcm.pcmBytes).flip();
            AL10.alBufferData(buffer, format, nativePcm, pcm.sampleRate);
            if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                AL10.alDeleteBuffers(buffer);
                handle.decodeFailed = true;
                return false;
            }
        } finally {
            MemoryUtil.memFree(nativePcm);
        }

        int source = AL10.alGenSources();
        if (source == 0 || AL10.alGetError() != AL10.AL_NO_ERROR) {
            if (source != 0) AL10.alDeleteSources(source);
            AL10.alDeleteBuffers(buffer);
            handle.decodeFailed = true;
            return false;
        }
        AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
        AL10.alSourcei(source, AL10.AL_LOOPING, loop ? AL10.AL_TRUE : AL10.AL_FALSE);
        AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, is2D ? AL10.AL_TRUE : AL10.AL_FALSE);
        AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 0.0f);
        AL10.alSourcef(source, AL10.AL_GAIN, Math.max(0.0f, gain));
        AL10.alSourcef(source, AL10.AL_PITCH, Math.max(0.5f, Math.min(2.0f, pitch)));
        if (is2D) {
            AL10.alSource3f(source, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
        } else {
            AL10.alSource3f(source, AL10.AL_POSITION, (float) x, (float) y, (float) z);
        }
        AL10.alSourcePlay(source);
        synchronized (handle) {
            if (handle.disposed.get()) {
                AL10.alSourceStop(source);
                AL10.alSourcei(source, AL10.AL_BUFFER, 0);
                AL10.alDeleteSources(source);
                AL10.alDeleteBuffers(buffer);
                return false;
            }
            handle.alBufferId = buffer;
            handle.alSourceId = source;
            handle.started = true;
        }
        return true;
    }

    /**
     * 更新外置 OpenAL 声源状态。返回 -1 表示已停止，2 表示暂停，1 表示播放中。
     */
    public static int updateOnMainThread(
        ExternalSourceHandle handle,
        boolean is2D,
        double x,
        double y,
        double z,
        float gain,
        float pitch,
        boolean shouldPause
    ) {
        if (!handle.isActive()) return -1;
        int src = handle.alSourceId;
        int state = AL10.alGetSourcei(src, AL10.AL_SOURCE_STATE);
        if (state == AL10.AL_STOPPED) {
            return -1;
        }
        AL10.alSourcef(src, AL10.AL_GAIN, Math.max(0.0f, gain));
        AL10.alSourcef(src, AL10.AL_PITCH, Math.max(0.5f, Math.min(2.0f, pitch)));
        if (!is2D) {
            AL10.alSource3f(src, AL10.AL_POSITION, (float) x, (float) y, (float) z);
        }
        if (shouldPause) {
            if (state == AL10.AL_PLAYING) {
                AL10.alSourcePause(src);
            }
            return 2;
        } else {
            if (state == AL10.AL_PAUSED) {
                AL10.alSourcePlay(src);
            }
            return 1;
        }
    }

    public static void disposeOnMainThread(ExternalSourceHandle handle) {
        if (handle == null) return;
        int sourceId;
        int bufferId;
        synchronized (handle) {
            handle.disposed.set(true);
            handle.pendingPcm = null;
            sourceId = handle.alSourceId;
            bufferId = handle.alBufferId;
            handle.alSourceId = 0;
            handle.alBufferId = 0;
            handle.started = false;
        }
        if (sourceId != 0) {
            AL10.alSourceStop(sourceId);
            AL10.alSourcei(sourceId, AL10.AL_BUFFER, 0);
            AL10.alDeleteSources(sourceId);
        }
        if (bufferId != 0) {
            AL10.alDeleteBuffers(bufferId);
        }
    }

    /**
     * 当客户端 OpenAL 上下文被 SoundEngine 重建时调用：旧上下文句柄均已失效，绝不能对新上下文调用 alDelete*。
     */
    public static void invalidateWithoutDeleteOnContextReset(ExternalSourceHandle handle) {
        if (handle == null) return;
        synchronized (handle) {
            handle.disposed.set(true);
            handle.pendingPcm = null;
            handle.alSourceId = 0;
            handle.alBufferId = 0;
            handle.started = false;
        }
    }
}
