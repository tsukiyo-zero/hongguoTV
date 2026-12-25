// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 伴机试播网关测试：覆盖启用开关、选档与能力、协议轮询、失败文案与取消停止。

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.DeviceRegister
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RequestScope
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TrialRelayTest {
    private lateinit var server: MockWebServer
    private var healthBody: JSONObject = JSONObject()
    private var createResponse: (JSONObject) -> MockResponse = { okCreate("sess0") }
    private var statusResponse: (String) -> MockResponse = { preparing() }
    private val recorded = CopyOnWriteArrayList<RecordedRequest>()
    private val deletes = CopyOnWriteArrayList<String>()
    private var statusCalls = 0

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    // 记录请求体前先复制文本，避免消费后断言拿不到原文。
                    val bodyText = request.body.clone().readUtf8()
                    recorded += request
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path == "/health" -> MockResponse().setBody(healthBody.toString())
                        path == "/session" && request.method == "POST" ->
                            createResponse(runCatching { JSONObject(bodyText) }.getOrDefault(JSONObject()))
                        path.startsWith("/session/") && request.method == "DELETE" -> {
                            deletes += path.removePrefix("/session/")
                            MockResponse().setBody("{}")
                        }
                        path.startsWith("/session/") -> {
                            statusCalls++
                            statusResponse(path.removePrefix("/session/"))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start()
        healthBody =
            JSONObject()
                .put("ffmpegOk", true)
                .put("protocolVersion", 2)
                .put("caps", JSONArray().put("bytevc2").put("bytevc1"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun okCreate(sessionId: String, hlsUrl: String = "http://127.0.0.1/hls/$sessionId/index.m3u8") =
        MockResponse()
            .setResponseCode(202)
            .setBody(
                JSONObject().put("sessionId", sessionId).put("hlsUrl", hlsUrl).put("state", "QUEUED").toString(),
            )

    private fun preparing() =
        MockResponse().setBody(JSONObject().put("state", "PREPARING").put("ready", false).toString())

    private fun ready() =
        MockResponse()
            .setBody(
                JSONObject().put("state", "RUNNING").put("ready", true).put("startOffsetSec", 0.0).toString(),
            )

    /** 全档 bytevc2 的播放模型；直接走 GET video_tab 响应即可得到可用 raw 档。 */
    private fun repository(): ContentRepository {
        val model =
            JSONObject()
                .put("code", 0)
                .put(
                    "data",
                    JSONObject().put(
                        "10101",
                        JSONObject().put(
                            "video_model",
                            JSONObject().put(
                                "video_list",
                                JSONArray().put(
                                    JSONObject()
                                        .put("main_url", "https://example.test/vvc")
                                        .put(
                                            "video_meta",
                                            JSONObject()
                                                .put("definition", "720p")
                                                .put("codec_type", "bytevc2")
                                                .put("vwidth", 720)
                                                .put("vheight", 1280),
                                        )
                                        .put("encrypt_info", JSONObject().put("encrypt", false)),
                                ),
                            ),
                        ),
                    ),
                )
                .toString()
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("fixture")
                        .body(model.toResponseBody())
                        .build()
                }
                .build()
        return ContentRepository(
            http,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
        )
    }

    private fun store(enabled: Boolean = true, token: String = "secret-token") =
        RelayStore(RuntimeEnvironment.getApplication()).apply {
            this.enabled = enabled
            host = "127.0.0.1:${server.port}"
            this.token = token
        }

    private fun gateway(store: RelayStore) =
        DefaultTrialRelayGateway(
            store,
            OkHttpClient(),
            sleep = {}, // 测试中轮询不等待真实秒数
        )

    private fun awaitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("条件在 ${timeoutMs}ms 内未满足")
    }

    @Test
    fun `新协议预生成会话ID并轮询到就绪返回HLS与源档标签`() {
        createResponse = { _ -> okCreate("sess-ready") }
        statusResponse = { if (statusCalls == 1) preparing() else ready() }
        val gateway = gateway(store())
        val waiting = CopyOnWriteArrayList<String>()
        try {
            val result =
                gateway.open(repository(), "10101") { text -> waiting += text }
            assertEquals("sess-ready", result.sessionId)
            assertEquals("http://127.0.0.1/hls/sess-ready/index.m3u8", result.hlsUrl)
            assertEquals("secret-token", result.token)
            assertTrue(result.qualityLabel.startsWith("720P源"))
            assertTrue(waiting.first() == "正在由伴机转码…")
            assertTrue(waiting.any { it == "正在准备伴机转码…" })
            // health / create / 两次 status 都携带令牌头。
            assertTrue(recorded.all { it.getHeader("X-Relay-Token") == "secret-token" })
            val create =
                recorded.first { it.path == "/session" }
                    .body
                    .clone()
                    .readUtf8()
                    .let(::JSONObject)
            assertTrue(create.optBoolean("async"))
            assertTrue(create.optString("sessionId").isNotBlank())
            assertEquals("bytevc2", create.optString("codec"))
            assertEquals("720P", create.optString("quality"))
            assertTrue("试播不应携带起始偏移", !create.has("offsetSec"))
        } finally {
            gateway.close()
        }
    }

    @Test
    fun `老伴机同步200直接返回不发送新协议字段`() {
        healthBody = JSONObject().put("ffmpegOk", true)
        createResponse = {
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    JSONObject()
                        .put("sessionId", "old-sync")
                        .put("hlsUrl", "http://127.0.0.1/hls/old-sync/index.m3u8")
                        .toString(),
                )
        }
        val gateway = gateway(store())
        try {
            val result = gateway.open(repository(), "10101") {}
            assertEquals("old-sync", result.sessionId)
            val create =
                recorded.first { it.path == "/session" }
                    .body
                    .clone()
                    .readUtf8()
                    .let(::JSONObject)
            assertTrue("老伴机不识别预生成 ID", !create.has("sessionId"))
            assertTrue("老伴机不识别 async", !create.has("async"))
            assertEquals("不应进入状态轮询", 2, recorded.size)
        } finally {
            gateway.close()
        }
    }

    @Test
    fun `未启用地址缺失健康失败缺解码器与能力不符均抛出对应文案`() {
        gateway(store(enabled = false)).use { disabled ->
            assertFailure("伴机未启用") { disabled.open(repository(), "10101") {} }
        }
        val missing = store()
        missing.host = ""
        gateway(missing).use { g ->
            assertFailure("伴机地址未配置，请在播放设置里填写") { g.open(repository(), "10101") {} }
        }
        healthBody = JSONObject().put("ffmpegOk", false)
        gateway(store()).use { g ->
            assertFailure("伴机缺少 VVC 解码器") { g.open(repository(), "10101") {} }
        }
        healthBody =
            JSONObject()
                .put("ffmpegOk", true)
                .put("protocolVersion", 2)
                .put("caps", JSONArray().put("bytevc1"))
        gateway(store()).use { g ->
            assertFailure("伴机版本过旧，请升级伴机后重试") { g.open(repository(), "10101") {} }
        }
    }

    private fun assertFailure(part: String, action: () -> Unit) {
        try {
            action()
            fail("应抛出包含「$part」的异常")
        } catch (expected: Exception) {
            assertTrue(
                "实际文案：${expected.message}",
                expected.message.orEmpty().contains(part),
            )
        }
    }

    private inline fun TrialRelayGateway.use(block: (TrialRelayGateway) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }

    @Test
    fun `409冲突保留占用会话不发送删除`() {
        createResponse = {
            MockResponse()
                .setResponseCode(409)
                .setBody(JSONObject().put("error", "伴机正被其他播放占用").put("sessionId", "old1").toString())
        }
        val gateway = gateway(store())
        try {
            assertFailure("伴机会话创建冲突") { gateway.open(repository(), "10101") {} }
            Thread.sleep(150)
            assertTrue("不得删除冲突会话", deletes.isEmpty())
        } finally {
            gateway.close()
        }
    }

    @Test
    fun `转码失败后异步停止本端会话`() {
        createResponse = { okCreate("sess-fail") }
        statusResponse = {
            MockResponse()
                .setBody(
                    JSONObject()
                        .put("state", "FAILED")
                        .put("ready", false)
                        .put("failReason", "取流失败")
                        .toString(),
                )
        }
        val gateway = gateway(store())
        try {
            assertFailure("伴机转码失败：取流失败") { gateway.open(repository(), "10101") {} }
            awaitUntil { deletes.contains("sess-fail") }
        } finally {
            gateway.close()
        }
    }

    @Test
    fun `等待中取消会停止已创建的会话`() {
        createResponse = { okCreate("sess-cancel") }
        val scope = RequestScope()
        var cancelledInPoll = false
        statusResponse = {
            if (!cancelledInPoll) {
                cancelledInPoll = true
                // 在首次轮询返回前触发页面取消，模拟切走作品/关闭页面。
                scope.cancel()
            }
            preparing()
        }
        val gateway = gateway(store())
        var failure: Throwable? = null
        try {
            val worker =
                Thread {
                    try {
                        scope.run { gateway.open(repository(), "10101") {} }
                    } catch (problem: Throwable) {
                        failure = problem
                    }
                }
            worker.start()
            worker.join(5_000)
            assertTrue(failure is InterruptedIOException)
            awaitUntil { deletes.contains("sess-cancel") }
        } finally {
            gateway.close()
        }
    }
}
