// Adapted 2026-10-21 from charlie901208/HGTV feat/phone-login (GPL-3.0-only).
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** 每次发送验证码都使用独立的登录状态，验码期间沿用同一次请求的会话。 */
class PhoneLogin(http: OkHttpClient, val diagnostics: PhoneDiagnostics? = null) {
    private val http = if (diagnostics == null) http else http.newBuilder()
        .addNetworkInterceptor { chain ->
            diagnostics.networkRequest()
            chain.proceed(chain.request())
        }.build()

    var deviceId = ""
    var installId = ""
    var mobile = ""
    var ticket = ""
    var type = LOGIN_CODE_TYPE
    private var expired = false
    private var registered: DeviceRegister.Registered? = null
    private val international get() = mobile.startsWith("+") && !mobile.startsWith("+86 ")
    val cookies = linkedMapOf<String, String>()
    /** Compatibility field; authentication responses are never retained here. */
    val trace = mutableListOf<String>()

    /** 平台拒绝时的可读原因，界面直接显示 [message]。 */
    class Failure(message: String, val errorCode: Int? = null, val canRetryCode: Boolean = false, val retrySeconds: Int = 0) :
        Exception(message)

    /** [maskedMobile] 是平台回显的打码号码（如 `+886******23`）。 */
    data class Sent(val maskedMobile: String, val retrySeconds: Int)

    private val pending = linkedMapOf<String, okhttp3.Cookie>()

    private fun clearInternational() {
        registered = null
        pending.clear()
        cookies.clear()
        ticket = ""
        expired = true
    }

    fun send(mobile: String): Sent {
        clearInternational()
        diagnostics?.begin(PhoneDiagnostics.Step.SEND)
        if (mobile.startsWith("+") && !mobile.startsWith("+86 ")) return sendInternational(mobile)
        // 官方 App 的短信登录不注册新设备：它直接用设备表里的固定 device_id/iid，且不携带
        // 注册 cookie。实测新注册设备 + query 带 device_id 会被 passport 判 `2046`。
        deviceId = VendorConstants.device.getValue("device_id")
        installId = VendorConstants.device.getValue("iid")
        cookies.clear()
        expired = false
        this.mobile = mobile
        val reply =
            call(
                "/passport/mobile/send_code/v1/",
                mapOf("mobile" to mobile, "type" to type),
                form = false,
            )
        val data = reply.optJSONObject("data") ?: JSONObject()
        // 风控要求滑块验证：电视上没法做，也不去绕它。
        if (data.has("verify_center_decision_conf"))
            throw Failure("平台要求先完成滑块验证，当前电视登录流程不支持，尚未完成登录。")
        if (reply.optString("message") != "success") {
            val error = data.optInt("error_code")
            val reason = when (error) {
                7 -> "请求受限，请稍后再试（错误码 7）"
                2301 -> "当前地区暂不支持注册，可尝试扫码登录（错误码 2301）"
                else -> describe(data) ?: "验证码发送失败（错误码 $error）"
            }
            val delay = retryDelay(data, error)
            throw Failure(reason, error, retrySeconds = delay)
        }
        ticket = data.optString("mobile_ticket")
        return Sent(data.optString("mobile").takeIf { it.contains('*') } ?: "****" + mobile.takeLast(2), retryDelay(data, null))
    }

    fun verify(code: String): AccountCredentials {
        if (expired) throw Failure("本次登录会话已失效，请重新获取验证码", 1)
        check(deviceId.isNotEmpty()) { "请先发送验证码" }
        if (international) {
            diagnostics?.begin(PhoneDiagnostics.Step.VERIFY)
            return try {
                verifyInternational(code).also { clearInternational() }
            } catch (failure: Failure) {
                if (!failure.canRetryCode) clearInternational()
                throw failure
            }
        }
        var params =
            mapOf("mobile" to mobile, "code" to code, "type" to type, "mobile_ticket" to ticket)
        val failures = mutableListOf<Failure>()
        for ((path, form) in VERIFY_ATTEMPTS) {
            val reply = call(path, params, form)
            if (cookies.containsKey("sessionid")) break
            val data = reply.optJSONObject("data")
            // 平台会在每次尝试后下发新的 mobile_ticket，后续端点沿用最新值。
            data?.optString("mobile_ticket")?.takeIf(String::isNotBlank)?.let { fresh ->
                ticket = fresh
                params = params + ("mobile_ticket" to fresh)
            }
            val errorCode = data?.optInt("error_code", 0) ?: 0
            when {
                // 1 = 会话过期：这条端点不适用于「未登录换验证码」，继续试下一条。
                errorCode == 0 || errorCode == 1 -> {
                    if (errorCode == 1) failures += Failure("会话过期，请重新登录（错误码 1）", 1)
                    continue
                }
                // 1203 = 错误次数过多或验证码过期：本次会话作废，继续提交只会更糟。
                errorCode == 1203 -> {
                    expired = true
                    cookies.clear()
                    ticket = ""
                    throw Failure(
                        describe(data) ?: "错误次数过多或验证码过期，请重新获取验证码（错误码 $errorCode）",
                        errorCode,
                    )
                }
                else ->
                    throw Failure(
                        describe(data) ?: "验证码校验失败（错误码 $errorCode）",
                        errorCode,
                        errorCode == 1102,
                    )
            }
        }
        if (!cookies.containsKey("sessionid")) {
            throw failures.firstOrNull()
                ?: Failure("登录没有成功，平台没有下发登录态")
        }
        val header = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
        return AccountCredentialsParser.parseHeader(header)
            .copy(
                deviceId = deviceId,
                installId = installId,
                device = mapOf("device_id" to deviceId, "iid" to installId),
            )
    }

