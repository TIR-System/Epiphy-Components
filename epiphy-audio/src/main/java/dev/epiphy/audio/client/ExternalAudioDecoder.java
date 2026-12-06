// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import org.jflac.FLACDecoder;
import org.jflac.PCMProcessor;
import org.jflac.metadata.StreamInfo;
import org.jflac.util.ByteData;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.stb.STBVorbisInfo;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 本地与服务端显式下放音频的多格式纯 Java 解码管线（支持 WAV / OGG / MP3 / FLAC）。
 *
 * <p>工作机制：
 * 1. 根据扩展名与文件头魔数自动路由至对应解码后端：WAV 走 JDK {@link AudioSystem}，OGG 复用 LWJGL {@link STBVorbis}，
 *    MP3 走内联 {@code JLayer}，FLAC 走内联 {@code jFLAC}，统一输出 16-bit Signed Little-Endian PCM；
 * 2. 当目标声源需要 3D 空间定位（{@code downmixToMono == true}）且源音频为多声道时，自动下混为单声道以满足 OpenAL 3D 空间化前置条件。
 *
 * <p>已知边界：
 * - 解码产出全量 PCM 缓冲，单文件大小受上游资产上限约束（默认 16 MB）；长时高码率音频应在后台线程调用本类避免阻塞客户端主线程；
 * - 仅支持标准 PCM WAV、Vorbis OGG、MPEG-1/2 Layer III MP3 与标准 8/16/24-bit FLAC。
 */
public final class ExternalAudioDecoder {

    private static final int MAX_DECODED_PCM_BYTES = 96 * 1024 * 1024;

    private ExternalAudioDecoder() {}

    public static final class DecodedPcm {
        public final byte[] pcmBytes;
        public final int sampleRate;
        public final int channels;

        public DecodedPcm(byte[] pcmBytes, int sampleRate, int channels) {
            this.pcmBytes = pcmBytes;
            this.sampleRate = sampleRate;
            this.channels = channels;
        }
    }

    public static DecodedPcm decodeFile(Path file, boolean downmixToMono) throws IOException {
        byte[] raw = Files.readAllBytes(file);
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return decodeBytes(raw, name, downmixToMono);
    }

    public static DecodedPcm decodeBytes(byte[] raw, String fileNameHint, boolean downmixToMono) throws IOException {
        if (raw == null || raw.length < 4) {
            throw new IOException("Audio payload is empty or too short");
        }
        String hint = fileNameHint == null ? "" : fileNameHint.toLowerCase(Locale.ROOT);
        DecodedPcm decoded;
        if (isOgg(raw, hint)) {
            decoded = decodeOgg(raw);
        } else if (isFlac(raw, hint)) {
            decoded = decodeFlac(raw);
        } else if (isWav(raw, hint)) {
            decoded = decodeWav(raw);
        } else if (isMp3(raw, hint)) {
            decoded = decodeMp3(raw);
        } else {
            throw new IOException("Unsupported audio format: " + fileNameHint);
        }

        if (decoded.pcmBytes.length == 0 || decoded.sampleRate <= 0 || decoded.channels <= 0) {
            throw new IOException("Decoded audio contains no PCM samples: " + fileNameHint);
        }
        if (downmixToMono && decoded.channels > 1) {
            return downmix16BitToMono(decoded);
        }
        if (!downmixToMono && decoded.channels > 2) {
            return downmix16BitToStereo(decoded);
        }
        return decoded;
    }

    private static boolean isOgg(byte[] raw, String hint) {
        return hint.endsWith(".ogg") || (raw[0] == 'O' && raw[1] == 'g' && raw[2] == 'g' && raw[3] == 'S');
    }

    private static boolean isFlac(byte[] raw, String hint) {
        return hint.endsWith(".flac") || (raw[0] == 'f' && raw[1] == 'L' && raw[2] == 'a' && raw[3] == 'C');
    }

