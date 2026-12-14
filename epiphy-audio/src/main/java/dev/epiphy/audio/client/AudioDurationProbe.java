// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.client;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 本地外部音频资产（WAV / FLAC / OGG Vorbis / MP3）轻量头部与尾部时长探测器。
 *
 * 工作机制：
 * 1. 仅按需读取文件首部（最多 16 KB）与尾部（OGG 最多 16 KB）元数据页，不执行整文件 PCM 解码；
 * 2. 以 `realPath + size + mtime` 为键维护上限 256 条的内存缓存，避免反复打开 Studio 音频浏览器时产生重复磁盘读取。
 *
 * 已知边界：
 * - 无 Xing/Info 帧计数头的无索引 VBR MP3 采用首个有效 MPEG 帧比特率做字节体积估算，可能存在小幅偏差；
 * - 损坏、截断或非标准封装文件统一返回 `-1.0`（调用方自动回退为仅显示容器扩展名）。
 */
public final class AudioDurationProbe {
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final int HEAD_READ_LIMIT = 16 * 1024;
    private static final int TAIL_READ_LIMIT = 16 * 1024;

    private static final int[] MPEG_SAMPLE_RATES_V1 = { 44100, 48000, 32000 };
    private static final int[] MPEG_SAMPLE_RATES_V2 = { 22050, 24000, 16000 };
    private static final int[] MPEG_SAMPLE_RATES_V25 = { 11025, 12000, 8000 };

    // MPEG Version 1, Layer III kbps table (index 1..14)
    private static final int[] BITRATE_V1_L3 = {
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
    };
    // MPEG Version 2 / 2.5, Layer III kbps table (index 1..14)
    private static final int[] BITRATE_V2_L3 = {
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
    };

