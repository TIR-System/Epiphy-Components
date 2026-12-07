# Epiphy 音频资源说明 (`Audio Assets Notes`)

> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

1. **随仓库分发的运行期音效**（Ogg Vorbis，供 `kubejs/assets/epiphy/sounds.json` 与游戏内事件使用）：
   - `air_raid_siren.ogg` (`epiphy:air_raid_siren`)
   - `atomic_bomb_explosion.ogg` (`epiphy:atomic_bomb_explosion`)
   - `hardware_error.ogg` (`epiphy:hardware_error`)

2. **公开仓库刻意排除的内容**（已加入 [`.gitignore`](../.gitignore)）：
   - **`children_of_the_city.ogg`**：第三方商业版权音乐，因许可证与体积原因不随公开代码库分发。
     `sounds.json` 与下游功能测试案例脚本仍保留 `epiphy:children_of_the_city` 事件槽位（由原生 `:epiphy-audio` 模块经 `audio.field@1` / `EpiphyAudio` 驱动播放）；如在本地实机需要对应 BGM，请自行将合规 `.ogg` 放入 `kubejs/assets/epiphy/sounds/children_of_the_city.ogg`，或在下游测试脚本中替换为自定义音效 ID。缺省该文件时仅无对应音乐播放，不影响测试方块的放置与屏幕弹幕功能。
   - **冗余 `.mp3` 源文件**（`atomic_bomb_explosion.mp3` / `air_raid_siren.mp3` / `hardware_error.mp3`）：这些 `sounds.json` 资源以 Ogg Vorbis 分发。

3. **原生外部音频**：`epiphy-audio` 可通过 `file:<相对路径>`（或 `.wav`/`.ogg`/`.mp3`/`.flac` 扩展名白名单校验下的本地别名 `alias:<别名>`）播放客户端本地文件，或通过 `server:<相对路径>` 播放服务端显式共享文件（位于 `<gameDir>/epiphy-data/shared-assets/`）。后者由 `epiphy-core` 的 `EpiphyAssetDistributionService` 在服务端 OP（>=2）或单人房主鉴权及异步 I/O 线程下完成目录扫描、`SHA-256` 报价、单报价配额、全服每 Tick 分片限流与符号链接边界防护后下放，客户端在后台 I/O 线程校验落盘并按 256 MB LRU 缓存管理。外部解码支持 WAV PCM、Ogg Vorbis（流式解码带 96 MB 上限防压缩炸弹）、MP3 和 FLAC，超过 2 声道的音轨自动降混（3D 声源自动混音为单声道），客户端将 Studio 试听槽与服务端调度槽隔离并监听 Forge `SoundEngineLoadEvent` 安全清理失效 OpenAL 句柄。Studio 播放表单与 `/epiphy audio`（带引号补全及 `anchorMode` 位置/全局切换）共用同一原生链路。

> 注：Minecraft / KubeJS 对 `kubejs/assets/<namespace>/` 内所有文件严格校验全小写资源路径字符（`[a-z0-9/._-]`），因此说明文档放在 `docs/` 下，不在 `kubejs/assets/` 中放置文本说明文件。
