# 伴机音频标准化、恢复逻辑与混合队列实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 伴机统一输出标准 AAC-LC 音频，TV 解码失败只做一次重建式恢复，并让直连与伴机之间也通过播放器队列无缝切换。

**Architecture:** 伴机 ffmpeg 两种模式统一重编码 AAC-LC 双声道 48kHz；TV 移除同播放器同源重试，改为释放播放器后从当前位置重建伴机会话；TV 将直连/伴机监听器抽成工厂，统一处理四种队列切换（直连→直连、伴机→伴机、直连→伴机、伴机→直连），切换只换监听器不停止播放器。

**Tech Stack:** Kotlin、Media3 1.11.1、ffmpeg、JUnit4、Robolectric、Gradle。

---

### Task 1: 伴机音频统一 AAC-LC 双声道 48kHz

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt`
- Test: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`
- Modify: `relay/README.md`、`relay/CHANGELOG.md`

- [ ] 在 `Session.kt` 定义统一音频参数：

```kotlin
private val AUDIO_ARGS = arrayOf(
    "-c:a", "aac", "-b:a", "160k", "-ac", "2", "-ar", "48000",
    "-profile:a", "aac_low", "-aac_pns", "0",
)
```

file 模式与 VVC 管道模式都用 `*AUDIO_ARGS` 替换原音频参数；管道模式不再 `-c:a copy`。

- [ ] 在 `SessionTest.kt` 的 pipe/file 参数测试中断言包含 `-c:a aac`、`-ac 2`、`-ar 48000`、`-profile:a aac_low`、`-aac_pns 0`，且不包含 `-c:a copy`。
- [ ] 运行 `./kotlin-tv/gradlew -p relay :relay:test`，提交 `fix: 伴机音频统一重编码为标准 AAC-LC`。

### Task 2: TV 伴机解码失败一次性重建恢复（R1）

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`

- [ ] 增加 `private var relayFreshRecoveryUsed = false`；在 `playEpisode` 中仅当 `!recovering` 时重置为 false；所有队列切换处重置为 false。
- [ ] `playEpisode` 增加参数 `forceRelay: Boolean = false`；在界面初始化完成、处理 `preparedRelay` 前增加：

```kotlin
if (forceRelay && relayStore.enabled) {
    relayAttempted = true
    attemptRelayPlayback(position, autoplay)
    return
}
```

- [ ] 伴机监听器 `onPlayerError` 移除同播放器 `relayDecodeRetried` 重试块，改为：

```kotlin
if (error.errorCode in 3000..4999 && !relayFreshRecoveryUsed && relayStore.enabled) {
    relayFreshRecoveryUsed = true
    val retryPosition = currentPosition().coerceAtLeast(0)
    android.util.Log.w(
        "HongguoTV",
        "Relay decode failure (${error.errorCode}); rebuilding player at ${formatTime(retryPosition)}",
    )
    stopRelaySpeedWatch()
    releasePlayer(keepPrepared = false)
    playEpisode(episodeIndex, retryPosition, requestedAutoplay, recovering = true, forceRelay = true)
    return
}
playerFailure(error)
```

- [ ] 删除不再使用的 `relayDecodeRetried` 字段与赋值。
- [ ] 运行 `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin`，提交 `fix: 伴机解码失败改为一次性重建恢复`。

### Task 3: TV 直连 ↔ 伴机混合队列（Q1）

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt`

- [ ] `queuePreparedEpisode` 移除伴机播放期间禁止入队的判断；`queuePreparedRelay` 移除 `relaySessionId == null` 限制；`maybePrefetch` 无条件尝试 `queuePreparedRelay(id, quality)`。
- [ ] 抽取 `createDirectListener(p, ticket, data, preloaded, reused, startedAt)` 与 `createRelayListener(p, ticket, data)`；`playEpisode` 直连成功回调与 `beginRelayPlayback` 改用工厂。
- [ ] 抽取公共 `finishQueuedTransition(p, data, oldPositionMs, oldDurationMs, completed, nextEpisode, nextQuality, configureMedia)`：保存旧进度/云进度、更新集数标题、移除旧媒体项、重置预加载与恢复标记、隐藏浮层、定时停止处理、保存新进度并同步媒体会话。
- [ ] 四个切换函数：
  - `advanceQueuedEpisode`：直连→直连，沿用并接入公共收尾；
  - `advanceQueuedRelayEpisode`：伴机→伴机，沿用并接入公共收尾；
  - `advanceQueuedRelayFromDirect`：直连→伴机，关闭旧直连资源、接管队列会话字段、更新基准偏移、安装伴机监听器、启动速度监测；
  - `advanceQueuedDirectFromRelay`：伴机→直连，换算旧集位置、停止旧伴机会话与速度监测、接管 `RemoteVideo`/传输、清空伴机字段、安装直连监听器。
- [ ] 两个监听器 `onPositionDiscontinuity` 同时识别 `queuedNext` 与 `queuedRelay` 目标媒体项，调用对应切换函数。
- [ ] 清理路径继续通过 `clearQueuedEpisode` / `clearQueuedRelay` / `cancelPrefetchState` 统一处理两类队列。
- [ ] 运行 `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest` 与 `:app:compileDebugKotlin`，提交 `feat: 直连与伴机下一集统一混合队列`。

### Task 4: 文档、全量检查与测试包

**Files:**
- Modify: `README.md`、`kotlin-tv/README.md`

- [ ] 同步伴机 AAC-LC 音频、一次性恢复、直连↔伴机混合队列说明。
- [ ] 运行：
  - `./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`
  - `./kotlin-tv/gradlew -p relay :relay:test`
  - `./kotlin-tv/gradlew -p relay :relay:jpackageCompanion`
- [ ] 生成 TV 与伴机调试包，提交文档并推送 PR #167。