    private static final Map<String, String> DURATION_CACHE = Collections.synchronizedMap(
        new LinkedHashMap<String, String>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > MAX_CACHE_ENTRIES;
            }
        }
    );

    private AudioDurationProbe() {}

    /**
     * 探测给定本地音频文件并格式化为 `MM:SS`（超过 1 小时则为 `HH:MM:SS`）；无法解析时返回空字符串 `""`。
     */
    public static String formatDuration(Path file) {
        if (file == null || !Files.isRegularFile(file)) return "";
        try {
            long size = Files.size(file);
            if (size < 16L) return "";
            long mtime = Files.getLastModifiedTime(file).toMillis();
            String cacheKey = file.toAbsolutePath().normalize() + "|" + size + "|" + mtime;
            String cached = DURATION_CACHE.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            double seconds = probeDurationSeconds(file, size);
            String formatted = seconds > 0.0 ? formatMmSs(seconds) : "";
            DURATION_CACHE.put(cacheKey, formatted);
            return formatted;
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    public static String formatMmSs(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0.0) return "";
        long totalSec = Math.max(1L, Math.round(durationSeconds));
        long hours = totalSec / 3600L;
        long minutes = (totalSec % 3600L) / 60L;
        long seconds = totalSec % 60L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    public static double probeDurationSeconds(Path file) {
        if (file == null || !Files.isRegularFile(file)) return -1.0;
        try {
            return probeDurationSeconds(file, Files.size(file));
        } catch (IOException e) {
            return -1.0;
        }
    }

    private static double probeDurationSeconds(Path file, long totalSize) throws IOException {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";

        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ)) {
            int headLen = (int) Math.min(totalSize, HEAD_READ_LIMIT);
            byte[] head = readFullyAt(ch, 0L, headLen);
            if (head.length < 12) return -1.0;

            if ("wav".equals(ext) || matchesAscii(head, 0, "RIFF")) {
                return parseWavDuration(ch, head, totalSize);
            }
            if ("flac".equals(ext) || matchesAscii(head, 0, "fLaC")) {
                return parseFlacBytes(head);
            }
            if ("ogg".equals(ext) || matchesAscii(head, 0, "OggS")) {
                int tailLen = (int) Math.min(totalSize, TAIL_READ_LIMIT);
                byte[] tail = (totalSize <= head.length)
                    ? head
                    : readFullyAt(ch, Math.max(0L, totalSize - tailLen), tailLen);
                return parseOggVorbisBytes(head, tail);
            }
            if ("mp3".equals(ext) || matchesAscii(head, 0, "ID3") || ((head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0)) {
                int id3Skip = computeId3v2TagBytes(head);
                byte[] frameWindow = head;
                if (id3Skip >= head.length - 128 && id3Skip < totalSize - 4) {
                    int winLen = (int) Math.min(totalSize - id3Skip, HEAD_READ_LIMIT);
                    frameWindow = readFullyAt(ch, id3Skip, winLen);
                    return parseMp3FrameWindow(frameWindow, 0, totalSize - id3Skip);
                }
                return parseMp3FrameWindow(frameWindow, id3Skip, Math.max(0L, totalSize - id3Skip));
            }
        }
        return -1.0;
    }

    /**
     * 纯内存字节探测入口（供单测与小缓冲区直接校验）。
     */
    public static double probeDurationSeconds(byte[] data, String extHint) {
        if (data == null || data.length < 12) return -1.0;
        String ext = extHint == null ? "" : extHint.trim().toLowerCase(Locale.ROOT);
        if ("wav".equals(ext) || matchesAscii(data, 0, "RIFF")) {
            return parseWavBytes(data, data.length);
        }
        if ("flac".equals(ext) || matchesAscii(data, 0, "fLaC")) {
            return parseFlacBytes(data);
        }
        if ("ogg".equals(ext) || matchesAscii(data, 0, "OggS")) {
            return parseOggVorbisBytes(data, data);
        }
        int id3Skip = computeId3v2TagBytes(data);
        if (id3Skip >= data.length - 4) return -1.0;
        return parseMp3FrameWindow(data, id3Skip, data.length - id3Skip);
    }

    private static double parseWavDuration(SeekableByteChannel ch, byte[] head, long totalSize) throws IOException {
        double fast = parseWavBytes(head, totalSize);
        if (fast > 0.0) return fast;
        if (!matchesAscii(head, 0, "RIFF") || !matchesAscii(head, 8, "WAVE")) return -1.0;

        long pos = 12L;
        int byteRate = -1;
        long dataSize = -1L;
        byte[] hdr = new byte[8];
        int guard = 0;
        while (pos + 8L <= totalSize && guard++ < 32) {
            byte[] chunkHdr = readFullyAt(ch, pos, 8);
            if (chunkHdr.length < 8) break;
            System.arraycopy(chunkHdr, 0, hdr, 0, 8);
            long chunkSize = Integer.toUnsignedLong(readLeInt(hdr, 4));
            if (matchesAscii(hdr, 0, "fmt ") && chunkSize >= 16L && pos + 24L <= totalSize) {
                byte[] fmt = readFullyAt(ch, pos + 8L, 16);
                if (fmt.length >= 12) {
                    byteRate = readLeInt(fmt, 8);
                }
            } else if (matchesAscii(hdr, 0, "data")) {
                dataSize = Math.min(chunkSize, Math.max(0L, totalSize - (pos + 8L)));
            }
            if (byteRate > 0 && dataSize > 0L) {
                return dataSize / (double) byteRate;
            }
            long advance = 8L + chunkSize + (chunkSize & 1L);
            if (advance <= 0L) break;
            pos += advance;
        }
        return -1.0;
    }

    private static double parseWavBytes(byte[] buf, long totalFileSize) {
        if (buf.length < 36 || !matchesAscii(buf, 0, "RIFF") || !matchesAscii(buf, 8, "WAVE")) {
            return -1.0;
        }
        int pos = 12;
        int byteRate = -1;
        long dataSize = -1L;
        while (pos + 8 <= buf.length) {
            long chunkSize = Integer.toUnsignedLong(readLeInt(buf, pos + 4));
            if (matchesAscii(buf, pos, "fmt ") && chunkSize >= 16L && pos + 20 <= buf.length) {
                byteRate = readLeInt(buf, pos + 16);
            } else if (matchesAscii(buf, pos, "data")) {
                dataSize = Math.min(chunkSize, Math.max(0L, totalFileSize - (pos + 8L)));
            }
            if (byteRate > 0 && dataSize > 0L) {
                return dataSize / (double) byteRate;
            }
            long next = pos + 8L + chunkSize + (chunkSize & 1L);
            if (next <= pos || next > buf.length) break;
            pos = (int) next;
        }
        return -1.0;
    }

    private static double parseFlacBytes(byte[] buf) {
        if (buf.length < 42 || !matchesAscii(buf, 0, "fLaC")) {
            return -1.0;
        }
        int pos = 4;
        while (pos + 4 <= buf.length) {
            int header = buf[pos] & 0xFF;
            boolean isLast = (header & 0x80) != 0;
            int blockType = header & 0x7F;
            int len = ((buf[pos + 1] & 0xFF) << 16) | ((buf[pos + 2] & 0xFF) << 8) | (buf[pos + 3] & 0xFF);
            pos += 4;
            if (pos + len > buf.length) break;
            if (blockType == 0 && len >= 18) {
                int b10 = buf[pos + 10] & 0xFF;
                int b11 = buf[pos + 11] & 0xFF;
                int b12 = buf[pos + 12] & 0xFF;
                int b13 = buf[pos + 13] & 0xFF;
                int sampleRate = ((b10 << 12) | (b11 << 4) | (b12 >>> 4)) & 0xFFFFF;
                long totalSamples = (((long) (b13 & 0x0F)) << 32)
                    | ((buf[pos + 14] & 0xFFL) << 24)
                    | ((buf[pos + 15] & 0xFFL) << 16)
                    | ((buf[pos + 16] & 0xFFL) << 8)
                    | (buf[pos + 17] & 0xFFL);
                if (sampleRate > 0 && totalSamples > 0L) {
                    return totalSamples / (double) sampleRate;
                }
                return -1.0;
            }
            if (isLast) break;
            pos += len;
        }
        return -1.0;
    }

    private static double parseOggVorbisBytes(byte[] head, byte[] tail) {
        if (head.length < 44 || !matchesAscii(head, 0, "OggS")) {
            return -1.0;
        }
        int sampleRate = -1;
        for (int i = 26; i + 16 <= head.length; i++) {
            if ((head[i] & 0xFF) == 0x01 && matchesAscii(head, i + 1, "vorbis")) {
                int ver = readLeInt(head, i + 7);
                int sr = readLeInt(head, i + 12);
                if (ver == 0 && sr >= 4000 && sr <= 384000) {
                    sampleRate = sr;
                    break;
                }
            }
        }
        if (sampleRate <= 0) return -1.0;

        long lastGranule = -1L;
        for (int i = tail.length - 27; i >= 0; i--) {
            if (matchesAscii(tail, i, "OggS") && (tail[i + 4] & 0xFF) == 0) {
                long g = readLeLong(tail, i + 6);
                if (g > 0L) {
                    lastGranule = g;
                    break;
                }
            }
        }
        return (lastGranule > 0L) ? (lastGranule / (double) sampleRate) : -1.0;
    }

    private static int computeId3v2TagBytes(byte[] head) {
        if (head.length < 10 || !matchesAscii(head, 0, "ID3")) return 0;
        int flags = head[5] & 0xFF;
        int s0 = head[6] & 0x7F;
        int s1 = head[7] & 0x7F;
        int s2 = head[8] & 0x7F;
        int s3 = head[9] & 0x7F;
        int tagSize = (s0 << 21) | (s1 << 14) | (s2 << 7) | s3;
        int footer = (flags & 0x10) != 0 ? 10 : 0;
        return 10 + tagSize + footer;
    }

    private static double parseMp3FrameWindow(byte[] buf, int startOffset, long payloadBytes) {
        int start = Math.max(0, startOffset);
        for (int i = start; i + 4 <= buf.length; i++) {
            int b0 = buf[i] & 0xFF;
            int b1 = buf[i + 1] & 0xFF;
            if (b0 != 0xFF || (b1 & 0xE0) != 0xE0) continue;

            int versionBits = (b1 >>> 3) & 0x03;
            int layerBits = (b1 >>> 1) & 0x03;
            if (versionBits == 1 || layerBits != 1) continue; // Layer III = 01

            int b2 = buf[i + 2] & 0xFF;
            int bitrateIdx = (b2 >>> 4) & 0x0F;
            int srIdx = (b2 >>> 2) & 0x03;
            if (bitrateIdx == 0 || bitrateIdx == 15 || srIdx == 3) continue;

            int sampleRate = switch (versionBits) {
                case 3 -> MPEG_SAMPLE_RATES_V1[srIdx];
                case 2 -> MPEG_SAMPLE_RATES_V2[srIdx];
                default -> MPEG_SAMPLE_RATES_V25[srIdx];
            };
            int bitrateKbps = (versionBits == 3) ? BITRATE_V1_L3[bitrateIdx] : BITRATE_V2_L3[bitrateIdx];
            if (sampleRate <= 0 || bitrateKbps <= 0) continue;

            int samplesPerFrame = (versionBits == 3) ? 1152 : 576;
            int channelMode = (buf[i + 3] >>> 6) & 0x03;
            int sideInfoLen = (versionBits == 3)
                ? (channelMode == 3 ? 17 : 32)
                : (channelMode == 3 ? 9 : 17);
            int xingOff = i + 4 + sideInfoLen;
            if (xingOff + 12 <= buf.length && (matchesAscii(buf, xingOff, "Xing") || matchesAscii(buf, xingOff, "Info"))) {
                int xingFlags = readBeInt(buf, xingOff + 4);
                if ((xingFlags & 0x01) != 0) {
                    long totalFrames = Integer.toUnsignedLong(readBeInt(buf, xingOff + 8));
                    if (totalFrames > 0L) {
                        return (totalFrames * (double) samplesPerFrame) / sampleRate;
                    }
                }
            }
            if (payloadBytes > 0L) {
                return (payloadBytes * 8.0) / (bitrateKbps * 1000.0);
            }
        }
        return -1.0;
    }

    private static byte[] readFullyAt(SeekableByteChannel ch, long pos, int len) throws IOException {
        ch.position(pos);
        ByteBuffer bb = ByteBuffer.allocate(len);
        while (bb.hasRemaining()) {
            int n = ch.read(bb);
            if (n < 0) break;
        }
        if (bb.position() == len) return bb.array();
        byte[] trimmed = new byte[bb.position()];
        System.arraycopy(bb.array(), 0, trimmed, 0, trimmed.length);
        return trimmed;
    }

    private static boolean matchesAscii(byte[] b, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > b.length) return false;
        for (int i = 0; i < ascii.length(); i++) {
            if ((b[offset + i] & 0xFF) != (ascii.charAt(i) & 0xFF)) return false;
        }
        return true;
    }

    private static int readLeInt(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static long readLeLong(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
    }

    private static int readBeInt(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).getInt();
    }
}
