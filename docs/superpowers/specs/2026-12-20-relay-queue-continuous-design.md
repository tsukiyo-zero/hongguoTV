# 伴机连续播放队列化与预创建时机优化设计

## 背景与实测结论

PR #167 已实现下一集伴机会话预创建与自动接管，但 2026-12-20 在电视实机连续播放伴机剧集时仍观察到：

- 伴机 → 伴机换集仍会黑屏一下再加载播放；
- 出现“转码速度低于当前倍速，可能频繁缓冲”提示；
- 部分集因 `EmptyPlaybackResponseException` 预取失败，换集时临时创建伴机会话，黑屏约 5～6 秒。

电视日志确认：

1. 预创建会话确实生效并被接管。例如第 11 集 `16:50:52` 下一集会话已 `READY`，`16:51:20` 换集直接打印 `Relay playback started episode=12`，没有重新创建会话；第 1 集 → 第 2 集同样直接接管。
2. 接管后仍调用 `startRelaySource`，内部执行 `p.stop()`、`p.clearMediaItems()`、`p.setMediaSource(...)`、`p.prepare()`，会停止并重建播放器与解码器，因此即使伴机会话已就绪仍会黑屏。
3. 短剧单集约 60～70 秒，而原预加载窗口为 60 秒，导致伴机开播 4～10 秒就启动下一集伴机会话。两路 ffmpeg 长时间同时转码抢占 CPU，当前会话速度下降，连续两次低速采样后触发速度提示。
4. 第 10 集 → 第 11 集、第 2 集 → 第 3 集时，下一集直连预取连续返回 `EmptyPlaybackResponseException`，重试 3 次后放弃，未进入伴机预创建；换集时才临时创建会话，黑屏 5～6 秒。

## 目标与非目标

### 目标

1. 伴机 → 伴机自动连播时，下一集已就绪的 HLS 源通过播放器队列无缝衔接，不再 `stop/clear/setMediaSource/prepare` 重建播放器与解码器。
2. 伴机播放时避免长时间双路转码争抢 CPU；预创建进行期间不因预创建本身触发“转码速度低于当前倍速”提示。
3. 直连预取因临时网络/空响应失败后，在结尾前补一次最终重试，尽量赶上伴机预创建或直连预热。
4. 保留现有老伴机兼容、起播锚定、进度换算、可靠删除和失败兜底能力。

### 非目标

- 不修改伴机协议和伴机转码逻辑，仅修改 TV 客户端。
- 不重构直连播放队列；本次只队列化“当前伴机播放时的下一集伴机源”。
- 不承诺所有网络异常和伴机失败下都零黑帧；未命中预加载时仍走现有兜底与错误处理。
- 暂不处理直连 → 伴机自动连播的队列化，仍沿用现有预创建接管流程。

## 总体架构

新增“队列中下一集伴机会话”状态，与现有直连 `queuedNext` 并列：

- `queuedRelay: NextRelaySession?`
- `queuedRelayEpisode: Int`

当下一集伴机会话 `READY` 且当前正在伴机播放、满足自动连播条件时，把下一集 `HlsMediaSource` 通过 `p.addMediaSource` 加入当前 ExoPlayer 队列，不停止播放器。播放器播完当前集后自动切到下一条 HLS 媒体项，伴机监听器在位置不连续回调中更新当前集、会话、进度基准和预加载状态，并停止旧伴机会话。

伴机监听器从“绑定初始会话参数”改为“读取当前播放状态”：

- `active()` 基于当前 `episodeIndex`、`relaySessionId` 与播放器当前媒体项判断；
- 当前 HLS 地址、清晰度、起始位置改由 Activity 字段保存，队列切换时同步更新；
- 新增 `onPositionDiscontinuity` 处理队列自动切换，避免依赖 `STATE_ENDED → playEpisode`。

## 预创建时机与速度提示策略

### 预创建窗口

`PrefetchPolicy` 的 `nearEnd` 与 `canStart` 增加可选窗口参数，默认保持 60 秒：

- 直连预加载窗口：`60_000ms`；
- 当前正在伴机播放且当前会话仍在转码：`15_000ms`；
- 当前伴机会话已进入 `COMPLETED`：允许按 60 秒窗口提前预创建，此时伴机 CPU 已空闲，不会与当前转码争抢。

速度监测轮询当前伴机会话状态时记录 `relayCurrentCompleted`：

- 状态阶段为 `COMPLETED` 时置为 true；
- 新伴机会话开始、队列切换或重新建立会话时置为 false；
- 状态查询失败时不改变该标记。

### 速度提示抑制

以下任一条件成立时视为“下一集伴机预创建进行中/已入队”：

- 预加载 worker 正在执行 `relayPrecreate`；
- `NextRelaySlot` 中存在匹配下一集的 `PREPARING` 或 `READY` 会话；
- `queuedRelay` 非空。

此时速度监测在主线程回调中清零 `relaySlowCount` 并跳过本次低速累计，不弹出速度提示；预创建结束、失败或切集后恢复正常统计。新伴机会话开始时重置 `relaySlowHintShown` 与低速计数。

## 伴机 HLS 队列化

### 入队条件

`maybePrefetch` 在主线程检查到下一集匹配的 `NextRelaySlot` 会话为 `READY` 时，调用 `queuePreparedRelay`，需同时满足：