    /** 境外号码（+区号 号码）走独立国际短信通道。 */
    private fun sendInternational(mobile: String): Sent {
        diagnostics?.begin(PhoneDiagnostics.Step.REGISTER)
        diagnostics?.callStarted()
        val reg = CloudAccountClient(http).registerDevice()
            ?: throw Failure("登录设备注册失败，请稍后重试")
        diagnostics?.begin(PhoneDiagnostics.Step.SEND)
        deviceId = reg.deviceId
        installId = reg.installId
        cookies.clear()
        this.mobile = mobile
        val request = InternationalSms.request(
            InternationalSms.BASE.resolve("/passport/mobile/send_code/v1/")!!,
            reg,
            mobile,
            null,
            System.currentTimeMillis(),
        )
        val (reply, received) = executeAuth(request)
        val data = reply.optJSONObject("data") ?: JSONObject()
        if (data.has("verify_center_decision_conf") || reply.has("verify_center_decision_conf") ||
            InternationalSms.needsVerification(data)
        ) throw Failure("平台要求额外验证，当前电视登录流程不支持，尚未完成登录。")
        val status = InternationalSms.status(reply, data)
            ?: throw Failure("登录服务返回格式异常，请稍后重试")
        if (reply.optString("message") != "success" || status != 0) {
            val reason = when (status) {
                7, 1106, 1107 -> "请求受限，请稍后再试（错误码 $status）"
                2301 -> "当前地区暂不支持注册，可尝试扫码登录（错误码 2301）"
                else -> "验证码发送失败（错误码 $status）"
            }
            val delay = retryDelay(data, status)
            throw Failure(reason, status, retrySeconds = delay)
        }
        // 发码响应不能证明已登录，仅暂存非登录态的辅助字段。
        for (cookie in received) {
            if (cookie.name !in sessionNames) pending[cookie.name] = cookie
        }
        registered = reg
        expired = false
        val retry = retryDelay(data, null)
        return Sent(data.optString("mobile").takeIf { it.contains('*') } ?: "****" + mobile.takeLast(2), retry)
    }

    private fun verifyInternational(code: String): AccountCredentials {
        val reg = registered ?: throw Failure("请先获取验证码")
        if (!code.matches(Regex("[0-9]{4,8}"))) throw Failure("请输入 4—8 位验证码", canRetryCode = true)
        val request = InternationalSms.request(
            InternationalSms.BASE.resolve("/passport/mobile/sms_login/")!!,
            reg,
            mobile,
            code,
            System.currentTimeMillis(),
        )
        val (reply, received) = executeAuth(request)
        val data = reply.optJSONObject("data") ?: JSONObject()
        if (data.has("verify_center_decision_conf") || reply.has("verify_center_decision_conf") ||
            InternationalSms.needsVerification(data)
        ) throw Failure("红果要求额外验证，本次登录未完成", 1105)
        val status = InternationalSms.status(reply, data)
            ?: throw Failure("登录服务返回格式异常，请稍后重试")
        val ok = reply.optString("message") == "success" && status == 0 && reply.optJSONObject("data") != null
        if (!ok) {
            when (status) {
                1102, 1202 -> throw Failure("验证码有误，请检查后重新输入", status, canRetryCode = true)
                1, 1103, 1104 -> throw Failure("验证码已失效，请重新获取后再试", status)
                1203 -> throw Failure("错误次数过多或验证码已过期，请重新获取验证码（错误码 $status）", status)
                7, 1106, 1107 -> throw Failure("请求过于频繁，请稍后再试（错误码 $status）",
                    status, retrySeconds = retryDelay(data, status))
                else -> throw Failure("手机号登录失败，请稍后重试（错误码 $status）", status)
            }
        }
        // 只合并成功响应。后出现的同名字段覆盖旧值，空值或过期值视为删除。
        for (cookie in received) pending[cookie.name] = cookie
        val now = System.currentTimeMillis()
        val valid = pending.values.filter { it.expiresAt > now && it.value.isNotBlank() }
        if (valid.none { it.name in sessionNames }) {
            throw Failure("登录没有成功，平台没有下发登录态")
        }
        val header = valid.joinToString("; ") { "${it.name}=${it.value}" }
        return AccountCredentialsParser.parseHeader(header).copy(
            deviceId = deviceId,
            installId = installId,
            device = mapOf("device_id" to deviceId, "iid" to installId),
        )
    }

