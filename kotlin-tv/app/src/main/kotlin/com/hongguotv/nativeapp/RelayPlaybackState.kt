// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 伴机会话阶段；未知新状态按继续等待处理，避免新旧版本叠加时直接中断。 */
internal enum class RelayPhase {
    QUEUED, PREPARING, STARTING, RUNNING, COMPLETED, FAILED, STOPPED, UNKNOWN;

    companion object {
        /** 协议字段缺失或无法识别时归入 UNKNOWN，由调用方决定继续等待。 */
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
    /** 当前 HLS 时间轴 0 对应的集内起始秒；老伴机缺失时按 0。 */
    val startOffsetSec: Double = 0.0,
)

/** 创建会话的结构化结果；调用方必须按 code 区分容量、冲突和老伴机。 */
internal data class RelayCreateResult(
    val code: Int,
    val sessionId: String? = null,
    val hlsUrl: String? = null,
    val phase: RelayPhase = RelayPhase.UNKNOWN,
    val error: String? = null,
)

/** 创建前预生成会话 ID，确保创建请求尚未返回时也能准确停止该会话。 */
internal fun newRelaySessionId(): String =
    UUID.randomUUID().toString().replace("-", "")

/** 排队 120 秒、准备/启动合计 60 秒；RUNNING 后由播放器和性能监测接管。 */
internal class RelayWaitPolicy {
    /** 仅对仍处于排队或准备阶段的会话计算超时，未知和运行状态不主动中断。 */
    fun expired(phase: String, elapsedMs: Long): Boolean = when (phase) {
        "QUEUED" -> elapsedMs >= 120_000
        "PREPARING", "STARTING" -> elapsedMs >= 60_000
        else -> false
    }
}

/** 等待超时：保留伴机会话供同集、同清晰度重试复用，禁止像播放失败那样删除。 */
internal class RelayWaitTimeoutException(message: String) : java.io.IOException(message)

/** 服务端拒绝或已取消本 ID：只清除本端意图，不删除占用、冲突或已失效的会话。 */
internal class RelaySessionRejectedException(message: String) : java.io.IOException(message)

/** 复用的旧会话已终态、不存在或被取消：放弃旧 ID，并允许本轮改用新 ID。 */
internal class RelaySessionInvalidatedException(message: String) : java.io.IOException(message)

/** 超时后允许复用的会话；清晰度使用全局档位，避免换档后绑定错误的转码任务。 */
internal data class ReusableRelayWait(
    val episodeId: String,
    val maxQuality: Int,
    val sessionId: String,
)

/**
 * 复用只允许同一集、同一 maxQuality；切集、退出、换清晰度及实际播放失败后的重建返回 null。
 * 调用方在 null 时停止 currentSessionId，在复用时沿用原 ID。
 */
internal fun selectReusableRelayWait(
    saved: ReusableRelayWait?,
    episodeId: String,
    maxQuality: Int,
): ReusableRelayWait? =
    saved?.takeIf { it.episodeId == episodeId && it.maxQuality == maxQuality }

/** 状态轮询文案：排队位置由服务端给出，准备/启动阶段使用固定中文提示。 */
internal fun relayWaitingText(status: RelaySessionStatus): String = when (status.phase) {
    RelayPhase.QUEUED ->
        if (status.queuePosition > 0) "等待伴机空闲，前面还有 ${status.queuePosition} 个会话"
        else "等待伴机空闲…"
    RelayPhase.PREPARING -> "正在准备伴机转码…"
    RelayPhase.STARTING -> "正在启动伴机转码…"
    else -> "正在等待伴机…"
}

/** 复用查询到终态或会话不存在时必须放弃旧 ID；其余状态继续等待，未知状态安全轮询。 */
internal fun shouldDiscardReusableWait(code: Int, status: RelaySessionStatus?): Boolean =
    code == 404 || code == 410 || status?.phase == RelayPhase.FAILED ||
        status?.phase == RelayPhase.STOPPED

/** 转码速度低于当前倍速并连续采样两次才提示；速度至少 1.0x，避免启动噪声。 */
internal fun relaySpeedWarning(speed: Float, playbackSpeed: Float, consecutiveLow: Int): Boolean =
    speed >= 1.0f && speed < playbackSpeed * 0.9f && consecutiveLow >= 1

/** 伴机状态里的起始秒换算为 HLS 时间轴 0 对应的集内毫秒；非法值按 0。 */
internal fun relayBaseOffsetMsOf(startOffsetSec: Double): Long =
    if (!startOffsetSec.isFinite() || startOffsetSec <= 0.0) 0L
    else (startOffsetSec * 1000.0).toLong()

/** 播放器 HLS 时间轴位置换算为集内绝对位置。 */
internal fun relayEpisodePosition(baseOffsetMs: Long, playerPositionMs: Long): Long =
    baseOffsetMs.coerceAtLeast(0L) + playerPositionMs.coerceAtLeast(0L)

/** 集内绝对位置换算为当前伴机播放器的 HLS 时间轴位置，不早于 0。 */
internal fun relayPlayerPosition(baseOffsetMs: Long, episodePositionMs: Long): Long =
    (episodePositionMs - baseOffsetMs.coerceAtLeast(0L)).coerceAtLeast(0L)

/** 起播锚定的目标相对位置：把请求的集内位置换算到当前会话的 HLS 时间轴。 */
internal fun relayTargetPlayerPosition(baseOffsetMs: Long, requestedEpisodeMs: Long): Long =
    relayPlayerPosition(baseOffsetMs, requestedEpisodeMs)

/** 仅 protocolVersion>=3 且目标位置大于 0 时发送 offsetSec，老伴机保持原请求形态。 */
internal fun relayShouldSendOffset(protocolVersion: Int, positionMs: Long): Boolean =
    protocolVersion >= 3 && positionMs > 0L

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

/** 合并后的伴机设置输入：规范化地址与最终令牌。 */
internal data class RelaySettingsInput(
    val host: String,
    val token: String,
)

/**
 * 合并手机扫码输入与电视当前输入：手机留空字段沿用电视已有值，
 * 返回 null 表示最终地址无效；令牌是否为空由调用方决定如何提示。
 */
internal fun resolveRelaySettingsInput(
    phoneHost: String?,
    phoneToken: String?,
    tvHost: String,
    tvToken: String,
): RelaySettingsInput? {
    val rawHost = phoneHost?.trim().takeUnless { it.isNullOrEmpty() } ?: tvHost.trim()
    val host = RelayClient.normalizeHost(rawHost) ?: return null
    val token = phoneToken?.trim().takeUnless { it.isNullOrEmpty() } ?: tvToken.trim()
    return RelaySettingsInput(host, token)
}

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
    private val pending: MutableMap<String, String> = ConcurrentHashMap(),
) {
    /** 登记待停止会话并异步执行；空地址或空 ID 无法定位伴机，直接忽略。 */
    fun enqueue(host: String, sessionId: String) {
        if (host.isBlank() || sessionId.isBlank()) return
        pending[sessionId] = host
        execute { drain(setOf(sessionId)) }
    }

    /** 重试当前所有待删会话；没有待删项时不向执行线程派发空任务。 */
    fun retryPending() {
        val snapshot = pending.keys.toList()
        if (snapshot.isNotEmpty()) execute { drain(snapshot) }
    }

    /** 供界面和测试确认指定会话是否仍等待成功停止。 */
    fun hasPending(sessionId: String): Boolean = pending.containsKey(sessionId)

    /** 在注入的执行线程中逐个停止；单轮失败不会丢弃待删记录。 */
    private fun drain(ids: Collection<String>) {
        for (id in ids) {
            val host = pending[id] ?: continue
            for (attempt in 0 until maxAttempts) {
                if (stop(host, id)) {
                    // 仅在停止成功后移除，失败、异常或重试耗尽均保留原 endpoint+id。
                    pending.remove(id)
                    break
                }
                if (attempt < maxAttempts - 1) runCatching { sleep(retryDelayMs) }
            }
            // 本轮重试耗尽时保留 pending，供下次 retryPending() 或伴机空闲回收处理。
        }
    }
}
