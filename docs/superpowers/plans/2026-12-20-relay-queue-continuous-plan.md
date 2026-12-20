# 伴机连续播放队列化与预创建时机优化实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让伴机 → 伴机自动连播通过 ExoPlayer 队列无缝衔接，并把伴机下一集预创建推迟到结尾前约 15 秒，避免双路转码争抢 CPU 和误触发速度提示。

**Architecture:** 在现有直连 `queuedNext` 旁新增 `queuedRelay` 队列状态；下一集伴机会话 `READY` 时把 `HlsMediaSource` 加入当前播放器队列，伴机监听器在位置不连续回调中更新集数、会话、进度基准并停止旧会话。伴机预创建窗口缩短到 15 秒，当前会话 `COMPLETED` 时允许提前到 60 秒；预创建进行期间暂停速度警告累计，直连预取失败后在结尾前补一次最终重试。

**Tech Stack:** Kotlin、Media3 1.11.1（ExoPlayer HLS）、JUnit4、Robolectric、Gradle。

---

## 文件结构

- `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt`：窗口参数、伴机窗口选择。
- `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt`：窗口与最终重试边界测试。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`：队列切换与速度警告抑制纯函数。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`：纯函数单测。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt`：增加 `takeReady`。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt`：`takeReady` 测试。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：预创建窗口、速度提示抑制、最终重试、伴机 HLS 队列与队列切换。
- `README.md`、`kotlin-tv/README.md`：行为说明同步。

---

### Task 1: 预加载窗口支持伴机 15 秒策略

