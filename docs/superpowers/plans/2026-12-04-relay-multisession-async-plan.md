# 伴机多会话与异步准备 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让果映伴机支持 2 路同时播放和可取消的异步准备，消除切集时因旧会话、孤儿下载和全局锁造成的“被占用”误报。

**Architecture:** TV 在创建前生成并保存 `sessionId`；伴机以 `SessionEntry` 管理每个 ID 的状态、取消、目录和实际 `Session`，`SessionManager` 只在短临界区维护 Map、FIFO 队列、2 个活跃名额和取消墓碑。新 TV 轮询自己的会话，旧 TV 继续使用同步创建协议。

**Tech Stack:** Kotlin/JVM 17、`com.sun.net.httpserver.HttpServer`、OkHttp、org.json、JUnit 4、Android Kotlin、Robolectric/MockWebServer、Gradle。

**设计依据：** `docs/superpowers/specs/2026-12-04-relay-multisession-async-design.md`

**Git 约束：** 当前分支为 `feature-relay-portrait-bytevc1`。计划中的提交检查点只有在用户明确要求提交时才执行；不得自行 commit、push 或直接修改 `debug-pr151-152` 远端。最终本地合并调试分支和打包按用户已确认的交付路径执行。

---

## 文件结构

### 伴机

- 新建 `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionEntry.kt`：单个 ID 的状态、进度、取消句柄和快照。
- 重写 `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionManager.kt`：多会话、FIFO、2 路名额、墓碑、逐会话回收。
- 修改 `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt`：准备进度、取消检查、终止回调；保留 VVC/文件模式和中文模块说明。
- 修改 `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayServer.kt`：异步创建、状态查询、按 ID 查找、容量错误和旧同步协议。
- 修改 `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayMain.kt`：selftest 适配和健康检查调用面。
- 修改 `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`：原会话回归及多会话管理测试。
- 新建 `relay/backend/src/test/kotlin/com/hongguotv/relay/RelayServerTest.kt`：REST 状态码、幂等、墓碑和旧协议测试。

### TV

- 新建 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`：协议模型、ID 生成、等待/倍速纯策略和停止重试队列。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayClient.kt`：预生成 ID、202、状态查询、结构化 HTTP 错误；409 不再自动 DELETE。
- 新建 `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`：等待复用、倍速判断和停止队列测试。
- 修改 `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayClientTest.kt`：新协议及老伴机 409 兼容测试。
- 修改 `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`：创建前绑定 ID、轮询、超时复用、可靠停止和当前会话性能监测。

### 文档

- 修改 `relay/README.md`、`relay/CHANGELOG.md`、根 `README.md`。
- 不修改 `relay/gradle.properties` 的正式版本号，除非用户另行要求发布；变更记录使用“下一版（未发布）”。

---

## Task 1: TV 协议模型、等待策略与可靠停止队列

**Files:**
- Create: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt`
- Create: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt`

- [ ] **Step 1: 写失败测试**

```kotlin
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPlaybackStateTest {
    @Test fun `会话 ID 为 32 位十六进制且符合伴机路径约束`() {
        val id = newRelaySessionId()
        assertTrue(id.matches(Regex("[A-Za-z0-9-]{8,64}")))
        assertEquals(id, id.lowercase())
    }

    @Test fun `只有低于当前倍速且连续两次才提示性能不足`() {
        assertFalse(relaySpeedWarning(speed = 1.5f, playbackSpeed = 2f, consecutiveLow = 0))
        assertFalse(relaySpeedWarning(speed = 1.5f, playbackSpeed = 1f, consecutiveLow = 1))
        assertTrue(relaySpeedWarning(speed = 1.5f, playbackSpeed = 2f, consecutiveLow = 1))
        assertFalse(relaySpeedWarning(speed = 0.9f, playbackSpeed = 2f, consecutiveLow = 0))
    }

    @Test fun `排队和准备窗口分别为 120 与 60 秒`() {
        val policy = RelayWaitPolicy()
        assertFalse(policy.expired("QUEUED", elapsedMs = 119_999))
        assertTrue(policy.expired("QUEUED", elapsedMs = 120_000))
        assertFalse(policy.expired("PREPARING", elapsedMs = 59_999))
        assertTrue(policy.expired("STARTING", elapsedMs = 60_000))
        assertFalse(policy.expired("RUNNING", elapsedMs = 3_600_000))
    }
}
```

- [ ] **Step 2: 运行并确认失败**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.hongguotv.nativeapp.RelayPlaybackStateTest'`（在 `kotlin-tv/` 下）

Expected: 编译失败，提示 `newRelaySessionId`、`relaySpeedWarning`、`RelayWaitPolicy` 未定义。

- [ ] **Step 3: 实现纯策略和协议状态**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.util.UUID

/** 伴机会话阶段；未知新状态按继续等待处理，避免新旧版本叠加时直接中断。 */
internal enum class RelayPhase {
    QUEUED, PREPARING, STARTING, RUNNING, COMPLETED, FAILED, STOPPED, UNKNOWN;

    companion object {
        fun parse(value: String?): RelayPhase =
            entries.firstOrNull { it.name == value } ?: UNKNOWN
    }
}

/** GET /session/{id} 的最小可展示状态。 */
internal data class RelaySessionStatus(
    val phase: RelayPhase,
    val ready: Boolean,
    val queuePosition: Int,
    val preparedBytes: Long,
    val totalBytes: Long,
    val speed: Double,
    val failReason: String?,
)

/** 创建会话的结构化结果；调用方必须按 code 区分容量、冲突和老伴机。 */
internal data class RelayCreateResult(
    val code: Int,
    val sessionId: String? = null,
    val hlsUrl: String? = null,
    val phase: RelayPhase = RelayPhase.UNKNOWN,
    val error: String? = null,
)

