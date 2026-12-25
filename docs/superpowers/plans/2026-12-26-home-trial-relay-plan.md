# 首页推荐试播接入伴机兜底实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 首页推荐试播在直连前三集均确定性不可播且伴机已启用时，自动改用伴机转码播放第一集；伴机不可用时保持现有失败行为，不跳过作品。

**Architecture:** 在 core 层把「全档 bytevc2 / 无可用档位」统一为确定性不可播异常；在 app 层新增 `TrialRelayGateway` 复用 `RelayClient`、`RelaySourcePicker`、`RelayWaitPolicy`、`RelayStopQueue` 实现伴机试播会话生命周期；`PublicFeedBackend.trial` 保持直连优先、仅前台兜底；`TrialClip` 增加伴机源，`Media3TrialPlayback` 按源类型选择 `ProgressiveMediaSource` 或带令牌头的 `HlsMediaSource`。

**Tech Stack:** Kotlin、Android Media3（ExoPlayer / HLS）、OkHttp / MockWebServer、Robolectric、JUnit。

---

## 文件结构

- 修改 `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt`：确定性不可播归类。
- 新建 `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/NoPlayableQualityException.kt`：跨模块共享的确定性不可播异常。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/PlaybackSources.kt`：类型别名兼容既有引用。
- 新建 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/TrialRelay.kt`：伴机试播网关（目标解析、创建、等待、停止）。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/FeedPlayback.kt`：`TrialClip`/`FeedBackend`/`PublicFeedBackend`/`Media3TrialPlayback`。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/HomeFeedScreen.kt`：提示文案、状态回调、生命周期清理。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：为首页后端注入伴机试播网关。
- 测试：`ContentRepositoryTest`、`TrialRelayTest`、`FeedTrialRelayTest`、`FeedPreloadPlaybackTest`、`HomeFeedScreenTest`。

测试命令（使用本机缓存的 Gradle，不执行仓库内 wrapper 脚本）：

```bash
GRADLE="$HOME/.gradle/wrapper/dists/gradle-8.14.3-bin/cv11ve7ro1n3o1j4so8xd9n66/gradle-8.14.3/bin/gradle"
cd /Users/skywing/Downloads/hongguoTV-main/kotlin-tv
"$GRADLE" :core:test --tests '*ContentRepositoryTest*'
"$GRADLE" :app:testDebugUnitTest --tests '*TrialRelayTest*' --tests '*FeedTrialRelayTest*' --tests '*FeedPreloadPlaybackTest*' --tests '*HomeFeedScreenTest*'
```

---

### Task 1: 确定性直连不可播语义（core + app 兼容）

**Files:**
- Create: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/NoPlayableQualityException.kt`
- Modify: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt:1350-1473`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/PlaybackSources.kt:107-113`
- Test: `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/ContentRepositoryTest.kt`

- [ ] **Step 1: 新建 core 异常并保留中文模块备注**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 确定性直连不可播：档位存在但均不可由本机使用（全档 bytevc2、无可用档位或被解码能力拒绝）。
 * 上层据此触发试播后移换集或伴机兜底；网络错误、空响应与取消不得归入此类。
 */
class NoPlayableQualityException :
    java.io.IOException("本集没有本机可解码的清晰度")
```

- [ ] **Step 2: `PlaybackSources.kt` 改为别名兼容既有引用**

删除原 `internal class NoPlayableQualityException`，替换为：

```kotlin
// 兼容既有 app 内引用：确定性不可播异常定义在 core，供内容解析与播放层共用。
internal typealias NoPlayableQualityException = com.hongguotv.core.NoPlayableQualityException
```

- [ ] **Step 3: 修改 `parsePlaybackEntry` 归类**

在 inline 过滤前记录原始行数 `inlineRows`；若 `inline` 为空、无 `fallback_api` 且 `inlineRows` 非空，抛 `NoPlayableQualityException()`；否则维持原 `IOException("没有电视可播放的清晰度…")`。fallback 分支在 `renditions.isEmpty()` 时，若 `offered` 非空抛 `NoPlayableQualityException()`，否则维持原 `IOException`。

- [ ] **Step 4: 补 core 单测**

