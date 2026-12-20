# 伴机起播锚定与起始偏移协议设计

- 日期：2026-12-20
- 分支：`fix-relay-start-anchor`
- 状态：已获用户确认，待实施与实机验收

## 1. 背景与根因

用户反馈：混合编码剧集走伴机兜底播放时，画面等待转圈数秒后起播，经常从“已经过去几秒”的位置开始，需要倒回去看；有时又能从第 1 秒正常开始，现象随机。

探查确认这不是单纯的网络问题，而是伴机提前转码与直播型 HLS 默认起播策略叠加的结果：

1. **伴机会话创建即从 0 秒持续转码**：`Session` 初始化调用 `start(0.0)`，且 `POST /session` 没有接收播放位置；`ready` 只要求 m3u8 与至少一个 TS 分段存在（`RelayServer.isReady`）。文件模式实测转码速度可达约 4.4x 实时，TV 收到 ready 时伴机往往已领先转出数秒。
2. **TV 等待期间伴机继续抢跑**：`awaitRelayReady` 每 1 秒轮询一次，之后 TV 才创建 HLS 媒体源、拉取播放列表和分片、初始化解码器；这段时间伴机仍在高速产出新分片。
3. **ExoPlayer 对直播型 HLS 默认不从头起播**：伴机 HLS 为 event 型且未完成时没有 `ENDLIST`，Media3 1.11.1 的 `HlsMediaSource` 默认起播位置为 `durationUs - targetOffset`，其中默认 `targetOffset = 3 * targetDuration`（约 6 秒）。TV 的 `startRelaySource` 只在 `prepare()` 前调用 `p.seekTo(position)`，没有在拿到直播窗口后重新锚定。
4. **TV 未调用伴机 `/seek`**：已有设计文档已记录该事实，伴机始终从 0 转码；续播或重试时 `position` 可能超出伴机已转码范围，被直播窗口钳到 live edge 附近。

随机性来自时序竞争：TV 准备完成时若伴机产出时长不超过约 6 秒，默认起播位置被钳到 0，于是能从第 1 秒开始；超过约 6 秒则起播位置变为“已转时长 − 6 秒”，于是跳到几秒后。轮询相位、网络和解码器初始化速度都会影响结果。

## 2. 目标与非目标

### 目标

- TV 起播伴机流时始终从本次期望的集内位置开始，消除“转圈几秒后直接跳到几秒后”。
- 续播、重试时伴机直接从目标位置开始转码，不从 0 重转。
- 兼容 protocolVersion < 3 的老伴机，并保持现有会话、取消、超时复用和倍速提示机制不变。

### 非目标

- 不提升 ffmpeg 转码速度，不改变选档策略、输出几何、caps 判定。
- 不改变弹幕、解码器学习、HLS 分片内拖动（已转码区间内）等既有逻辑。
- 不引入账号鉴权、TLS 或设备身份体系。
- 不做伴机“等 TV 接入后再转码”的握手节流方案。

## 3. 方案 A：起播锚定

### 3.1 伴机播放列表注入起播提示

`RelayServer.serveHls` 返回 `.m3u8` 时，在响应内容中 `#EXTM3U` 行之后插入 `#EXT-X-START:TIME-OFFSET=0.0`。只改 HTTP 响应字节，不改磁盘上的 `index.m3u8`，也不改 ffmpeg 行为。

Media3 的 `HlsMediaSource` 在播放列表带 `EXT-X-START` 时优先将其作为直播窗口默认起播点，因此默认从 0 起播，不再使用 live edge 往前 3 个分片。该改动同时改善老 TV 从第 0 秒起播的场景。

### 3.2 TV 一次性显式锚定

- `startRelaySource` 记录本次伴机会话的目标相对位置 `relayAnchorTargetMs`，并置 `relayAnchorPending = true`。
- 在伴机专用监听器的 `onTimelineChanged`（时间轴非空且播放器已离开 IDLE 时）与 `onPlaybackStateChanged(STATE_READY)` 兜底检查中，一次性调用 `p.seekTo(relayAnchorTargetMs)`，随后清除待锚定标记。
- 一次性标记防止重复 seek 或覆盖用户后续拖动；`prepare()` 前原有的 `seekTo` 保留为快速路径。
- `playEpisode`、`releasePlayer`、切集及伴机会话失效时重置锚定状态。