internal fun newRelaySessionId(): String =
    UUID.randomUUID().toString().replace("-", "")

/** 排队 120 秒、准备/启动合计 60 秒；RUNNING 后由播放器和性能监测接管。 */
internal class RelayWaitPolicy {
    fun expired(phase: String, elapsedMs: Long): Boolean = when (phase) {
        "QUEUED" -> elapsedMs >= 120_000
        "PREPARING", "STARTING" -> elapsedMs >= 60_000
        else -> false
    }
}

/** 转码速度低于当前倍速并连续采样两次才提示；速度至少 1.0x，避免启动噪声。 */
internal fun relaySpeedWarning(speed: Float, playbackSpeed: Float, consecutiveLow: Int): Boolean =
    speed >= 1.0f && speed < playbackSpeed * 0.9f && consecutiveLow >= 1
```

- [ ] **Step 4: 增加停止队列测试并实现**

在同一测试类追加：

```kotlin
@Test fun `停止失败保留待删 ID 并可再次重试`() {
    val attempts = mutableListOf<String>()
    var fail = true
    val pending = java.util.concurrent.ConcurrentHashMap<String, String>()
    val queue = RelayStopQueue(
        execute = { it.run() },
        stop = { _, id ->
            attempts += id
            !fail
        },
        maxAttempts = 1,
        retryDelayMs = 0,
        sleep = {},
        pending = pending,
    )
    queue.enqueue("host:1", "sid-1")
    assertTrue(queue.hasPending("sid-1"))
    fail = false
    queue.retryPending()
    assertFalse(queue.hasPending("sid-1"))
    assertEquals(listOf("sid-1", "sid-1"), attempts)
}
```

实现追加到 `RelayPlaybackState.kt`：

```kotlin
/**
 * 伴机删除队列：失败时保留 endpoint+id，下一次播放或重试可再次删除。
 * execute 由 MainActivity 注入守护单线程池，测试则直接同步执行。
 */
internal class RelayStopQueue(
    private val execute: (Runnable) -> Unit,
    private val stop: (host: String, sessionId: String) -> Boolean,
    private val retryDelayMs: Long = 500,
    private val maxAttempts: Int = 3,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val pending: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap(),
) {
    fun enqueue(host: String, sessionId: String) {
        if (host.isBlank() || sessionId.isBlank()) return
        pending[sessionId] = host
        execute { drain(setOf(sessionId)) }
    }

    fun retryPending() {
        val snapshot = pending.keys.toList()
        if (snapshot.isNotEmpty()) execute { drain(snapshot) }
    }

    fun hasPending(sessionId: String): Boolean = pending.containsKey(sessionId)

    private fun drain(ids: Collection<String>) {
        for (id in ids) {
            val host = pending[id] ?: continue
            var delivered = false
            for (attempt in 0 until maxAttempts) {
                if (stop(host, id)) {
                    pending.remove(id)
                    delivered = true
                    break
                }
                if (attempt < maxAttempts - 1) runCatching { sleep(retryDelayMs) }
            }
            // 本轮重试耗尽时保留 pending，供下次 retryPending() 或伴机空闲回收处理。
        }
    }
}
```

Run: 同一测试命令。Expected: 全部 PASS。

- [ ] **Step 5: 检查点**

检查 `git diff --check` 和本任务测试。只有用户明确要求提交时，才执行：

`git add kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayPlaybackState.kt kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayPlaybackStateTest.kt && git commit -m "feat: 增加伴机会话等待策略与可靠停止队列"`

---

## Task 2: 伴机会话条目、取消信号和多会话管理器

**Files:**
- Create: `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionEntry.kt`
- Rewrite: `relay/backend/src/main/kotlin/com/hongguotv/relay/SessionManager.kt`
- Modify: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`

- [ ] **Step 1: 定义后端接口并写多会话失败测试**

先在 `SessionEntry.kt` 定义管理器所需的最小后端接口，真实 `Session` 和测试假类都实现它：

```kotlin
interface SessionBackend {
    val id: String
    val alive: Boolean
    val workDir: java.nio.file.Path
    val lastAccessMs: Long
    fun touch()
    fun stop()
    fun seek(offsetSec: Double): Boolean
    fun status(): SessionBackendStatus
}
```

将 `SessionTest` 中“单活跃会话互斥与复用”和“空闲回收”两个测试替换为以下可控测试；保留其他真实 ffmpeg 测试：

```kotlin
@Test fun `两个会话活跃第三个排队删除队首后启动下一个`() {
    val manager = SessionManager(
        temp.root.toPath(), activeLimit = 2, queueLimit = 4,
        cleanup = {}, start = { entry -> TestEntrySession(entry) },
    )
    val a = manager.createAsync("a".padEnd(8, '0'), "same")
    val b = manager.createAsync("b".padEnd(8, '0'), "same")
    val c = manager.createAsync("c".padEnd(8, '0'), "same")
    eventually { a.phase == SessionPhase.RUNNING && b.phase == SessionPhase.RUNNING }
    assertEquals(SessionPhase.QUEUED, c.phase)
    assertEquals(1, manager.queuePosition(c.id))
    manager.stop(a.id)
    eventually { c.phase == SessionPhase.RUNNING }
    manager.stop(b.id)
    manager.stop(c.id)
}

@Test fun `队列超限与重复内容冲突返回明确异常`() {
    val manager = SessionManager(
        temp.root.toPath(), activeLimit = 1, queueLimit = 0,
        cleanup = {}, start = { TestEntrySession(it) },
    )
    val a = manager.createAsync("a".padEnd(8, '0'), "one")
    try {
        manager.createAsync("b".padEnd(8, '0'), "two")
        fail("容量应已满")
    } catch (expected: SessionManager.CapacityException) {
    }
    try {
        manager.createAsync(a.id, "other")
        fail("同 ID 不同内容应拒绝")
    } catch (expected: SessionManager.IdConflictException) {
    }
    manager.stop(a.id)
}

@Test fun `DELETE 先到留下墓碑且迟到创建不能复活`() {
    val manager = SessionManager(temp.root.toPath(), cleanup = {}) { TestEntrySession(it) }
    manager.stop("late".padEnd(8, '0'))
    try {
        manager.createAsync("late".padEnd(8, '0'), "url")
        fail("墓碑 ID 必须拒绝")
    } catch (expected: SessionManager.GoneException) {
    }
}
```

