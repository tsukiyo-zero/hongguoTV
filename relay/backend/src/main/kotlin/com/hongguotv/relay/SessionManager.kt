// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 多会话管理：ConcurrentHashMap 保存 ID → 条目，短锁只保护 FIFO、活跃计数和墓碑。
 * 下载、采样表扫描、Session 构造、ffmpeg 停止/等待以及目录删除一律在锁外执行。
 */
class SessionManager(
    private val workRoot: Path,
    val activeLimit: Int = 2,
    val queueLimit: Int = 4,
    private val cleanup: (SessionEntry) -> Unit = { it.workDir.toFile().deleteRecursively() },
    start: (SessionEntry) -> SessionBackend = {
        error("SessionManager 未配置统一 start；旧 create 适配会传入本次构建函数")
    },
) {
    /** RelayServer 在构造时安装真实启动工厂；@Volatile 保证工作线程立即看到完整初始化。 */
    @Volatile
    private var start: (SessionEntry) -> SessionBackend = start

    /**
     * 由 REST 组合根安装统一启动工厂。保留构造参数中的测试注入入口，
     * 同时允许 RelayMain 先创建 manager、再由 RelayServer 注入依赖，避免循环引用得到空工厂。
     */
    internal fun installStart(factory: (SessionEntry) -> SessionBackend) {
        start = factory
    }

    /** 仅测试注入虚拟时间；保留 start 为构造函数末位参数，兼容计划中的尾部 Lambda。 */
    internal var clock: () -> Long = System::currentTimeMillis
    /** 旧同步 REST 的容量冲突；保留 sessionId 供旧 TV 409 响应定位占用者。 */
    class BusyException(val sessionId: String) : IllegalStateException("已有活跃会话")

    class CapacityException : IllegalStateException("伴机等待队列已满，请稍后重试")
    class IdConflictException : IllegalStateException("会话 ID 已用于其他播放内容")
    class GoneException : IllegalStateException("会话已取消，不能以同一 ID 重建")

    private val entries = ConcurrentHashMap<String, SessionEntry>()
    private val tombstones = ConcurrentHashMap<String, Long>()
    private val waiting = ArrayDeque<String>()
    private val lock = Any()
    private var active = 0
    private var shutdown = false
    private val shutdownOnce = AtomicBoolean(false)

    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "relay-session").apply { isDaemon = true }
    }
    private val cleaner: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "relay-session-cleanup").apply { isDaemon = true }
    }

    init {
        require(activeLimit > 0) { "activeLimit 必须大于 0" }
        require(queueLimit >= 0) { "queueLimit 不能为负数" }
    }

    /**
     * 新 TV 异步创建：成功返回的条目可能仍在 QUEUED，也可能已开始 PREPARING。
     * 同 ID 同指纹的重复请求幂等；容量失败不会留下 Map 项或工作目录。
     */
    fun createAsync(id: String, fingerprint: String, startContext: Any? = null): SessionEntry {
        requireValidSessionId(id)
        val candidate = SessionEntry(id, fingerprint, workRoot.resolve(id), createdAtMs = clock())
        candidate.startContext = startContext
        var existing: SessionEntry? = null
        var launchNow = false

        synchronized(lock) {
            purgeTombstonesLocked(clock())
            val current = entries[id]
            if (current != null) {
                if (current.fingerprint != fingerprint) throw IdConflictException()
                if (current.isCancelled() || tombstones.containsKey(id)) throw GoneException()
                existing = current
            } else {
                if (shutdown || tombstones.containsKey(id)) throw GoneException()
                val mustQueue = active >= activeLimit
                if (mustQueue && waiting.size >= queueLimit) throw CapacityException()
                // 容量检查通过后再登记，避免查询线程短暂看到即将因 429 移除的条目。
                // 先登记再计算队列位置，否则新队尾尚不在 Map 中会被位置更新跳过。
                entries[id] = candidate
                if (mustQueue) {
                    waiting.addLast(id)
                    candidate.updatePhase(SessionPhase.QUEUED)
                    updateQueuePositionsLocked()
                } else {
                    active++
                    candidate.acquirePermit()
                    candidate.queuePosition = 0
                    launchNow = true
                }
                // 与 stop 共用同一把锁：登记后 stop 一定能摘到该条目；
                // 若 stop 先写墓碑，这里必然拒绝，不会留下孤儿 Map 项。
            }
        }

        existing?.let {
            // 创建重试也属于续期；只刷新这一个会话。
            it.touch()
            return it
        }
        if (launchNow) launch(candidate)
        return candidate
    }

    /**
     * 旧 TV 同步创建：只有立即拿到活跃名额才执行，不进入无法取消的等待队列。
     * 同一 ID 已准备完成时直接复用；仍在准备则按容量冲突处理。
     */
    fun createSync(id: String, fingerprint: String, startContext: Any? = null): SessionBackend =
        createSyncInternal(id, fingerprint, start, startContext)

    /** 同步创建的内部构建器入口；旧 create 用本次调用的 build，新协议用统一 start。 */
    private fun createSyncInternal(
        id: String,
        fingerprint: String,
        build: (SessionEntry) -> SessionBackend,
        startContext: Any? = null,
    ): SessionBackend {
        requireValidSessionId(id)
        val candidate = SessionEntry(id, fingerprint, workRoot.resolve(id), createdAtMs = clock())
        candidate.startContext = startContext
        var existing: SessionEntry? = null

        synchronized(lock) {
            purgeTombstonesLocked(clock())
            val current = entries[id]
            if (current != null) {
                if (current.fingerprint != fingerprint) throw IdConflictException()
                if (current.isCancelled() || tombstones.containsKey(id)) throw GoneException()
                existing = current
            } else {
                if (shutdown || tombstones.containsKey(id)) throw GoneException()
                if (active >= activeLimit) throw CapacityException()
                active++
                candidate.acquirePermit()
                candidate.queuePosition = 0
                entries[id] = candidate
            }
        }

        existing?.let {
            it.session?.let { backend ->
                it.touch()
                return backend
            }
            throw CapacityException()
        }

        return try {
            candidate.checkActive()
            candidate.updatePhase(SessionPhase.PREPARING)
            val backend = build(candidate)
            candidate.session = backend
            // 统一以管理器时钟记录创建后的访问；默认与 Session 的系统时钟相同，测试可注入虚拟时间。
            candidate.touch(clock())
            if (candidate.isCancelled()) {
                runCatching { backend.stop() }
                throw SessionCancelledException()
            }
            val status = backend.status()
            if (!backend.alive) {
                candidate.updatePhase(
                    if (status.failReason != null) SessionPhase.FAILED else SessionPhase.COMPLETED,
                    status.failReason,
                )
                release(candidate)
            } else if (candidate.phase != SessionPhase.COMPLETED &&
                candidate.phase != SessionPhase.FAILED
            ) {
                // 极短 ffmpeg 可能在构造返回前已走 onTerminal；不能把终态覆盖回 RUNNING。
                candidate.updatePhase(SessionPhase.RUNNING)
            }
            backend
        } catch (problem: Throwable) {
            if (!candidate.isCancelled() && problem !is SessionCancelledException) {
                val reason = "${problem.javaClass.simpleName}: ${problem.message?.take(160)}"
                candidate.updatePhase(SessionPhase.FAILED, reason)
            }
            entries.remove(id, candidate)
            release(candidate)
            throw problem
        }
    }

    /**
     * 旧同步 REST 兼容入口，Task 4 后移除。保留短 ID 测试/内部调用和 30 秒闲置接管；
     * 真正的准备过程不持管理锁，停止旧会话也不会阻塞其他 ID 的查找和停止。
     */
    @Deprecated("旧同步 REST 兼容，Task4 后移除；新代码使用 createSync/createAsync")
    fun create(id: String, build: (Path) -> Session): Session {
        require(id.matches(LEGACY_ID_REGEX)) { "sessionId 无效" }
        return try {
            @Suppress("DEPRECATION")
            createSyncInternal(id, LEGACY_FINGERPRINT, build = { entry -> build(entry.workDir) }) as? Session
                ?: error("旧同步创建必须返回 Session")
        } catch (full: CapacityException) {
            // 旧实现允许电视异常退出 30 秒后接管；多会话下只停止符合条件的具体条目。
            val replaceable = entries.values.firstOrNull { entry ->
                entry.session?.alive == false || idleFor(entry, clock()) > STALE_MS
            }
            if (replaceable != null) {
                stop(replaceable.id)
                return try {
                    @Suppress("DEPRECATION")
                    createSyncInternal(id, LEGACY_FINGERPRINT, build = { entry -> build(entry.workDir) }) as Session
                } catch (_: CapacityException) {
                    throw BusyException(currentOrNull()?.id ?: replaceable.id)
                }
            }
            throw BusyException(currentOrNull()?.id ?: "")
        }
    }

    /** 真实 Session 的 ffmpeg 结束/失败回调；幂等释放名额，不删除 HLS。 */
    fun onSessionTerminal(entry: SessionEntry) {
        release(entry)
    }

    /** 新 REST 使用的条目查询；条目在 QUEUED/PREPARING 时也可查询。 */
    fun entry(id: String): SessionEntry? = entries[id]

    /** Task 4 可直接使用的别名，避免把旧 find 的 Session? 与新条目查询混淆。 */
    fun findEntry(id: String): SessionEntry? = entries[id]

    /** 旧 HLS/seek/audio 调用面：只返回真实 Session，不改变新条目的可见性。 */
    fun find(id: String): Session? = entries[id]?.session as? Session

    /** 旧 /health 兼容：返回最近访问的真实 Session；Task 4 将移除全局摘要。 */
    fun currentOrNull(): Session? =
        entries.values.mapNotNull { it.session as? Session }
            .maxByOrNull { it.lastAccessMs }

    /** 0 表示不在队列或已经开始；队首为 1，与 TV“前面还有 N 个会话”的文案一致。 */
    fun queuePosition(id: String): Int = entries[id]?.queuePosition ?: 0

    /** 墓碑在 5 分钟保留期内返回 true；过期记录视为不存在，允许 ID 复用。 */
    fun isGone(id: String): Boolean {
        val deletedAt = tombstones[id] ?: return false
        return clock() - deletedAt < TOMBSTONE_TTL_MS
    }

    /** Task 4 的 410 判断别名。 */
    fun gone(id: String): Boolean = isGone(id)

    /** 返回（活跃名额数，排队数）；等待数不包含已取消但尚未物理出队的 ID。 */
    fun healthCounts(): Pair<Int, Int> = synchronized(lock) {
        active to waiting.size
    }

    fun activeCount(): Int = synchronized(lock) { active }

    fun queuedCount(): Int = synchronized(lock) { waiting.size }

    /**
     * 停止任意状态的会话，未知 ID 也留下墓碑。首次停止返回 true，重复停止返回 false；
     * 墓碑时间以第一次 DELETE 为准，重复请求不会延长保留期。
     */
    fun stop(id: String): Boolean {
        val entry: SessionEntry?
        val cancellation: (() -> Unit)?
        val newlyGone: Boolean
        var permitToRelease = false
        synchronized(lock) {
            val nowMs = clock()
            purgeTombstonesLocked(nowMs)
            // 锁内读取并摘除，保证与 create 的“检查墓碑 + 登记”只有一个顺序。
            entry = entries.remove(id)
            waiting.remove(id)
            updateQueuePositionsLocked()
            newlyGone = tombstones.putIfAbsent(id, nowMs) == null
            // 写入后立即执行上限淘汰，确保表大小不会停留在 MAX+1。
            purgeTombstonesLocked(nowMs)
            // 排队项可能仍保存 URL/密钥上下文；摘除后立即释放，启动工厂不会再读取它。
            entry?.startContext = null
            entry?.redactionKeyB64 = null
            // beginCancel 只改内存状态并取出回调，不执行 close/stop，可在短临界区内调用。
            cancellation = entry?.beginCancel()
            permitToRelease = entry?.holdsActivePermit() == true
        }

        // 排队项没有取得活跃名额，绝不能递减 active 或触发错误的下一个会话。
        if (permitToRelease && entry != null) release(entry)
        if (entry != null) dispatchCleanup(entry, cancellation)
        return entry != null || newlyGone
    }

    /**
     * 逐会话空闲回收。COMPLETED/FAILED 只释放名额，HLS 和失败状态仍保留到空闲超时，
     * 避免转码快于观看时提前删掉播放器仍在读取的尾部；STOPPED 残留立即清理。
     */
    fun sweepIdle(nowMs: Long, timeoutMs: Long) {
        synchronized(lock) { purgeTombstonesLocked(nowMs) }
        entries.values.toList().forEach { entry ->
            if (entry.phase == SessionPhase.STOPPED) {
                stop(entry.id)
                return@forEach
            }
            // Task 3 接入正式 onTerminal 前，兼容旧 Session：扫描时发现进程已结束也释放名额。
            if (entry.session?.alive == false) release(entry)
            if (nowMs - lastAccess(entry) > timeoutMs) stop(entry.id)
        }
    }

    /** 清除超过 5 分钟的墓碑，并把总量限制在 [MAX_TOMBSTONES] 内。 */
    fun purgeTombstones(nowMs: Long = clock()) {
        synchronized(lock) { purgeTombstonesLocked(nowMs) }
    }

    /** 关闭执行器并取消全部条目；不等待 ffmpeg，也不在管理锁内删除目录。 */
    fun shutdown() {
        if (!shutdownOnce.compareAndSet(false, true)) return
        val snapshot: List<SessionEntry>
        synchronized(lock) {
            shutdown = true
            waiting.clear()
            snapshot = entries.values.toList()
            entries.clear()
            snapshot.forEach {
                it.startContext = null
                it.redactionKeyB64 = null
            }
            active = 0
        }
        snapshot.forEach { entry ->
            val cancellation = entry.beginCancel()
            // 标记该名额已释放；release 在 shutdown 状态下只更新计数，不调度新会话。
            entry.releasePermitOnce {
                synchronized(lock) { if (active > 0) active-- }
            }
            dispatchCleanup(entry, cancellation)
        }
        workers.shutdownNow()
        // 不调用 shutdownNow：已排队的取消/目录清理仍有机会由守护线程完成。
        cleaner.shutdown()
    }

    /** 所有阻塞式 source.close/ffmpeg.stop 和目录删除都通过此入口离开调用线程与管理锁。 */
    private fun dispatchCleanup(entry: SessionEntry, cancellation: (() -> Unit)?) {
        val task = Runnable {
            runCatching { cancellation?.invoke() }
            runCatching { cleanup(entry) }
        }
        try {
            cleaner.execute(task)
        } catch (_: RejectedExecutionException) {
            // shutdown 与 DELETE 竞争时也要尽力清理；守护兜底线程不阻塞 HTTP 或管理锁。
            Thread(task, "relay-session-cleanup-fallback").apply { isDaemon = true }.start()
        }
    }

    private fun launch(entry: SessionEntry) {
        try {
            workers.execute {
                try {
                    entry.checkActive()
                    entry.updatePhase(SessionPhase.PREPARING)
                    val backend = start(entry)
                    entry.session = backend
                    // stop 可能发生在 start 返回与 session 赋值之间；赋值后必须再次检查并停止。
                    if (entry.isCancelled()) {
                        runCatching { backend.stop() }
                        throw SessionCancelledException()
                    }
                    val status = backend.status()
                    if (!backend.alive) {
                        entry.updatePhase(
                            if (status.failReason != null) SessionPhase.FAILED else SessionPhase.COMPLETED,
                            status.failReason,
                        )
                        release(entry)
                    } else if (entry.phase != SessionPhase.COMPLETED &&
                        entry.phase != SessionPhase.FAILED
                    ) {
                        // onTerminal 可能先于 start 返回；保留终态，不能延迟覆盖为 RUNNING。
                        entry.updatePhase(SessionPhase.RUNNING)
                    }
                } catch (_: SessionCancelledException) {
                    release(entry)
                } catch (problem: Throwable) {
                    if (!entry.isCancelled()) {
                        val reason = "${problem.javaClass.simpleName}: ${problem.message?.take(160)}"
                        // 异步创建已经返回 202，必须保留 FAILED 条目供 GET 查询具体原因；
                        // 名额仍立即释放，条目和部分产物由 DELETE 或逐会话空闲回收清理。
                        entry.updatePhase(SessionPhase.FAILED, reason)
                    }
                    release(entry)
                }
            }
        } catch (rejected: RejectedExecutionException) {
            entry.updatePhase(SessionPhase.FAILED, "RejectedExecutionException: 会话工作线程已关闭")
            release(entry)
        }
    }

    private fun release(entry: SessionEntry) {
        entry.releasePermitOnce {
            var next: SessionEntry? = null
            synchronized(lock) {
                if (active > 0) active--
                // shutdown 已清空注册表和队列；迟到的终态回调不能重新调度会话。
                if (!shutdown) {
                    while (next == null && waiting.isNotEmpty()) {
                        val id = waiting.removeFirst()
                        val candidate = entries[id]
                        if (candidate == null || candidate.isCancelled() || tombstones.containsKey(id)) {
                            candidate?.queuePosition = 0
                            continue
                        }
                        active++
                        candidate.acquirePermit()
                        candidate.queuePosition = 0
                        next = candidate
                    }
                    updateQueuePositionsLocked()
                }
            }
            // 只把启动任务提交到线程池，绝不在锁内执行 start。
            next?.let { launch(it) }
        }
    }

    private fun updateQueuePositionsLocked() {
        var position = 0
        for (id in waiting) {
            val entry = entries[id] ?: continue
            if (entry.isCancelled()) continue
            position++
            entry.queuePosition = position
        }
    }

    private fun purgeTombstonesLocked(nowMs: Long) {
        val iterator = tombstones.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value >= TOMBSTONE_TTL_MS) iterator.remove()
        }
        // 超出上限时循环淘汰最旧记录，防止异常 DELETE 无限增长。
        while (tombstones.size > MAX_TOMBSTONES) {
            val oldest = tombstones.minByOrNull { it.value }?.key ?: break
            tombstones.remove(oldest)
        }
    }

    private fun lastAccess(entry: SessionEntry): Long =
        maxOf(entry.lastAccessMs, entry.session?.lastAccessMs ?: 0L)

    private fun idleFor(entry: SessionEntry, nowMs: Long): Long = nowMs - lastAccess(entry)

    private fun requireValidSessionId(id: String) {
        require(id.matches(SESSION_ID_REGEX)) { "sessionId 无效" }
    }

    companion object {
        /** 新协议 ID：8–64 位字母、数字和连字符，同时保证可安全用作目录名。 */
        private val SESSION_ID_REGEX = Regex("[A-Za-z0-9-]{8,64}")

        /** 旧内部测试曾使用单字符 ID；仍禁止路径分隔符和点，避免越出 workRoot。 */
        private val LEGACY_ID_REGEX = Regex("[A-Za-z0-9-]{1,64}")

        /** 旧同步创建使用固定指纹；新协议必须传入 URL/密钥/编码/质量的真实摘要。 */
        private const val LEGACY_FINGERPRINT = "legacy-sync"

        /** 会话超过该时长无人拉流即视为遗留（电视端异常退出未发 DELETE）；仅旧 create 适配用于允许新会话接管。 */
        const val STALE_MS = 30_000L

        /** 已取消 ID 的墓碑至少保留 5 分钟；重复 DELETE 不续期。 */
        const val TOMBSTONE_TTL_MS = 5 * 60_000L

        /** 墓碑硬上限，超过后淘汰最旧记录。 */
        const val MAX_TOMBSTONES = 1024
    }
}