## 4. 方案 B：协议 v3 起始偏移

### 4.1 伴机侧

- `/health` 的 `protocolVersion` 从 `2` 升到 `3`。
- `POST /session` 增加可选字段 `offsetSec`（Double），缺省 0；校验必须为有限数且 ≥ 0，非法返回 400。
- `CreateParameters` 与 `StartRequest` 增加 `offsetSec`，随 `SessionEntry.startContext` 一起进入排队和启动流程。
- `Session` 构造增加 `initialOffsetSec: Double = 0.0`，初始化时从该偏移调用 `start(offsetSec)`：
  - 文件模式沿用 `-ss` 关键帧吸附逻辑（`TranscodeFeed.seekSeconds`）；
  - VVC 模式沿用 `startIndex` 的 RAP 对齐逻辑；
  - 偏移超过片长时在 `Session` 内钳制到有效范围（估算片长 = 最后样本 dts 加一帧步长，保留 1ms 余量），避免 ffmpeg 空输出。
- 单独记录 `baseOffsetSec`（实际吸附后的起点秒），不随 `-progress` 的 `positionUs` 覆盖；`/seek` 重启时同步更新。
- `SessionBackendStatus` 增加 `startOffsetSec: Double = 0.0`；`GET /session/{id}` 返回 `startOffsetSec`。
- 会话指纹仍只包含 URL、keyB64、codec、quality，不加入 offset，保持同 ID 幂等和超时复用语义。

### 4.2 TV 侧

- `RelayClient.createSession` 增加可选 `offsetSec: Double? = null`，非空时写入请求 JSON。
- `relayOpen` 在伴机 `protocolVersion >= 3` 且目标位置大于 0 时发送 `offsetSec = position / 1000.0`；老伴机保持原请求形态，不发送新字段。
- `RelaySessionStatus` 增加 `startOffsetSec: Double = 0.0` 并从状态 JSON 解析；老伴机缺失字段按 0 处理。
- `RelayPlayback` 增加 `baseOffsetMs: Long = 0L`，由 `startOffsetSec * 1000` 取整得到。
- TV 维护 `relayBaseOffsetMs`（当前伴机 HLS 时间轴 0 对应的集内毫秒；直接播放、老伴机或 offset 为 0 时为 0），并在 `RelayPlaybackState.kt` 提供纯函数统一换算：
  - `relayEpisodePosition(baseOffsetMs, playerPositionMs)` = `baseOffsetMs + playerPositionMs.coerceAtLeast(0)`
  - `relayPlayerPosition(baseOffsetMs, episodePositionMs)` = `(episodePositionMs - baseOffsetMs).coerceAtLeast(0)`
  - `relayTargetPlayerPosition(baseOffsetMs, requestedEpisodeMs)` = `relayPlayerPosition(baseOffsetMs, requestedEpisodeMs)`
  - `relayShouldSendOffset(protocolVersion, positionMs)` = `protocolVersion >= 3 && positionMs > 0`
- `pendingSeek` 统一存储集内绝对位置；`seekRunnable` 执行前经 `relayPlayerPosition` 转为播放器时间轴位置。
- 以下位置统一改用集内绝对时间，避免进度显示、续播保存、拖动和媒体会话偏差：
  - `currentPosition()`、`seekTo()`、`pendingSeek`、`seekRunnable`
  - `updatePlaybackText()`、`syncMediaSession()`
  - `saveProgress()`、`episodeDuration`
  - `retryPosition`、快进快退 `seek()`
- `playEpisode` 开头、`releasePlayer` 与切集时重置 `relayBaseOffsetMs = 0` 与锚定状态。
- 伴机成功回调中先设置 `relayBaseOffsetMs = result.baseOffsetMs`，再计算目标相对位置并调用 `startRelaySource`；解码失败延迟重试同一伴机源时沿用同一基准偏移。

## 5. 数据流（新 TV + 新伴机）