测试辅助类只模拟状态和取消，不启动 ffmpeg：

```kotlin
private class TestEntrySession(val entry: SessionEntry) : SessionBackend {
    override val id: String get() = entry.id
    override val alive: Boolean get() = entry.phase != SessionPhase.STOPPED
    override val workDir: java.nio.file.Path get() = entry.workDir
    override val lastAccessMs: Long get() = entry.lastAccessMs
    override fun touch() = entry.touch()
    override fun stop() = entry.cancel()
    override fun seek(offsetSec: Double) = true
    override fun status() = SessionBackendStatus()
}
```

`SessionEntry.session` 保存 `SessionBackend?`，因此测试不需要启动真实 ffmpeg；真实取消和进程清理仍由 Task 3 的阻塞源测试及原有 `SessionTest` 覆盖。

- [ ] **Step 2: 运行并确认失败**

Run: `./gradlew :backend:test --tests 'com.hongguotv.relay.SessionTest'`（在 `relay/` 下）

Expected: 编译失败，提示 `SessionEntry`、`SessionPhase`、`createAsync` 等不存在。

- [ ] **Step 3: 实现状态与条目**

```kotlin
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** 对外会话阶段；QUEUED 不占活跃名额。 */
enum class SessionPhase { QUEUED, PREPARING, STARTING, RUNNING, COMPLETED, FAILED, STOPPED }

/** GET /session/{id} 与 /health 所需快照，不暴露密钥或请求头。 */
data class SessionBackendStatus(
    val positionSec: Double = 0.0,
    val speed: Double? = null,
    val failReason: String? = null,
)

/**
 * 一个 TV 播放意图对应的完整会话。session 在采样表解析并构造成功后才赋值；
 * 此前用 cancelAction 关闭正在进行的取流，解决“创建响应未返回就切集”的孤儿下载。
 */
class SessionEntry(
    val id: String,
    val fingerprint: String,
    val workDir: Path,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    @Volatile var phase = SessionPhase.QUEUED
    @Volatile var failReason: String? = null
    @Volatile var preparedBytes: Long = 0
    @Volatile var totalBytes: Long = 0
    @Volatile var queuePosition: Int = 0
    @Volatile var session: SessionBackend? = null
    @Volatile var lastAccessMs: Long = createdAtMs
    private val cancelled = AtomicBoolean(false)
    private val permitAcquired = AtomicBoolean(false)
    private val permitReleased = AtomicBoolean(false)
    private val cancelActions = mutableListOf<() -> Unit>()

    fun isCancelled(): Boolean = cancelled.get()

    fun checkActive() {
        if (cancelled.get()) throw SessionCancelledException()
    }

    /** 注册创建中的取消动作；支持分别关闭视频源和音频源，DELETE 先到时立即执行。 */
    fun attachCancel(action: () -> Unit) {
        val runNow = synchronized(cancelActions) {
            if (cancelled.get()) true else {
                cancelActions += action
                false
            }
        }
        if (runNow) runCatching { action() }
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        phase = SessionPhase.STOPPED
        val actions = synchronized(cancelActions) {
            cancelActions.toList().also { cancelActions.clear() }
        }
        actions.forEach { runCatching { it() } }
        session?.let { runCatching { it.stop() } }
    }

    fun acquirePermit() {
        permitAcquired.set(true)
    }

    fun releasePermitOnce(release: () -> Unit) {
        if (permitAcquired.get() && permitReleased.compareAndSet(false, true)) release()
    }

    fun touch(nowMs: Long = System.currentTimeMillis()) {
        lastAccessMs = nowMs
        session?.touch()
    }
}

class SessionCancelledException : RuntimeException("会话已取消")
```

- [ ] **Step 4: 重写管理器的关键逻辑**

`SessionManager` 使用 `ConcurrentHashMap<String, SessionEntry>` 保存会话，`Any()` 只保护 `waiting` 队列、活跃计数和墓碑。构造参数：

```kotlin
class SessionManager(
    private val workRoot: Path,
    private val activeLimit: Int = 2,
    private val queueLimit: Int = 4,
    private val cleanup: (SessionEntry) -> Unit = { it.workDir.toFile().deleteRecursively() },
    private val start: (SessionEntry) -> SessionBackend,
) {
    class BusyException(val sessionId: String) : IllegalStateException("已有活跃会话")
    class CapacityException : IllegalStateException("伴机等待队列已满，请稍后重试")
    class IdConflictException : IllegalStateException("会话 ID 已用于其他播放内容")
    class GoneException : IllegalStateException("会话已取消，不能以同一 ID 重建")

    private val entries = java.util.concurrent.ConcurrentHashMap<String, SessionEntry>()
    private val tombstones = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val waiting = ArrayDeque<String>()
    private val lock = Any()
    private var active = 0
    private val workers = java.util.concurrent.Executors.newCachedThreadPool { task ->
        Thread(task, "relay-session").apply { isDaemon = true }
    }
    private val cleaner = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "relay-session-cleanup").apply { isDaemon = true }
    }
}
```

