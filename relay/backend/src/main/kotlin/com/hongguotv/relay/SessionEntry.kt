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
    /** 当前 HLS 时间轴 0 对应的集内起始秒（已按关键帧吸附）；用于 TV 进度换算。 */
    val startOffsetSec: Double = 0.0,
)

/**
 * 管理器所需的最小会话后端抽象。真实 [Session] 与测试假类分别实现，
 * 使名额、队列和回收逻辑不依赖 ffmpeg，也不会在管理锁内等待进程退出。
 */
interface SessionBackend {
    val id: String
    val alive: Boolean
    val workDir: Path
    val lastAccessMs: Long
    fun touch()
    fun stop()
    fun seek(offsetSec: Double): Boolean
    fun status(): SessionBackendStatus
}

/**
 * 一个 TV 播放意图对应的完整会话。session 在采样表解析并构造成功后才赋值；
 * 此前用 cancelAction 关闭正在进行的取流，解决“创建响应未返回就切集”的孤儿下载。
 *
 * 取消动作可能分别来自视频源和音频源，因此使用列表而不是单个回调；
 * 动作列表只在专用锁内增删，真正的 close/stop 均在锁外执行。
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

    /**
     * 排队/准备前的取流上下文（RelayServer 的 StartRequest），随条目一起原子登记；
     * 启动工厂读取后立即清空，避免服务器另存 ID Map 造成同 ID 并发覆盖或误删。
     */
    @Volatile
    internal var startContext: Any? = null

    /** 仅用于运行期 failReason 精确替换 keyB64；DELETE/shutdown 时随条目一起清空。 */
    @Volatile
    internal var redactionKeyB64: String? = null

    private val cancelled = AtomicBoolean(false)
    private val permitAcquired = AtomicBoolean(false)
    private val permitReleased = AtomicBoolean(false)
    private val cancelActions = mutableListOf<() -> Unit>()
    private val cancelActionLock = Any()
    private val phaseLock = Any()
    private val touchGuard = ThreadLocal<Boolean>()

    fun isCancelled(): Boolean = cancelled.get()

    fun checkActive() {
        if (cancelled.get()) throw SessionCancelledException()
    }

    /**
     * 异步创建线程更新阶段；DELETE 已设置 STOPPED 后，迟到的准备/启动结果不能覆盖它。
     * 公开 phase 仍供状态快照读取，Task 3/4 的终止回调也应通过本方法更新终态。
     */
    fun updatePhase(newPhase: SessionPhase, reason: String? = null) {
        synchronized(phaseLock) {
            if (phase == SessionPhase.STOPPED && newPhase != SessionPhase.STOPPED) return
            // 极短 ffmpeg 可能在 start 返回前已通知 COMPLETED/FAILED；
            // 启动线程迟到的 RUNNING 不能在锁外检查后覆盖终态。DELETE 仍可写入 STOPPED。
            if ((phase == SessionPhase.COMPLETED || phase == SessionPhase.FAILED) &&
                newPhase == SessionPhase.RUNNING
            ) {
                return
            }
            if (cancelled.get() && newPhase != SessionPhase.STOPPED) return
            phase = newPhase
            if (reason != null) failReason = reason
        }
    }

    /** 注册创建中的取消动作；支持分别关闭视频源和音频源，DELETE 先到时立即执行。 */
    fun attachCancel(action: () -> Unit) {
        val runNow = synchronized(cancelActionLock) {
            if (cancelled.get()) {
                true
            } else {
                cancelActions += action
                false
            }
        }
        // 已取消时不能在 cancelActionLock 内执行回调，避免 close 反向等待管理器。
        if (runNow) runCatching { action() }
    }

    /** 取消并执行关闭动作；调用方应放在管理锁和 HTTP 请求线程之外。 */
    fun cancel() {
        val actions = markCancelled() ?: return
        runCancellation(actions)
    }

    /**
     * 先以原子操作进入 STOPPED 并取出关闭动作。管理器据此可先幂等释放名额，
     * 再在锁外执行可能阻塞的取流关闭和 ffmpeg 停止。
     */
    fun beginCancel(): (() -> Unit)? {
        val actions = markCancelled() ?: return null
        return { runCancellation(actions) }
    }

    private fun markCancelled(): List<() -> Unit>? {
        if (!cancelled.compareAndSet(false, true)) return null
        synchronized(phaseLock) {
            phase = SessionPhase.STOPPED
            failReason = null
            queuePosition = 0
        }
        return synchronized(cancelActionLock) {
            cancelActions.toList().also { cancelActions.clear() }
        }
    }

    private fun runCancellation(actions: List<() -> Unit>) {
        actions.forEach { runCatching { it() } }
        // start() 与取消存在竞争：若 session 尚未赋值，创建线程会在赋值后再次检查并 stop。
        session?.let { runCatching { it.stop() } }
    }

    /** 只有真正取得过活跃名额的条目才能调用 [releasePermitOnce] 释放。 */
    fun acquirePermit() {
        permitAcquired.set(true)
    }

    /** 终态、创建失败和 DELETE 可能竞争；CAS 保证活跃名额最多释放一次。 */
    fun releasePermitOnce(release: () -> Unit) {
        if (permitAcquired.get() && permitReleased.compareAndSet(false, true)) release()
    }

    /** 供空闲回收判断名额状态，排队项即使被 DELETE 也不会误减 active。 */
    fun holdsActivePermit(): Boolean = permitAcquired.get() && !permitReleased.get()

    /** 状态查询、HLS/音频读取和 seek 都只刷新当前会话，不影响其他会话。 */
    fun touch(nowMs: Long = System.currentTimeMillis()) {
        // 测试假后端可能把 touch() 委托回 entry.touch()；重入时必须立即返回，
        // 既避免无限递归，也不能用嵌套调用的当前时间覆盖外层指定的测试时间。
        if (touchGuard.get() == true) return
        lastAccessMs = nowMs
        touchGuard.set(true)
        try {
            session?.touch()
        } finally {
            touchGuard.remove()
        }
    }
}

/** 创建中或准备中收到 DELETE；由创建工作线程识别并静默结束，不覆盖 STOPPED 状态。 */
class SessionCancelledException : RuntimeException("会话已取消")
