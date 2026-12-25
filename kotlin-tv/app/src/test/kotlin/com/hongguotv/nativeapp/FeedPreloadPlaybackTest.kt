// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.hongguotv.core.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
@LooperMode(LooperMode.Mode.PAUSED)
class FeedPreloadPlaybackTest {
    @Test
    fun realMedia3ManagerRegistersRemovesSelectsAndClearsSourcesOnBothSupportedApis() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val playback = Media3TrialPlayback(controller.get())
        fun clip(id: String) =
            TrialClip(
                Detail(Series(id, "测试"), listOf(id + "01")),
                RemoteVideo(OkHttpClient(), StreamInfo("https://example.test/video", null, "测试")),
            )
        val first = clip("1")
        val second = clip("2")
        try {
            playback.setCurrentIndex(0)
            assertFalse(playback.select(first, 0, false))
            playback.queue(first, 0)
            playback.queue(first, 0)
            playback.queue(second, 1)
            playback.remove("2")
            assertFalse(playback.select(second, 0, false))
            assertTrue(playback.select(first, 0, false))
            playback.pause()
            assertFalse(playback.canPrefetch())
            playback.clear()
            assertFalse(playback.select(first, 0, false))
        } finally {
            playback.release()
            first.close()
            second.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun relayHlsSourceQueuesSelectsRemovesAndClearsWithoutTouchingDirectPreload() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val playback = Media3TrialPlayback(controller.get())
        val stopped = mutableListOf<String>()
        fun relayClip(id: String) =
            TrialClip(
                Detail(Series(id, "伴机测试"), listOf(id + "01")),
                video = null,
                relay =
                    RelayTrialSource(
                        hlsUrl = "http://127.0.0.1:1/hls/$id/index.m3u8",
                        sessionId = "sess-$id",
                        host = "127.0.0.1:46521",
                        token = "tok",
                        qualityLabel = "720P源",
                        stop = { _, session -> stopped += session },
                    ),
            )
        val relay = relayClip("r1")
        val direct = TrialClip(
            Detail(Series("d1", "直连测试"), listOf("d101")),
            RemoteVideo(OkHttpClient(), StreamInfo("https://example.test/video", null, "720P")),
        )
        try {
            playback.setCurrentIndex(0)
            assertFalse(playback.select(relay, 0, false))
            playback.queue(relay, 0)
            playback.queue(direct, 1)
            assertTrue(playback.select(relay, 0, false))
            playback.pause()
            playback.clear()
            assertFalse("清理后伴机片段不可再选", playback.select(relay, 0, false))
            // 伴机片段的关闭由上层调用，播放器不负责发送 DELETE。
            relay.close()
            relay.close()
            assertEquals(listOf("sess-r1"), stopped)
        } finally {
            playback.release()
            relay.close()
            direct.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun relayDataSourceSendsConfiguredTokenHeaderAndSkipsBlankToken() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        server.start()
        try {
            val withToken = relayTrialDataSourceFactory("tok-123").createDataSource()
            withToken.open(DataSpec(Uri.parse(server.url("/hls/token.m3u8").toString())))
            assertEquals("tok-123", server.takeRequest().getHeader("X-Relay-Token"))
            withToken.close()

            val withoutToken = relayTrialDataSourceFactory("").createDataSource()
            withoutToken.open(DataSpec(Uri.parse(server.url("/hls/plain.m3u8").toString())))
            assertNull(server.takeRequest().getHeader("X-Relay-Token"))
            withoutToken.close()
        } finally {
            server.shutdown()
        }
    }
}