实现必须满足以下伪代码对应的完整分支，不能省略：

```kotlin
fun createAsync(id: String, fingerprint: String): SessionEntry {
    require(id.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "sessionId 无效" }
    tombstones[id]?.let { throw GoneException() }
    val entry = SessionEntry(id, fingerprint, workRoot.resolve(id))
    val existing = entries.putIfAbsent(id, entry)
    if (existing != null) {
        if (existing.fingerprint != fingerprint) throw IdConflictException()
        return existing
    }
    synchronized(lock) {
        if (active >= activeLimit) {
            if (waiting.size >= queueLimit) {
                entries.remove(id)
                throw CapacityException()
            }
            waiting.addLast(id)
            entry.phase = SessionPhase.QUEUED
            updateQueuePositions()
        } else {
            active++
            entry.acquirePermit()
            launch(entry)
        }
    }
    return entry
}

/** 旧 TV 同步创建：只有立即拿到活跃名额才执行，不进入无法取消的等待队列。 */
fun createSync(id: String, fingerprint: String): SessionBackend {
    require(id.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "sessionId 无效" }
    tombstones[id]?.let { throw GoneException() }
    val entry = SessionEntry(id, fingerprint, workRoot.resolve(id))
    val existing = entries.putIfAbsent(id, entry)
    if (existing != null) {
        if (existing.fingerprint != fingerprint) throw IdConflictException()
        return existing.session ?: throw CapacityException()
    }
    synchronized(lock) {
        if (active >= activeLimit) {
            entries.remove(id, entry)
            throw CapacityException()
        }
        active++
    }
    entry.acquirePermit()
    return try {
        entry.phase = SessionPhase.PREPARING
        val backend = start(entry)
        entry.session = backend
        if (entry.isCancelled()) {
            runCatching { backend.stop() }
            throw SessionCancelledException()
        }
        entry.phase = if (backend.alive) SessionPhase.RUNNING
            else if (backend.status().failReason != null) SessionPhase.FAILED
            else SessionPhase.COMPLETED
        backend
    } catch (problem: Throwable) {
        if (!entry.isCancelled() && problem !is SessionCancelledException) {
            entry.phase = SessionPhase.FAILED
            entry.failReason = "${problem.javaClass.simpleName}: ${problem.message?.take(160)}"
        }
        entries.remove(id, entry)
        release(entry)
        throw problem
    }
}

/** 真实 Session 的 ffmpeg 结束/失败回调；幂等释放名额，不删除 HLS。 */
fun onSessionTerminal(entry: SessionEntry) {
    release(entry)
}

private fun launch(entry: SessionEntry) {
    entry.phase = SessionPhase.PREPARING
    workers.execute {
        try {
            entry.checkActive()
            val backend = start(entry)
            entry.session = backend
            if (entry.isCancelled()) {
                runCatching { backend.stop() }
                throw SessionCancelledException()
            }
            if (!backend.alive) {
                entry.phase = if (backend.status().failReason != null)
                    SessionPhase.FAILED else SessionPhase.COMPLETED
            } else {
                entry.phase = SessionPhase.RUNNING
            }
        } catch (_: SessionCancelledException) {
            release(entry)
        } catch (problem: Throwable) {
            if (!entry.isCancelled()) {
                entry.phase = SessionPhase.FAILED
                entry.failReason = "${problem.javaClass.simpleName}: ${problem.message?.take(160)}"
            }
            release(entry)
        }
    }
}

private fun release(entry: SessionEntry) {
    entry.releasePermitOnce {
        synchronized(lock) {
            if (active > 0) active--
            val next = waiting.removeFirstOrNull()
            updateQueuePositions()
            next?.let { id ->
                entries[id]?.takeIf { !it.isCancelled() }?.let {
                    active++
                    it.acquirePermit()
                    launch(it)
                }
            }
        }
    }
}
```

`stop(id)` 的顺序：

1. `entries[id]` 存在则 `entry.cancel()`，从 `entries` 移除并加入 5 分钟墓碑；排队中从 `waiting` 删除。
2. 若 entry 已占名额，调用 `release(entry)`；若仍在排队则不释放活跃计数。
3. `cleaner.execute { cleanup(entry) }`，不在 HTTP 线程等待 ffmpeg 或删除目录。
4. 不存在的 ID 也写入墓碑并返回成功；重复停止保持幂等。
5. `find(id)` 只返回仍在 `entries` 的条目；`statusCode` 由 Server 根据墓碑区分 410。
6. `sweepIdle(nowMs, timeoutMs)` 遍历 entries，对终态或超过 timeout 未访问的活跃 entry 调用 `stop`；`shutdown()` 停止 worker/cleaner 并取消全部 entry。
7. `healthCounts()` 返回 `active` 和 `waiting.size`。
8. 定期 `purgeTombstones(nowMs)` 删除超过 5 分钟的记录，墓碑超过 1024 条时淘汰最旧记录。

- [ ] **Step 5: 运行测试**

Run: `./gradlew :backend:test --tests 'com.hongguotv.relay.SessionTest'`

Expected: 新多会话测试和原真实 ffmpeg 测试均 PASS。若采用 `SessionBackend`，先让真实 `Session` 实现接口再运行；不得删除原 `seek 重启转码进程`、`stop 清理会话目录`、`文件模式 seek 复用缓存` 测试。

- [ ] **Step 6: 检查点**

