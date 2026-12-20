// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 伴机交互失败：message 为用户可读文案，经 playbackFailureSummary 原样透出。 */
internal class RelayException(message: String) : java.io.IOException(message)

/** 一次伴机转码会话的接入信息：sessionId/hlsUrl + 用户可见的分辨率标签。 */
internal data class RelayPlayback(
    val sessionId: String,
    val hlsUrl: String,
    val qualityLabel: String,
    /** 当前 HLS 时间轴 0 对应的集内毫秒；老伴机为 0。 */
    val baseOffsetMs: Long = 0L,
)

/** 单会话状态查询结果；404/410/429 等 HTTP 错误码原样保留，网络失败为 0。 */
internal data class RelayStatusResult(
    val code: Int,
    val status: RelaySessionStatus? = null,
    val error: String? = null,
)

/** 伴机设置持久化（独立 SharedPreferences，不与观看偏好混存）。 */
internal class RelayStore(context: Context) {
    private val prefs = context.getSharedPreferences("relay", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    var host: String
        get() = prefs.getString("host", "") ?: ""
        set(value) = prefs.edit().putString("host", value).apply()

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) = prefs.edit().putString("token", value).apply()
}

/**
 * 果映伴机客户端：健康检查、会话创建/状态查询/seek/停止。健康检查网络异常返回 null，
 * 创建和状态查询以 code=0 表示网络失败，seek/stop 返回 false，由调用方决定降级或等待。
 * 伴机端协议见 relay/ 模块（零登录态，TV 传 stream info）。
 * 令牌非空时自动附加 X-Relay-Token 头；401 的状态码和服务端文案由创建/状态结果保留。
 */
