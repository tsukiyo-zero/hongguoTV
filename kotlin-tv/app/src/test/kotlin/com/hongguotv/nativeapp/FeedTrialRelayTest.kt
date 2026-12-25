// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 首页试播兜底测试：直连优先、前三集全失败才走伴机、未启用/预加载不创建会话。

import com.hongguotv.core.*
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class FeedTrialRelayTest {
    private class FakeGateway(
        var enabledFlag: Boolean = true,
        var failure: Exception? = null,
    ) : TrialRelayGateway {
        var opens = 0
        val openedEpisodes = mutableListOf<String>()
        val stops = mutableListOf<Pair<String, String>>()
        var closed = false
        val waitingTexts = mutableListOf<String>()

        override fun enabled(): Boolean = enabledFlag

        override fun open(
            repository: ContentRepository,
            episodeId: String,
            onWaiting: (String) -> Unit,
        ): RelayTrialPlayback {
            opens++
            openedEpisodes += episodeId
            onWaiting("正在由伴机转码…")
            waitingTexts += "正在由伴机转码…"
            failure?.let { throw it }
            return RelayTrialPlayback(
                sessionId = "sess-trial",
                host = "127.0.0.1:46521",
                hlsUrl = "http://127.0.0.1:46521/hls/sess-trial/index.m3u8",
                qualityLabel = "720P源",
                token = "tok",
            )
        }

        override fun stop(host: String, sessionId: String) {
            stops += host to sessionId
        }

        override fun close() {
            closed = true
        }
    }

    private val previousShape = PlaybackShapeMemory.current()

    @Before
    fun setUp() {
        PlaybackShapeMemory.restore(null)
    }

    @After
    fun tearDown() {
        PlaybackShapeMemory.restore(previousShape)
    }

    /** 构造内容接口夹具：ep1 全 bytevc2，ep2/3 是否可直连由参数控制。 */
    private fun backend(
        ep2Direct: Boolean,
        ep2Codec: String = if (ep2Direct) "h264" else "bytevc2",
        relay: TrialRelayGateway? = null,
    ): PublicFeedBackend {
        val file = ByteArray(1024 * 1024)
        java.nio.ByteBuffer.wrap(file).putInt(8).put("ftyp".toByteArray()).putInt(8).put("moov".toByteArray())
        val ids = listOf("10101", "10102", "10103")
        fun model(id: String): String {
            val codec = if (id == "10102") ep2Codec else "bytevc2"
            return JSONObject()
                .put("code", 0)
                .put(
                    "data",
                    JSONObject().put(
                        id,
                        JSONObject().put(
                            "video_model",
                            JSONObject().put(
                                "video_list",
                                JSONArray().put(
                                    JSONObject()
                                        .put("main_url", "https://example.test/$id.mp4")
                                        .put(
                                            "video_meta",
                                            JSONObject()
                                                .put("definition", "720p")
                                                .put("codec_type", codec)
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
        }
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val range = req.header("Range")
                    if (range != null) {
                        val bounds = range.removePrefix("bytes=").split('-').map(String::toInt)
                        val start = bounds[0]
                        val end = minOf(bounds[1], file.size - 1)
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(206)
                            .message("partial")
                            .header("Content-Range", "bytes $start-$end/${file.size}")
                            .body(file.copyOfRange(start, end + 1).toResponseBody("video/mp4".toMediaType()))
                            .build()
                    }
                    val json =
                        when {
                            path.startsWith("/reading/bookapi/video_tab/") ->
                                """{"code":100103,"message":"PARAM_INVALID","data":null}"""
                            path == "/detail" ->
                                """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"101","series_title":"缓存作品","vid_list":["10101","10102","10103"]}}}};</script>"""
                            else -> {
                                val body =
                                    req.body?.let { b ->
                                        okio.Buffer().also { b.writeTo(it) }.readUtf8()
                                    }.orEmpty()
                                val id = ids.firstOrNull { body.contains(it) } ?: ids.first()
                                model(id)
                            }
                        }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
        return PublicFeedBackend(
            720,
            http = http,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
            relay = relay,
        )
    }

    private val series = Series("101", "缓存作品")

    @Test
    fun directSecondEpisodePlayableDoesNotCreateRelaySession() {
        val gateway = FakeGateway()
        val backend = backend(ep2Direct = true, relay = gateway)
        try {
            backend.trial(series).use { clip ->
                assertNull("直连成功后不得走伴机", clip.relay)
                assertEquals("10102", clip.episodeId)
                assertEquals(2, clip.trialEpisodeIndex)
                assertEquals(0, gateway.opens)
            }
        } finally {
            backend.close()
        }
        assertTrue("关闭后端时释放网关", gateway.closed)
    }

    @Test
    fun allFirstThreeUnplayableCreatesRelaySessionForFirstEpisode() {
        val gateway = FakeGateway()
        val backend = backend(ep2Direct = false, relay = gateway)
        val hints = mutableListOf<String>()
        try {
            backend.trial(series) { text -> hints += text }.use { clip ->
                assertEquals("10101", clip.episodeId)
                assertEquals(1, clip.trialEpisodeIndex)
                assertNull("伴机片段没有直连视频", clip.video)
                val relay = clip.relay
                assertTrue("应返回伴机源", relay != null)
                assertEquals("sess-trial", relay!!.sessionId)
                assertEquals("http://127.0.0.1:46521/hls/sess-trial/index.m3u8", relay.hlsUrl)
                assertEquals("tok", relay.token)
                assertEquals("720P源", relay.qualityLabel)
                assertEquals(1, gateway.opens)
                assertEquals(listOf("10101"), gateway.openedEpisodes)
                assertTrue(hints.contains("正在由伴机转码…"))
            }
        } finally {
            backend.close()
        }
        assertEquals(listOf("127.0.0.1:46521" to "sess-trial"), gateway.stops)
    }

    @Test
    fun allUnplayableWithoutEnabledRelayKeepsExistingFailureAndNeverSkips() {
        val gateway = FakeGateway(enabledFlag = false)
        val backend = backend(ep2Direct = false, relay = gateway)
        try {
            val error = assertThrows(IOException::class.java) { backend.trial(series).close() }
            assertEquals("该剧暂无电视可解码的清晰度", error.message)
            assertEquals(0, gateway.opens)
        } finally {
            backend.close()
        }
    }

    @Test
    fun relayFailurePropagatesWithoutFallbackToOtherEpisode() {
        val gateway = FakeGateway(failure = RelayException("伴机不可达（1.2.3.4:46521）"))
        val backend = backend(ep2Direct = false, relay = gateway)
        try {
            val error = assertThrows(RelayException::class.java) { backend.trial(series).close() }
            assertTrue(error.message.orEmpty().contains("伴机不可达"))
            assertEquals(1, gateway.opens)
            assertEquals(listOf("10101"), gateway.openedEpisodes)
        } finally {
            backend.close()
        }
    }

    @Test
    fun preloadAndSpeculativeTrialNeverCreateRelaySession() {
        val gateway = FakeGateway()
        val backend = backend(ep2Direct = false, relay = gateway)
        try {
            val error = assertThrows(IOException::class.java) { backend.preload(series) }
            assertEquals("该剧暂无电视可解码的清晰度", error.message)
            assertEquals("后台预加载不得创建伴机会话", 0, gateway.opens)
        } finally {
            backend.close()
        }
    }
}