Run: `./gradlew :backend:test`。Expected: PASS。提交仍需用户明确授权。

---

## Task 3: Session 接入取消、进度和终止回调

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/Session.kt`
- Modify: `relay/backend/src/test/kotlin/com/hongguotv/relay/SessionTest.kt`

- [ ] **Step 1: 写取消测试**

```kotlin
@Test fun `文件下载期间取消会关闭取流且不启动 ffmpeg`() {
    val source = BlockingSource()
    val dir = temp.newFolder("cancel-download").toPath()
    val entry = SessionEntry("cancel01", "fp", dir)
    val script = fakeFfmpeg(slow = true)
    val session = fileSession(script, dir.toFile(), total = 2L * (1 shl 20))
    // 通过新增构造参数把 entry.checkActive 和 onProgress 注入 Session。
    // BlockingSource.read 在第一个分块后等待；entry.cancel() 必须调用 source.close()。
}
```

实施时不要保留只有注释的空测试。将 `BlockingSource` 写成 `VideoSource` 实现：首块读取后进入 `CountDownLatch.await`，`close()` 释放 latch；测试在独立线程调用 `ensureInput` 路径，取消后断言 latch 释放、状态 STOPPED、ffmpeg 参数文件不存在。若直接调用私有 `ensureInput` 不便，则通过 `Session` 构造函数和 `entry` 驱动完整路径。

- [ ] **Step 2: 运行确认失败**

Run: `./gradlew :backend:test --tests 'com.hongguotv.relay.SessionTest'`

Expected: 新测试因缺少取消注入而无法编译或超时。

- [ ] **Step 3: 修改构造参数和状态转换**

在 `Session` 主构造函数末尾增加带默认值的参数，保持现有测试调用兼容：

```kotlin
private val cancelled: () -> Boolean = { false },
private val onProgress: (read: Long, total: Long) -> Unit = { _, _ -> },
private val onStarting: () -> Unit = {},
private val onTerminal: (State) -> Unit = {},
```

实现 `SessionBackend` 所需的 `touch()`：

```kotlin
override fun touch() {
    lastAccessMs = System.currentTimeMillis()
}

override fun status(): SessionBackendStatus =
    SessionBackendStatus(
        positionSec = positionUs / 1_000_000.0,
        speed = null, // speed 仍由 RelayServer 根据 startedAtMs 计算，避免改变现有算法。
        failReason = failReason,
    )
```

在 `ensureInput()` 每个 1 MiB 分块前后：

```kotlin
if (cancelled()) throw SessionCancelledException()
val blob = source.read(offset, n)
if (cancelled()) throw SessionCancelledException()
onProgress(offset, source.total)
```

在 `ProcessBuilder.start()` 前调用 `onStarting()`。新增独立的 `terminalNotified = AtomicBoolean()` 和统一终止方法：

```kotlin
private fun finish(state: State, reason: String? = null) {
    if (stopping.get()) return
    synchronized(this) {
        if (this.state == State.STOPPED) return
        this.state = state
        failReason = reason
    }
    if (terminalNotified.compareAndSet(false, true)) onTerminal(state)
}
```

`ensureInput()` 超限或失败时也必须调用 `finish(FAILED, reason)`，不能只给 `state` 赋值后返回。feed 失败和 watch 退出统一走 `finish(FAILED, reason)` / `finish(COMPLETED)`，由 `terminalNotified` 保证两个线程竞争时只释放一次名额。`stop()` 由管理器直接释放名额，不调用 `onTerminal`；`seek()` 重启进程时也不得调用会话级 `onTerminal()`，因为新进程仍属于同一会话。

- [ ] **Step 4: 运行回归**

Run: `./gradlew :backend:test --tests 'com.hongguotv.relay.SessionTest' --tests 'com.hongguotv.relay.TranscodeFeedTest'`

Expected: PASS，尤其文件模式 input.mp4 保留、seek 后命令包含新 `-ss`、stop 删除目录。

---

## Task 4: RelayServer 异步协议与 REST 隔离

**Files:**
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayServer.kt`
- Create: `relay/backend/src/test/kotlin/com/hongguotv/relay/RelayServerTest.kt`
- Modify: `relay/backend/src/main/kotlin/com/hongguotv/relay/RelayMain.kt`

- [ ] **Step 1: 写 REST 测试**

使用 `HttpServer` 随机端口和假 `VideoSource`，启动两个会话并验证以下请求顺序；每个用例使用独立 server/manager：

```kotlin
@Test fun `异步创建立即返回 202 且可按 ID 查询`() {
    // POST /session {"sessionId":"tv000001","async":true,...}
    // 断言 202、sessionId=tv000001、state 为 QUEUED/PREPARING/STARTING/RUNNING 之一。
    // GET /session/tv000001 断言 200 且包含 ready/state/queuePosition/speed/failReason。
}

@Test fun `老伴机同步模式仍返回 200`() {
    // 请求不带 sessionId/async，假 ffmpeg 立即写 index.m3u8+seg00000.ts。
    // 断言 200 与响应 sessionId 长度为 12，随后 DELETE 返回 200。
}

@Test fun `取消后迟到创建返回 410 且同 ID 不同内容返回 409`() {
    // DELETE /session/late0001 后 POST 同 ID → 410。
    // 先创建 same0001，再用不同 URL POST 同 ID → 409 且原 ID 不被停止。
}

@Test fun `健康检查不返回全局唯一 session`() {
    // 创建会话后 GET /health：activeSessions>=1、sessionLimit=2，且 !has("session")。
}
```

