// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Path

/**
 * RelayServer REST 协议回归：随机端口、假取流源和测试 ffmpeg，不访问 CDN 或真实编码器。
 * 每个用例使用独立 manager、工作目录和 HTTP 服务，避免墓碑与容量状态相互影响。
 */
class RelayServerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private var manager: SessionManager? = null
    private var server: RelayServer? = null
    private var port = 0
    private val token = "relay-test-token"
    private val mp4Header by lazy { buildPlayableHeader() }

    /** 个别用例可替换取流工厂；RelayServer 每次创建会话时动态读取。 */
    private var sourceFactory: (com.hongguotv.core.StreamInfo) -> VideoSource = { FakeSource(mp4Header) }

    @Before
    fun setUp() {
        // 假 ffmpeg 是 POSIX shell 脚本；Windows 由其他平台测试和安装冒烟覆盖。
        Assume.assumeFalse(System.getProperty("os.name").orEmpty().contains("Windows", true))
        val workRoot = temp.newFolder("sessions").toPath()
        val ffmpeg = fakeFfmpeg()
        val sessions = SessionManager(workRoot, activeLimit = 2, queueLimit = 4)
        manager = sessions
        // 端口 0 由系统分配；先取空闲端口再交给 HttpServer，避免测试依赖固定端口。
        port = ServerSocket(0).use { it.localPort }
        server = RelayServer(
            port = port,
            manager = sessions,
            publicBase = "http://relay.test:46521",
            version = "test-version",
            encoder = "libx264",
            ffmpegOk = true,
            ffmpegPath = ffmpeg.absolutePath,
            relayToken = token,
            caps = listOf("bytevc1", "bytevc2"),
            activitySink = {},
            sourceFactory = { sourceFactory(it) },
        ).also { it.start() }
    }

    @After
    fun tearDown() {
        server?.stop()
        manager?.shutdown()
        server = null
        manager = null
    }

    @Test
    fun `异步创建立即返回 202 且可按 ID 查询并等待 ready`() {
        val created = request(
            "POST", "/session",
            createBody(sessionId = "async0001", async = true),
        )
        assertEquals(created.body, 202, created.status)
        val createJson = JSONObject(created.body)
        assertEquals("async0001", createJson.getString("sessionId"))
        assertTrue(createJson.getString("hlsUrl").endsWith("/hls/async0001/index.m3u8"))
        assertTrue(
            createJson.getString("state") in
                setOf("QUEUED", "PREPARING", "STARTING", "RUNNING", "COMPLETED", "FAILED"),
        )

        // 准备在线程中推进；ready 必须等播放列表和至少一个普通分段都落盘。
        eventually {
            val response = request("GET", "/session/async0001")
            assertEquals(response.body, 200, response.status)
            val json = JSONObject(response.body)
            assertEquals("async0001", json.getString("sessionId"))
            assertTrue(json.has("state"))
            assertTrue(json.has("queuePosition"))
            assertTrue(json.has("preparedBytes"))
            assertTrue(json.has("totalBytes"))
            assertTrue(json.has("positionSec"))
            assertTrue("缺少 speed 字段：$json", json.has("speed"))
            assertTrue("缺少 failReason 字段：$json", json.has("failReason"))
            assertTrue("缺少 startOffsetSec 字段：$json", json.has("startOffsetSec"))
            assertTrue("尚未 ready：$json", json.getBoolean("ready"))
        }
    }

    @Test
    fun `旧同步模式生成 12 位 ID 返回 200 且 DELETE 幂等成功`() {
        val created = request("POST", "/session", createBody())
        assertEquals(created.body, 200, created.status)
        val json = JSONObject(created.body)
        val id = json.getString("sessionId")
        assertEquals(12, id.length)
        assertTrue(id.matches(Regex("[A-Za-z0-9-]{12}")))
        assertTrue(json.getString("hlsUrl").endsWith("/hls/$id/index.m3u8"))

        // 旧 TV 的实际播放路径保持不变；等待假 ffmpeg 写出最小 HLS 产物后逐段读取。
        eventually {
            val playlist = request("GET", "/hls/$id/index.m3u8")
            assertEquals(playlist.body, 200, playlist.status)
            assertTrue(playlist.body.contains("#EXTM3U"))
        }
        val segment = request("GET", "/hls/$id/seg00000.ts")
        assertEquals(segment.body, 200, segment.status)
        assertEquals("fake-segment", segment.body)
        val audio = request(
            "GET", "/a/$id/audio.mp4",
            headers = mapOf("Range" to "bytes=0-3"),
        )
        assertEquals(audio.body, 206, audio.status)
        assertTrue("音频 Range 应只返回 4 字节：${audio.bytes.size}", audio.bytes.contentEquals(mp4Header.copyOfRange(0, 4)))
        val seek = request("POST", "/session/$id/seek", """{"offsetSec":1.0}""")
        assertEquals(seek.body, 200, seek.status)
        val afterSeek = request("GET", "/session/$id")
        assertEquals(afterSeek.body, 200, afterSeek.status)
        assertEquals("RUNNING", JSONObject(afterSeek.body).getString("state"))

        val deleted = request("DELETE", "/session/$id")
        assertEquals(deleted.body, 200, deleted.status)
        assertTrue(JSONObject(deleted.body).getBoolean("ok"))
        val repeated = request("DELETE", "/session/$id")
        assertEquals(repeated.body, 200, repeated.status)
        assertTrue(JSONObject(repeated.body).getBoolean("ok"))
    }

    @Test
    fun `取消后迟到创建返回 410 且同 ID 不同内容返回 409`() {
        assertEquals(200, request("DELETE", "/session/late0001").status)
        val late = request("POST", "/session", createBody(sessionId = "late0001", async = true))
        assertEquals(late.body, 410, late.status)
        assertEquals(410, request("GET", "/session/late0001").status)

        val first = request("POST", "/session", createBody(sessionId = "same0001", async = true))
        assertEquals(first.body, 202, first.status)
        val retry = request("POST", "/session", createBody(sessionId = "same0001", async = true))
        assertEquals(retry.body, 202, retry.status)
        assertEquals(
            JSONObject(first.body).getString("hlsUrl"),
            JSONObject(retry.body).getString("hlsUrl"),
        )
        val conflict = request(
            "POST", "/session",
            createBody(sessionId = "same0001", async = true, url = "https://example.test/other.mp4"),
        )
        assertEquals(conflict.body, 409, conflict.status)
        assertEquals(
            "会话 ID 已用于其他播放内容",
            JSONObject(conflict.body).getString("error"),
        )
        val current = request("GET", "/session/same0001")
        assertEquals(current.body, 200, current.status)
        assertTrue(JSONObject(current.body).getString("state") != "STOPPED")

        val missing = request("GET", "/session/missing1")
        assertEquals(missing.body, 404, missing.status)
    }

    @Test
    fun `健康检查不返回全局 session 且提供多会话计数和协议版本`() {
        val created = request("POST", "/session", createBody(sessionId = "health0001", async = true))
        assertEquals(created.body, 202, created.status)
        eventually {
            val response = request("GET", "/health")
            assertEquals(response.body, 200, response.status)
            val json = JSONObject(response.body)
            assertTrue(json.getBoolean("ok"))
            assertTrue("activeSessions 应至少为 1：$json", json.getInt("activeSessions") >= 1)
            assertEquals(0, json.getInt("queuedSessions"))
            assertEquals(2, json.getInt("sessionLimit"))
            assertEquals(3, json.getInt("protocolVersion"))
            assertTrue(json.has("caps"))
            assertFalse("不得再暴露全局唯一 session：$json", json.has("session"))
        }
    }

    @Test
    fun `阻塞准备时健康检查和 DELETE 不被管理锁或 HTTP 线程阻塞`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val allowReturn = java.util.concurrent.CountDownLatch(1)
        val blocking = object : VideoSource by FakeSource(mp4Header) {
            override fun prepare() {
                entered.countDown()
                check(allowReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    "测试阻塞源等待放行超时"
                }
            }
        }
        sourceFactory = { blocking }

        val created = request("POST", "/session", createBody(sessionId = "block0001", async = true))
        assertEquals(created.body, 202, created.status)
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val health = request("GET", "/health")
        assertEquals(health.body, 200, health.status)
        val deleted = request("DELETE", "/session/block0001")
        assertEquals(deleted.body, 200, deleted.status)
        allowReturn.countDown()
        eventually {
            val response = request("GET", "/session/block0001")
            assertEquals(response.body, 410, response.status)
        }
    }

    @Test
    fun `文件模式共用源只关闭一次而 VVC 视频和音频源分别关闭`() {
        val sources = java.util.Collections.synchronizedList(mutableListOf<CountingSource>())
        sourceFactory = {
            CountingSource(mp4Header).also { sources += it }
        }

        assertEquals(
            202,
            request("POST", "/session", createBody(sessionId = "closefile", async = true)).status,
        )
        eventually { assertEquals(1, sources.size) }
        eventually { assertNotNull(manager?.entry("closefile")?.session) }
        assertEquals(200, request("DELETE", "/session/closefile").status)
        eventually { assertEquals(1, sources.sumOf { it.closeCount }) }

        assertEquals(
            202,
            request(
                "POST", "/session",
                createBody(sessionId = "closevvc01", async = true, codec = "bytevc2"),
            ).status,
        )
        eventually { assertEquals(3, sources.size) }
        eventually { assertNotNull(manager?.entry("closevvc01")?.session) }
        assertEquals(200, request("DELETE", "/session/closevvc01").status)
        eventually { assertEquals(2, sources.drop(1).sumOf { it.closeCount }) }
        assertTrue("VVC 两个取流通道都应关闭：${sources.map { it.closeCount }}", sources.drop(1).all { it.closeCount == 1 })
    }

    @Test
    fun `队列满和旧同步无名额均返回 429 且非法 ID 保持 400`() {
        val entered = java.util.concurrent.CountDownLatch(2)
        val allowReturn = java.util.concurrent.CountDownLatch(1)
        sourceFactory = {
            object : VideoSource by FakeSource(mp4Header) {
                override fun prepare() {
                    entered.countDown()
                    check(allowReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        "容量测试阻塞源等待放行超时"
                    }
                }

                override fun close() = allowReturn.countDown()
            }
        }
        assertEquals(400, request("POST", "/session", createBody(sessionId = "bad/id001", async = true)).status)

        val activeIds = listOf("active01", "active02")
        val queuedIds = listOf("queued01", "queued02", "queued03", "queued04")
        activeIds.forEach { id ->
            assertEquals(202, request("POST", "/session", createBody(sessionId = id, async = true)).status)
        }
        assertTrue("两个活跃准备应已进入阻塞", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        queuedIds.forEach { id ->
            assertEquals(202, request("POST", "/session", createBody(sessionId = id, async = true)).status)
        }
        val overflow = request("POST", "/session", createBody(sessionId = "overflow", async = true))
        assertEquals(overflow.body, 429, overflow.status)
        val legacy = request("POST", "/session", createBody())
        assertEquals(legacy.body, 429, legacy.status)

        (activeIds + queuedIds).forEach { id ->
            assertEquals(200, request("DELETE", "/session/$id").status)
        }
        allowReturn.countDown()
    }

    @Test
    fun `异步准备失败保留具体原因且不泄露 URL 签名或密钥`() {
        val signedUrl = "https://example.test/video.mp4?token=secret-signature"
        val keyB64 = "c2VjcmV0LWtleS0xMjM0NTY="
        sourceFactory = {
            object : VideoSource by FakeSource(ByteArray(16)) {
                override fun readHeader(): ByteArray {
                    throw java.io.IOException("下载失败：$signedUrl key=$keyB64")
                }
            }
        }
        val created = request(
            "POST", "/session",
            createBody(sessionId = "failed001", async = true, url = signedUrl, keyB64 = keyB64),
        )
        assertEquals(created.body, 202, created.status)
        eventually {
            val response = request("GET", "/session/failed001")
            val json = JSONObject(response.body)
            assertEquals(response.body, 200, response.status)
            assertEquals("FAILED", json.getString("state"))
            val reason = json.getString("failReason")
            assertTrue("failReason 应保留可读异常：$reason", reason.contains("下载失败"))
            assertFalse("不得泄露完整 URL：$reason", reason.contains("secret-signature"))
            assertFalse("不得泄露 keyB64：$reason", reason.contains(keyB64))
            assertTrue("应显示脱敏占位：$reason", reason.contains("<url>") && reason.contains("<key>"))
        }
    }

    @Test
    fun `创建会话校验起始偏移并返回状态基准位置`() {
        assertEquals(
            400,
            request("POST", "/session", createBody(sessionId = "bad-off1", async = true, offsetSec = -1.0)).status,
        )
        assertEquals(
            400,
            request(
                "POST", "/session",
                """{"url":"https://example.test/video.mp4","quality":"1080P","codec":"bytevc1","sessionId":"bad-off2","async":true,"offsetSec":"abc"}""",
            ).status,
        )
        val created = request(
            "POST", "/session",
            createBody(sessionId = "offset01", async = true, offsetSec = 1.0),
        )
        assertEquals(created.body, 202, created.status)
        eventually {
            val status = request("GET", "/session/offset01")
            assertEquals(status.body, 200, status.status)
            val json = JSONObject(status.body)
            assertTrue("缺少 startOffsetSec：$json", json.has("startOffsetSec"))
            // 测试样本表只有单个 0 秒样本，偏移钳制后基准为 0。
            assertEquals(0.0, json.getDouble("startOffsetSec"), 1e-9)
        }
    }

    @Test
    fun `HLS 播放列表注入起播提示且分段不受影响`() {
        val created = request("POST", "/session", createBody())
        assertEquals(created.body, 200, created.status)
        val id = JSONObject(created.body).getString("sessionId")
        eventually {
            val playlist = request("GET", "/hls/$id/index.m3u8")
            assertEquals(playlist.body, 200, playlist.status)
            assertTrue(playlist.body.contains("#EXT-X-START:TIME-OFFSET=0.0"))
        }
        val segment = request("GET", "/hls/$id/seg00000.ts")
        assertEquals(segment.body, 200, segment.status)
        assertEquals("fake-segment", segment.body)
    }

    /** 测试 ffmpeg 只写最小 HLS 产物，然后保持进程存活，确保 activeSessions 不会因快速结束而归零。 */
    private fun fakeFfmpeg(): File =
        File(temp.root, "fake-ffmpeg.sh").apply {
            writeText(
                """
                #!/bin/sh
                for last in "${'$'}@"; do :; done
                dir=${'$'}(dirname "${'$'}last")
                mkdir -p "${'$'}dir"
                printf '#EXTM3U\n' > "${'$'}last"
                printf 'fake-segment' > "${'$'}dir/seg00000.ts"
                exec sleep 30
                """.trimIndent(),
            )
            setExecutable(true)
        }

    private fun createBody(
        sessionId: String? = null,
        async: Boolean? = null,
        url: String = "https://example.test/video.mp4",
        codec: String = "bytevc1",
        keyB64: String = "",
        offsetSec: Double? = null,
    ): String {
        val json = JSONObject()
            .put("url", url)
            .put("keyB64", keyB64)
            .put("quality", "1080P")
            .put("codec", codec)
        if (sessionId != null) json.put("sessionId", sessionId)
        if (async != null) json.put("async", async)
        if (offsetSec != null) json.put("offsetSec", offsetSec)
        return json.toString()
    }

    private data class Response(val status: Int, val bytes: ByteArray) {
        val body: String get() = bytes.toString(Charsets.UTF_8)
    }

    /** 发起本地 HTTP 请求；GET 与 HLS/状态查询一样不要求变更令牌。 */
    private fun request(
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val connection = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 3_000
        connection.readTimeout = 5_000
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (method != "GET") connection.setRequestProperty("X-Relay-Token", token)
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        connection.disconnect()
        return Response(status, bytes)
    }

    private fun eventually(timeoutMs: Long = 8_000, check: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastFailure: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                check()
                return
            } catch (problem: Throwable) {
                lastFailure = problem
            }
            Thread.sleep(50)
        }
        throw AssertionError("等待条件超时", lastFailure)
    }

    /** 可被 Mp4SampleTable 解析的单样本视频轨；stss 完整，因此不会触发额外带内 RAP 扫描。 */
    private fun buildPlayableHeader(): ByteArray {
        val sampleEntry = box(
            "avc1",
            ByteArray(24) + u16(720) + u16(1280) + u16(0x0018) + u16(0xFFFF),
        )
        val stsd = box("stsd", u32(0) + u32(1) + sampleEntry)
        val stsz = box("stsz", u32(0) + u32(28) + u32(1))
        val stsc = box("stsc", u32(0) + u32(1) + u32(1) + u32(1) + u32(1))
        val stco = box("stco", u32(0) + u32(1) + u32(0))
        val stts = box("stts", u32(0) + u32(1) + u32(1) + u32(1000))
        val stss = box("stss", u32(0) + u32(1) + u32(1))
        val stbl = box("stbl", stsd + stsz + stsc + stco + stts + stss)
        val minf = box("minf", box("vmhd", ByteArray(8)) + stbl)
        val hdlr = box("hdlr", u32(0) + u32(0) + "vide".toByteArray(Charsets.US_ASCII))
        val mdhd = box(
            "mdhd",
            u32(0) + u32(0) + u32(0) + u32(1000) + u32(0) + u16(0) + u16(0),
        )
        val mdia = box("mdia", mdhd + hdlr + minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        val ftyp = box("ftyp", "isom".toByteArray(Charsets.US_ASCII) + u32(0))
        return ftyp + moov
    }

    private fun box(type: String, payload: ByteArray = ByteArray(0)): ByteArray =
        u32(payload.size + 8L) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun u16(value: Int): ByteArray = byteArrayOf(
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun u32(value: Long): ByteArray {
        val out = ByteArrayOutputStream(4)
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
        return out.toByteArray()
    }

    /** 记录关闭次数的假源，用于验证文件模式共享实例与 VVC 独立音视频通道的取消语义。 */
    private class CountingSource(data: ByteArray) : VideoSource by FakeSource(data) {
        private val closes = java.util.concurrent.atomic.AtomicInteger()
        val closeCount: Int get() = closes.get()
        override fun close() {
            closes.incrementAndGet()
        }
    }

    /** 内存假 MP4：文件模式会完整下载它，但不会发起任何网络请求。 */
    private open class FakeSource(private val data: ByteArray) : VideoSource {
        override val total: Long get() = data.size.toLong()
        override fun prepare() = Unit
        override fun readHeader(): ByteArray = data
        override fun read(start: Long, length: Int): ByteArray {
            if (start < 0 || start >= data.size || length <= 0) return ByteArray(0)
            val from = start.toInt()
            val until = minOf(data.size, from + length)
            return data.copyOfRange(from, until)
        }

        override fun close() = Unit
    }
}
