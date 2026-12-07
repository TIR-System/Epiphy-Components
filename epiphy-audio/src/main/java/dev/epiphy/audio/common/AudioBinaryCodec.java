// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.common;

import dev.epiphy.api.io.BinaryWire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * `epiphy-audio` 紧凑二进制音频指令帧编解码器（纯 Java 17 实现，运行于 `epiphy:main` 子通道 `audio/s2c_frame`）。
 *
 * 工作机制：
 * - `RESET` 与 `STOP_ALL` 仅传输包头与淡出时长；`STOP` 传输句柄号与淡出时长；`UPDATE` 传输音量/音高/坐标/半径热更新；
 * - `START` 传输完整声源锚点、衰减模型、淡入/淡出、优先级与音乐避让标志；
 * - 全部字符串与浮点均经由 {@link BinaryWire} 校验长度与有限性。
 *
 * 已知边界：
 * - 魔数或版本号不匹配、或字符串长度越界时抛出 `IllegalArgumentException` 由收包器安全丢弃。
 */
public final class AudioBinaryCodec {
    private AudioBinaryCodec() {}

    public static byte[] encode(AudioWireFrame frame) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(frame.getAction() == AudioAction.START ? 160 : 48);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(AudioConstants.BINARY_MAGIC);
            out.writeByte(AudioConstants.BINARY_VERSION);
            out.writeByte(frame.getAction().getCode());
            out.writeLong(frame.getSessionId());
            out.writeInt(frame.getHandleId());

