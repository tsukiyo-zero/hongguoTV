# 伴机音频标准化、解码失败恢复与混合队列设计

## 背景与实测结论

2026-12-20 电视实机连续播放伴机剧集后出现三类问题：

1. **同一集中断多次解码、音画不同步**：系统日志显示媒体服务 `omx@1.0-service` 以 `ubsan: add-overflow` 中止，崩溃栈位于 `libstagefright_soft_aacdec.so` 的 `fft_16`、`sbr_dec`、`aacDecoder_DecodeFrame`。即索尼 Android 9 的软件 AAC 解码器在处理伴机 HLS 音频时崩溃，并非视频解码器问题。崩溃后 ExoPlayer 报 `ERROR_CODE_DECODING_FAILED (4003)`，当前 TV 逻辑先在同一播放器上从最初起始位置重试同一伴机源，再次失败后重建播放器/会话，导致同一集重复中断、从头重播和音画不同步。重建播放器后从当前进度续播仍在约 18 秒后触发同一 AAC 解码器崩溃，说明问题来自伴机输出的音频流。
2. **伴机 → 伴机连续播放已能队列衔接，但直连 ↔ 伴机切换仍经常黑屏**：现有队列只覆盖直连 → 直连与伴机 → 伴机；直连 → 伴机、伴机 → 直连仍走 `playEpisode` 的 `stop/clearMediaItems/setMediaSource/prepare`，且直连预取偶发 `EmptyPlaybackResponseException` 会错过预创建，导致 5～8 秒黑屏。
3. 伴机 VVC 管道模式当前使用 `-c:a copy` 透传原始音频，可能把 HE-AAC/SBR 或多声道音频交给电视软件 AAC 解码器，正好命中上述缺陷；file 模式虽已重编码，也未强制标准 AAC-LC 双声道 48kHz。

## 目标与非目标

### 目标

1. 伴机所有转码模式统一输出标准 AAC-LC 双声道 48kHz 音频，消除触发电视软件 AAC 解码器崩溃的输入条件。
2. 伴机解码失败时最多自动执行一次“重建播放器 + 重建伴机会话”的恢复，按当前播放位置续播，不再在原播放器上从头重试同一源，避免重复中断和音画不同步。
3. 直连与伴机之间的下一集切换同样通过播放器队列无缝衔接，不再停止并重建播放器。
4. 保持现有老伴机兼容、协议 v3 起播锚定、基准偏移换算、可靠删除和失败兜底能力。

### 非目标

- 不修改伴机协议字段；仅调整伴机 ffmpeg 音频参数与 TV 播放状态机。
- 不引入第二个 ExoPlayer 实例或双解码器并行方案。
- 不承诺所有极端电视解码器/网络故障下绝对零黑帧；未命中队列时仍保留现有兜底与错误面板。

## 第一部分：伴机音频统一 AAC-LC 标准化

### 转码参数

`relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt` 的 file 模式与 VVC 管道模式统一使用：

```kotlin
"-c:a", "aac", "-b:a", "160k", "-ac", "2", "-ar", "48000",
"-profile:a", "aac_low", "-aac_pns", "0"
```

要求：

- file 模式替换原有 `"-c:a", "aac", "-b:a", "160k"`，增加双声道、48kHz、AAC-LC、关闭 PNS。
- VVC 管道模式替换原有 `"-c:a", "copy"`，改为对 `audioUrl` 输入音频重编码，禁止直接透传原始音频。
- 注释与 README/CHANGELOG 同步说明：伴机音频统一重编码为标准 AAC-LC 立体声，避免电视软件 AAC 解码器兼容问题。

### 测试

- 伴机 `SessionTest` 增加断言：file 模式与管道模式启动参数都包含 `-c:a aac`、`-ac 2`、`-ar 48000`、`-profile:a aac_low`、`-aac_pns 0`，且管道模式不再包含 `-c:a copy`。
- 现有伴机测试全部通过。

## 第二部分：TV 伴机解码失败恢复（R1）

### 移除原播放器重试

伴机监听器的 `onPlayerError` 不再对 3000..4999 错误在原播放器上执行 `p.stop()` 后延迟 `startRelaySource(...)` 的“同源重试”。移除该重试块，避免媒体服务崩溃后继续复用损坏的播放器/解码器状态，也避免从原始起始位置重新播放。