1. TV 在 `attemptRelayPlayback(position)` 中拿到集内目标位置（0 或续播位置）。
2. `relayOpen` 在 protocolVersion ≥ 3 且位置大于 0 时发送 `offsetSec = position / 1000.0`。
3. 伴机按吸附后的关键帧起点开始转码，记录 `baseOffsetSec`，HLS 时间轴从 0 开始。
4. TV 轮询状态拿到 `startOffsetSec`，设置 `relayBaseOffsetMs`。
5. TV 目标相对位置 = `relayTargetPlayerPosition(relayBaseOffsetMs, position)`，通常为 0 到几秒的吸附差。
6. 伴机通过 `EXT-X-START` 把默认起播点固定为 0；播放列表加载后，TV 在时间轴回调中一次性锚定到目标相对位置。

## 6. 兼容矩阵

| TV / 伴机 | 行为 |
|---|---|
| 新 TV + 新伴机（v3） | 完整修复：发送 `offsetSec`，使用 `startOffsetSec` 基准偏移，`EXT-X-START` + 时间轴锚定 |
| 新 TV + 老伴机（< v3） | 不发送 `offsetSec`，`relayBaseOffsetMs = 0`，仍用 A 锚定；第 0 秒起播可修复，远距离续播位置超过已转码进度时仍可能被直播窗口钳制，需要升级伴机 |
| 旧 TV + 新伴机（v3） | `offsetSec` 缺省 0，`EXT-X-START` 顺带改善旧 TV 从第 0 秒起播 |
| 会话超时复用 | 以状态返回的 `startOffsetSec` 为准，目标相对位置按当前请求位置重新计算 |

## 7. 边界与错误处理

- `offsetSec` 为负数、NaN、Infinity 时，伴机返回 400。
- 偏移超过片长时，伴机钳制到有效范围；TV 发送前对位置做 `coerceAtLeast(0)`。
- 锚定只执行一次；用户后续拖动完全走既有 `seekTo` / `pendingSeek` 换算逻辑。
- 伴机 `/seek` 或会话复用时更新 `baseOffsetSec`；`startOffsetSec` 始终表示当前 HLS 时间轴 0 对应的集内起点。
- 伴机失败回落错误面板时保持既有行为；下一次 `playEpisode` 重置基准偏移。

## 8. 测试与文档

### 伴机测试

- `SessionTest`：文件模式与 VVC 模式的初始偏移分别体现在 `-ss` 与 `startIndex`；`baseOffsetSec` 通过 `status()` 正确上报；超长偏移钳制；`/seek` 更新 `baseOffsetSec`。
- `RelayServerTest`：`offsetSec` 校验（负数/非法 JSON/NaN 返回 400）与传递；`/health protocolVersion == 3`；`GET /session/{id}` 返回 `startOffsetSec`；`.m3u8` 响应包含 `#EXT-X-START:TIME-OFFSET=0.0` 且不影响 TS 响应。
- 更新现有断言 `protocolVersion == 2` 的测试为 3。

### TV 测试

- `RelayClientTest`：提供 `offsetSec` 时请求体包含该字段，未提供时不包含；状态解析 `startOffsetSec`，缺失按 0。
- `RelayPlaybackStateTest`：基准偏移双向换算、目标相对位置计算、协议门控 `relayShouldSendOffset`、负值钳制。
- 保持现有 `RelayPlaybackStateTest`、`PlaybackLoadingStateTest` 等回归测试通过。

### 本地检查

- 伴机测试：`./kotlin-tv/gradlew -p relay :relay:test`。
- TV 测试与构建：`./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`。
- 上述检查全部通过。

### 文档同步

- 本设计文档。
- `relay/README.md`：`/health protocolVersion=3`、`POST /session` 可选 `offsetSec`、`GET /session/{id}` 的 `startOffsetSec`、HLS `EXT-X-START` 说明。
- `relay/CHANGELOG.md`：记录起播锚定与起始偏移协议。
- 主 `README.md` / `kotlin-tv/README.md`：如涉及用户可见伴机播放行为，补充“从目标位置起播”的说明。

## 9. 验收标准

- 混合编码剧集走伴机兜底时，从第 0 秒起播稳定落在第 1 秒，不再因等待时长随机跳到几秒后。
- 续播位置大于 0 时，新伴机直接从目标关键帧附近开始转码，TV 起播位置与集内续播位置一致，进度显示和保存位置不偏移。
- 老伴机、旧 TV 兼容路径行为不回退，现有伴机相关测试全部通过。
