// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * App passport 短信登录（`/passport/mobile/` 三个端点）：网页端已要求滑块，这条通道仍未要求；
 * 用例只验证请求构造、响应解析与错误分类，真实验证码与 sessionid 需实机验收。
 */
class PhoneLoginTest {

    private fun client(
        cookies: Map<String, String> = emptyMap(),
        respond: (Request) -> Pair<Int, String>,
    ) =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = respond(request)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("fixture")
                    .apply { cookies.forEach { (k, v) -> addHeader("Set-Cookie", "$k=$v; Path=/") } }
                    .body(body.toResponseBody())
                    .build()
            }
            .build()

    private fun deviceRegister(request: Request) =
        request.url.encodedPath == "/service/2/device_register/"

    private val registered = 200 to """{"device_id":"333","install_id":"444"}"""

    @Test
    fun sendReportsMaskedNumberRetryAndTicket() {
        val login = PhoneLogin(
            client { request ->
                if (deviceRegister(request)) registered
                else 200 to """{"message":"success","data":{"mobile":"138******00","retry_time":60,"mobile_ticket":"tk"}}"""
            }
        )
        val sent = login.send("13800000000")
        assertEquals("138******00", sent.maskedMobile)
        assertEquals(60, sent.retrySeconds)
        assertEquals("tk", login.ticket)
        // 官方 App 的登录直接用设备表里的固定号，不注册新设备。
        assertEquals("1905892595378490", login.deviceId)
        assertEquals("1905892595382586", login.installId)
    }

    @Test
    fun sliderChallengeIsReportedAsUnsupported() {
        val login = PhoneLogin(
            client { request ->
                if (deviceRegister(request)) registered
                else 200 to """{"message":"success","data":{"verify_center_decision_conf":"{}"}}"""
            }
        )
        try {
            login.send("13800000000")
            fail("expected slider failure")
        } catch (failure: PhoneLogin.Failure) {
            assertTrue(failure.message.orEmpty().contains("滑块"))
        }
    }

    @Test
    fun verifyReturnsCredentialsBoundToTheRegisteredDevice() {
        val calls = AtomicInteger()
        val login = PhoneLogin(
            client(
                respond = { request ->
                    when {
                        deviceRegister(request) -> registered
                        request.url.encodedPath.contains("/send_code/") ->
                            200 to """{"message":"success","data":{"mobile":"138******00","mobile_ticket":"tk"}}"""
                        else -> {
                            calls.incrementAndGet()
                            200 to """{"message":"success","data":{}}"""
                        }
                    }
                },
                cookies = mapOf("sessionid" to "abc"),
            )
        )
        login.send("13800000000")
        val credentials = login.verify("123456")
        assertEquals("sessionid=abc", credentials.cookie)
        assertEquals("1905892595378490", credentials.deviceId)
        assertEquals("1905892595382586", credentials.installId)
        assertEquals("1905892595378490", credentials.device["device_id"])
        assertEquals(1, calls.get())
    }

    /** `error_code 1` 表示端点不适用（validate_code 对未登录会话固定回它），应继续尝试后续端点。 */
    @Test
    fun sessionExpiredErrorKeepsTryingOtherEndpoints() {
        val endpoints = mutableListOf<String>()
        val login = PhoneLogin(
            client { request ->
                when {
                    deviceRegister(request) -> registered
                    request.url.encodedPath.contains("/send_code/") ->
                        200 to """{"message":"success","data":{"mobile":"138******00","mobile_ticket":"tk"}}"""
                    else -> {
                        endpoints += request.url.encodedPath
                        200 to """{"message":"error","data":{"error_code":1,"description":"会话过期，请重新登录"}}"""
                    }
                }
            }
        )
        login.send("13800000000")
        try {
            login.verify("123456")
            fail("expected rejected session")
        } catch (failure: PhoneLogin.Failure) {
            assertEquals(1, failure.errorCode)
            assertFalse(failure.canRetryCode)
        }
        // 五条端点都试过，且不会把会话标记成不可再用（用户可换验证码重试）。
        assertEquals(5, endpoints.size)
        try {
            login.verify("123456")
            fail("expected another rejection")
        } catch (failure: PhoneLogin.Failure) {
            assertFalse(failure.message.orEmpty().contains("已失效"))
        }
    }

    /** 1203 是「错误次数过多或验证码过期」，本次会话作废，不再继续提交。 */
    @Test
    fun tooManyAttemptsExpiresTheSession() {
        val login = PhoneLogin(
            client { request ->
                when {
                    deviceRegister(request) -> registered
                    request.url.encodedPath.contains("/send_code/") ->
                        200 to """{"message":"success","data":{"mobile":"138******00","mobile_ticket":"tk"}}"""
                    else ->
                        200 to """{"message":"error","data":{"error_code":1203,"description":"错误次数过多或验证码过期，请稍后重试"}}"""
                }
            }
        )
        login.send("13800000000")
        try {
            login.verify("123456")
            fail("expected exhausted session")
        } catch (failure: PhoneLogin.Failure) {
            assertEquals(1203, failure.errorCode)
            assertTrue(failure.message.orEmpty().contains("错误次数过多"))
        }
        try {
            login.verify("123456")
            fail("expected expired session")
        } catch (failure: PhoneLogin.Failure) {
            assertTrue(failure.message.orEmpty().contains("已失效"))
        }
    }

    /** sms_login 成功时直接基于它建立会话，不应再打 validate_code。 */
    @Test
    fun smsLoginEstablishesSessionWithoutTouchingValidateCode() {
        val paths = mutableListOf<String>()
        val login = PhoneLogin(
            client(
                cookies = mapOf("sessionid" to "abc"),
                respond = { request ->
                    when {
                        deviceRegister(request) -> registered
                        request.url.encodedPath.contains("/send_code/") ->
                            200 to """{"message":"success","data":{"mobile":"138******00","mobile_ticket":"tk"}}"""
                        else -> {
                            paths += request.url.encodedPath
                            200 to """{"message":"success","data":{}}"""
                        }
                    }
                },
            )
        )
        login.send("13800000000")
        login.verify("123456")
        assertEquals(listOf("/passport/mobile/sms_login/"), paths)
    }

    @Test
    fun formatAcceptsMainlandAndOverseasNumbers() {
        assertEquals("13800138000", PhoneLogin.format("86", "138 0013 8000"))
        assertEquals("+886 912345678", PhoneLogin.format("886", "0912345678"))
        try {
            PhoneLogin.format("86", "12345")
            fail("expected invalid mainland number")
        } catch (problem: IllegalArgumentException) {
            assertTrue(problem.message.orEmpty().contains("11 位"))
        }
    }

    @Test
    fun officialRegionsAcceptLocalAndCompactInternationalInput() {
        val codes = "86 852 853 886 60 65 62 95 63 84 855 81 82 971".split(" ")
        assertEquals(codes, PhoneRegions.all.map { it.code })
        for (region in PhoneRegions.all) {
            for (length in region.lengths) {
                val digits = (if (region.code == "86") "1" else "9") + "0".repeat(length - 1)
                val local = if (region.trunkZero) "0$digits" else digits
                val expected = if (region.code == "86") digits else "+${region.code} $digits"
                assertEquals(expected, PhoneLogin.format(region.code, local))
                assertEquals(expected, PhoneLogin.parse("+${region.code}$digits"))
                assertEquals(expected, PhoneLogin.parse("+${region.code}-$local"))
            }
            for (length in listOf(region.lengths.first - 1, region.lengths.last + 1)) {
                assertTrue(runCatching { PhoneLogin.format(region.code, "1".repeat(length)) }.isFailure)
            }
        }
        for (bad in listOf("+44 1234", "+1 555", "+852" + "1".repeat(11), "+65 1234abcd5678")) {
            assertTrue(runCatching { PhoneLogin.parse(bad) }.isFailure)
        }
    }

    @Test
    fun sendFailureKeepsErrorAndCooldownWithoutRetry() {
        for ((error, delay) in listOf(7 to 60, 2301 to 0)) {
            var calls = 0
            val login = PhoneLogin(client {
                calls++
                200 to """{"message":"error","data":{"error_code":$error}}"""
            })
            // 大陆号码仍走原 passport 发码通道；境外号码改走国际短信通道。
            val failure = runCatching { login.send("13800000000") }.exceptionOrNull()
            assertTrue(failure is PhoneLogin.Failure)
            assertEquals(error, (failure as PhoneLogin.Failure).errorCode)
            assertEquals(delay, failure.retrySeconds)
            assertEquals(1, calls)
        }
    }

    @Test
    fun diagnosticsDistinguishLocalAndRemoteCooldownWithoutRawData() {
        val number = PhoneRegions.normalize("852", "5".repeat(8))
        for (delay in listOf(0, 75)) {
            val diag = PhoneDiagnostics(number)
            val login = PhoneLogin(client { request ->
                if (deviceRegister(request)) registered
                else 200 to """{"message":"error","data":{"error_code":7,"retry_time":$delay,"description":"private","mobile_ticket":"secret"}}"""
            }, diag)
            val failure = runCatching { login.send(number.formatted) }.exceptionOrNull()
            assertTrue(failure is PhoneLogin.Failure && failure.errorCode == 7)
            val report = diag.report(failure)
            assertTrue(report.contains("本步调用 1 次"))
            assertTrue(report.contains("+852 · 本地号码 8 位"))
            assertTrue(report.contains("HTTP 200 · 业务码 7"))
            assertTrue(report.contains(if (delay == 0) "本地等待 60" else "服务端等待 75"))
            assertFalse(report.contains(number.digits))
            assertFalse(report.contains("private"))
            assertFalse(report.contains("secret"))
            diag.begin(PhoneDiagnostics.Step.VERIFY)
            diag.callStarted()
            repeat(2) { diag.networkRequest() }
            val retry = diag.report(java.net.SocketTimeoutException("private"))
            assertTrue(retry.contains("验码 · 超时"))
            assertTrue(retry.contains("网络请求 2 次"))
            assertFalse(retry.contains("private"))
            assertFalse(retry.contains("业务码 7"))
        }
    }

    @Test
    fun internationalNumberUsesDedicatedChannelAndCompletesLogin() {
        val seen = mutableListOf<Pair<String, String>>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                seen += request.url.host to request.url.encodedPath
                val (code, body) = when {
                    deviceRegister(request) -> registered
                    request.url.host == "api5-normal-lq.fqnovel.com" &&
                        request.url.encodedPath.endsWith("/send_code/v1/") ->
                        200 to """{"message":"success","data":{"mobile":"+852******67","retry_time":60}}"""
                    request.url.host == "api5-normal-lq.fqnovel.com" &&
                        request.url.encodedPath.endsWith("/sms_login/") ->
                        200 to """{"message":"success","data":{"user_id":"1"}}"""
                    else -> error("unexpected request ${request.url}")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("fixture")
                    .apply {
                        if (request.url.encodedPath.endsWith("/sms_login/")) {
                            addHeader("Set-Cookie", "sessionid=fixture; Path=/")
                        }
                    }
                    .body(body.toResponseBody())
                    .build()
            }
            .build()
        val login = PhoneLogin(http)
        val sent = login.send("+852 61234567")
        assertEquals("+852******67", sent.maskedMobile)
        assertEquals("333", login.deviceId)
        assertTrue(seen.any { it.first == "api5-normal-lq.fqnovel.com" && it.second.endsWith("/send_code/v1/") })
        val credentials = login.verify("1234")
        assertEquals("sessionid=fixture", credentials.cookie)
        assertEquals("444", credentials.installId)
        assertTrue(seen.any { it.first == "api5-normal-lq.fqnovel.com" && it.second.endsWith("/sms_login/") })
    }

    // 所有响应由本地拦截器提供，任何未预期请求都直接失败。
    private fun fixtureLogin(
        diag: PhoneDiagnostics? = null,
        response: (Request) -> Pair<String, List<String>>,
    ): PhoneLogin {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (body, headers) = if (deviceRegister(request)) registered.second to emptyList()
                else response(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .apply { headers.forEach { addHeader("Set-Cookie", it) } }
                .body(body.toResponseBody()).build()
        }.build()
        return PhoneLogin(http, diag)
    }

    private val successBody = """{"message":"success","data":{}}"""
    private val testNumber = PhoneRegions.normalize("852", "5".repeat(8))

    @Test
    fun failedRegistrationIsNotCountedAsSend() {
        val diag = PhoneDiagnostics(testNumber)
        val login = PhoneLogin(client { request ->
            check(deviceRegister(request))
            throw java.net.SocketTimeoutException()
        }, diag)
        val error = runCatching { login.send(testNumber.formatted) }.exceptionOrNull()
        assertTrue(error is java.net.SocketTimeoutException)
        assertTrue(diag.report(error).contains("设备初始化 · 超时"))
        assertFalse(diag.report(error).contains("发码"))
    }

    @Test
    fun sendAndRegistrationHaveSeparateCounters() {
        val diag = PhoneDiagnostics(testNumber)
        diag.begin(PhoneDiagnostics.Step.REGISTER)
        diag.networkRequest()
        diag.begin(PhoneDiagnostics.Step.SEND)
        diag.callStarted()
        diag.networkRequest()
        val report = diag.report(null)
        assertTrue(report.contains("设备初始化已完成 · 网络请求 1 次"))
        assertTrue(report.contains("本步调用 1 次 · 网络请求 1 次"))
    }

    @Test
    fun staleFailedAndDeletedSessionsNeverCompleteLogin() {
        for (headers in listOf(emptyList(), listOf("sessionid=temp", "sessionid=; Max-Age=0"),
            listOf("sessionid_ss=old; Max-Age=0"))) {
            var calls = 0
            val login = fixtureLogin {
                when (++calls) {
                    1 -> successBody to listOf("sessionid=stale")
                    2 -> """{"message":"error","data":{"error_code":1202}}""" to listOf("sessionid_ss=failed")
                    3 -> successBody to headers
                    else -> error("不应再次验码")
                }
            }
            login.send(testNumber.formatted)
            val first = runCatching { login.verify("1234") }.exceptionOrNull()
            assertTrue(first is PhoneLogin.Failure && first.canRetryCode)
            repeat(2) { assertTrue(runCatching { login.verify("5678") }.exceptionOrNull() is PhoneLogin.Failure) }
            assertEquals(3, calls)
            assertTrue(login.cookies.isEmpty())
        }
    }

    @Test
    fun retryUsesOnlySuccessfulCredentialsAndRoundTripsWithoutSecretsInLogs() {
        var calls = 0
        val login = fixtureLogin {
            when (++calls) {
                1 -> successBody to listOf("aux=keep", "obsolete=remove")
                2 -> """{"message":"error","data":{"error_code":1102}}""" to listOf("sessionid=failed")
                3 -> successBody to listOf("obsolete=; Max-Age=0", "sessionid_ss=fixture")
                else -> error("不应重复验码")
            }
        }
        login.send(testNumber.formatted)
        assertTrue(runCatching { login.verify("1234") }.isFailure)
        val result = login.verify("5678")
        assertTrue(result.cookie == "aux=keep; sessionid_ss=fixture")
        val restored = AccountCredentials.fromJson(result.toJson())
        assertTrue(restored == result)
        assertFalse(restored.toString().contains("fixture"))
        assertTrue(runCatching { login.verify("5678") }.isFailure)
        val cloud = CloudAccountClient(client { 503 to "{}" })
        assertTrue(runCatching { cloud.profile(restored) }.exceptionOrNull() is java.io.IOException)
        assertEquals(3, calls)
    }

    @Test
    fun expiredAndLimitedCodesStopRetries() {
        for (status in listOf(1, 1103, 1104, 1203, 7, 1106, 1107)) {
            var calls = 0
            val login = fixtureLogin {
                if (++calls == 1) successBody to emptyList()
                else """{"message":"error","data":{"error_code":$status}}""" to emptyList()
            }
            login.send(testNumber.formatted)
            val error = runCatching { login.verify("1234") }.exceptionOrNull() as PhoneLogin.Failure
            assertEquals(status, error.errorCode)
            assertEquals(if (status in listOf(7, 1106, 1107)) 60 else 0, error.retrySeconds)
            assertTrue(runCatching { login.verify("1234") }.isFailure)
            assertEquals(2, calls)
        }
    }

    @Test
    fun internationalCooldownUsesServerDurationOrDefault() {
        for (status in listOf(7, 1106, 1107)) for (seconds in listOf(0, 75, 7200)) {
            val login = fixtureLogin {
                """{"message":"error","data":{"error_code":$status,"retry_time":$seconds}}""" to emptyList()
            }
            val error = runCatching { login.send(testNumber.formatted) }.exceptionOrNull() as PhoneLogin.Failure
            assertEquals(if (seconds == 0) 60 else seconds, error.retrySeconds)
        }
    }
}