### 一次性重建式恢复

- 新增每集恢复标记 `relayFreshRecoveryUsed`，在 `playEpisode`、所有队列切换（含混合队列）开始时重置为 false。
- 伴机监听器收到 `PlaybackException` 且错误码在 3000..4999、当前是伴机播放、`relayFreshRecoveryUsed == false` 时：
  1. 置 `relayFreshRecoveryUsed = true`；
  2. 记录当前集内播放位置（使用现有 `currentPosition()`，已包含 `relayBaseOffsetMs` 换算）；
  3. 停止速度监测与当前伴机会话，释放旧播放器；
  4. 调用 `playEpisode(当前集, 当前位置, requestedAutoplay, recovering = true, forceRelay = true)`，直接以新播放器创建新的伴机会话并从当前位置续播，跳过直连探测。
- `playEpisode` 增加 `forceRelay: Boolean = false` 参数：在常规界面与状态初始化完成后，若 `forceRelay && relayStore.enabled`，跳过直连 `work`，直接设置 `relayAttempted = true` 并调用 `attemptRelayPlayback(position, autoplay)`。
- 如果一次性恢复后仍失败，或伴机不可用，则走现有错误面板与手动重试流程，不再自动循环重建。
- 清理逻辑：退出播放、切换其他集、队列切换时重置 `relayFreshRecoveryUsed`。

### 恢复行为

- 恢复期间保留旧集进度保存；新会话按当前集内位置发送 `offsetSec`（协议 v3）。
- 恢复只影响当前播放，不覆盖预加载槽；释放播放器会通过现有 `cancelPrefetchState` 清理下一集准备资源。
- 日志记录“伴机解码失败，执行一次性重建恢复”，只包含集标识、错误码、当前位置，不记录敏感信息。

## 第三部分：直连 ↔ 伴机混合队列（Q1）

### 队列入队规则

允许当前播放类型与下一集类型任意组合：

- `queuePreparedEpisode` 移除“伴机播放期间不入队”的限制：当前为伴机播放时，下一集直连源准备好后同样通过 `addMediaSource` 加入当前播放器队列。
- `queuePreparedRelay` 移除“当前必须正在伴机播放”的限制：当前为直连播放时，下一集伴机会话 `READY` 后同样加入当前播放器队列。
- 两类队列都保持现有条件：前台、播放器页、未出错、自动连播开启、睡眠剩余集数不为 1、无已入队下一集、当前播放器仅一个媒体项且媒体项 ID 与当前集一致。
- `maybePrefetch` 不再仅在 `relaySessionId != null` 时尝试入队伴机源；只要下一集伴机槽存在 `READY` 会话，就尝试 `queuePreparedRelay`。
- 已入队状态继续互斥：`queuedNext`（直连）与 `queuedRelay`（伴机）任一非空时，不再启动新的下一集预加载。

### 监听器工厂化

为避免混合切换时无法接管播放器，抽取两个监听器构造器：

- `createDirectListener(p, ticket, data, firstReady, firstFrame, ...)`：承载现有直连监听器逻辑，包含首帧/首 ready 日志、播放状态、错误处理、位置不连续队列切换。
- `createRelayListener(p, ticket, data)`：承载现有伴机监听器逻辑，使用动态 `episodeIndex` / `relaySessionId` 判断 `active()`，包含位置不连续队列切换、错误恢复、READY 时长与速度监测起点。

初始起播与混合队列切换都复用这两个工厂；切换监听器时只执行 `removeListener(old)` 与 `addListener(new)`，不停止播放器、不清空媒体项。

### 四种自动切换