**Files:**
- Modify: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt`
- Test: `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt`

- [ ] **Step 1: 更新测试**

在 `LowEndPlaybackTest.kt` 末尾追加：

```kotlin
    @Test
    fun relayPrefetchWindowIsShortUntilCurrentTranscodeCompletes() {
        assertEquals(60_000L, PrefetchPolicy.relayWindowMs(relayPlaying = false, relayCompleted = false))
        assertEquals(60_000L, PrefetchPolicy.relayWindowMs(relayPlaying = false, relayCompleted = true))
        assertEquals(15_000L, PrefetchPolicy.relayWindowMs(relayPlaying = true, relayCompleted = false))
        assertEquals(60_000L, PrefetchPolicy.relayWindowMs(relayPlaying = true, relayCompleted = true))
    }

    @Test
    fun relayWindowBoundariesRespectSpeedAndShortEpisodes() {
        assertTrue(PrefetchPolicy.nearEnd(170_000, 180_000, 1f, PrefetchPolicy.RELAY_WINDOW_MS))
        assertFalse(PrefetchPolicy.nearEnd(164_000, 180_000, 1f, PrefetchPolicy.RELAY_WINDOW_MS))
        assertTrue(PrefetchPolicy.nearEnd(150_000, 180_000, 2f, PrefetchPolicy.RELAY_WINDOW_MS))
        assertFalse(PrefetchPolicy.nearEnd(149_999, 180_000, 2f, PrefetchPolicy.RELAY_WINDOW_MS))
        assertTrue(PrefetchPolicy.canStart(170_000, 180_000, 1f, 1500, 5000, PrefetchPolicy.RELAY_WINDOW_MS))
        assertFalse(PrefetchPolicy.canStart(164_000, 180_000, 1f, 1500, 5000, PrefetchPolicy.RELAY_WINDOW_MS))
        assertFalse(PrefetchPolicy.nearEnd(170_000, 180_000, 1f, 0L))
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test --tests "com.hongguotv.core.LowEndPlaybackTest"`

Expected: 编译失败，提示 `relayWindowMs`、`RELAY_WINDOW_MS` 或 `windowMs` 参数不存在。

- [ ] **Step 3: 修改 PrefetchPolicy**

```kotlin
object PrefetchPolicy {
    const val WARM_BYTES = 2 * 1024 * 1024
    const val DEFAULT_WINDOW_MS = 60_000L

    /** 伴机仍在转码时缩短预创建窗口，避免长时间两路 ffmpeg 争抢 CPU。 */
    const val RELAY_WINDOW_MS = 15_000L

    /** 当前伴机播放选择预创建窗口：会话已完成可提前，否则只在结尾前 15 秒启动。 */
    fun relayWindowMs(relayPlaying: Boolean, relayCompleted: Boolean): Long =
        if (!relayPlaying || relayCompleted) DEFAULT_WINDOW_MS else RELAY_WINDOW_MS

    /** 按倍速折算的实际剩余时间；默认提前到 60 秒给媒体预热和伴机会话启动留出余量。 */
    fun nearEnd(
        position: Long,
        duration: Long,
        speed: Float,
        windowMs: Long = DEFAULT_WINDOW_MS,
    ): Boolean {
        if (
            duration <= 0 || position < 0 || position >= duration || !speed.isFinite() || speed <= 0 ||
                windowMs <= 0
        )
            return false
        return (duration - position) / speed <= windowMs.toFloat()
    }

    /** Start sooner on short dramas, but do not compete with a starving current episode. */
    fun canStart(
        position: Long,
        duration: Long,
        speed: Float,
        stableFor: Long,
        bufferedAhead: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
    ): Boolean =
        nearEnd(position, duration, speed, windowMs) &&
            stableFor >= 1500 &&
            bufferedAhead >= minOf(5000L, duration - position)
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test --tests "com.hongguotv.core.LowEndPlaybackTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt
git commit -m "feat: 预加载策略支持伴机短窗口"
```

---

### Task 2: 队列切换与警告抑制纯函数

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`

- [ ] **Step 1: 写失败测试**

在 `RelayPlaybackStateTest.kt` 末尾追加：

```kotlin
    @Test
    fun relayQueuedAdvanceConvertsOldPlayerPositionAndCarriesOldSession() {
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = 5_000,
                episodeDurationMs = 30_000,
                oldBaseOffsetMs = 1_000,
                oldSessionId = "sid-old",
                oldHost = "192.168.1.2:46521",
                nextBaseOffsetMs = 0,
            )
        assertEquals(6_000, advance.oldEpisodePositionMs)
        assertEquals(30_000, advance.oldDurationMs)
        assertEquals("sid-old", advance.oldSessionId)
        assertEquals("192.168.1.2:46521", advance.oldHost)
        assertEquals(0, advance.newBaseOffsetMs)
    }

    @Test
    fun relayQueuedAdvanceClampsPositionsAndDropsBlankSession() {
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = -500,
                episodeDurationMs = 1_000,
                oldBaseOffsetMs = -10,
                oldSessionId = "  ",
                oldHost = "host",
                nextBaseOffsetMs = -5,
            )
        assertEquals(0, advance.oldEpisodePositionMs)
        assertEquals(1_000, advance.oldDurationMs)
        assertNull(advance.oldSessionId)
        assertEquals(0, advance.newBaseOffsetMs)
    }

    @Test
    fun relaySpeedWarningIsSuppressedWhileNextRelayIsPreparingOrQueued() {
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = true, slotFresh = false, queuedRelay = false))
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = true, queuedRelay = false))
        assertTrue(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = false, queuedRelay = true))
        assertFalse(shouldSuppressRelaySpeedWarning(prefetchActive = false, slotFresh = false, queuedRelay = false))
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest"`

Expected: 编译失败，找不到 `relayQueuedAdvance`、`shouldSuppressRelaySpeedWarning`。

- [ ] **Step 3: 实现纯函数**

在 `RelayPlaybackState.kt` 末尾追加：

```kotlin
/** 伴机队列自动切换所需的旧集进度与新会话基准；只做纯计算，不改外部状态。 */
internal data class RelayQueuedAdvance(
    val oldEpisodePositionMs: Long,
    val oldDurationMs: Long,
    val oldSessionId: String?,
    val oldHost: String,
    val newBaseOffsetMs: Long,
)

/** 计算伴机队列切换时的旧集进度与新会话基准；旧位置按旧基准偏移换算为集内位置。 */
internal fun relayQueuedAdvance(
    oldPlayerPositionMs: Long,
    episodeDurationMs: Long,
    oldBaseOffsetMs: Long,
    oldSessionId: String?,
    oldHost: String,
    nextBaseOffsetMs: Long,
): RelayQueuedAdvance {
    val oldPosition = relayEpisodePosition(oldBaseOffsetMs, oldPlayerPositionMs)
    return RelayQueuedAdvance(
        oldEpisodePositionMs = oldPosition,
        oldDurationMs = maxOf(episodeDurationMs.coerceAtLeast(0L), oldPosition),
        oldSessionId = oldSessionId?.takeIf(String::isNotBlank),
        oldHost = oldHost,
        newBaseOffsetMs = nextBaseOffsetMs.coerceAtLeast(0L),
    )
}

/** 下一集伴机预创建进行中或已入队时暂停速度警告累计，避免预创建抢 CPU 触发提示。 */
internal fun shouldSuppressRelaySpeedWarning(
    prefetchActive: Boolean,
    slotFresh: Boolean,
    queuedRelay: Boolean,
): Boolean = prefetchActive || slotFresh || queuedRelay
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt
git commit -m "feat: 增加伴机队列切换与速度警告抑制纯函数"
```

---

### Task 3: 伴机预创建窗口、速度提示抑制与最终重试

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`

- [ ] **Step 1: 增加状态字段**

在 `relayPrefetchAttempts` 附近增加：

```kotlin
    // 当前伴机会话是否已转码完成：完成后伴机 CPU 空闲，可提前预创建下一集。
    @Volatile private var relayCurrentCompleted = false
    // 预加载 worker 正在为哪一集执行伴机预创建；用于速度警告抑制。
    @Volatile private var relayPrefetchActiveKey = ""
    // 直连预取常规次数耗尽后，是否已在末尾窗口执行最终重试。
    private var prefetchFinalAttemptDone = false
    // 已加入播放器队列的下一集伴机会话；Task 4 会补齐队列切换逻辑。
    private var queuedRelay: NextRelaySession? = null
```

在 `playEpisode` 重置预加载计数附近增加：

```kotlin
        relayCurrentCompleted = false
        prefetchFinalAttemptDone = false
```

在 `advanceQueuedEpisode` 重置计数附近增加：

```kotlin
        prefetchFinalAttemptDone = false
```

- [ ] **Step 2: 修改 maybePrefetch 窗口与最终重试**

在 `maybePrefetch` 中计算窗口并传给 `canStart`：

```kotlin
        val windowMs =
            PrefetchPolicy.relayWindowMs(
                relayPlaying = relaySessionId != null,
                relayCompleted = relayCurrentCompleted,
            )
        val now = android.os.SystemClock.elapsedRealtime()
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                    windowMs,
                )
        )
            return