    private fun executeAuth(request: Request): Pair<JSONObject, List<okhttp3.Cookie>> {
        diagnostics?.callStarted()
        return http.newCall(request).execute().use { response ->
            diagnostics?.response(response.code)
            val text = cloudResponse(response)
            val parsed = runCatching { JSONObject(text) }.getOrNull()
            diagnostics?.parsed(parsed)
            val reply = parsed ?: throw Failure("登录服务返回格式异常，请稍后重试")
            return@use reply to okhttp3.Cookie.parseAll(response.request.url, response.headers)
        }
    }

    /** 带这台设备的身份签名后发一次 passport 请求；`Set-Cookie` 并进 [cookies]，返回 JSON（非 JSON 时包成 `raw`）。 */
    private fun call(path: String, params: Map<String, String>, form: Boolean): JSONObject {
        val device =
            LinkedHashMap(VendorConstants.device).apply {
                put("device_id", deviceId)
                put("iid", installId)
                for (key in
                    listOf(
                        "version_code",
                        "manifest_version_code",
                        "update_version_code",
                        "pv_player",
                    )) put(key, "73932")
                put("version_name", "7.3.9.32")
            }
        val passport =
            mapOf("aid" to "8662", "app_name" to "novelread", "device_platform" to "android") +
                params.filterValues { it.isNotBlank() }
        val payload = if (form) Signer.encode(passport).toByteArray() else null
        // 官方 App 的 passport 请求把 device_id/iid 从 query 里去掉（设备靠 Cookie 识别），
        // 带着它们发会被判异常设备；签名器内部仍使用完整设备表。
        val queryDevice = device.filterKeys { it != "device_id" && it != "iid" }
        val signed =
            Signer(device = device)
                .sign(PASSPORT + path, if (form) queryDevice else queryDevice + passport, payload)
        val request = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        // 刻意不回发 Cookie：实测把 send_code 下发的 cookie 带到 sms_login 会被 passport
        // 判 `2046`，而不带 cookie 时同一请求回 `1202 验证码错误`。Set-Cookie 仍会解析并保留，
        // 只用于判断是否已经拿到 sessionid。
        if (payload != null)
            request.post(payload.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
        diagnostics?.callStarted()
        val reply =
            http.newCall(request.build()).execute().use { response ->
                diagnostics?.response(response.code)
                response.headers("Set-Cookie").forEach { line ->
                    val pair = line.substringBefore(';')
                    val name = pair.substringBefore('=').trim()
                    val value = pair.substringAfter('=', "").trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) cookies[name] = value
                }
                val text = cloudResponse(response)
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                diagnostics?.parsed(parsed)
                parsed ?: throw Failure("登录服务返回格式异常，请稍后重试")
            }
        return reply
    }

    private fun describe(data: JSONObject): String? =
        data
            .optString("description")
            .takeIf { it.isNotBlank() }
            ?.let { "$it（错误码 ${data.optInt("error_code")}）" }

    companion object {
        private val sessionNames = setOf("sessionid", "sessionid_ss")
        internal val limitedCodes = setOf(7, 1106, 1107)

        private fun retryDelay(data: JSONObject, error: Int?): Int =
            data.optInt("retry_time").takeIf { it > 0 }
                ?: if (error == null || error in limitedCodes) 60 else 0

        /** 官方 App 的 passport 域是 `security.snssdk.com`；`is.snssdk.com` 上短信登录会被风控回 2046。 */
        private const val PASSPORT = "https://security.snssdk.com"
        /** login-lab 实测：24 = 登录验证码；1 / 3 是绑定 / 换绑手机号。 */
        const val LOGIN_CODE_TYPE = "24"
        /**
         * 短信登录的主端点是 `sms_login` 系列；`validate_code` 是「已登录后校验手机号」的入口，
         * 对未登录会话固定回 `error_code 1 会话过期`（2026-11-03 实测），因此放到最后兜底。
         */
        private val VERIFY_ATTEMPTS =
            listOf(
                "/passport/mobile/sms_login/" to true,
                "/passport/mobile/sms_login_only/" to true,
                "/passport/mobile/sms_login_continue/" to true,
                "/passport/mobile/validate_code/v1/" to false,
                "/passport/mobile/validate_code/v1/" to true,
            )

        fun format(countryCode: String, number: String): String =
            PhoneRegions.normalize(countryCode, number).formatted

        fun parse(raw: String): String = format("86", raw)
    }
}
