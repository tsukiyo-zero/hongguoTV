// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 首页试播伴机兜底网关：解析伴机配置与档位、创建并等待会话、异步停止会话。
// 仅由前台试播兜底调用，语义与正式播放的伴机规则保持一致，避免协议或选档漂移。

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.RelayGeometry
import com.hongguotv.core.RelaySourcePicker
import com.hongguotv.core.Rendition
import com.hongguotv.core.RequestScope
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** 伴机试播会话结果：HLS 地址、会话标识与停止所需的端点/令牌。 */
internal data class RelayTrialPlayback(
    val sessionId: String,
    val host: String,
    val hlsUrl: String,
    val qualityLabel: String,
    val token: String,
)

/** 首页试播使用的伴机网关；测试可注入假实现验证不跳过、不泄漏会话。 */
internal interface TrialRelayGateway {
    /** 当前是否允许创建伴机会话（以伴机开关为准）。 */
    fun enabled(): Boolean

    /** 为指定集创建并等待伴机会话就绪；取消、拒绝或超时抛异常。 */
    fun open(
        repository: ContentRepository,
        episodeId: String,
        onWaiting: (String) -> Unit,
    ): RelayTrialPlayback

    /** 异步停止会话；失败由内部停止队列保留重试。 */
    fun stop(host: String, sessionId: String)

    /** 页面关闭时释放本地线程资源；不打断已登记停止任务。默认 no-op。 */
    fun close() {}
}

/**
 * 默认伴机试播网关：健康检查与选档复用 [RelaySourcePicker] / [RelayGeometry]，
 * 会话创建遵循 protocolVersion>=2 的预生成 ID + 异步轮询协议，老伴机保持同步 200 协议。
 * 停止请求走 [RelayStopQueue]，失败重试后保留至伴机空闲回收。
 */