在 `ContentRepositoryTest` 增加：全档 bytevc2 的 inline 模型、全档 bytevc2 的 fallback 模型均抛 `NoPlayableQualityException`；空 `video_list` 且无 fallback 仍抛普通 `IOException`（非 `NoPlayableQualityException`）。

- [ ] **Step 5: 运行测试**

```bash
"$GRADLE" :core:test --tests '*ContentRepositoryTest*'
```

Expected: PASS。

---

### Task 2: 伴机试播网关

**Files:**
- Create: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/TrialRelay.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/TrialRelayTest.kt`

- [ ] **Step 1: 写网关接口与默认实现**

包含：`RelayTrialPlayback`、`TrialRelayGateway`（`enabled`、`open`、`stop`、`retryStops`、`close`）、`DefaultTrialRelayGateway(store, http, sleep)`。`open` 语义：
1. 未启用抛 `RelayException("伴机未启用")`；进入即回调 `onWaiting("正在由伴机转码…")`。
2. 复用 `MainActivity.relayTarget` 规则：地址为空、`/health` 不可达、缺 `ffmpegOk`、`RelaySourcePicker.pick(rawVideoModel, streamLadder)`、`capsAllow`、分辨率标签。
3. `protocolVersion >= 2` 使用 `newRelaySessionId()` 预生成 ID、`async=true`；老伴机不传 `sessionId`/`async`，200 同步即返回。
4. 创建错误码 401/409/429/404/410 与其他非 2xx 映射为 `RelayException`/`RelaySessionRejectedException`。
5. 取消检查：创建返回后、每次轮询前后调用 `RequestScope.ensureActive()`；已成功创建的会话在取消/失败时通过停止队列异步 `stop`（`RelaySessionRejectedException`/`RelaySessionInvalidatedException` 不停止）。
6. 轮询复用 `RelayWaitPolicy`、`relayWaitingText`、`shouldDiscardReusableWait`；`ready` 返回，`FAILED`/`STOPPED`/401/404/410/连续 5 次网络错误/排队 120 秒/准备启动 60 秒抛对应异常。

- [ ] **Step 2: 写 `TrialRelayTest`（Robolectric + MockWebServer）**

覆盖：启用开关、地址缺失/健康失败/缺 ffmpeg/无档位/caps 拒绝文案；新协议预生成 ID + 轮询到 ready 返回 HLS；老伴机同步 200；409 不删除占用会话；转码 FAILED 后停止队列收到 DELETE；等待中取消触发停止；令牌头随 health/create/status 请求发送。

- [ ] **Step 3: 运行测试**

```bash
"$GRADLE" :app:testDebugUnitTest --tests '*TrialRelayTest*'
```

Expected: PASS。

---

### Task 3: 后端直连优先与伴机兜底

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/FeedPlayback.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/FeedTrialRelayTest.kt`

- [ ] **Step 1: 扩展 `TrialClip` 与 `FeedBackend`**

`TrialClip.video` 改为 `RemoteVideo?`，新增 `relay: RelayTrialSource? = null`（字段：`hlsUrl`、`sessionId`、`host`、`token`、`qualityLabel`、`stop: (String, String) -> Unit`）。`close()` 关闭直连视频并停止伴机会话。`FeedBackend` 增加 `fun trial(series: Series, onStatus: (String) -> Unit): TrialClip = trial(series)`。

- [ ] **Step 2: `PublicFeedBackend` 注入网关并改写试播流程**

构造参数末尾增加 `private val relay: TrialRelayGateway? = null`。`openTrialEpisode` 三集全确定性不可播时返回 `null` 而非抛错；`trial` 中直连成功直接返回；仅当 `!speculative && relay?.enabled() == true` 时调用 `relay.open(repository, hint.episodeId, onStatus)` 创建伴机片段（`trialEpisodeIndex = 1`）；否则维持 `IOException("该剧暂无电视可解码的清晰度")`。`preload`/`speculative` 永不调用网关。

- [ ] **Step 3: 写 `FeedTrialRelayTest`**