```

将 `attemptsAllowed` 替换为：

```kotlin
        val relayNeeded = nextRelayKey == key
        val finalRetry =
            !relayNeeded &&
                prefetchAttempts >= 3 &&
                !prefetchFinalAttemptDone &&
                PrefetchPolicy.nearEnd(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    PrefetchPolicy.RELAY_WINDOW_MS,
                )
        val attemptsAllowed =
            if (relayNeeded) {
                relayPrefetchAttempts < 3 &&
                    (relayPrefetchAttempts == 0 || now - relayPrefetchAttemptAt >= 10_000)
            } else {
                (prefetchAttempts < 3 &&
                    (prefetchAttempts == 0 || now - prefetchAttemptAt >= 15_000)) || finalRetry
            }
```

在 `if (relayNeeded) { ... } else { ... }` 计数分支增加最终重试标记：

```kotlin
        if (relayNeeded) {
            relayPrefetchAttempts++
            relayPrefetchAttemptAt = now
        } else {
            prefetchAttemptAt = now
            prefetchAttempts++
            if (finalRetry) prefetchFinalAttemptDone = true
        }
```

在 worker 调用 `relayPrecreate` 处包上活动标记：

```kotlin
                    if (!directHandled && relayStore.enabled) {
                        relayPrefetchActiveKey = key
                        try {
                            val relay = relayPrecreate(id, quality, relayRequestId, relayTicket.first, scope)
                            android.util.Log.i(
                                "HongguoTV",
                                "Next relay session episode=${relay.episodeId} state=${relay.state} quality=${relay.qualityLabel}",
                            )
                        } finally {
                            if (relayPrefetchActiveKey == key) relayPrefetchActiveKey = ""
                        }
                    }