internal class DefaultTrialRelayGateway(
    private val store: RelayStore,
    private val http: OkHttpClient = defaultRelayHttp(),
    private val sleep: (Long) -> Unit = Thread::sleep,
) : TrialRelayGateway {
    companion object {
        /** 与正式播放一致的伴机短超时，避免试播准备期长时间卡住遥控器。 */
        fun defaultRelayHttp(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
    }

    // 删除任务使用守护单线程；关闭后迟到的创建成功由临时守护线程执行，不能丢弃待删记录。
    private val stopWorker =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "trial-relay-stop").apply { isDaemon = true }
        }
    private val stopQueue =
        RelayStopQueue(
            execute = { task ->
                try {
                    stopWorker.execute(task)
                } catch (_: RejectedExecutionException) {
                    Thread(task, "trial-relay-stop-late").apply { isDaemon = true }.start()
                }
            },
            stop = { host, id -> RelayClient(http, host, store.token).stop(id) },
            sleep = sleep,
        )

    private data class Target(
        val host: String,
        val client: RelayClient,
        val newProtocol: Boolean,
        val pick: Rendition,
        val label: String,
    )

    override fun enabled(): Boolean = store.enabled

    override fun stop(host: String, sessionId: String) {
        stopQueue.enqueue(host, sessionId)
    }

    override fun close() {
        // shutdown 允许已排队的停止任务继续执行；后续迟到登记走 RejectedExecutionException 兜底分支。
        stopWorker.shutdown()
    }

    /** 解析伴机地址、健康状态、能力与可转码档位；规则与正式播放 relayTarget 对齐。 */
    private fun resolveTarget(repository: ContentRepository, episodeId: String): Target {
        val host = store.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(http, host, store.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        val protocolVersion = health.optInt("protocolVersion", 0)
        val newProtocol = protocolVersion >= 2
        val caps =
            health.optJSONArray("caps")?.let { json ->
                (0 until json.length()).mapNotNull { json.optString(it).takeIf(String::isNotEmpty) }
            }
        // bytevc2 最高档优先，否则回退 ladder 最高档；raw 保留 bytevc2 原始档位供伴机转码。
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
                val sourceW = pick.width ?: 0
                val sourceH = pick.height ?: 0
                val output = RelayGeometry.outputSize(sourceW, sourceH)
                when {
                    output != null -> append(" · 输出 ${output.width}×${output.height}")
                    sourceH > 0 && sourceW > 0 -> append(" · 输出 $sourceW×$sourceH")
                }
            }
        return Target(host, client, newProtocol, pick, label)
    }

    override fun open(
        repository: ContentRepository,
        episodeId: String,
        onWaiting: (String) -> Unit,
    ): RelayTrialPlayback {
        if (!store.enabled) throw RelayException("伴机未启用")
        val target = resolveTarget(repository, episodeId)
        val requestId = newRelaySessionId()
        val keyB64 =
            target.pick.key?.let {
                android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
            }
        RequestScope.ensureActive()
        onWaiting("正在由伴机转码…")
        val created =
            target.client.createSession(
                target.pick.url,
                keyB64,
                if (target.pick.quality > 0) "${target.pick.quality}P" else "自动",
                target.pick.codec,
                // 新伴机预生成 ID，创建请求返回前取消也能按 ID 停止迟到会话；老伴机保持原请求形态。
                sessionId = if (target.newProtocol) requestId else null,
                async = target.newProtocol,
            )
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
        // 创建期间被取消：已成功受理的会话必须立即停止，不能把迟到会话留给伴机占用。
        if (runCatching { RequestScope.ensureActive() }.isFailure) {
            stop(target.host, sessionId)
            throw InterruptedIOException("伴机会话请求已取消")
        }
        if (created.code == 200 && !target.newProtocol) {
            // 老伴机同步创建即就绪，不进入状态轮询。
            return RelayTrialPlayback(sessionId, target.host, hlsUrl, target.label, store.token)
        }
        try {
            awaitReady(target.client, sessionId, onWaiting)
            RequestScope.ensureActive()
            return RelayTrialPlayback(sessionId, target.host, hlsUrl, target.label, store.token)
        } catch (problem: Exception) {
            // 除服务端明确拒绝/已失效外，失败或取消后都异步停止本端会话，停止失败由队列重试。
            if (problem !is RelaySessionRejectedException &&
                problem !is RelaySessionInvalidatedException
            ) {
                stop(target.host, sessionId)
            }
            throw problem
        }
    }

    /**
     * 每秒查询本端会话：排队 120 秒，PREPARING/STARTING 共用 60 秒。
     * 网络错误连续 5 次后终止；取消通过 RequestScope 与线程中断感知。
     */
    private fun awaitReady(
        client: RelayClient,
        sessionId: String,
        onWaiting: (String) -> Unit,
    ) {
        val policy = RelayWaitPolicy()
        val waitStartedAt = android.os.SystemClock.elapsedRealtime()
        var preparingSince: Long? = null
        var consecutiveNetworkErrors = 0
        while (true) {
            RequestScope.ensureActive()
            val result = client.sessionStatus(sessionId)
            RequestScope.ensureActive()
            val status = result.status
            if (status == null) {
                when (result.code) {
                    401 ->
                        throw RelaySessionRejectedException(
                            result.error ?: "伴机令牌不匹配，请在播放设置核对令牌",
                        )
                    404, 410 -> throw RelaySessionInvalidatedException("伴机会话已失效，请重新重试")
                    in 500..599, 0 -> {
                        consecutiveNetworkErrors++
                        if (consecutiveNetworkErrors >= 5)
                            throw RelayException("伴机状态查询连续失败，请检查伴机网络后重试")
                    }
                    else -> throw RelayException("伴机会话状态查询失败（HTTP ${result.code}）")
                }
            } else {
                consecutiveNetworkErrors = 0
                if (status.phase == RelayPhase.FAILED) {
                    throw RelayException("伴机转码失败：${status.failReason ?: "未知错误"}")
                }
                if (status.phase == RelayPhase.STOPPED) {
                    throw RelayException("伴机会话已停止，请重新重试")
                }
                // ready 是起播唯一依据；RUNNING 但未就绪继续等待。
                if (status.ready) return
                val now = android.os.SystemClock.elapsedRealtime()
                when (status.phase) {
                    RelayPhase.QUEUED -> {
                        if (policy.expired("QUEUED", now - waitStartedAt))
                            throw RelayWaitTimeoutException("伴机排队等待超时，请稍后重试")
                    }
                    RelayPhase.PREPARING, RelayPhase.STARTING -> {
                        // 两个阶段之间切换不重新计时，合计准备窗口最多 60 秒。
                        val started = preparingSince ?: now.also { preparingSince = it }
                        if (policy.expired(status.phase.name, now - started))
                            throw RelayWaitTimeoutException("伴机准备或启动超时，请稍后重试")
                    }
                    else -> Unit
                }
                onWaiting(relayWaitingText(status))
            }
            val delayMs =
                if (status == null) minOf(5_000L, 1_000L * consecutiveNetworkErrors) else 1_000L
            try {
                sleep(delayMs.coerceAtLeast(200L))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("伴机会话等待已取消")
            }
        }
    }
}
