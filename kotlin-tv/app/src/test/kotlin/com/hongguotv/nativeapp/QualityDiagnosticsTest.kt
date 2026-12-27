// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.util.DisplayMetrics
import com.hongguotv.core.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26])
class QualityDiagnosticsTest {
    @Test fun decoderLineIncludesModeAndLessonKeys() {
        val line = QualityDiagnostics.decoderLine(DecoderMode.AUTO, listOf("hvc1|1080|1920|2|1000"))
        assertEquals("解码 自动 · 失败经验 hvc1|1080|1920", line)
        assertNull(QualityDiagnostics.decoderLine(DecoderMode.AUTO, emptyList()))
    }

    @Test fun bitrateIsExplicitAboutEstimateAndMissingData() {
        assertEquals("视频平均码率  2.50 Mbps", QualityDiagnostics.bitrate(2500000, 1, 1))
        assertEquals("估算总码率  4.00 Mbps（含音频）", QualityDiagnostics.bitrate(-1, 500000, 1000))
        assertEquals("码率  未提供", QualityDiagnostics.bitrate(null, 22, -1))
    }

    @Test fun cachedSelectionIsPerVideoAndContainsNoAddress() {
        val low = Rendition(720, "bytevc1", 720, 1280, "https://example.com/private", null)
        val high = low.copy(quality = 1080, width = 1080, height = 1920)
        val http = OkHttpClient()
        val video = RemoteVideo(http, low.toStreamInfo())
        QualityDiagnostics.remember(video, StreamLadder(listOf(high, low)), low)
        val current = QualityDiagnostics.tiers(video)
        assertTrue(QualityDiagnostics.selection(current, 1080).contains("已降档"))
        assertTrue(QualityDiagnostics.selection(current, 720).contains("达到"))
        assertNull(QualityDiagnostics.tiers(RemoteVideo(http, low.toStreamInfo())))
        QualityDiagnostics.remember(video, StreamLadder(listOf(low)), low)
        val report = QualityDiagnostics.snapshot(null, video, VideoTracks.Track("hvc1", 720, 1280),
            1, 1080, "720P", "适应", "硬解", DisplayMetrics(), false)
        assertTrue(report.sources.contains("低于设置上限"))
        assertTrue(report.playback.contains("720 × 1280"))
        assertFalse(report.toString().contains("private"))
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val tools = TvTools(activity.get())
        try {
            tools.showQualityReport(report, android.view.View(activity.get()))
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
        } finally {
            tools.destroy()
            activity.pause().stop().destroy()
        }
    }
}
