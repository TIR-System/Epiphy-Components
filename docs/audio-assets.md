# Epiphy 音频资源说明 (`Audio Assets Notes`)

1. **随仓库分发的运行期音效**（Ogg Vorbis，供 `kubejs/assets/epiphy/sounds.json` 与游戏内事件使用）：
   - `air_raid_siren.ogg` (`epiphy:air_raid_siren`)
   - `atomic_bomb_explosion.ogg` (`epiphy:atomic_bomb_explosion`)
   - `hardware_error.ogg` (`epiphy:hardware_error`)

2. **公开仓库刻意排除的内容**（已加入 [`.gitignore`](../.gitignore)）：
   - **`children_of_the_city.ogg`**：第三方商业版权音乐，因许可证与体积原因不随公开代码库分发。
     `sounds.json` 与下游功能测试案例脚本仍保留 `epiphy:children_of_the_city` 事件槽位（由原生 `:epiphy-audio` 模块经 `audio.field@1` / `EpiphyAudio` 驱动播放）；如在本地实机需要对应 BGM，请自行将合规 `.ogg` 放入 `kubejs/assets/epiphy/sounds/children_of_the_city.ogg`，或在下游测试脚本中替换为自定义音效 ID。缺省该文件时仅无对应音乐播放，不影响测试方块的放置与屏幕弹幕功能。
   - **冗余 `.mp3` 源文件**（`atomic_bomb_explosion.mp3` / `air_raid_siren.mp3` / `hardware_error.mp3`）：这些 `sounds.json` 资源以 Ogg Vorbis 分发。

3. **原生外部音频**：`epiphy-audio` 可通过 `file:<相对路径>` 播放客户端本地文件，或通过 `server:<相对路径>` 播放服务端显式共享文件。后者由基座完成资产下放，客户端等待资产就绪后解码。外部解码支持 WAV PCM、Ogg Vorbis、MP3 和 FLAC。Studio 播放表单可输入资源 ID、客户端本地路径或服务端共享路径，编解码与文件下放沿用原生链路。

> 注：Minecraft / KubeJS 对 `kubejs/assets/<namespace>/` 内所有文件严格校验全小写资源路径字符（`[a-z0-9/._-]`），因此说明文档放在 `docs/` 下，不在 `kubejs/assets/` 中放置文本说明文件。