使用 MockWebServer/拦截器构造详情与播放模型，覆盖：第二/三集直连可播时不创建会话；前三集全不可播且网关禁用/为空时抛既有消息；网关启用时以第一集创建会话并返回伴机 `TrialClip`；`preload` 不调用网关；`close()` 触发会话停止。

- [ ] **Step 4: 运行测试**

```bash
"$GRADLE" :app:testDebugUnitTest --tests '*FeedTrialRelayTest*'
```

Expected: PASS。

---

### Task 4: Media3 试播播放器支持伴机 HLS

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/FeedPlayback.kt:365-571`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/FeedPreloadPlaybackTest.kt`

- [ ] **Step 1: 新增带令牌头的数据源工厂与双源支持**

新增 `internal fun relayTrialDataSourceFactory(token: String)`：`DefaultHttpDataSource.Factory`，令牌非空时 `setDefaultRequestProperties(mapOf("X-Relay-Token" to token))`。`Media3TrialPlayback` 中伴机片段构造 `HlsMediaSource.Factory(relayTrialDataSourceFactory(token))`，不加入 `preloadManager`，另存 `relaySources` 映射；`register`/`play`/`remove`/`clear`/`release`/`queue` 按源类型分支。直连源保持原 `ProgressiveMediaSource` 与预加载逻辑。

- [ ] **Step 2: 补测试**

`FeedPreloadPlaybackTest` 增加：伴机片段可 `queue`/`select`/`remove`/`clear` 且不影响直连预加载；`relayTrialDataSourceFactory("tok")` 打开 MockWebServer 请求携带 `X-Relay-Token: tok`。

- [ ] **Step 3: 运行测试**

```bash
"$GRADLE" :app:testDebugUnitTest --tests '*FeedPreloadPlaybackTest*'
```

Expected: PASS。

---

### Task 5: 首页界面提示与生命周期

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/HomeFeedScreen.kt`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:949-965`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/HomeFeedScreenTest.kt`

- [ ] **Step 1: 文案与状态回调**

`attach` 对 `relay != null` 设置 `meta = "伴机转码试播 · 共 N 集..."`；`status` READY / `toggle` 使用伴机文案「伴机转码试播 · 喜欢就看全集」；`BUFFERING` 使用「正在加载伴机试播…」。`loadCurrent` 调用 `backend.trial(series, relayHint)`，`relayHint` 主线程校验 `!closed && active && loading && clip == null && 当前作品一致` 后更新 `status.text`。

- [ ] **Step 2: 生命周期与失败不跳过**

失败仍走既有 `failed = true` 与错误文案，不修改 `state.items/index`。`clearCurrent`/`clearCache`/`trimCache`/`close` 通过 `TrialClip.close()` 停止伴机会话；`pause()` 不关闭片段。缓存命中直接 `attach`，不重复创建会话。

- [ ] **Step 3: MainActivity 注入网关**

`MainActivity` 构造 `PublicFeedBackend` 时传入 `relay = DefaultTrialRelayGateway(RelayStore(this))`（或在 `HomeFeedScreen` 关闭时由 backend 释放）；不改正式播放伴机链路。

- [ ] **Step 4: 补页面测试**

`HomeFeedScreenTest` 增加：伴机片段显示「伴机转码试播」并响应状态文案；伴机失败后仍停留当前作品、按钮为「重试试播」、上下切换作品列表不跳过；切换作品、清理缓存、`pause`/`resume`、`close` 时关闭/保留会话符合设计；准备阶段收到 `onStatus` 更新状态栏。

- [ ] **Step 5: 运行回归**

```bash
"$GRADLE" :app:testDebugUnitTest --tests '*HomeFeedScreenTest*' --tests '*FeedTrialRelayTest*' --tests '*FeedPreloadPlaybackTest*' --tests '*TrialRelayTest*' --tests '*PlaybackSourcesTest*' --tests '*RelayClientTest*'
```

Expected: PASS。

---

## 自查

- 规格覆盖：直连优先、三集后移、伴机第一集、未启用/失败不跳过、全档 bytevc2 归类、preload 不建会话、取消迟到停止、HLS 令牌头、界面提示、缓存/暂停/关闭生命周期均有对应任务与测试。
- 所有新增/调整模块保留中文备注；不改正式播放伴机链路与推荐分页逻辑。
