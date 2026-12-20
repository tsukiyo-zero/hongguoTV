// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RelayClientTest {
    private lateinit var context: android.content.Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client() = RelayClient(OkHttpClient(), "127.0.0.1:${server.port}")

    @Test
    fun `地址规范化补默认端口并校验形态`() {
        assertEquals("192.168.1.100:46521", RelayClient.normalizeHost("192.168.1.100"))
        assertEquals("192.168.1.100:8080", RelayClient.normalizeHost(" 192.168.1.100:8080 "))
        assertNull(RelayClient.normalizeHost(""))
        assertNull(RelayClient.normalizeHost("192.168.1.100:80"))
        assertNull(RelayClient.normalizeHost("192.168.1.100:99999"))
        assertNull(RelayClient.normalizeHost("http://192.168.1.100:46521"))
        assertNull(RelayClient.normalizeHost("192.168.1.100:端口"))
    }

    @Test
    fun `伴机失败文案经摘要原样透出`() {
        assertEquals(
            "伴机不可达（1.2.3.4:46521）",
            playbackFailureSummary(RelayException("伴机不可达（1.2.3.4:46521）")),
        )
        assertEquals(
            "伴机没有可转码的档位",
            playbackFailureSummary(RelayException("伴机没有可转码的档位")),
        )
        assertEquals(
            "伴机版本过旧，请升级伴机后重试",
            playbackFailureSummary(RelayException("伴机版本过旧，请升级伴机后重试")),
        )
    }

    @Test
    fun `health 解析正常响应`() {
        server.enqueue(
            MockResponse().setBody(
                JSONObject().put("ok", true).put("version", "0.1.0-mvp").put("ffmpegOk", true).toString(),
            ),
        )
        val health = client().health()!!
        assertTrue(health.optBoolean("ffmpegOk"))
        assertEquals("0.1.0-mvp", health.optString("version"))
    }

    @Test
    fun `不可达与非 2xx 返回结构化失败`() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        val client = client()
        assertNull(client.health())
        val failed = client.createSession("https://cdn/x", null, "720P", "bytevc2")
        assertEquals(500, failed.code)
        assertNull(failed.sessionId)
        assertFalse(client.stop("abc"))
        // 已关端口：健康检查为 null，创建和状态查询以 code=0 表示网络失败。
        val port = server.port
        server.shutdown()
        val unreachable = RelayClient(OkHttpClient(), "127.0.0.1:$port")
        assertNull(unreachable.health())
        assertEquals(0, unreachable.createSession("https://cdn/x", null, "720P", "bytevc2").code)
        assertEquals(0, unreachable.sessionStatus("missing1").code)
    }

    @Test
    fun `旧 200 同步创建响应仍返回会话与播放地址`() {
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "abc123")
                    .put("hlsUrl", "http://192.168.1.100:46521/hls/abc123/index.m3u8")
                    .toString(),
            ),
        )
        val created = client().createSession("https://cdn/x", "a2V5", "720P", "bytevc1")
        assertEquals(200, created.code)
        assertEquals("abc123", created.sessionId)
        assertEquals("http://192.168.1.100:46521/hls/abc123/index.m3u8", created.hlsUrl)
        val recorded = server.takeRequest()
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("https://cdn/x", body.optString("url"))
        assertEquals("a2V5", body.optString("keyB64"))
        assertEquals("720P", body.optString("quality"))
        assertEquals("bytevc1", body.optString("codec"))
        assertFalse("未预生成 ID 时不应发送 sessionId", body.has("sessionId"))
        assertFalse("同步创建不应显式发送 async", body.has("async"))
        assertFalse("未传偏移时不应发送 offsetSec", body.has("offsetSec"))
        assertEquals("/session", recorded.path)
    }

    @Test
    fun `409 只返回冲突且不删除占用会话`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody(JSONObject().put("error", "伴机正被其他播放占用").put("sessionId", "old1").toString()),
        )
        val result = client().createSession("https://cdn/x", null, "720P", "bytevc2", "new1", true)
        assertEquals(409, result.code)
        assertEquals("old1", result.sessionId)
        assertEquals("伴机正被其他播放占用", result.error)
        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/session", recorded.path)
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("new1", body.optString("sessionId"))
        assertTrue(body.optBoolean("async"))
    }

    @Test
    fun `202 解析异步创建结果和阶段`() {
        server.enqueue(
            MockResponse().setResponseCode(202).setBody(
                JSONObject()
                    .put("sessionId", "tv000001")
                    .put("hlsUrl", "http://x/hls/tv000001/index.m3u8")
                    .put("state", "QUEUED")
                    .put("queuePosition", 2)
                    .toString(),
            ),
        )
        val result = client().createSession("https://cdn/x", null, "720P", "bytevc2", "tv000001", true)
        assertEquals(202, result.code)
        assertEquals("tv000001", result.sessionId)
        assertEquals("http://x/hls/tv000001/index.m3u8", result.hlsUrl)
        assertEquals(RelayPhase.QUEUED, result.phase)
        assertNull(result.error)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/session", recorded.path)
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("tv000001", body.optString("sessionId"))
        assertTrue(body.optBoolean("async"))
    }

    @Test
    fun `401 保留结构化令牌错误原文`() {
        val message = "伴机令牌不匹配，请核对 TV 端播放设置"
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(JSONObject().put("error", message).toString()),
        )
        val result = client().createSession("https://cdn/x", null, "720P", "bytevc2")
        assertEquals(401, result.code)
        assertEquals(message, result.error)
    }

    @Test
    fun `sessionStatus 解析进度速度和失败原因`() {
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("sessionId", "tv000001")
                    .put("state", "PREPARING")
                    .put("ready", false)
                    // 字符串数字也按 Double 转换，兼容伴机不同 JSON 序列化实现。
                    .put("queuePosition", "1")
                    .put("preparedBytes", "1024")
                    .put("totalBytes", "4096")
                    .put("speed", "1.25")
                    .put("failReason", "取流失败")
                    .toString(),
            ),
        )
        val result = client().sessionStatus("tv000001")
        assertEquals(200, result.code)
        assertNull(result.error)
        val status = result.status!!
        assertEquals(RelayPhase.PREPARING, status.phase)
        assertFalse(status.ready)
        assertEquals(1, status.queuePosition)
        assertEquals(1024L, status.preparedBytes)
        assertEquals(4096L, status.totalBytes)
        assertEquals(1.25, status.speed, 0.0001)
        assertEquals("取流失败", status.failReason)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/session/tv000001", recorded.path)
    }

    @Test
    fun `sessionStatus 对未知阶段和缺失字段安全降级`() {
        server.enqueue(
            MockResponse().setBody(JSONObject().put("state", "FUTURE_PHASE").toString()),
        )
        val status = client().sessionStatus("future1").status!!
        assertEquals(RelayPhase.UNKNOWN, status.phase)
        assertFalse(status.ready)
        assertEquals(0, status.queuePosition)
        assertEquals(0L, status.preparedBytes)
        assertEquals(0L, status.totalBytes)
        assertTrue("speed 缺失应为 NaN", status.speed.isNaN())
        assertNull(status.failReason)
        assertEquals(0.0, status.startOffsetSec, 1e-9)
    }

    @Test
    fun `sessionStatus 保留 404 和 410 错误码`() {
        listOf(404, 410).forEach { code ->
            server.enqueue(
                MockResponse().setResponseCode(code)
                    .setBody(JSONObject().put("error", if (code == 404) "会话不存在" else "会话已取消").toString()),
            )
        }
        val client = client()
        val missing = client.sessionStatus("missing1")
        assertEquals(404, missing.code)
        assertNull(missing.status)
        assertEquals("会话不存在", missing.error)
        val gone = client.sessionStatus("gone1")
        assertEquals(410, gone.code)
        assertNull(gone.status)
        assertEquals("会话已取消", gone.error)
    }

    @Test
    fun `令牌随请求头透出`() {
        server.enqueue(
            MockResponse().setBody(JSONObject().put("ok", true).put("ffmpegOk", true).toString()),
        )
        RelayClient(OkHttpClient(), "127.0.0.1:${server.port}", "abcd1234").health()
        assertEquals("abcd1234", server.takeRequest().getHeader("X-Relay-Token"))
    }

    @Test
    fun `设置持久化开关与地址`() {
        val store = RelayStore(context)
        assertFalse(store.enabled)
        store.enabled = true
        store.host = "192.168.1.100:46521"
        assertTrue(RelayStore(context).enabled)
        assertEquals("192.168.1.100:46521", RelayStore(context).host)
    }

    @Test
    fun `创建会话按需发送起始偏移且状态解析基准位置`() {
        server.enqueue(
            MockResponse().setResponseCode(202).setBody(
                JSONObject()
                    .put("sessionId", "tv000002")
                    .put("hlsUrl", "http://x/hls/tv000002/index.m3u8")
                    .toString(),
            ),
        )
        val created = client().createSession(
            "https://cdn/x", null, "720P", "bytevc2", "tv000002", true, offsetSec = 12.5,
        )
        assertEquals(202, created.code)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(12.5, body.getDouble("offsetSec"), 1e-9)

        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("state", "RUNNING")
                    .put("ready", true)
                    .put("startOffsetSec", 11.8)
                    .toString(),
            ),
        )
        val status = client().sessionStatus("tv000002").status!!
        assertEquals(11.8, status.startOffsetSec, 1e-9)
    }
}
