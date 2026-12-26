// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/** 仅在调试界面使用。只保留当前步骤的计数和枚举，不接收号码、验证码、请求头或地址。 */
class PhoneDiagnostics(number: PhoneRegions.Number) {
    enum class Step(val label: String) {
        REGISTER("设备初始化"), SEND("发码"), VERIFY("验码"), PROFILE("读取资料"), SAVE("保存登录状态")
    }

    private val area = PhoneRegions.all.single { it == number.region }.code
    private val digitCount = number.digits.length
    private var step = Step.SEND
    private var registrationRequests: Int? = null
    private var calls = 0
    private val exchanges = AtomicInteger()
    private var http = 0
    private var business: Int? = null
    private var delay = 0
    private var challenge = false
    private var malformed = false
    private var started = System.nanoTime()

    fun begin(next: Step) {
        registrationRequests = if (step == Step.REGISTER && next == Step.SEND) exchanges.get() else null
        step = next
        calls = 0
        exchanges.set(0)
        started = System.nanoTime()
        resetResponse()
    }

    private fun resetResponse() {
        http = 0
        business = null
        delay = 0
        challenge = false
        malformed = false
    }

    internal fun callStarted() {
        calls++
        resetResponse()
    }

    internal fun networkRequest() { exchanges.incrementAndGet() }
    internal fun response(code: Int) { http = code }

    internal fun parsed(reply: JSONObject?) {
        val data = reply?.optJSONObject("data")
        malformed = reply == null || (!reply.has("message") && data == null)
        business = reply?.let { InternationalSms.status(it, data ?: JSONObject()) }
            ?.takeIf { it in 1..99999 || (it == 0 && data?.has("error_code") == true) }
        delay = data?.optInt("retry_time", 0)?.takeIf { it > 0 } ?: 0
        challenge = reply?.has("verify_center_decision_conf") == true ||
            (data != null && (data.has("verify_center_decision_conf") || InternationalSms.needsVerification(data)))
    }

    fun report(error: Throwable?): String {
        val result = when {
            error is java.net.UnknownHostException -> "域名解析失败"
            error is java.net.SocketTimeoutException -> "超时"
            error is javax.net.ssl.SSLException -> "安全连接失败"
            error is EmptyAccountResponseException -> "空响应"
            http >= 400 -> "HTTP 错误"
            error is java.io.IOException -> "网络或读取失败"
            malformed -> "响应格式异常"
            challenge -> "需要安全验证"
            error == null -> "成功"
            business in PhoneLogin.limitedCodes -> "请求受限"
            business == 2301 -> "地区注册受限"
            else -> "未完成"
        }
        return buildString {
            append("短信诊断 D3 · +$area · 本地号码 $digitCount 位\n")
            append("${step.label} · $result · ${(System.nanoTime() - started) / 1000000} ms")
            registrationRequests?.let { append("\n设备初始化已完成 · 网络请求 $it 次") }
            if (step == Step.REGISTER) append("\n初始化调用 $calls 次 · 网络请求 ${exchanges.get()} 次")
            if (step == Step.SEND || step == Step.VERIFY) {
                append("\n本步调用 $calls 次 · 网络请求 ${exchanges.get()} 次")
                append("\n末次 HTTP ${http.takeIf { it > 0 } ?: "—"} · 业务码 ${business ?: "—"}")
                append("\n额外验证提示：${if (challenge) "有" else "未检测到"}")
                if (step == Step.SEND || error != null) {
                    val wait = (error as? PhoneLogin.Failure)?.retrySeconds ?: 0
                    when {
                        delay > 0 -> append("\n服务端等待 $delay 秒")
                        wait > 0 -> append("\n本地等待 $wait 秒（服务端未指定）")
                    }
                }
            }
        }
    }
}