测试代码使用 `java.net.HttpURLConnection` 或 OkHttp；不得依赖真实 CDN、账号或外部 ffmpeg。`sourceFactory` 返回 `SessionTest` 同款假源，`ffmpegPath` 指向测试生成的 shell 脚本，Windows 用例按现有规则跳过或仅在 POSIX 执行。

- [ ] **Step 2: 运行确认失败**

Run: `./gradlew :backend:test --tests 'com.hongguotv.relay.RelayServerTest'`

Expected: 404/400/缺少字段等断言失败。

- [ ] **Step 3: 重构 buildSession**

将现有 `buildSession(info, codec)` 的“准备 source + 解析 table + 构造 Session”改为管理器工厂：

```kotlin
private fun startSession(entry: SessionEntry, info: StreamInfo, codec: String): Session {
    val fileMode = codec.lowercase() !in setOf("bytevc2", "bvc2")
    val source = sourceFactory(info)
    entry.attachCancel { source.close() }
    entry.checkActive()
    source.prepare()
    entry.checkActive()
    entry.totalBytes = source.total
    val table = Mp4SampleTable.parse(source.readHeader())
        ?: throw IOException("视频轨采样表解析失败（非 progressive MP4？）")
    entry.checkActive()

    val audioSource = if (fileMode) source else sourceFactory(info).also { audio ->
        entry.attachCancel {
            source.close()
            audio.close()
        }
        audio.prepare()
    }
    val rapIndices = if (table.syncSamples.isEmpty()) {
        TranscodeFeed.scanSyncSamples(source, table).also { entry.checkActive() }
    } else emptyList()

    return Session(
        entry.id, source, audioSource, table, rapIndices, entry.workDir,
        "http://127.0.0.1:$listenPort/a/${entry.id}/audio.mp4",
        ffmpegPath, encoder, codec,
        onProgress = { read, total ->
            entry.preparedBytes = read
            entry.totalBytes = total
        },
        cancelled = entry::isCancelled,
        onStarting = { entry.phase = SessionPhase.STARTING },
        onTerminal = {
            if (!entry.isCancelled()) {
                entry.phase = if (it == Session.State.COMPLETED) SessionPhase.COMPLETED else SessionPhase.FAILED
            }
            manager.onSessionTerminal(entry)
        },
    )
}
```

实际实现需让 `onTerminal` 能接收终态；可定义 `onTerminal: (Session.State) -> Unit`，与 Task 3 的无参版本不同，执行时统一为该签名并同步修改 Task 3 测试/代码。`attachCancel` 多次调用不能只保留最后一个动作；应改为组合列表，确保 VVC 的两个 source 都关闭。

- [ ] **Step 4: 接入 HTTP 路由**

- `POST /session`：读取可选 `sessionId`、`async`；计算不含密钥明文的 fingerprint（对 URL+keyB64+codec+quality 做 SHA-256，响应和日志只出现指纹短码）。
- 异步：调用 `manager.createAsync`，捕获 `CapacityException → 429`、`IdConflictException → 409`、`GoneException → 410`，返回 JSON `error/sessionId`；成功 `202`。
- 旧同步：不传新字段时生成 12 位 ID，调用 `manager.createSync`；无名额返回 `429`，准备异常返回 `500`，成功 `200`。不要把同步旧请求放入不可取消的 FIFO。
- `GET /session/{id}`：返回 entry 快照；墓碑 410，未知 404。`ready` 判断 `index.m3u8` 存在且至少一个 `seg*.ts` 是普通文件。`speed` 沿用 `positionUs / (now-startedAt)`，仅在 elapsed >1 时输出。
- `DELETE`：调用 `manager.stop(id)`，返回 `{"ok":true}`。
- HLS/audio：使用 `manager.find(id)?.session`，不存在或尚未准备完成返回 404/409；每次成功读取调用 `entry.touch()`。
- `/health`：移除全局 `session`，输出 `activeSessions/queuedSessions/sessionLimit/protocolVersion=2`。
- `/seek`：仅操作该 entry 的 session，并 `touch`。

- [ ] **Step 5: selftest 与主程序适配**

`RelayMain` 的 `server.buildSession(...)` 改为返回 `Session` 的同步辅助方法；selftest 不是 HTTP 请求，可直接使用 `createSync` 并等待启动完成。`manager.sweepIdle` 保持每分钟调用，但现在逐会话回收。

- [ ] **Step 6: 全量伴机测试**

Run: `./gradlew :backend:test`

Expected: PASS。再执行 `./gradlew :backend:fatJar`，Expected: BUILD SUCCESSFUL。

---

## Task 5: RelayClient 新协议与老伴机兼容

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/RelayClient.kt`
- Modify: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/RelayClientTest.kt`

- [ ] **Step 1: 改写 409 测试并增加 202/状态测试**

```kotlin
@Test fun `409 不删除占用会话`() {
    server.enqueue(MockResponse().setResponseCode(409)
        .setBody(JSONObject().put("sessionId", "old1").put("error", "occupied").toString()))
    val result = client().createSession("https://cdn/x", null, "720P", "bytevc2", "new1", true)
    assertEquals(409, result.code)
    assertEquals(0, server.requestCount - 1) // 只有 POST，没有 DELETE
}

@Test fun `202 返回预生成 ID 并轮询自己的状态`() {
    server.enqueue(MockResponse().setResponseCode(202).setBody(
        JSONObject().put("sessionId", "tv000001").put("hlsUrl", "http://x/hls/tv000001/index.m3u8")
            .put("state", "QUEUED").toString()))
    server.enqueue(MockResponse().setBody(
        JSONObject().put("sessionId", "tv000001").put("state", "RUNNING")
            .put("ready", true).put("queuePosition", 0).put("speed", 1.2).toString()))
    // 断言 GET /session/tv000001，且不请求 /health 的全局 session。
}
```