    private static boolean isWav(byte[] raw, String hint) {
        return hint.endsWith(".wav") || hint.endsWith(".aiff") || hint.endsWith(".au")
            || (raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F');
    }

    private static boolean isMp3(byte[] raw, String hint) {
        if (hint.endsWith(".mp3")) return true;
        if (raw[0] == 'I' && raw[1] == 'D' && raw[2] == '3') return true;
        return (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xE0) == 0xE0;
    }

    private static DecodedPcm decodeWav(byte[] raw) throws IOException {
        try (AudioInputStream rawStream = AudioSystem.getAudioInputStream(new BufferedInputStream(new ByteArrayInputStream(raw)))) {
            AudioFormat base = rawStream.getFormat();
            int ch = Math.max(1, base.getChannels());
            AudioFormat target = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                base.getSampleRate(),
                16,
                ch,
                ch * 2,
                base.getSampleRate(),
                false
            );
            try (AudioInputStream pcmStream = AudioSystem.getAudioInputStream(target, rawStream)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16_384];
                int read;
                while ((read = pcmStream.read(buf)) > 0) {
                    if ((long) out.size() + read > MAX_DECODED_PCM_BYTES) {
                        throw new IOException("Decoded WAV exceeds PCM memory cap");
                    }
                    out.write(buf, 0, read);
                }
                return new DecodedPcm(out.toByteArray(), Math.round(target.getSampleRate()), ch);
            }
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception ex) {
            throw new IOException("Failed to decode WAV audio", ex);
        }
    }

    private static DecodedPcm decodeOgg(byte[] raw) throws IOException {
        ByteBuffer nativeBuf = MemoryUtil.memAlloc(raw.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            nativeBuf.put(raw).flip();
            IntBuffer errorBuf = stack.mallocInt(1);
            long decoder = STBVorbis.stb_vorbis_open_memory(nativeBuf, errorBuf, null);
            if (decoder == 0L) {
                throw new IOException("STBVorbis failed to open OGG stream (error=" + errorBuf.get(0) + ")");
            }
            try {
                STBVorbisInfo info = STBVorbisInfo.malloc(stack);
                STBVorbis.stb_vorbis_get_info(decoder, info);
                int channels = info.channels();
                int sampleRate = info.sample_rate();
                if (channels <= 0 || channels > 16 || sampleRate <= 0) {
                    throw new IOException("Invalid OGG stream metadata (channels=" + channels + ", rate=" + sampleRate + ")");
                }
                int chunkShorts = 4096 * channels;
                ShortBuffer shortBuf = MemoryUtil.memAllocShort(chunkShorts);
                byte[] chunkBytesBuf = new byte[chunkShorts * 2];
                ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length * 4, 4 * 1024 * 1024));
                try {
                    while (true) {
                        shortBuf.clear();
                        int frames = STBVorbis.stb_vorbis_get_samples_short_interleaved(decoder, channels, shortBuf);
                        if (frames <= 0) break;
                        int totalShorts = frames * channels;
                        long byteLen = (long) totalShorts * 2L;
                        if ((long) out.size() + byteLen > MAX_DECODED_PCM_BYTES) {
                            throw new IOException("Decoded OGG exceeds PCM memory cap");
                        }
                        int outIdx = 0;
                        for (int i = 0; i < totalShorts; i++) {
                            short s = shortBuf.get(i);
                            chunkBytesBuf[outIdx++] = (byte) (s & 0xFF);
                            chunkBytesBuf[outIdx++] = (byte) ((s >>> 8) & 0xFF);
                        }
                        out.write(chunkBytesBuf, 0, outIdx);
                    }
                    return new DecodedPcm(out.toByteArray(), sampleRate, channels);
                } finally {
                    MemoryUtil.memFree(shortBuf);
                }
            } finally {
                STBVorbis.stb_vorbis_close(decoder);
            }
        } finally {
            MemoryUtil.memFree(nativeBuf);
        }
    }

    private static DecodedPcm decodeMp3(byte[] raw) throws IOException {
        Bitstream bitstream = new Bitstream(new ByteArrayInputStream(raw));
        Decoder decoder = new Decoder();
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length * 4, 4 * 1024 * 1024));
        int sampleRate = 44100;
        int channels = 2;
        try {
            Header frameHeader;
            while ((frameHeader = bitstream.readFrame()) != null) {
                SampleBuffer sb = (SampleBuffer) decoder.decodeFrame(frameHeader, bitstream);
                sampleRate = sb.getSampleFrequency();
                channels = sb.getChannelCount();
                short[] buf = sb.getBuffer();
                int len = sb.getBufferLength();
                if (out.size() + len * 2 > MAX_DECODED_PCM_BYTES) {
                    throw new IOException("Decoded MP3 exceeds PCM memory cap");
                }
                for (int i = 0; i < len; i++) {
                    short s = buf[i];
                    out.write(s & 0xFF);
                    out.write((s >>> 8) & 0xFF);
                }
                bitstream.closeFrame();
            }
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception ex) {
            throw new IOException("Failed to decode MP3 audio", ex);
        } finally {
            try {
                bitstream.close();
            } catch (Exception ignored) {
            }
        }
        return new DecodedPcm(out.toByteArray(), sampleRate, Math.max(1, channels));
    }

    private static DecodedPcm decodeFlac(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length * 2, 4 * 1024 * 1024));
        int[] meta = new int[] { 44100, 2, 16 };
        FLACDecoder decoder = new FLACDecoder(new ByteArrayInputStream(raw));
        decoder.addPCMProcessor(new PCMProcessor() {
            @Override
            public void processStreamInfo(StreamInfo streamInfo) {
                meta[0] = streamInfo.getSampleRate();
                meta[1] = streamInfo.getChannels();
                meta[2] = streamInfo.getBitsPerSample();
            }

            @Override
            public void processPCM(ByteData pcm) {
                byte[] data = pcm.getData();
                int len = pcm.getLen();
                int bps = meta[2];
                long decodedBytes = switch (bps) {
                    case 8 -> (long) len * 2;
                    case 16 -> len;
                    case 24 -> (long) (len / 3) * 2;
                    default -> throw new UncheckedIOException(new IOException("Unsupported FLAC bit depth: " + bps));
                };
                if (decodedBytes > MAX_DECODED_PCM_BYTES - out.size()) {
                    throw new UncheckedIOException(new IOException("Decoded FLAC exceeds PCM memory cap"));
                }
                if (bps == 16) {
                    out.write(data, 0, len);
                } else if (bps == 24) {
                    for (int i = 0; i + 2 < len; i += 3) {
                        // 24-bit signed LE -> 16-bit signed LE (discard lowest byte)
                        out.write(data[i + 1]);
                        out.write(data[i + 2]);
                    }
                } else if (bps == 8) {
                    for (int i = 0; i < len; i++) {
                        int s16 = (data[i] << 8);
                        out.write(s16 & 0xFF);
                        out.write((s16 >>> 8) & 0xFF);
                    }
                }
            }
        });
        try {
            decoder.decode();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return new DecodedPcm(out.toByteArray(), meta[0], Math.max(1, meta[1]));
    }

    public static DecodedPcm downmix16BitToStereo(DecodedPcm src) {
        if (src.channels <= 2) return src;
        int ch = src.channels;
        int frameBytes = ch * 2;
        int frames = src.pcmBytes.length / frameBytes;
        byte[] stereo = new byte[frames * 4];
        ByteBuffer in = ByteBuffer.wrap(src.pcmBytes).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.wrap(stereo).order(ByteOrder.LITTLE_ENDIAN);
        for (int f = 0; f < frames; f++) {
            int leftSum = 0;
            int rightSum = 0;
            int leftCount = 0;
            int rightCount = 0;
            for (int c = 0; c < ch; c++) {
                int s = in.getShort();
                if (c % 2 == 0) {
                    leftSum += s;
                    leftCount++;
                } else {
                    rightSum += s;
                    rightCount++;
                }
            }
            int l = leftCount > 0 ? leftSum / leftCount : 0;
            int r = rightCount > 0 ? rightSum / rightCount : l;
            out.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, l)));
            out.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, r)));
        }
        return new DecodedPcm(stereo, src.sampleRate, 2);
    }

    public static DecodedPcm downmix16BitToMono(DecodedPcm src) {
        if (src.channels <= 1) return src;
        int ch = src.channels;
        int frameBytes = ch * 2;
        int frames = src.pcmBytes.length / frameBytes;
        byte[] mono = new byte[frames * 2];
        ByteBuffer in = ByteBuffer.wrap(src.pcmBytes).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN);
        for (int f = 0; f < frames; f++) {
            int sum = 0;
            for (int c = 0; c < ch; c++) {
                sum += in.getShort();
            }
            int avg = sum / ch;
            if (avg > Short.MAX_VALUE) avg = Short.MAX_VALUE;
            if (avg < Short.MIN_VALUE) avg = Short.MIN_VALUE;
            out.putShort((short) avg);
        }
        return new DecodedPcm(mono, src.sampleRate, 1);
    }
}