internal class RelayClient(
    private val http: OkHttpClient,
    private val host: String,
    private val token: String = "",
) {
    private val json = "application/json; charset=utf-8".toMediaType()

    /** 带默认端口补全的规范化地址；不合法返回 null（交由调用方提示）。 */
    companion object {
        const val DEFAULT_PORT = 46521
        private val SHAPE = Regex("^([A-Za-z0-9.\\-]+):(\\d{2,5})$")

        fun normalizeHost(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val candidate =
                if (trimmed.contains(':')) trimmed
                else "$trimmed:$DEFAULT_PORT"
            val match = SHAPE.matchEntire(candidate) ?: return null
            val port = match.groupValues[2].toIntOrNull() ?: return null
            if (port !in 1024..65535) return null
            return candidate
        }
    }

    private fun request(path: String, method: String = "GET", body: JSONObject? = null): Request {
        val builder = Request.Builder().url("http://$host$path")
        if (token.isNotBlank()) builder.header("X-Relay-Token", token)
        when {
            body != null -> builder.post(body.toString().toRequestBody(json))
            method == "DELETE" -> builder.delete()
        }
        return builder.build()
    }

    private fun send(path: String, method: String = "GET", body: JSONObject? = null): JSONObject? =
        try {
            http.newCall(request(path, method, body)).execute().use { response ->
                if (!response.isSuccessful) {
                    android.util.Log.w(
                        "HongguoTV",
                        "relay $method $path → HTTP ${response.code}",
                    )
                    return null
                }
                responseJson(response.body?.string())
            }
        } catch (problem: Exception) {
            // 伴机探测失败原因必须可诊断：超时/拒绝/网段问题在日志里一眼可分。
            android.util.Log.w("HongguoTV", "relay $method $path → ${problem.javaClass.simpleName}: ${problem.message?.take(120)}")
            null
        }

    /** 空白或非 JSON 响应统一按无正文处理，避免错误页导致轮询线程异常。 */
    private fun responseJson(text: String?): JSONObject? =
        text?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** 可选字符串缺失、NULL 或空白时返回 null，避免把 "null" 当成真实错误文案。 */
    private fun JSONObject.optNonBlankString(name: String): String? =
        if (has(name) && !isNull(name)) optString(name).takeIf(String::isNotBlank) else null

    /** 状态字段使用 optDouble 兼容数字字符串；缺失速度保持 NaN，由性能监测忽略。 */
    private fun JSONObject.toRelaySessionStatus(): RelaySessionStatus =
        RelaySessionStatus(
            phase = RelayPhase.parse(optNonBlankString("state")),
            ready = optBoolean("ready", false),
            queuePosition = optDouble("queuePosition", 0.0).toInt(),
            preparedBytes = optDouble("preparedBytes", 0.0).toLong(),
            totalBytes = optDouble("totalBytes", 0.0).toLong(),
            speed = optDouble("speed", Double.NaN),
            failReason = optNonBlankString("failReason"),
            startOffsetSec = optDouble("startOffsetSec", 0.0),
        )

    /** GET /health：null = 不可达。 */
    fun health(): JSONObject? = send("/health")

    /**
     * POST /session：创建同步或异步转码会话。
     * 200 为老伴机同步就绪，202 为新伴机已受理；409/410/429 等错误码和 error 原文保留给
     * 调用方区分。任何冲突都不自动 DELETE 其他会话。会话创建含伴机侧取流（文件模式含整集
     * 下载）与采样表扫描，同步创建超时放宽到 20s（正常秒级）。
     */
    fun createSession(
        videoUrl: String,
        keyB64: String?,
        quality: String,
        codec: String,
        sessionId: String? = null,
        async: Boolean = false,
        offsetSec: Double? = null,
    ): RelayCreateResult {
        val payload = JSONObject().put("url", videoUrl).put("quality", quality).put("codec", codec)
        if (keyB64 != null) payload.put("keyB64", keyB64)
        // 老伴机不识别新字段时保持原请求形态；显式 async=false 也不发送该字段。
        if (!sessionId.isNullOrBlank()) payload.put("sessionId", sessionId)
        if (async) payload.put("async", true)
        if (offsetSec != null) payload.put("offsetSec", offsetSec)
        val longCall = http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()

        return try {
            longCall.newCall(request("/session", body = payload)).execute().use { response ->
                val body = responseJson(response.body?.string())
                val code = response.code
                if (code !in 200..299) {
                    android.util.Log.w("HongguoTV", "relay POST /session → HTTP $code")
                    return RelayCreateResult(
                        code = code,
                        sessionId = body?.optNonBlankString("sessionId"),
                        phase = RelayPhase.parse(body?.optString("state")),
                        error = body?.optNonBlankString("error"),
                    )
                }
                if (body == null) {
                    android.util.Log.w("HongguoTV", "relay POST /session → HTTP $code 缺少 JSON")
                    return RelayCreateResult(code = code, error = "伴机返回了无法识别的创建响应")
                }
                val createdId = body.optNonBlankString("sessionId")
                val hlsUrl = body.optNonBlankString("hlsUrl")
                if (createdId == null || hlsUrl == null) {
                    RelayCreateResult(
                        code = code,
                        sessionId = createdId,
                        phase = RelayPhase.parse(body.optString("state")),
                        error = "伴机会话响应缺少 sessionId 或 hlsUrl",
                    )
                } else {
                    RelayCreateResult(
                        code = code,
                        sessionId = createdId,
                        hlsUrl = hlsUrl,
                        phase = RelayPhase.parse(body.optString("state")),
                    )
                }
            }
        } catch (problem: Exception) {
            // 网络异常与协议错误分开：code=0 供 Task6 做有限退避，不丢失异常诊断日志。
            android.util.Log.w(
                "HongguoTV",
                "relay POST /session → ${problem.javaClass.simpleName}: ${problem.message?.take(120)}",
            )
            RelayCreateResult(code = 0)
        }
    }

    /** GET /session/{id}：解析当前会话阶段与进度；未知状态由 RelayPhase 归为 UNKNOWN。 */
    fun sessionStatus(sessionId: String): RelayStatusResult =
        try {
            http.newCall(request("/session/$sessionId")).execute().use { response ->
                val code = response.code
                val body = responseJson(response.body?.string())
                if (code != 200 || body == null) {
                    if (code != 404 && code != 410) {
                        android.util.Log.w("HongguoTV", "relay GET /session/$sessionId → HTTP $code")
                    }
                    RelayStatusResult(
                        code = code,
                        error = body?.optNonBlankString("error"),
                    )
                } else {
                    RelayStatusResult(code = code, status = body.toRelaySessionStatus())
                }
            }
        } catch (problem: Exception) {
            android.util.Log.w(
                "HongguoTV",
                "relay GET /session/$sessionId → ${problem.javaClass.simpleName}: ${problem.message?.take(120)}",
            )
            RelayStatusResult(code = 0)
        }

    fun seek(sessionId: String, offsetSec: Double): Boolean =
        runCatching {
            http.newCall(
                    request(
                        "/session/$sessionId/seek",
                        body = JSONObject().put("offsetSec", offsetSec),
                    ),
                )
                .execute()
                .use { it.isSuccessful }
        }.getOrDefault(false)

    fun stop(sessionId: String): Boolean =
        runCatching {
            http.newCall(request("/session/$sessionId", method = "DELETE"))
                .execute()
                .use { it.isSuccessful }
        }.getOrDefault(false)
}
