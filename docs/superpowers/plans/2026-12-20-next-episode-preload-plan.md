# 连续播放下一集预加载增强实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让连续播放自动换集时，普通直连下一集开头媒体数据已提前缓冲，伴机下一集会话已提前创建并可直接接管，减少黑屏等待和偶发网络失败。

**Architecture:** 仅修改 TV 客户端。直连预加载在原有播放模型/文件头/索引基础上预热 2 MiB 前缀缓存；伴机预创建使用独立的 `NextRelaySlot` 保存下一集会话，不修改当前播放会话状态；自动连播优先接管预创建伴机会话，再接管直连准备结果，未命中时保留现有兜底并显示准备提示。

**Tech Stack:** Kotlin、Media3 1.11.1（ExoPlayer）、OkHttp、JUnit4、Robolectric、Gradle。

**基线说明：** 本计划基于当前 `feature-next-episode-preload` 分支（最新 `main`）。若实施前 PR #166 已合并，先执行 `git fetch origin && git rebase origin/main`；合入后需要把伴机起播锚定字段一并保留，`startPreparedRelayPlayback` 中使用 `prepared.baseOffsetMs` 设置当前基准偏移（当前基线没有该字段，默认 0 即可）。

---

## 文件结构

- `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt`：预加载窗口提前到 60 秒。
- `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt`：预加载窗口与稳定性单测。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt`：下一集伴机会话槽（新增纯 Kotlin 类）。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt`：下一集伴机会话槽单测（新增）。
- `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：直连媒体预热、队列保护、伴机预创建、自动连播接管与加载提示。
- `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt`：队列保护与自动连播提示测试。
- `README.md`、`kotlin-tv/README.md`：用户可见行为说明同步。

---

### Task 1: 预加载窗口提前到 60 秒

**Files:**
- Modify: `kotlin-tv/core/src/main/kotlin/com/hongguotv/core/PrefetchPolicy.kt:7-14`
- Test: `kotlin-tv/core/src/test/kotlin/com/hongguotv/core/LowEndPlaybackTest.kt:97-119`

- [ ] **Step 1: 更新测试为 60 秒窗口**

将 `LowEndPlaybackTest.kt` 中 `prefetchWindowUsesRemainingWallTimeAndRejectsUnknownDuration` 和 `nextEpisodeWarmupUsesThirtySecondsAndStableBufferedPlayback` 替换为：

```kotlin
    @Test
    fun prefetchWindowUsesRemainingWallTimeAndRejectsUnknownDuration() {
        assertFalse(PrefetchPolicy.nearEnd(5_000, 180_000, 1f))
        assertTrue(PrefetchPolicy.nearEnd(150_000, 180_000, 1f))
        assertTrue(PrefetchPolicy.nearEnd(120_000, 180_000, 1f))
        assertFalse(PrefetchPolicy.nearEnd(119_999, 180_000, 1f))
        assertTrue(PrefetchPolicy.nearEnd(120_000, 180_000, 2f))
        assertFalse(PrefetchPolicy.nearEnd(59_999, 180_000, 2f))
        assertTrue(PrefetchPolicy.nearEnd(150_000, 180_000, .5f))
        assertFalse(PrefetchPolicy.nearEnd(149_999, 180_000, .5f))
        assertFalse(PrefetchPolicy.nearEnd(0, 0, 1f))
        assertFalse(PrefetchPolicy.nearEnd(0, 180_000, Float.NaN))
    }

    @Test
    fun nextEpisodeWarmupUsesSixtySecondsAndStableBufferedPlayback() {
        assertTrue(PrefetchPolicy.canStart(32000, 60000, 1f, 1500, 5000))
        assertTrue(PrefetchPolicy.canStart(120000, 180000, 1f, 3000, 10000))
        assertFalse(PrefetchPolicy.canStart(119999, 180000, 1f, 3000, 10000))
        assertFalse(PrefetchPolicy.canStart(32000, 60000, 1f, 1499, 10000))
        assertFalse(PrefetchPolicy.canStart(32000, 60000, 1f, 3000, 4999))
        assertTrue(PrefetchPolicy.canStart(58000, 60000, 1f, 3000, 2000))
        assertFalse(PrefetchPolicy.canStart(0, 0, 1f, 3000, 10000))
        assertFalse(PrefetchPolicy.canStart(60000, 60000, 1f, 3000, 10000))
        assertFalse(PrefetchPolicy.canStart(0, 60000, Float.NaN, 3000, 10000))
        assertEquals(2 * 1024 * 1024, PrefetchPolicy.WARM_BYTES)
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test --tests "com.hongguotv.core.LowEndPlaybackTest"`

Expected: FAIL，`prefetchWindowUsesRemainingWallTimeAndRejectsUnknownDuration` 中 60 秒边界断言失败。

- [ ] **Step 3: 修改 PrefetchPolicy**

将 `PrefetchPolicy.kt` 中 `nearEnd` 的 30 秒阈值改为 60 秒：

```kotlin
object PrefetchPolicy {
    const val WARM_BYTES = 2 * 1024 * 1024

    /** 按倍速折算的实际剩余时间；提前到 60 秒给媒体预热和伴机会话启动留出余量。 */
    fun nearEnd(position: Long, duration: Long, speed: Float): Boolean {
        if (
            duration <= 0 || position < 0 || position >= duration || !speed.isFinite() || speed <= 0
        )
            return false
        return (duration - position) / speed <= 60_000f
    }

    /** Start sooner on short dramas, but do not compete with a starving current episode. */
    fun canStart(
        position: Long,
        duration: Long,
        speed: Float,
        stableFor: Long,
        bufferedAhead: Long,
    ): Boolean =
        nearEnd(position, duration, speed) &&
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
git commit -m "feat: 提前下一集预加载窗口到六十秒"
```

---

### Task 2: 下一集伴机会话槽

**Files:**
- Create: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt`

- [ ] **Step 1: 写失败测试**

创建 `NextRelaySlotTest.kt`：

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 下一集伴机预创建槽的匹配、升级、过期与清理测试。 */
class NextRelaySlotTest {
    private fun session(
        episodeId: String = "102",
        maxQuality: Int = 720,
        sessionId: String = "sid-1",
        state: NextRelayState = NextRelayState.PREPARING,
        createdAtMs: Long = 1_000,
    ) = NextRelaySession(
        episodeId = episodeId,
        maxQuality = maxQuality,
        requestId = "req-$sessionId",
        sessionId = sessionId,
        host = "192.168.1.2:46521",
        hlsUrl = "http://192.168.1.2:46521/hls/$sessionId/index.m3u8",
        qualityLabel = "720P源",
        state = state,
        createdAtMs = createdAtMs,
    )

    @Test
    fun `匹配的预创建会话可被取出且按集与清晰度隔离`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val preparing = session()
        assertTrue(slot.store(ticket, preparing).stored)
        assertNull(slot.takeMatching("103", 720))
        assertNull(slot.takeMatching("102", 1080))
        assertNotNull(slot.peekFresh("102", 720))
        assertEquals(preparing, slot.takeMatching("102", 720))
        assertNull(slot.takeMatching("102", 720))
    }

    @Test
    fun `准备中会话可升级为就绪且保留同一接管信息`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val preparing = session()
        assertTrue(slot.store(ticket, preparing).stored)
        val ready = preparing.copy(state = NextRelayState.READY)
        assertTrue(slot.upgradeReady(ticket, ready))
        assertTrue(slot.holds(ticket, preparing.sessionId))
        assertEquals(ready, slot.takeMatching("102", 720))
    }

    @Test
    fun `过期会话不可匹配但可取出清理`() {
        val now = longArrayOf(1_000)
        val slot = NextRelaySlot({ now[0] })
        val ticket = slot.begin().first
        val old = session(createdAtMs = 1_000)
        assertTrue(slot.store(ticket, old).stored)
        now[0] = 121_001
        assertNull(slot.peekFresh("102", 720))
        assertNull(slot.takeMatching("102", 720))
        assertEquals(old, slot.takeExpired())
        assertNull(slot.takeExpired())
    }

    @Test
    fun `取消或接管后旧 ticket 不能写入或升级`() {
        val slot = NextRelaySlot({ 2_000 })
        val firstTicket = slot.begin().first
        val first = session(sessionId = "sid-1")
        assertTrue(slot.store(firstTicket, first).stored)
        val taken = slot.takeMatching("102", 720)
        assertEquals(first, taken)
        val late = session(sessionId = "sid-late", state = NextRelayState.READY)
        val result = slot.store(firstTicket, late)
        assertFalse(result.stored)
        assertNull(result.displaced)
        assertFalse(slot.upgradeReady(firstTicket, first.copy(state = NextRelayState.READY)))
        assertNull(slot.takeMatching("102", 720))
    }

    @Test
    fun `新一轮开始和清空都会返回旧会话供停止`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val old = session(sessionId = "sid-old")
        assertTrue(slot.store(ticket, old).stored)
        val (nextTicket, displaced) = slot.begin()
        assertEquals(old, displaced)
        assertTrue(nextTicket > ticket)
        assertNull(slot.takeMatching("102", 720))
        val newer = session(sessionId = "sid-new")
        assertTrue(slot.store(nextTicket, newer).stored)
        assertEquals(newer, slot.clear())
        assertNull(slot.clear())
    }

    @Test
    fun `替换不同会话时返回被替换项且移除只命中持有项`() {
        val slot = NextRelaySlot({ 2_000 })
        val ticket = slot.begin().first
        val first = session(sessionId = "sid-1")
        assertTrue(slot.store(ticket, first).stored)
        val second = session(sessionId = "sid-2")
        val replaced = slot.store(ticket, second)
        assertTrue(replaced.stored)
        assertEquals(first, replaced.displaced)
        assertNull(slot.removeIfHolds(ticket, "sid-1"))
        assertEquals(second, slot.removeIfHolds(ticket, "sid-2"))
        assertNull(slot.removeIfHolds(ticket, "sid-2"))
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest"`

Expected: 编译失败，提示找不到 `NextRelaySlot`、`NextRelaySession`、`NextRelayState`。

- [ ] **Step 3: 创建 NextRelaySlot.kt**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 下一集伴机会话的准备状态：PREPARING 可继续等待，READY 已确认可播。 */
internal enum class NextRelayState { PREPARING, READY }

/** 下一集预创建会话的完整接管信息；与当前正在播放的伴机会话隔离。 */
internal data class NextRelaySession(
    val episodeId: String,
    val maxQuality: Int,
    val requestId: String,
    val sessionId: String,
    val host: String,
    val hlsUrl: String,
    val qualityLabel: String,
    val state: NextRelayState,
    val createdAtMs: Long,
    val baseOffsetMs: Long = 0L,
)

/** 写入结果：displaced 表示被替换、需要停止的旧会话（仅成功写入且会话不同）。 */
internal data class NextRelayStoreResult(
    val stored: Boolean,
    val displaced: NextRelaySession?,
)

/**
 * 下一集伴机预创建槽：单条记录、按集与清晰度匹配、120 秒过期。
 * 所有方法线程安全；begin/take/clear/removeIfHolds 会使旧的 ticket 失效。
 */
internal class NextRelaySlot(
    private val clock: () -> Long,
    private val ttlMs: Long = 120_000,
) {
    private var revision = 0L
    private var entry: NextRelaySession? = null

    /** 开始新一轮预创建；返回新 ticket 与需要清理的旧会话。 */
    @Synchronized
    fun begin(): Pair<Long, NextRelaySession?> {
        val old = entry
        entry = null
        revision++
        return revision to old
    }

    /** 写入新会话；ticket 已失效时返回 stored=false 且不接管旧记录。 */
    @Synchronized
    fun store(ticket: Long, next: NextRelaySession): NextRelayStoreResult {
        if (ticket != revision) return NextRelayStoreResult(false, null)
        val old = entry
        entry = next
        return NextRelayStoreResult(true, old?.takeIf { it.sessionId != next.sessionId })
    }

    /** 把同一会话从 PREPARING 升级为 READY；槽已被接管或清理时返回 false。 */
    @Synchronized
    fun upgradeReady(ticket: Long, ready: NextRelaySession): Boolean {
        val current = entry ?: return false
        if (ticket != revision || current.sessionId != ready.sessionId) return false
        entry = ready
        return true
    }

    /** 判断指定 ticket 与会话是否仍由本槽持有。 */
    @Synchronized
    fun holds(ticket: Long, sessionId: String): Boolean =
        revision == ticket && entry?.sessionId == sessionId

    /** 取出匹配且未过期的会话；过期或集/清晰度不匹配时不取走。 */
    @Synchronized
    fun takeMatching(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        if (!isFresh(current)) return null
        entry = null
        revision++
        return current
    }

    /** 查看匹配且未过期的会话但不取走，用于避免重复启动预创建。 */
    @Synchronized
    fun peekFresh(episodeId: String, maxQuality: Int): NextRelaySession? {
        val current = entry ?: return null
        if (current.episodeId != episodeId || current.maxQuality != maxQuality) return null
        return current.takeIf(::isFresh)
    }

    /** 取出已过期会话供调用方停止；未过期或为空时返回 null。 */
    @Synchronized
    fun takeExpired(): NextRelaySession? {
        val current = entry ?: return null
        if (isFresh(current)) return null
        entry = null
        revision++
        return current
    }

    /** 仅在槽仍持有该 ticket 与会话时移除并返回，供预创建失败清理。 */
    @Synchronized
    fun removeIfHolds(ticket: Long, sessionId: String): NextRelaySession? {
        val current = entry ?: return null
        if (revision != ticket || current.sessionId != sessionId) return null
        entry = null
        revision++
        return current
    }

    /** 清空并返回当前会话，供切集、暂停、退出等统一清理。 */
    @Synchronized
    fun clear(): NextRelaySession? {
        val old = entry
        entry = null
        revision++
        return old
    }

    private fun isFresh(session: NextRelaySession): Boolean =
        clock() - session.createdAtMs in 0..ttlMs
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/NextRelaySlot.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/NextRelaySlotTest.kt
git commit -m "feat: 增加下一集伴机会话准备槽"
```

---

### Task 3: 直连下一集预热媒体数据并保护伴机播放队列

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:3450-3529`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt`

- [ ] **Step 1: 写失败测试**

在 `PlaybackQueueTest.kt` 的 `cancellationDropsOnlyQueuedSourceAndClosesItsResource` 测试后追加：

```kotlin
    @Test
    fun relayPlaybackDoesNotQueueDirectNextSource() =
        fixture { activity, fake, library, _ ->
            set(activity, "relaySessionId", "sid-relay")
            set(activity, "relayRequestId", "sid-relay")
            invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
            assertEquals(listOf("101"), fake.items.map { it.mediaId })
            assertNull(get(activity, "queuedNext"))
            @Suppress("UNCHECKED_CAST")
            val slot = get(activity, "preparedNext") as PreparedSlot<RemoteVideo>
            assertTrue(slot.isFresh("102:${library.maxQuality}"))
        }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.PlaybackQueueTest.relayPlaybackDoesNotQueueDirectNextSource"`

Expected: FAIL，`fake.items` 变为 `["101", "102"]`，伴机播放期间直连源被错误入队。

- [ ] **Step 3: 实现媒体预热与队列保护**

在 `maybePrefetch` 的 worker 中，将 `openStream` 之后的准备逻辑改为先预热再完成槽：

```kotlin
                    val prepared =
                        scope.run {
                            val opened =
                                // 播放地址复用当前 Repository 的设备身份和会话；仅视频传输独立取消。
                                openStream(
                                    http,
                                    repository,
                                    id,
                                    quality,
                                    CodecCapabilities::supports,
                                    initialBytes = 32 * 1024,
                                    metadataAhead = metadataAhead,
                                    speculative = true,
                                ) {
                                    it == null || CodecCapabilities.supports(it)
                                } ?: throw java.io.IOException("没有电视可播放的清晰度")
                            val video = opened.video
                            remote = video
                            // 预取开头媒体数据，换集时直接命中内存前缀，不再等待首个网络分段。
                            try {
                                video.warm(PrefetchPolicy.WARM_BYTES)
                            } catch (problem: Exception) {
                                // 取消必须继续上抛；普通预热失败保留已准备的头与索引。
                                RequestScope.ensureActive()
                                android.util.Log.i(
                                    "HongguoTV",
                                    "Next episode media warm skipped: ${problem.javaClass.simpleName}",
                                )
                            }
                            video
                        }
                    if (preparedNext.complete(ticket, key, prepared)) {
                        android.util.Log.i(
                            "HongguoTV",
                            "Next episode header ready warmedBytes=${prepared.cachedBytes(0)}; handing media buffering to playback queue",
                        )
                        main.post { queuePreparedEpisode(key) }
                    }
```

在 `queuePreparedEpisode` 的条件中增加伴机会话保护：

```kotlin
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                next !in data.episodes.indices ||
                key != "${data.episodes[next]}:${library.maxQuality}" ||
                p.mediaItemCount != 1 ||
                // 伴机播放期间不把直连下一集加入播放器队列，留给切集时由 playEpisode 接管。
                relayRequestId != null ||
                relaySessionId != null ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
```

- [ ] **Step 4: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.PlaybackQueueTest.relayPlaybackDoesNotQueueDirectNextSource"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt
git commit -m "feat: 预热下一集开头媒体数据并保护伴机播放队列"
```

---

### Task 4: 抽取伴机目标解析与可取消等待

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt:3854-4062`

- [ ] **Step 1: 抽取 RelayTarget**

在 `relayOpen` 前增加目标解析辅助类型与函数，并让 `relayOpen` 使用它。将 `relayOpen` 开头解析健康状态、能力、选档和标签的代码替换为：

```kotlin
        val target = relayTarget(episodeId)
        val host = target.host
        val client = target.client
        val newProtocol = target.newProtocol
        val pick = target.pick
        val label = target.label
```

在 `relayOpen` 前插入：

```kotlin
    private data class RelayTarget(
        val host: String,
        val client: RelayClient,
        val newProtocol: Boolean,
        val pick: Rendition,
        val label: String,
    )

    /**
     * 解析伴机地址、健康状态、能力与可转码档位；正式兜底与下一集预创建共用。
     * 保留原有选档规则与用户可见文案，不修改当前播放会话状态。
     */
    private fun relayTarget(episodeId: String): RelayTarget {
        val host = relayStore.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(relayHttp, host, relayStore.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        // 不再读取 /health 的全局 session：多会话下其他设备的状态与本端无关。
        val newProtocol = health.optInt("protocolVersion", 0) >= 2
        val caps =
            health.optJSONArray("caps")?.let { json ->
                (0 until json.length()).mapNotNull { json.optString(it).takeIf(String::isNotEmpty) }
            }
        val pick =
            RelaySourcePicker.pick(
                repository.rawVideoModel(episodeId),
                runCatching { repository.streamLadder(episodeId).renditions }.getOrDefault(emptyList()),
            ) ?: throw RelayException("伴机没有可转码的档位")
        if (!RelaySourcePicker.capsAllow(caps, pick.codec))
            throw RelayException("伴机版本过旧，请升级伴机后重试")
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P源" else "自动源")
                // 实际输出几何：与伴机转码共用 RelayGeometry，显示值与实际输出同源一致。
                val sourceW = pick.width ?: 0
                val sourceH = pick.height ?: 0
                val output = RelayGeometry.outputSize(sourceW, sourceH)
                when {
                    output != null -> append(" · 输出 ${output.width}×${output.height}")
                    sourceH > 0 && sourceW > 0 -> append(" · 输出 $sourceW×$sourceH")
                }
            }
        return RelayTarget(host, client, newProtocol, pick, label)
    }
```

- [ ] **Step 2: 参数化 awaitRelayReady**

将 `awaitRelayReady` 签名改为：

```kotlin
    private fun awaitRelayReady(
        client: RelayClient,
        requestId: String,
        sessionId: String,
        hlsUrl: String,
        qualityLabel: String,
        ticket: Int,
        reusedSession: Boolean,
        active: () -> Boolean = { isRelayRequestCurrent(requestId, sessionId) },
        onWaiting: (String) -> Unit = { waitingText ->
            main.post {
                if (generation == ticket && isRelayRequestCurrent(requestId, sessionId)) {
                    playbackText.text = waitingText
                }
            }
        },
    ): RelayPlayback {
```

将循环内两处 `if (!isRelayRequestCurrent(requestId, sessionId))` 替换为 `if (!active())`，并将：

```kotlin
                val waitingText = relayWaitingText(status)
                main.post {
                    if (generation == ticket && isRelayRequestCurrent(requestId, sessionId)) {
                        playbackText.text = waitingText
                    }
                }
```

替换为：

```kotlin
                val waitingText = relayWaitingText(status)
                onWaiting(waitingText)
```

- [ ] **Step 3: 编译并运行现有伴机测试**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.RelayPlaybackStateTest"`

Expected: `BUILD SUCCESSFUL`，现有伴机行为不变。

- [ ] **Step 4: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "refactor: 抽取伴机目标解析与可取消等待"
```

---

### Task 5: 后台预创建下一集伴机会话

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`

- [ ] **Step 1: 增加预创建字段与辅助方法**

在 `prefetchHttp` 字段后增加：

```kotlin
    // 下一集伴机预创建槽：与当前播放会话隔离，避免自动连播等待新会话创建。
    private val nextRelaySlot =
        NextRelaySlot({ android.os.SystemClock.elapsedRealtime() })
    @Volatile private var nextRelayKey = ""
    private var relayPrefetchAttempts = 0
    private var relayPrefetchAttemptAt = 0L
```

在 `enqueueRelayStop` 附近增加：

```kotlin
    /** 停止并丢弃下一集预创建槽中的会话；无会话或空 ID 时忽略。 */
    private fun stopNextRelayEntry(entry: NextRelaySession?) {
        if (entry == null) return
        enqueueRelayStop(entry.host, entry.sessionId)
    }
```

在 `cancelPrefetchState` 中增加槽清理（放在 `clearQueuedEpisode()` 后）：

```kotlin
        stopNextRelayEntry(nextRelaySlot.clear())
```

- [ ] **Step 2: 增加伴机预创建与探测方法**

在 `relayTarget` 后插入：

```kotlin
    /**
     * 在后台为下一集创建伴机会话并等待就绪；不修改当前播放的 relayRequestId/relaySessionId。
     * 会话创建成功后立即写入下一集槽的 PREPARING 状态，等待超时保留供换集时复用；
     * 失败时清理本任务仍持有的会话并抛出异常。
     */
    private fun relayPrecreate(
        episodeId: String,
        maxQuality: Int,
        requestId: String,
        ticket: Long,
        scope: RequestScope,
    ): NextRelaySession =
        scope.run {
            val target = relayTarget(episodeId)
            val keyB64 =
                target.pick.key?.let {
                    android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                }
            RequestScope.ensureActive()
            val created =
                target.client.createSession(
                    target.pick.url,
                    keyB64,
                    if (target.pick.quality > 0) "${target.pick.quality}P" else "自动",
                    target.pick.codec,
                    sessionId = if (target.newProtocol) requestId else null,
                    async = target.newProtocol,
                )
            // 创建成功后先登记/停止迟到会话，再处理取消，避免已创建的会话泄漏。
            if (created.code == 401) {
                throw RelaySessionRejectedException(
                    created.error ?: "伴机令牌不匹配，请在播放设置核对令牌",
                )
            }
            if (created.code == 409) {
                throw RelaySessionRejectedException(
                    if (!target.newProtocol) "当前伴机仅支持单会话，请升级伴机"
                    else "伴机会话创建冲突：${created.error ?: "会话 ID 已被占用"}",
                )
            }
            if (created.code == 429) {
                throw RelaySessionRejectedException("伴机等待队列已满，请稍后重试")
            }
            if (created.code == 404 || created.code == 410) {
                throw RelaySessionRejectedException("伴机会话已失效，请重新重试")
            }
            if (created.code != 200 && created.code != 202) {
                val detail = created.error?.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()
                throw RelayException("伴机会话创建失败（HTTP ${created.code}）$detail")
            }
            val sessionId = created.sessionId ?: throw RelayException("伴机会话响应缺少 sessionId")
            val hlsUrl = created.hlsUrl ?: throw RelayException("伴机会话响应缺少 hlsUrl")
            val preparing =
                NextRelaySession(
                    episodeId = episodeId,
                    maxQuality = maxQuality,
                    requestId = requestId,
                    sessionId = sessionId,
                    host = target.host,
                    hlsUrl = hlsUrl,
                    qualityLabel = target.label,
                    state = NextRelayState.PREPARING,
                    createdAtMs = android.os.SystemClock.elapsedRealtime(),
                )
            val stored = nextRelaySlot.store(ticket, preparing)
            stored.displaced?.let(::stopNextRelayEntry)
            if (!stored.stored) {
                // 槽已取消或替换：迟到会话必须停止，不能再被播放器接管。
                enqueueRelayStop(target.host, sessionId)
                throw java.io.InterruptedIOException("下一集伴机预创建已取消")
            }
            if (created.code == 200 && !target.newProtocol) {
                // 老伴机同步创建即就绪；未预生成 ID 时以服务端返回的实际 ID 为准。
                val ready = preparing.copy(state = NextRelayState.READY)
                val readyStore = nextRelaySlot.store(ticket, ready)
                readyStore.displaced?.let(::stopNextRelayEntry)
                if (!readyStore.stored) {
                    enqueueRelayStop(target.host, sessionId)
                    throw java.io.InterruptedIOException("下一集伴机预创建已取消")
                }
                return@run ready
            }
            try {
                awaitRelayReady(
                    target.client,
                    requestId,
                    sessionId,
                    hlsUrl,
                    target.label,
                    generation,
                    reusedSession = false,
                    active = { nextRelaySlot.holds(ticket, sessionId) },
                    onWaiting = {},
                )
            } catch (timeout: RelayWaitTimeoutException) {
                // 等待超时不是失败：保留 PREPARING 会话，换集时继续等待。
                android.util.Log.i(
                    "HongguoTV",
                    "Next relay still preparing episode=$episodeId; keeping session",
                )
                return@run preparing
            } catch (problem: Exception) {
                // 只有槽仍归本任务时才清理；被主线程接管或已清理时不能重复删除。
                val owned = nextRelaySlot.removeIfHolds(ticket, sessionId)
                if (owned != null &&
                    problem !is RelaySessionInvalidatedException &&
                    problem !is RelaySessionRejectedException
                ) {
                    enqueueRelayStop(target.host, sessionId)
                }
                throw problem
            }
            val ready = preparing.copy(state = NextRelayState.READY)
            if (!nextRelaySlot.upgradeReady(ticket, ready)) {
                // 等待期间已被切集接管或清理，本任务不再触碰会话。
                throw java.io.InterruptedIOException("下一集伴机会话已被接管")
            }
            probeNextRelaySource(hlsUrl)
            ready
        }

    /** 下一集伴机源就绪后尽力预读播放列表与首个分段；失败只记录日志，不影响接管。 */
    private fun probeNextRelaySource(hlsUrl: String) {
        val token = relayStore.token
        fun fetch(url: String, readBody: (okhttp3.ResponseBody?) -> Unit) {
            val builder = okhttp3.Request.Builder().url(url)
            if (token.isNotBlank()) builder.header("X-Relay-Token", token)
            relayHttp.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                readBody(response.body)
            }
        }
        try {
            var playlist = ""
            fetch(hlsUrl) { body -> playlist = body?.string().orEmpty() }
            val segment =
                playlist
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: throw java.io.IOException("播放列表暂无分段")
            val segmentUrl = java.net.URI(hlsUrl).resolve(segment).toString()
            fetch(segmentUrl) { body ->
                body?.byteStream()?.use { stream -> stream.read(ByteArray(4096)) }
            }
        } catch (problem: Exception) {
            android.util.Log.i(
                "HongguoTV",
                "Next relay probe skipped: ${problem.javaClass.simpleName}",
            )
        }
    }
```

- [ ] **Step 3: 重写 maybePrefetch 接入直连预热与伴机预创建**

将 `maybePrefetch` 整体替换为：

```kotlin
    private fun maybePrefetch() {
        val p = player ?: return
        val data = detail ?: return
        // 清理过期的下一集伴机预创建会话，避免占用伴机名额。
        stopNextRelayEntry(nextRelaySlot.takeExpired())
        if (
            !foreground ||
                !p.isPlaying ||
                !library.autoNext ||
                playError ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                episodeIndex >= data.episodes.lastIndex
        )
            return
        val id = data.episodes[episodeIndex + 1]
        val metadataAhead = data.episodes.drop(episodeIndex + 2).take(2)
        val quality = library.maxQuality
        val key = "$id:$quality"
        if (
            preparedNext.isFresh(key) ||
                nextRelaySlot.peekFresh(id, quality) != null ||
                prefetchJob?.isDone == false
        )
            return
        val now = android.os.SystemClock.elapsedRealtime()
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                )
        )
            return
        val relayNeeded = nextRelayKey == key
        val attemptsAllowed =
            if (relayNeeded) {
                relayPrefetchAttempts < 3 &&
                    (relayPrefetchAttempts == 0 || now - relayPrefetchAttemptAt >= 10_000)
            } else {
                prefetchAttempts < 3 &&
                    (prefetchAttempts == 0 || now - prefetchAttemptAt >= 15_000)
            }
        if (
            !attemptsAllowed ||
                connectivity.isActiveNetworkMetered ||
                !networkAvailable()
        )
            return
        cancelPrefetch()
        prefetchedFor = key
        if (relayNeeded) {
            relayPrefetchAttempts++
            relayPrefetchAttemptAt = now
        } else {
            prefetchAttemptAt = now
            prefetchAttempts++
        }
        val ticket = preparedNext.begin(key)
        val relayTicket = nextRelaySlot.begin()
        stopNextRelayEntry(relayTicket.second)
        val relayRequestId = newRelaySessionId()
        val http = newPrefetchTransport()
        prefetchHttp = http
        val scope = RequestScope()
        prefetchScope = scope
        prefetchJob =
            prefetchWorker.submit {
                var remote: RemoteVideo? = null
                var directHandled = false
                try {
                    if (!relayNeeded) {
                        try {
                            val video =
                                scope.run {
                                    val opened =
                                        // 播放地址复用当前 Repository 的设备身份和会话；仅视频传输独立取消。
                                        openStream(
                                            http,
                                            repository,
                                            id,
                                            quality,
                                            CodecCapabilities::supports,
                                            initialBytes = 32 * 1024,
                                            metadataAhead = metadataAhead,
                                            speculative = true,
                                        ) {
                                            it == null || CodecCapabilities.supports(it)
                                        } ?: throw java.io.IOException("没有电视可播放的清晰度")
                                    val openedVideo = opened.video
                                    remote = openedVideo
                                    // 预取开头媒体数据，换集时直接命中内存前缀，不再等待首个网络分段。
                                    try {
                                        openedVideo.warm(PrefetchPolicy.WARM_BYTES)
                                    } catch (problem: Exception) {
                                        // 取消必须继续上抛；普通预热失败保留已准备的头与索引。
                                        RequestScope.ensureActive()
                                        android.util.Log.i(
                                            "HongguoTV",
                                            "Next episode media warm skipped: ${problem.javaClass.simpleName}",
                                        )
                                    }
                                    openedVideo
                                }
                            if (preparedNext.complete(ticket, key, video)) {
                                android.util.Log.i(
                                    "HongguoTV",
                                    "Next episode header ready warmedBytes=${video.cachedBytes(0)}; handing media buffering to playback queue",
                                )
                                main.post { queuePreparedEpisode(key) }
                            }
                            directHandled = true
                        } catch (problem: NoPlayableQualityException) {
                            RequestScope.ensureActive()
                            if (!relayStore.enabled) throw problem
                            // 下一集只能走伴机：记住该集并立即开始预创建会话，不等下一次轮询。
                            nextRelayKey = key
                            relayPrefetchAttempts = 1
                            relayPrefetchAttemptAt = android.os.SystemClock.elapsedRealtime()
                            android.util.Log.i(
                                "HongguoTV",
                                "Next episode direct unavailable; preparing relay session",
                            )
                        }
                    }
                    if (!directHandled && relayStore.enabled) {
                        val relay = relayPrecreate(id, quality, relayRequestId, relayTicket.first, scope)
                        android.util.Log.i(
                            "HongguoTV",
                            "Next relay session episode=${relay.episodeId} state=${relay.state} quality=${relay.qualityLabel}",
                        )
                    }
                } catch (problem: Exception) {
                    remote?.close()
                    android.util.Log.i(
                        "HongguoTV",
                        "Next episode preparation unavailable: ${problem.javaClass.simpleName}",
                    )
                }
            }
    }
```

- [ ] **Step 4: 在换集/队列推进时重置预创建状态**

在 `playEpisode` 的 `prefetchAttempts = 0` 附近增加：

```kotlin
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
```

在 `advanceQueuedEpisode` 的 `prefetchAttempts = 0` 附近增加同样三行：

```kotlin
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
```

- [ ] **Step 5: 运行相关测试与编译**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:compileDebugKotlin :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.NextRelaySlotTest" --tests "com.hongguotv.nativeapp.PlaybackQueueTest"`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 6: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt
git commit -m "feat: 预创建下一集伴机会话并接入预加载"
```

---

### Task 6: 自动连播接管预创建伴机会话与加载提示

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`
- Test: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt`

- [ ] **Step 1: 写失败测试**

在 `PlaybackQueueTest.kt` 末尾追加：

```kotlin
    @Test
    fun automaticNextShowsPreparingHintOnlyBeforeFirstFrame() =
        fixture { activity, _, _, _ ->
            val hud = get(activity, "hud") as LinearLayout
            val text = get(activity, "playbackText") as TextView
            set(activity, "waitingForFirstFrame", true)
            set(activity, "hideAutoplayOverlay", true)
            set(activity, "panel", false)
            set(activity, "playError", false)
            (get(activity, "showAutoNextHint") as Runnable).run()
            assertEquals(android.view.View.VISIBLE, hud.visibility)
            assertEquals("正在准备下一集…", text.text.toString())
            invoke(activity, "playbackFirstFrame")
            assertEquals(android.view.View.GONE, hud.visibility)
        }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.PlaybackQueueTest.automaticNextShowsPreparingHintOnlyBeforeFirstFrame"`

Expected: FAIL，找不到 `showAutoNextHint` 字段。

- [ ] **Step 3: 增加提示字段与延迟停止辅助**

在伴机字段附近增加：

```kotlin
    // 预创建会话接管时旧会话延迟到新源开始后再删除，避免切集瞬间提前停掉旧流。
    private var pendingRelayStopAfterSwitch: Pair<String, String>? = null
    // 自动连播未命中预加载时的加载提示，避免长时间纯黑无反馈。
    private var autoNextPreparingHint = false
    private val showAutoNextHint =
        Runnable {
            if (screen == "player" && waitingForFirstFrame && !playError && !panel &&
                hideAutoplayOverlay
            ) {
                hideAutoplayOverlay = false
                autoNextPreparingHint = true
                playbackText.text = "正在准备下一集…"
                hud.visibility = View.VISIBLE
                updateClock()
            }
        }
```

在 `stopNextRelayEntry` 附近增加：

```kotlin
    private fun flushPendingRelayStop() {
        val pending = pendingRelayStopAfterSwitch ?: return
        pendingRelayStopAfterSwitch = null
        enqueueRelayStop(pending.first, pending.second)
    }

    /** 把下一集预创建会话接管为当前播放会话；返回需要在切换后停止的旧会话。 */
    private fun adoptPreparedRelay(prepared: NextRelaySession): Pair<String, String>? =
        synchronized(relaySessionLock) {
            val old =
                relaySessionId?.takeIf(String::isNotBlank)?.let { id ->
                    (relaySessionHost ?: relayStore.host) to id
                }
            relayRequestId = prepared.requestId
            relaySessionId = prepared.sessionId
            relaySessionHost = prepared.host
            old
        }
```

- [ ] **Step 4: 抽取统一伴机起播并支持预创建等待**

在 `attemptRelayPlayback` 前增加 `awaitPreparedRelayReady`、`beginRelayPlayback`、`startPreparedRelayPlayback`：

```kotlin
    /** 预创建会话仍处于 PREPARING 时继续等待，不重新创建会话。 */
    private fun awaitPreparedRelayReady(
        prepared: NextRelaySession,
        ticket: Int,
    ): RelayPlayback {
        val client = RelayClient(relayHttp, prepared.host, relayStore.token)
        return awaitRelayReady(
            client,
            prepared.requestId,
            prepared.sessionId,
            prepared.hlsUrl,
            prepared.qualityLabel,
            ticket,
            reusedSession = true,
            active = { generation == ticket },
            onWaiting = { waitingText ->
                main.post {
                    if (generation == ticket) playbackText.text = waitingText
                }
            },
        )
    }

    /** 伴机会话就绪后的统一起播：绑定监听器、切 HLS、启动性能监测。须在主线程调用。 */
    private fun beginRelayPlayback(
        result: RelayPlayback,
        requestedId: String,
        requestId: String,
        position: Long,
        ticket: Int,
        alreadyRegistered: Boolean,
    ) {
        val data = detail ?: return
        if (generation != ticket || !isRelayRequestCurrent(requestId, result.sessionId)) return
        // 同一请求的状态轮询只返回一次成功；额外回调不得重复 setMediaSource/prepare。
        if (relaySourceStartedRequest == requestId) return
        relaySourceStartedRequest = requestId
        relayDecodeRetried = false
        relayWaiting = false
        // 成功以服务端返回的实际 ID 为准；老伴机 200 的 ID 可能与预生成意图不同。
        if (!alreadyRegistered) registerCreatedRelaySession(requestId, result.sessionId, relayStore.host)
        reusableRelayWait = null
        relayReuseForFailure = null
        // 正式路径监听器可能仍挂着（硬解失败路径），换上伴机专用监听避免双重处理。
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        val p = ensurePlayer()
        val relayListener =
            object : Player.Listener {
                private fun active() =
                    player === p &&
                        generation == ticket &&
                        relaySessionId == result.sessionId &&
                        p.currentMediaItem?.mediaId == requestedId

                override fun onRenderedFirstFrame() {
                    if (active() && waitingForFirstFrame) playbackFirstFrame()
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (!active()) return
                    if (state == Player.STATE_READY) {
                        playbackReady = true
                        episodeDuration = p.duration.coerceAtLeast(0)
                        // 伴机源同样记录稳定起点，供下一集预加载判断当前播放已稳定。
                        if (readySince == 0L) readySince = android.os.SystemClock.elapsedRealtime()
                        if (hud.visibility == View.VISIBLE) updatePlaybackText()
                    }
                    syncMediaSession()
                    if (state == Player.STATE_ENDED) {
                        saveProgress(true)
                        if (sleepTimer.episodeEnded()) stopForSleep()
                        else if (
                            foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext &&
                                !sleepStopped &&
                                episodeIndex + 1 < data.episodes.size
                        ) {
                            playEpisode(episodeIndex + 1, automaticNext = true)
                        } else if (foreground && requestedAutoplay && !pausedForLifecycle &&
                            !sleepStopped && library.autoNext && episodeIndex == data.episodes.lastIndex) {
                            finishSeason(data)
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!active()) return
                    // 伴机流解码失败（3000..4999）：连播切集瞬间 MTK 旧解码器实例尚未归还
                    // 硬件资源，新解码器初始化报 GRM「No Enough Resource」的瞬态竞争
                    // （2026-12-09 实机复现，720×1280 格式初始化全部成功，非码流问题）。
                    // 延迟后对同一伴机源重试一次——会话仍在转码，HLS 复用零成本；重试成功
                    // 不落 learnFailure，避免瞬态失败被持久化成能力黑名单。仍失败交回
                    // playerFailure 走既有面板（relayAttempted 已置位，不会循环重试伴机）。
                    if (error.errorCode in 3000..4999 && !relayDecodeRetried) {
                        relayDecodeRetried = true
                        android.util.Log.w(
                            "HongguoTV",
                            "Relay decode error (${error.errorCode}); retrying same relay source in 2s",
                        )
                        playbackText.text = "伴机解码等待资源释放，即将重试…"
                        progressBar.visibility = View.VISIBLE
                        p.stop()
                        playbackText.postDelayed(
                            {
                                if (generation != ticket || relaySessionId != result.sessionId || player !== p)
                                    return@postDelayed
                                startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
                            },
                            2_000,
                        )
                        return
                    }
                    playerFailure(error)
                }
            }
        playerListener = relayListener
        p.addListener(relayListener)
        startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
        startRelaySpeedWatch(ticket)
        android.util.Log.i(
            "HongguoTV",
            "Relay playback started episode=${episodeIndex + 1} position=$position quality=${result.qualityLabel}",
        )
    }

    /** 接管下一集预创建会话：READY 直接起播，PREPARING 继续等待；失败回退现有伴机兜底。 */
    private fun startPreparedRelayPlayback(
        prepared: NextRelaySession,
        position: Long,
        autoplay: Boolean,
    ) {
        val ticket = generation
        val requestedId = prepared.episodeId
        if (prepared.state == NextRelayState.READY) {
            relayAttempted = true
            relayWaiting = false
            beginRelayPlayback(
                RelayPlayback(prepared.sessionId, prepared.hlsUrl, prepared.qualityLabel),
                requestedId,
                prepared.requestId,
                position,
                ticket,
                alreadyRegistered = true,
            )
            return
        }
        relayWaiting = true
        playbackText.text = "正在准备下一集伴机转码…"
        progressBar.visibility = View.VISIBLE
        work(
            { awaitPreparedRelayReady(prepared, ticket) },
            { result ->
                if (generation != ticket || !isRelayRequestCurrent(prepared.requestId, result.sessionId)) return@work
                relayAttempted = true
                relayWaiting = false
                beginRelayPlayback(
                    result,
                    requestedId,
                    prepared.requestId,
                    position,
                    ticket,
                    alreadyRegistered = true,
                )
            },
            { problem ->
                if (generation != ticket) return@work
                relayWaiting = false
                relayReuseForFailure = null
                reusableRelayWait = null
                if (problem is RelaySessionInvalidatedException ||
                    problem is RelaySessionRejectedException
                ) {
                    clearRelayRequest()
                } else {
                    relayStopAsync()
                }
                flushPendingRelayStop()
                if (!relayAttempted) {
                    relayAttempted = true
                    attemptRelayPlayback(position, autoplay)
                } else {
                    playerFailure(problem)
                }
            },
        )
    }
```

将 `attemptRelayPlayback` 的 `work` 成功回调整段（从 `{ result ->` 到 `},`，即 `{ problem ->` 之前）替换为：

```kotlin
            { result ->
                beginRelayPlayback(
                    result,
                    requestedId,
                    requestId,
                    position,
                    ticket,
                    alreadyRegistered = false,
                )
            },
```

- [ ] **Step 5: 在 playEpisode 中消费下一集准备结果**

在 `playEpisode` 的 `val selectedIndex = ...` 后增加：

```kotlin
        val selectedEpisodeId = data.episodes[selectedIndex]
        val maxQuality = library.maxQuality
        val preparedRelay =
            if (position == 0L && !recovering) {
                nextRelaySlot.takeMatching(selectedEpisodeId, maxQuality)
            } else {
                null
            }
        if (preparedRelay == null) stopNextRelayEntry(nextRelaySlot.clear())
```

将队列快捷返回条件增加 `preparedRelay == null &&`，并把 `prepareKey` 改为：

```kotlin
        if (
            position == 0L &&
                autoplay &&
                !recovering &&
                !playError &&
                preparedRelay == null &&
                queuedEpisode == selectedIndex &&
                queuedNext != null &&
                player?.hasNextMediaItem() == true &&
                // 伴机切集必须走下面的 relayStopAsync；队列快捷返回不能绕过 DELETE。
                relayRequestId == null && relaySessionId == null
        ) {
            requestedAutoplay = true
            pausedForLifecycle = false
            player?.seekToNextMediaItem()
            player?.play()
            return
        }
        val prepareKey = "$selectedEpisodeId:$maxQuality"
```

将 `reusable` 与伴机清理部分替换为：

```kotlin
        // 只有超时后同集、同清晰度的重试可以跳过 DELETE；其余重建一律结束旧会话。
        val requestedEpisodeForReuse = data.episodes[selectedIndex]
        val reusable =
            if (preparedRelay == null) {
                selectReusableRelayWait(
                    reusableRelayWait,
                    requestedEpisodeForReuse,
                    maxQuality,
                )
            } else {
                null
            }
        reusableRelayWait = null
        relayReuseForFailure = reusable
        if (preparedRelay != null) {
            // 预创建会话接管：旧会话延迟到新源开始后再停止。
            flushPendingRelayStop()
            pendingRelayStopAfterSwitch = adoptPreparedRelay(preparedRelay)
        } else if (reusable != null) {
            adoptRelayReuse(reusable)
        } else {
            relayStopAsync()
        }
```

删除后面重复的 `val maxQuality = library.maxQuality`（原第 3157 行）。在 `val requestedId = data.episodes[episodeIndex]` 前插入：

```kotlin
        if (preparedRelay != null) {
            startPreparedRelayPlayback(preparedRelay, position, autoplay)
            return
        }
```

在 `playEpisode` 开头 `val data = detail ?: return` 后增加提示清理：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
```

在 `hideAutoplayOverlay = automaticNext && !keepRecoveryStatus` 后增加：

```kotlin
        if (hideAutoplayOverlay) main.postDelayed(showAutoNextHint, 300)
```

- [ ] **Step 6: 补齐提示与延迟停止的清理点**

在 `startRelaySource` 末尾增加：

```kotlin
        flushPendingRelayStop()
```

在 `playbackFirstFrame` 开头增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        if (autoNextPreparingHint) {
            autoNextPreparingHint = false
            hideAutoplayOverlay = true
        }
```

在 `showHud` 开头增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
```

在 `playerFailure` 开头增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
```

在 `releasePlayer` 开头增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
```

在 `onPause` 开头增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
```

在 `advanceQueuedEpisode` 的 `hideAutoplayOverlay = completed` 附近增加：

```kotlin
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
```

- [ ] **Step 7: 运行测试确认通过**

Run: `./kotlin-tv/gradlew -p kotlin-tv :app:testDebugUnitTest --tests "com.hongguotv.nativeapp.PlaybackQueueTest"`

Expected: `BUILD SUCCESSFUL`，包括新增的加载提示测试。

- [ ] **Step 8: 提交**

```bash
git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackQueueTest.kt
git commit -m "feat: 自动连播接管预创建伴机会话并增加准备提示"
```

---

### Task 7: 文档同步、全量检查与交付

**Files:**
- Modify: `README.md`
- Modify: `kotlin-tv/README.md`

- [ ] **Step 1: 更新根 README**

将 `README.md` 中原“正式播放切到正在准备的下一集时接续原任务……不等待固定 2 MiB 下载。”一条替换为：

```markdown
- 正式播放切到正在准备的下一集时接续原任务，避免取消后重复请求；下一集沿用当前播放会话，索引准备好后额外预热开头最多 2 MiB 媒体数据，再入队由播放器继续缓冲；预热失败仍保留已准备的头与索引。伴机播放时提前预创建下一集伴机会话，换集直接接管已就绪会话，仍在准备则继续等待；未命中预加载的自动连播在首帧前显示“正在准备下一集…”，失败或过期仍回退现有流程并清理会话。
```

并在伴机能力说明末尾补充：

```markdown
连续播放自动换集时会在剩余约 60 秒（按倍速折算）开始准备下一集，直连与伴机路径均尽量提前缓冲。
```

- [ ] **Step 2: 更新 TV README**

将 `kotlin-tv/README.md` 中“正式播放与下一集”两段替换为：

```markdown
自动连播按倍速折算后剩余 60 秒内准备下一集，仍要求当前播放稳定、有足够缓冲、前台且非计费网络。播放地址复用当前 Repository 的设备标识与匿名会话；视频传输保持独立的连接池和请求调度器，继承正常播放的超时，取消预加载不会取消当前集的请求。

下一集先读取 32 KiB，并按实际 MP4 索引长度继续补齐；索引可用后继续预热开头最多 2 MiB 媒体数据，再放入准备槽并加入同一播放器队列，由播放器继续缓冲；预热失败仍保留已准备的头与索引。手动或自动切集时，若对应准备任务尚未结束，则在后台接续该任务，不先取消重来；准备失败时仍可回退到正常获取流程。伴机播放时会在后台为下一集预创建伴机会话（占用第二路会话名额），换集时直接接管已就绪会话，仍在准备则继续等待，失败、过期或切到其他集时清理；未命中预加载的自动连播在首帧前显示“正在准备下一集…”。退出、切换其他集或取消播放会取消接管任务并关闭迟到资源。已经入队的下一集保持原有同播放器接续、进度保存与定时停止规则；不承诺所有网络、格式和电视均无缝切集。
```

- [ ] **Step 3: 运行全量本地检查**

Run: `./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`

Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 提交文档**

```bash
git add README.md kotlin-tv/README.md
git commit -m "docs: 更新下一集预加载与伴机预创建说明"
```

- [ ] **Step 5: 生成调试测试包**

Run:

```bash
mkdir -p outputs
cp kotlin-tv/app/build/outputs/apk/debug/app-debug.apk outputs/GuoyingTV-debug-next-episode-preload-20261220.apk
```

Expected: `outputs/GuoyingTV-debug-next-episode-preload-20261220.apk` 存在。

- [ ] **Step 6: 推送分支并创建 PR**

Run:

```bash
git push -u origin feature-next-episode-preload
gh pr create --repo tsukiyo-zero/hongguoTV --base main --head feature-next-episode-preload --title "feat: 连续播放下一集预加载增强" --body "直连下一集预热开头最多 2 MiB 媒体数据并提前到剩余 60 秒触发；伴机播放时后台预创建下一集会话，自动连播直接接管；未命中预加载时显示准备提示；补齐单元测试与 README 说明。"
```

Expected: PR 创建成功，返回 PR 链接。