            switch (frame.getAction()) {
                case RESET -> {
                    // 仅需包头
                }
                case STOP_ALL -> {
                    out.writeInt(frame.getFadeOutMs());
                    out.writeByte(frame.getPriority());
                }
                case STOP -> {
                    out.writeInt(frame.getFadeOutMs());
                }
                case UPDATE -> {
                    BinaryWire.writeFiniteDouble(out, frame.getX(), 0.0);
                    BinaryWire.writeFiniteDouble(out, frame.getY(), 0.0);
                    BinaryWire.writeFiniteDouble(out, frame.getZ(), 0.0);
                    BinaryWire.writeFiniteFloat(out, frame.getVolume(), 1.0f);
                    BinaryWire.writeFiniteFloat(out, frame.getPitch(), 1.0f);
                    BinaryWire.writeFiniteFloat(out, frame.getRange(), AudioConstants.DEFAULT_RANGE);
                }
                case START -> {
                    BinaryWire.writeBoundedUtf8(out, frame.getSoundId(), 192);
                    out.writeByte(frame.getCategory().getCode());
                    out.writeByte(frame.getFalloff().getCode());
                    out.writeByte(frame.getAnchorKind().getCode());
                    BinaryWire.writeBoundedUtf8(out, frame.getDimension(), 128);
                    BinaryWire.writeFiniteDouble(out, frame.getX(), 0.0);
                    BinaryWire.writeFiniteDouble(out, frame.getY(), 0.0);
                    BinaryWire.writeFiniteDouble(out, frame.getZ(), 0.0);
                    out.writeInt(frame.getFollowEntityId());
                    BinaryWire.writeFiniteFloat(out, frame.getVolume(), 1.0f);
                    BinaryWire.writeFiniteFloat(out, frame.getPitch(), 1.0f);
                    BinaryWire.writeFiniteFloat(out, frame.getRange(), AudioConstants.DEFAULT_RANGE);
                    int flags = (frame.getLoop() ? 1 : 0)
                        | (frame.getDuckVanillaMusic() ? 2 : 0)
                        | (frame.isPlayerTier() ? 4 : 0);
                    out.writeByte(flags);
                    out.writeInt(frame.getFadeInMs());
                    out.writeInt(frame.getFadeOutMs());
                    out.writeByte(frame.getPriority());
                    if (frame.getFalloff() == AudioFalloff.CUSTOM) {
                        BinaryWire.writeBoundedUtf8(out, frame.getCustomCurveSpec(), 256);
                    }
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return baos.toByteArray();
    }

    public static AudioWireFrame decode(byte[] bytes) {
        try (DataInputStream inp = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = inp.readInt();
            if (magic != AudioConstants.BINARY_MAGIC) {
                throw new IllegalArgumentException("Invalid AudioWireFrame magic: 0x" + Integer.toHexString(magic));
            }
            int ver = inp.readUnsignedByte();
            if (ver != AudioConstants.BINARY_VERSION) {
                throw new IllegalArgumentException("Unsupported AudioWireFrame version: " + ver);
            }
            AudioAction action = AudioAction.fromCode(inp.readByte());
            long sessionId = inp.readLong();
            int handleId = inp.readInt();

            return switch (action) {
                case RESET -> new AudioWireFrame(
                    action, sessionId, handleId,
                    "", AudioCategory.RECORDS, AudioFalloff.LINEAR, AudioAnchorKind.NONE,
                    "", 0.0, 0.0, 0.0, -1, 1.0f, 1.0f, AudioConstants.DEFAULT_RANGE,
                    false, 0, 0, false, 2, false, ""
                );
                case STOP_ALL -> {
                    int fadeOutMs = clampInt(inp.readInt(), 0, 60_000);
                    int maxPri = clampInt(inp.readByte(), 0, 10);
                    yield new AudioWireFrame(
                        action, sessionId, handleId,
                        "", AudioCategory.RECORDS, AudioFalloff.LINEAR, AudioAnchorKind.NONE,
                        "", 0.0, 0.0, 0.0, -1, 1.0f, 1.0f, AudioConstants.DEFAULT_RANGE,
                        false, 0, fadeOutMs, false, maxPri, false, ""
                    );
                }
                case STOP -> {
                    int fadeOutMs = clampInt(inp.readInt(), 0, 60_000);
                    yield new AudioWireFrame(
                        action, sessionId, handleId,
                        "", AudioCategory.RECORDS, AudioFalloff.LINEAR, AudioAnchorKind.NONE,
                        "", 0.0, 0.0, 0.0, -1, 1.0f, 1.0f, AudioConstants.DEFAULT_RANGE,
                        false, 0, fadeOutMs, false, 2, false, ""
                    );
                }
                case UPDATE -> {
                    double x = BinaryWire.readFiniteDouble(inp, 0.0);
                    double y = BinaryWire.readFiniteDouble(inp, 0.0);
                    double z = BinaryWire.readFiniteDouble(inp, 0.0);
                    float vol = BinaryWire.readClampedFloat(inp, 0.0f, 2.0f, 1.0f);
                    float pitch = BinaryWire.readClampedFloat(inp, 0.5f, 2.0f, 1.0f);
                    float range = BinaryWire.readClampedFloat(inp, AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE, AudioConstants.DEFAULT_RANGE);
                    yield new AudioWireFrame(
                        action, sessionId, handleId,
                        "", AudioCategory.RECORDS, AudioFalloff.LINEAR, AudioAnchorKind.POS,
                        "", x, y, z, -1, vol, pitch, range,
                        false, 0, 600, false, 2, false, ""
                    );
                }
                case START -> {
                    String soundId = BinaryWire.readBoundedUtf8(inp, 384);
                    AudioCategory cat = AudioCategory.fromCode(inp.readByte());
                    AudioFalloff falloff = AudioFalloff.fromCode(inp.readUnsignedByte());
                    AudioAnchorKind anchorKind = AudioAnchorKind.fromCode(inp.readByte());
                    String dim = BinaryWire.readBoundedUtf8(inp, 256);
                    double x = BinaryWire.readFiniteDouble(inp, 0.0);
                    double y = BinaryWire.readFiniteDouble(inp, 0.0);
                    double z = BinaryWire.readFiniteDouble(inp, 0.0);
                    int followEntityId = inp.readInt();
                    float vol = BinaryWire.readClampedFloat(inp, 0.0f, 2.0f, 1.0f);
                    float pitch = BinaryWire.readClampedFloat(inp, 0.5f, 2.0f, 1.0f);
                    float range = BinaryWire.readClampedFloat(inp, AudioConstants.MIN_RANGE, AudioConstants.MAX_RANGE, AudioConstants.DEFAULT_RANGE);
                    int flags = inp.readUnsignedByte();
                    boolean loop = (flags & 1) != 0;
                    boolean duck = (flags & 2) != 0;
                    boolean playerTier = (flags & 4) != 0;
                    int fadeInMs = clampInt(inp.readInt(), 0, 60_000);
                    int fadeOutMs = clampInt(inp.readInt(), 0, 60_000);
                    int pri = clampInt(inp.readByte(), 0, 10);
                    String customCurveSpec = falloff == AudioFalloff.CUSTOM
                        ? BinaryWire.readBoundedUtf8(inp, 256)
                        : "";
                    yield new AudioWireFrame(
                        action, sessionId, handleId,
                        soundId, cat, falloff, anchorKind,
                        dim, x, y, z, followEntityId, vol, pitch, range,
                        loop, fadeInMs, fadeOutMs, duck, pri, playerTier, customCurveSpec
                    );
                }
            };
        } catch (IOException ex) {
            throw new IllegalArgumentException("Malformed AudioWireFrame payload: " + ex.getMessage(), ex);
        }
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