- [ ] **Step 2: 运行确认失败**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.hongguotv.nativeapp.RelayClientTest'`

Expected: 编译失败或返回旧的 Pair 类型断言失败。

- [ ] **Step 3: 实现客户端 API**

保留 `health()`、`seek()`、`stop()`，将 `createSession` 改为返回 `RelayCreateResult`：

```kotlin
fun createSession(
    videoUrl: String,
    keyB64: String?,
    quality: String,
    codec: String,
    sessionId: String? = null,
    async: Boolean = false,
): RelayCreateResult
```

请求体仅在非空时加入 `sessionId`，`async=true` 时加入 `"async": true`。解析所有 2xx（200/202）和错误 JSON；网络异常返回 `code=0`，不抛出未分类异常。401 仍由调用方转换为令牌错误。删除原来的“409 后 stop(busyId) 再 POST”整段逻辑。

新增：

```kotlin
fun sessionStatus(sessionId: String): RelayStatusResult
```

其中 `RelayStatusResult` 定义为：

```kotlin
internal data class RelayStatusResult(
    val code: Int,
    val status: RelaySessionStatus? = null,
    val error: String? = null,
)
```

`sessionStatus` 对 200 解析 `state/ready/queuePosition/preparedBytes/totalBytes/speed/failReason`；404/410 保留 code；网络异常 code=0。`stop()` 继续使用短超时并返回 Boolean。

- [ ] **Step 4: 运行测试**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.hongguotv.nativeapp.RelayClientTest'`

Expected: 全部 PASS，包括地址规范化、令牌、旧 200 响应和 401 文案。

---

## Task 6: MainActivity 生命周期、轮询和性能监测接入

**Files:**
- Modify: `kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt`
- Modify: `kotlin-tv/app/src/test/kotlin/com/hongguotv/nativeapp/PlaybackLoadingStateTest.kt`（仅当抽取的 UI 文案需要纯函数测试时）

- [ ] **Step 1: 增加可测试的等待文案函数**

在 `RelayPlaybackState.kt` 增加：

```kotlin
internal fun relayWaitingText(status: RelaySessionStatus): String = when (status.phase) {
    RelayPhase.QUEUED ->
        if (status.queuePosition > 0) "等待伴机空闲，前面还有 ${status.queuePosition} 个会话"
        else "等待伴机空闲…"
    RelayPhase.PREPARING -> "正在准备伴机转码…"
    RelayPhase.STARTING -> "正在启动伴机转码…"
    else -> "正在等待伴机…"
}
```

在 `RelayPlaybackStateTest` 断言 QUEUED 且 position=2 时包含“前面还有 2 个会话”。

- [ ] **Step 2: 改造会话字段和停止队列**

保留 `relaySessionId: String?` 供播放器回调判断，新增：

```kotlin
private data class ReusableRelayWait(
    val episodeId: String,
    val maxQuality: Int,
    val sessionId: String,
)
private var reusableRelayWait: ReusableRelayWait? = null
private val relayStopWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
    Thread(task, "relay-stop").apply { isDaemon = true }
}
private val relayStopQueue by lazy {
    RelayStopQueue(
        execute = { relayStopWorker.execute(it) },
        stop = { host, id -> RelayClient(relayHttp, host, relayStore.token).stop(id) },
    )
}
```

`relayStopAsync()` 不再清空后遗忘：取出 ID 和当前 host，先将 `relaySessionId=null`，再 `relayStopQueue.enqueue(host,id)`。`playEpisode()` 开头：

```kotlin
val requestedEpisodeForReuse = data.episodes[selectedIndex]
val reuse = reusableRelayWait?.takeIf {
    it.episodeId == requestedEpisodeForReuse && it.maxQuality == library.maxQuality
}
if (reuse == null) relayStopAsync()
else relaySessionId = reuse.sessionId
reusableRelayWait = null
relayStopQueue.retryPending()
```

切集、退出、清晰度变化时 `reuse == null`，原 ID 必删。`onDestroy()` 只 `shutdown()` 停止接收新任务，不 `shutdownNow()` 打断最后一次 DELETE；不调用 `awaitTermination` 阻塞主线程。

- [ ] **Step 3: 创建前绑定 ID 并轮询**

在 `attemptRelayPlayback(position, autoplay)` 主线程入口：

```kotlin
val requestedId = data.episodes[episodeIndex]
val reuse = reusableRelayWait?.takeIf { it.episodeId == requestedId && it.maxQuality == library.maxQuality }
val sessionId = reuse?.sessionId ?: newRelaySessionId()
relaySessionId = sessionId
if (reuse == null) reusableRelayWait = null
```

`relayOpen` 改为接收 `sessionId`，完成 health/caps/pick 后：

1. 新 ID 调用 `createSession(..., sessionId, async=true)`；复用 ID 先 `sessionStatus`。
2. `401` 保持令牌文案；老伴机 `409` 抛「当前伴机仅支持单会话，请升级伴机」，不得调用 `stop(busyId)`。
3. 老伴机返回 200 且带 hlsUrl 时直接返回 `RelayPlayback`，走原起播流程。
4. 新伴机 202 或复用状态为 QUEUED/PREPARING/STARTING 时，每秒查询当前 ID，并更新 `playbackText`；UI 更新必须 `main.post` 且校验 `generation` 和 `relaySessionId == sessionId`。
5. `ready=true` 才返回；`FAILED` 抛出包含 `failReason` 的 `RelayException`；`429` 显示“伴机等待队列已满，请稍后重试”；`404/410` 清除复用标记并提示重新重试。
6. 使用 `RelayWaitPolicy` 分别计时。超时抛新增 `RelayWaitTimeoutException`，但不 DELETE；把 `ReusableRelayWait(requestedId, library.maxQuality, sessionId)` 保存到 `reusableRelayWait`。
7. 每次循环调用 `RequestScope.ensureActive()` 并检查线程中断；旧任务即使收到迟到响应，也因 generation 不匹配而不能绑定播放器。

