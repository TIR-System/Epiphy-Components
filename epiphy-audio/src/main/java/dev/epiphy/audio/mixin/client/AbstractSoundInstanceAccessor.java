// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio.mixin.client;

import net.minecraft.client.resources.sounds.AbstractSoundInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 编译期生成的 {@link AbstractSoundInstance} 受保护字段访问器（由 `epiphy-audio` 独占持有）。
 */
@Mixin(AbstractSoundInstance.class)
public interface AbstractSoundInstanceAccessor {

    @Accessor("volume")
    float epiphyAudio$getVolume();

    @Accessor("volume")
    void epiphyAudio$setVolume(float volume);

    @Accessor("pitch")
    float epiphyAudio$getPitch();

    @Accessor("pitch")
    void epiphyAudio$setPitch(float pitch);

    @Accessor("x")
    double epiphyAudio$getX();

    @Accessor("x")
    void epiphyAudio$setX(double x);

    @Accessor("y")
    double epiphyAudio$getY();

    @Accessor("y")
    void epiphyAudio$setY(double y);

    @Accessor("z")
    double epiphyAudio$getZ();

    @Accessor("z")
    void epiphyAudio$setZ(double z);
}