1. **直连 → 直连**：沿用现有 `advanceQueuedEpisode`，更新 `video`、`playbackHttp`、集数、进度、预加载计数，移除旧媒体项，不更换监听器。
2. **伴机 → 伴机**：沿用现有 `advanceQueuedRelayEpisode`，更新伴机会话、基准偏移、旧会话停止、集数、进度与预加载计数，移除旧媒体项，不更换监听器。
3. **直连 → 伴机**：
   - 直连监听器在 `onPositionDiscontinuity` 检测到目标媒体项为 `queuedRelay`；
   - 保存旧直连集进度并上传云进度；
   - 关闭旧 `video` 与 `playbackHttp`；
   - 更新当前集、标题、清晰度为伴机源，接管队列会话的 `requestId/sessionId/host`、HLS 地址、清晰度、起始位置 0、基准偏移；
   - 移除已播完的旧媒体项；
   - 停止旧伴机会话（若存在）、重置预加载计数/恢复状态/加载提示，启动速度监测；
   - 移除直连监听器，安装伴机监听器，保持当前 HLS 媒体项继续播放。
4. **伴机 → 直连**：
   - 伴机监听器在 `onPositionDiscontinuity` 检测到目标媒体项为 `queuedNext`；
   - 按旧 `relayBaseOffsetMs` 换算旧集实际位置并保存本机/云端进度；
   - 停止旧伴机会话并停止速度监测；
   - 接管直连 `RemoteVideo` 与 `playbackHttp`，更新集数、标题、清晰度与播放器媒体状态；
   - 移除旧媒体项；
   - 移除伴机监听器，安装直连监听器，保持当前直连媒体项继续播放。

### 公共状态更新

抽取公共辅助方法处理所有队列切换都需要执行的动作：

- 保存旧集本机进度与云端进度；
- 更新 `episodeIndex`、`group`、播放标题、清空面板与控件；
- 移除旧媒体项，保留当前播放项；
- 重置 `pendingSeek`、`startPosition`、`readySince`、预加载尝试计数、最终重试标记、`relayFreshRecoveryUsed`、恢复状态与加载提示；
- 按自动连播隐藏浮层，处理定时停止；
- 记录队列切换日志。

不同类型切换只负责更新自身媒体源、会话字段与监听器。

### 清理

- `clearQueuedEpisode` 负责移除播放器中直连下一集媒体项并关闭 `RemoteVideo`/传输。
- `clearQueuedRelay` 负责移除播放器中伴机下一集媒体项并停止对应会话。
- `cancelPrefetchState`、`releasePlayer`、`playerFailure`、手动切集继续统一清理两类队列与预创建槽，确保退出或切换后无残留媒体项和伴机会话。

## 错误处理与日志

- 伴机音频重编码失败沿用现有会话失败与清理逻辑。
- 混合切换中媒体项不匹配、用户已离开播放器或状态不一致时，切换函数返回 false，不破坏当前状态；后续走现有错误/兜底流程。
- 队列切换与恢复日志只记录集标识、类型（直连/伴机）、会话 ID、错误码、位置与耗时，不记录播放地址、密钥、Cookie。
- 保留所有原有中文功能模块备注与 GPL/SPDX 声明。

## 测试与验证

### 单元测试

- 伴机 `SessionTest`：校验 file/pipe 两种模式音频参数均为 AAC-LC 双声道 48kHz 且关闭 PNS；管道模式不再 `copy`。
- TV 纯函数测试：`relayQueuedAdvance`、`shouldSuppressRelaySpeedWarning`、`PrefetchPolicy` 现有测试保持通过；补充 `forceRelay`/恢复位置相关纯逻辑测试（若抽出）。
- 现有 `PlaybackQueueTest`、`NextRelaySlotTest`、`RelayPlaybackStateTest`、`RelayClientTest` 保持通过。

### 本地检查

```bash
./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
./kotlin-tv/gradlew -p relay :relay:test
```

需要重新构建伴机调试包供实机测试。

### 实机验收

- 连续播放多集伴机剧集：不再出现同一集中断多次、从头重播或音画明显不同步；系统日志不再出现 `libstagefright_soft_aacdec` 的 UBSan 崩溃。
- 伴机解码异常时只自动恢复一次，并按当前进度续播。
- 直连 → 伴机、伴机 → 直连自动换集均不再出现 5～8 秒黑屏，画面衔接接近直连队列体验。
- 手动切集、退出播放后无残留媒体项与伴机会话。

## 预计涉及文件

- `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt`
- `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`
- `relay/README.md`、`relay/CHANGELOG.md`
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`（如补充纯函数）
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`、`PlaybackQueueTest.kt`
- `README.md`、`kotlin-tv/README.md`