`attemptRelayPlayback` 成功回调只在 ticket、generation、当前 ID 都匹配时设置 `relaySessionId=result.sessionId`、清空 `reusableRelayWait` 并启动播放器。失败回调同样校验 ticket；超时异常不能被当成实际播放错误去 DELETE。

- [ ] **Step 4: 性能监测只查当前 ID**

将 `startRelaySpeedWatch` 中的 `client.health()` 改为 `client.sessionIdStatus(currentId)`：

```kotlin
val status = client.sessionStatus(sessionId)
    .status?.takeIf { it.phase == RelayPhase.RUNNING || it.phase == RelayPhase.COMPLETED }
val low = status?.let {
    relaySpeedWarning(it.speed.toFloat(), library.playbackSpeed, relaySlowCount)
} == true
```

连续低速计数达到两次后显示「转码速度低于当前倍速，可能频繁缓冲」。倍速菜单修改后，下一次采样读取最新 `library.playbackSpeed`，不调用 `setPlaybackSpeed` 之外的额外降速。

- [ ] **Step 5: 编译和 TV 单测**

Run: `./gradlew :core:test :app:testDebugUnitTest`（在 `kotlin-tv/` 下）

Expected: PASS。若有测试直接调用旧 `createSession` Pair 返回值，按新 `RelayCreateResult` 修改断言，不删除原有用例。

---

## Task 7: 文档、全量检查、调试包与 PR

**Files:**
- Modify: `relay/README.md`
- Modify: `relay/CHANGELOG.md`
- Modify: `README.md`

- [ ] **Step 1: 同步用户可见说明**

`relay/README.md` 的“行为说明”改为：

- 最多 2 路活跃会话，额外最多 4 个排队；队列满时明确提示，不再显示“其他播放占用”。
- 创建后后台准备，TV 显示排队、下载/解析和启动状态；切集/退出会取消本端会话。
- 每路会话独立回收，10 分钟无访问清理；说明 CPU 和磁盘成本。
- REST 表增加 `GET /session/{id}`，`POST /session` 增加可选 `sessionId/async` 和 202/429/410，`/health` 增加计数且不再返回全局 `session`。

`relay/CHANGELOG.md` 顶部增加：

```markdown
## 下一版（未发布）

- 支持 2 路同时转码与最多 4 个排队，多设备不再共用全局唯一会话。
- 创建会话改为可查询的异步准备；TV 预生成会话 ID，创建中切集或退出也能准确取消。
- 下载、解析、ffmpeg 启停和目录清理移出全局管理锁；停止失败保留重试，逐会话空闲回收。
- 伴机性能提示按当前播放倍速判断，不再把容量或准备失败误报为“被占用”。
```

根 `README.md` 第 74 行附近的伴机长条目补充“支持双设备会话、异步准备与切集取消”，不得声称已完成真实双设备验收；只描述代码实现与自动化测试覆盖的行为。

- [ ] **Step 2: 运行最终检查**

Run in `relay/`: `./gradlew :backend:test :backend:fatJar`

Run in `kotlin-tv/`: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`

Expected: 全部 BUILD SUCCESSFUL。若 lint 报告既有无关问题，区分新增与存量，不得通过删除 lint 任务或全局关闭检查掩盖。

- [ ] **Step 3: 检查差异和敏感文件**

Run: `git diff --check && git status --short`

确认没有 APK、`input.mp4`、HLS 分片、令牌、账号数据库、日志或构建产物被暂存。检查所有被修改模块的中文备注仍然存在，特别是 `Session.kt` 中 VVC/文件模式、seek 关键帧、输出几何和音视频同步说明。

- [ ] **Step 4: 交付调试包**

只有在用户明确要求提交/推送时才创建中文 Conventional Commit 并推送当前伴机分支、更新 PR。随后：

1. 本地切换或合并到 `debug-pr151-152`，保留弹幕提交和 caps 修复。
2. 重新执行 `:app:assembleDebug`。
3. 将 APK 复制到 `outputs/` 下便于交付的独立文件名，例如 `GuoyingTV-debug-relay-multisession.apk`；该目录若已有忽略规则则不提交。
4. 切回 `feature-relay-portrait-bytevc1`，报告 APK 绝对路径、PR 链接、检查结果和未做的真实设备验证。

不得自行安装 APK、操作模拟器或发布正式 TV/伴机版本。

---

## 自审记录

- 规格第 1–3 节由 Task 2–4 覆盖；第 4 节状态、名额、墓碑、回收由 Task 2–4 覆盖。
- 规格第 5 节创建/查询/删除/health 由 Task 4 覆盖；旧 TV 同步协议和新 TV 老伴机 409 由 Task 4–5 覆盖。
- 规格第 6 节 ID 预绑定、取消队列、轮询、超时复用和倍速提示由 Task 1、5、6 覆盖。
- 规格第 7 节兼容由 Task 4–6 覆盖；第 8 节测试由 Task 1–6 覆盖；第 9 节文档、检查和交付由 Task 7 覆盖。
- 实施时必须统一 `onTerminal` 签名和 `SessionBackend` 抽象，执行 Task 3/4 时以计划中明确的数据结构为准，不允许留下空测试或仅注释的步骤。