- 前台、播放器页面、未处于播放错误、未停止；
- 开启自动连播、睡眠定时剩余集数不为 1；
- 当前没有 `queuedNext` 与 `queuedRelay`；
- 当前正在伴机播放（`relaySessionId != null`）；
- 当前播放器只有当前集一个媒体项，且媒体项 ID 与当前集一致；
- 目标集为当前集下一集、清晰度匹配。

入队成功后：

- 从 `NextRelaySlot` 取出会话，写入 `queuedRelay` / `queuedRelayEpisode`；
- 用与 `startRelaySource` 相同的 `HlsMediaSource` 构造方式创建下一集媒体源，`mediaId` 为下一集 ID；
- 调用 `p.addMediaSource(source)`，不停止、不清空、不重新 prepare 当前播放器；
- 记录“下一集伴机源已入队”日志。

### 自动切换

伴机监听器新增 `onPositionDiscontinuity`：

- 当 `queuedRelay != null`、目标媒体项 ID 匹配队列下一集、原因属于自动切换或 seek 时，调用 `advanceQueuedRelayEpisode(oldPositionMs, completed)`；
- 传入的旧位置先用旧 `relayBaseOffsetMs` 换算为旧集集内位置。

`advanceQueuedRelayEpisode` 行为：

1. 用旧集位置与旧时长保存本机 `WatchProgress`，并上传云进度；`completed` 表示自动播完切换。
2. 更新当前伴机会话为 `queuedRelay` 的 `requestId/sessionId/host`，更新当前 HLS 地址、清晰度、起始位置为 0、基准偏移 `baseOffsetMs`；清空起播锚定标记。
3. 将旧伴机会话放入可靠删除队列。
4. 更新 `episodeIndex`、`group`、标题、清晰度，清空 `queuedRelay`。
5. 移除播放器中已播完的旧媒体项（保留当前项），不调用 `stop/clearMediaItems/setMediaSource/prepare`。
6. 重置 `pendingSeek`、`startPosition`、`playbackReady`、`episodeDuration`、`readySince`、预加载尝试计数、直连最终重试标记、恢复状态与加载提示。
7. 重启速度监测并重置低速计数/提示标记；处理自动连播浮层与定时停止规则。
8. 记录队列切换日志；后续 `STATE_READY` 继续更新新集时长与进度，后续预加载自然准备再下一集。

### 队列清理

新增 `clearQueuedRelay()`：

- 若播放器当前项之后存在队列媒体项，移除它们；
- 取出 `queuedRelay` 并放入可靠删除队列停止会话；
- 清空 `queuedRelay` 与 `queuedRelayEpisode`。

调用点：

- `cancelPrefetchState`（手动切集、取消预取、播放失败、释放播放器）；
- `releasePlayer`（退出播放、返回详情、切后台释放）；
- 其他已有清理路径通过上述入口覆盖。

## 直连预取末尾最终重试

- 新增 `prefetchFinalAttemptDone` 标记，换集、队列切换或取消预取时重置。
- 直连预取已消耗 3 次常规尝试后，若仍未换集且进入剩余约 15 秒窗口，允许一次最终尝试：
  - 最终尝试成功：按现有流程预热并完成直连准备；
  - 最终尝试发现 `NoPlayableQualityException`：立即进入伴机预创建；
  - 仍为网络/空响应失败：保留现有换集兜底。
- 最终尝试只执行一次，不改变伴机预创建自身的 3 次上限与冷却策略。

## 错误处理与日志

- 队列切换失败、媒体项不匹配或用户已离开播放器时，`advanceQueuedRelayEpisode` 返回 false，不破坏当前状态；后续走现有错误/兜底流程。
- 队列中的伴机会话在清理、失败、退出时都必须停止；停止失败仍由可靠删除队列保留重试。
- 新增日志仅包含集标识、会话 ID、阶段与耗时，不记录播放地址、密钥、Cookie 等敏感信息。
- 保持伴机协议 v3 兼容：队列中的 HLS 源沿用现有 `HlsMediaSource`，不修改伴机接口。

## 测试与验证

### 单元测试

- `PrefetchPolicy`：默认 60 秒窗口、伴机 15 秒窗口、倍速折算、未知时长、`COMPLETED` 提前窗口判定。
- 队列切换纯逻辑（抽小函数或小类）：会话替换结果、基准偏移、旧会话停止列表、清理判定。
- 现有 `NextRelaySlotTest`、`RelayPlaybackStateTest`、`RelayClientTest`、`PlaybackQueueTest` 保持通过；按需补充队列切换状态测试。

### 本地检查

```bash
./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

### 实机验收

- 连续播放两集伴机剧集：换集不再出现长时间黑屏加载，画面切换明显接近直连队列体验。
- 伴机预创建不再从开播几秒就长期双路转码；正常播放过程中不再出现因预创建触发的“转码速度低于当前倍速”提示。
- 日志中可见下一集伴机源入队与队列切换记录，不再出现换集时 `Relay playback started` 伴随 `stop/clear` 重建。
- 直连预取临时失败时，末尾最终重试可在部分场景赶上预创建；仍未命中时正常兜底。
- 手动切集、退出播放、关闭页面后，伴机活跃会话正常回落，无队列残留。

## 预计涉及文件

- `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt`
- `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt`
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`（如抽队列切换纯函数）
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt`
- `README.md`、`kotlin-tv/README.md`：同步用户可见行为说明