```

- [ ] **Step 3: 修改速度监测**

在 `startRelaySpeedWatch` 的 `main.post` 中，状态更新后先处理完成标记与预创建抑制：

```kotlin
                            main.post {
                                if (generation != ticket || relaySessionId != sessionId) return@post
                                if (status != null) {
                                    relayCurrentCompleted = status.phase == RelayPhase.COMPLETED
                                }
                                if (relayNextPreparingForWarning()) {
                                    relaySlowCount = 0
                                    main.postDelayed(this, 10_000)
                                    return@post
                                }
                                // 计数包含本次采样：第一次低速由 0→1，第二次由 1→2 时提示。
                                val low = status?.let {
                                    relaySpeedWarning(
                                        it.speed.toFloat(),
                                        library.playbackSpeed,
                                        relaySlowCount + 1,
                                    )
                                } == true
                                if (low) {
                                    relaySlowCount++
                                    if (relaySlowCount >= 2 && !relaySlowHintShown) {
                                        relaySlowHintShown = true
                                        playbackText.text = "转码速度低于当前倍速，可能频繁缓冲"
                                        // HUD 可能已自动隐藏或被下一秒状态刷新，Toast 确保警告实际可见。
                                        Toast.makeText(
                                            this@MainActivity,
                                            "转码速度低于当前倍速，可能频繁缓冲",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                } else {
                                    // 网络失败或状态不可用也打断“连续低速”计数。
                                    relaySlowCount = 0
                                }
                                main.postDelayed(this, 10_000)
                            }
```

在 `startRelaySpeedWatch` 前增加辅助：

```kotlin
    /** 下一集伴机正在预创建、会话槽已有准备结果或已入队时，不累计速度警告。 */
    private fun relayNextPreparingForWarning(): Boolean {
        val data = detail
        val nextFresh =
            if (data != null && episodeIndex < data.episodes.lastIndex) {
                val nextId = data.episodes[episodeIndex + 1]
                nextRelaySlot.peekFresh(nextId, library.maxQuality) != null
            } else {
                false
            }
        return shouldSuppressRelaySpeedWarning(
            prefetchActive = relayPrefetchActiveKey.isNotBlank(),
            slotFresh = nextFresh,
            queuedRelay = queuedRelay != null,
        )
    }
```

- [ ] **Step 4: 编译与测试**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "feat: 缩短伴机预创建窗口并抑制预创建速度误报"
```

---

### Task 4: 伴机 HLS 队列化与队列自动切换

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt`
- Modify: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt`
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`

- [ ] **Step 1: 为 NextRelaySlot 增加 takeReady 测试**

在 `NextRelaySlotTest.kt` 末尾追加：

```kotlin
    @Test
    fun `takeReady只取走就绪且未过期的匹配会话`() {
        val now = longArrayOf(1_000)
        val slot = NextRelaySlot({ now[0] })
        val ticket = slot.begin().first
        val preparing = session(state = NextRelayState.PREPARING)
        assertTrue(slot.store(ticket, preparing).stored)
        assertNull(slot.takeReady("102", 720))
        assertNotNull(slot.peekFresh("102", 720))
        val ready = preparing.copy(state = NextRelayState.READY)
        assertTrue(slot.upgradeReady(ticket, ready))
        assertNull(slot.takeReady("103", 720))
        assertNull(slot.takeReady("102", 1080))
        assertEquals(ready, slot.takeReady("102", 720))
        assertNull(slot.takeReady("102", 720))
        now[0] = 2_000
        val nextTicket = slot.begin().first
        val expired = session(sessionId = "sid-expired", state = NextRelayState.READY, createdAtMs = 1_000)
        assertTrue(slot.store(nextTicket, expired).stored)
        now[0] = 121_001
        assertNull(slot.takeReady("102", 720))
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest"`

Expected: 编译失败，找不到 `takeReady`。

- [ ] **Step 3: 实现 takeReady**

在 `NextRelaySlot.kt` 的 `takeMatching` 后增加：

```kotlin
    /** 只取走匹配且就绪、未过期的会话；准备中、过期或键不匹配时保留原记录。 */
    @Synchronized
    fun takeReady(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        if (current.state != NextRelayState.READY || !isFresh(current)) return null
        entry = null
        revision++
        return current
    }
```

- [ ] **Step 4: 运行 NextRelaySlot 测试通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: MainActivity 增加队列状态与媒体源构造**

在字段区增加：

```kotlin
    private var queuedRelayEpisode = -1
    // 当前伴机源重试与队列切换所需信息，随会话更新。
    private var relayCurrentHlsUrl = ""
    private var relayCurrentQualityLabel = ""
    private var relayCurrentStartPosition = 0L
```

在 `startRelaySource` 前增加媒体源辅助函数，并把 `startRelaySource` 中的 `source` 构造替换为调用它：

```kotlin
    /** 构造伴机 HLS 媒体源；正式起播与队列预加载共用同一配置。 */
    private fun relayMediaSource(id: String, hlsUrl: String): androidx.media3.exoplayer.source.MediaSource =
        androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(this),
        )
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(hlsUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
```

`startRelaySource` 内：

```kotlin
        val source = relayMediaSource(id, hlsUrl)
```

- [ ] **Step 6: 实现 queuePreparedRelay 与 clearQueuedRelay**

在 `queuePreparedEpisode` 后增加：

```kotlin
    /** 伴机播放期间把已就绪的下一集 HLS 源加入当前播放器队列，避免结尾 stop/clear 重建。 */
    private fun queuePreparedRelay(id: String, quality: Int) {
        val p = player ?: return
        val data = detail ?: return
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                queuedRelay != null ||
                episodeIndex >= data.episodes.lastIndex ||
                data.episodes[episodeIndex + 1] != id ||
                quality != library.maxQuality ||
                relaySessionId == null ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val relay = nextRelaySlot.takeReady(id, quality) ?: return
        p.addMediaSource(relayMediaSource(id, relay.hlsUrl))
        queuedRelay = relay
        queuedRelayEpisode = episodeIndex + 1
        relaySlowCount = 0
        android.util.Log.i(
            "HongguoTV",
            "Next relay added to playback queue target=${episodeIndex + 2} session=${relay.sessionId}",
        )
    }

    /** 清理尚未自动切换的队列下一集伴机源，并停止对应会话。 */
    private fun clearQueuedRelay() {
        val queued = queuedRelay
        val p = player
        if (queued != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount) {
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        }
        queuedRelay = null
        queuedRelayEpisode = -1
        if (queued != null) stopNextRelayEntry(queued)
    }
```

在 `cancelPrefetchState` 的 `clearQueuedEpisode()` 后增加：

```kotlin
        clearQueuedRelay()
```

在 `maybePrefetch` 开头条件增加 `queuedRelay != null`，并在 `key` 计算后、重复检查前增加：

```kotlin
        if (relaySessionId != null) queuePreparedRelay(id, quality)
```

并把重复检查改为：

```kotlin
        if (
            preparedNext.isFresh(key) ||
                nextRelaySlot.peekFresh(id, quality) != null ||
                queuedRelay != null ||
                prefetchJob?.isDone == false
        )
            return
```

- [ ] **Step 7: 实现 advanceQueuedRelayEpisode**

在 `advanceQueuedEpisode` 后增加：

```kotlin
    /** 伴机队列自动切换：不停止播放器，只更新会话、进度与预加载状态。 */
    private fun advanceQueuedRelayEpisode(oldPlayerPositionMs: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedRelay ?: return false
        if (
            queuedRelayEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedRelayEpisode)
        )
            return false
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = oldPlayerPositionMs,
                episodeDurationMs = episodeDuration,
                oldBaseOffsetMs = relayBaseOffsetMs,
                oldSessionId = relaySessionId,
                oldHost = relaySessionHost ?: relayStore.host,
                nextBaseOffsetMs = next.baseOffsetMs,
            )
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                advance.oldEpisodePositionMs,
                advance.oldDurationMs,
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        synchronized(relaySessionLock) {
            relayRequestId = next.requestId
            relaySessionId = next.sessionId
            relaySessionHost = next.host
        }
        advance.oldSessionId?.let { enqueueRelayStop(advance.oldHost, it) }
        relayCurrentHlsUrl = next.hlsUrl
        relayCurrentQualityLabel = next.qualityLabel
        relayCurrentStartPosition = 0L
        relayBaseOffsetMs = advance.newBaseOffsetMs
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
        relayCurrentCompleted = false
        relaySlowHintShown = false
        social.reset()
        episodeIndex = queuedRelayEpisode
        group = episodeIndex / 20
        queuedRelay = null
        queuedRelayEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        quality = "伴机转码 ${next.qualityLabel}"
        pendingSeek = null
        startPosition = 0
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
        readySince = android.os.SystemClock.elapsedRealtime()
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
        prefetchFinalAttemptDone = false
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        controls.removeAllViews()
        controls.visibility = View.GONE
        panel = false
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        hideAutoplayOverlay = completed
        if (completed) hidePlaybackOverlay()
        transportPlay = null
        startRelaySpeedWatch(generation)
        saveProgress()
        syncMediaSession()
        android.util.Log.i(
            "HongguoTV",
            "Relay queue transition episode=${episodeIndex+1} session=${next.sessionId}",
        )
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }
```

- [ ] **Step 8: 改造伴机监听器为可跨队列项工作**

在 `beginRelayPlayback` 中、监听器创建前增加：

```kotlin
        relayCurrentHlsUrl = result.hlsUrl
        relayCurrentQualityLabel = result.qualityLabel
        relayCurrentStartPosition = position
        relayCurrentCompleted = false
```

将 `relayListener` 的 `active()` 改为动态判断：

```kotlin
                private fun active() =
                    player === p &&
                        generation == ticket &&
                        relaySessionId != null &&
                        p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)
```

在 `onRenderedFirstFrame` 中保留首帧处理并增加日志：

```kotlin
                override fun onRenderedFirstFrame() {
                    if (!active()) return
                    if (waitingForFirstFrame) playbackFirstFrame()
                    android.util.Log.i(
                        "HongguoTV",
                        "Relay first frame episode=${episodeIndex + 1} session=$relaySessionId",
                    )
                }
```

在 `onRenderedFirstFrame` 前增加位置不连续处理：

```kotlin
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (
                        player === p &&
                            generation == ticket &&
                            queuedRelay != null &&
                            newPosition.mediaItem?.mediaId == data.episodes.getOrNull(queuedRelayEpisode) &&
                            reason in
                                listOf(
                                    Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                    Player.DISCONTINUITY_REASON_SEEK,
                                )
                    ) {
                        advanceQueuedRelayEpisode(
                            oldPosition.positionMs,
                            reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                        )
                    }
                    if (active()) syncMediaSession()
                }
```

将 `onPlayerError` 中重试逻辑改为读取动态字段：

```kotlin
                    if (error.errorCode in 3000..4999 && !relayDecodeRetried) {
                        relayDecodeRetried = true
                        android.util.Log.w(
                            "HongguoTV",
                            "Relay decode error (${error.errorCode}); retrying same relay source in 2s",
                        )
                        playbackText.text = "伴机解码等待资源释放，即将重试…"
                        progressBar.visibility = View.VISIBLE
                        p.stop()
                        val retryEpisodeIndex = episodeIndex
                        playbackText.postDelayed(
                            {
                                if (generation != ticket || relaySessionId == null || player !== p ||
                                    episodeIndex != retryEpisodeIndex
                                )
                                    return@postDelayed
                                val retryId = data.episodes.getOrNull(episodeIndex) ?: return@postDelayed
                                startRelaySource(
                                    p,
                                    relayCurrentHlsUrl,
                                    retryId,
                                    relayCurrentStartPosition,
                                    relayCurrentQualityLabel,
                                )
                            },
                            2_000,
                        )
                        return
                    }
                    playerFailure(error)
```

- [ ] **Step 9: 更新警告抑制对 queuedRelay 的判断**

`relayNextPreparingForWarning` 中已使用 `queuedRelay != null`；确认 `maybePrefetch` 与清理路径均包含 `queuedRelay`。

- [ ] **Step 10: 编译与测试**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest" --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest" --tests "com.hongguotv.nativeapp.PlaybackQueueTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 11: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt
git commit -m "feat: 伴机下一集通过播放器队列无缝衔接"
```

---

### Task 5: 文档同步、全量检查与实机测试包

**Files:**
- Modify: `README.md`
- Modify: `kotlin-tv/README.md`

- [ ] **Step 1: 更新 README**

在 `README.md` 的伴机/连续播放说明中补充：伴机下一集在会话就绪后直接加入播放器队列无缝切换；伴机仍在转码时只在结尾前约 15 秒预创建，当前会话完成后可提前；预创建期间不触发转码速度提示；直连预取临时失败会在结尾前补一次最终重试。

在 `kotlin-tv/README.md` 的下一集预加载说明中同步以上行为，保留原有直连 60 秒窗口、2 MiB 预热、伴机预创建与失败清理说明。

- [ ] **Step 2: 全量检查**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 3: 提交文档**

```bash
git add README.md kotlin-tv/README.md
git commit -m "docs: 更新伴机队列续播与预创建时机说明"
```

- [ ] **Step 4: 生成并推送测试包**

```bash
mkdir -p outputs
cp kotlin-tv/app/build/outputs/apk/debug/app-debug.apk outputs/GuoyingTV-debug-relay-queue-20261220.apk
git push origin feature-next-episode-preload
```

Expected: APK 生成，PR #167 更新。
