package com.hongguotv.nativeapp

import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackQueueTest {
    @Test fun backBufferFollowsDeviceBudget() {
        assertEquals(15_000, EpisodeBuffer.backMs(true, 256))
        assertEquals(15_000, EpisodeBuffer.backMs(false, 128))
        assertEquals(60_000, EpisodeBuffer.backMs(false, 256))
    }

    @Test fun longerBufferPreservesStartupAndSmallHeapBudget() {
        val mib = 1024 * 1024
        assertEquals(12 * mib, EpisodeBuffer.targetBytes(true, 256))
        assertEquals(12 * mib, EpisodeBuffer.targetBytes(false, 128))
        assertEquals(16 * mib, EpisodeBuffer.targetBytes(false, 256))
        assertEquals(30_000, EpisodeBuffer.MIN_MS)
        assertEquals(300_000, EpisodeBuffer.MAX_MS)
        assertEquals(1000, EpisodeBuffer.START_MS)
        assertEquals(2000, EpisodeBuffer.RESUME_MS)
    }

    private fun get(target: Any, name: String) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any? {
        val method = target.javaClass.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return method.invoke(target, *args)
    }

    private fun blockDuplicateMetadataRequests(activity: MainActivity): AtomicInteger {
        val requests = AtomicInteger()
        val http =
            OkHttpClient.Builder()
                .addInterceptor {
                    requests.incrementAndGet()
                    throw java.io.IOException("测试禁止重复获取播放信息")
                }
                .build()
        set(
            activity,
            "repository",
            ContentRepository(http, playbackSession = testPlaybackDeviceSession()),
        )
        return requests
    }

    private class QueuePlayer {
        val items = mutableListOf(MediaItem.Builder().setMediaId("101").build())
        val calls = mutableListOf<String>()
        var buffered = 0L
        var currentMs = 0L
        var duration = 90000L
        var state = Player.STATE_READY
        var index = 0
        val player =
            Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java),
            ) { _, method, args ->
                calls += method.name
                when (method.name) {
                    "getCurrentMediaItem" -> items.getOrNull(index)
                    "getMediaItemCount" -> items.size
                    "getCurrentMediaItemIndex" -> index
                    "getCurrentPosition" -> currentMs
                    "getDuration" -> duration
                    "getBufferedPosition" -> buffered
                    "getPlaybackState" -> state
                    "getPlaybackParameters" -> PlaybackParameters(1f)
                    "getPlayWhenReady",
                    "isPlaying" -> true
                    "hasNextMediaItem" -> index + 1 < items.size
                    "addMediaSource" -> {
                        items += (args!![0] as MediaSource).mediaItem
                        null
                    }
                    "removeMediaItems" -> {
                        val start = args!![0] as Int
                        val end = args[1] as Int
                        items.subList(start, end).clear()
                        if (start < index) index -= (end - start)
                        null
                    }
                    "seekToNextMediaItem" -> {
                        index++
                        null
                    }
                    "clearMediaItems" -> {
                        items.clear()
                        index = 0
                        null
                    }
                    "setMediaSource" -> {
                        items.clear()
                        items += (args!![0] as MediaSource).mediaItem
                        index = 0
                        null
                    }
                    else ->
                        when (method.returnType) {
                            java.lang.Boolean.TYPE -> false
                            java.lang.Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                }
            } as ExoPlayer
    }

    private fun fixture(test: (MainActivity, QueuePlayer, Library, RemoteVideo) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            (get(get(activity, "cloudAccount")!!, "worker") as ExecutorService)
                .submit {}
                .get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            library.autoNext = true
            val data = Detail(Series("1", "接续测试", badge = "共3集"), listOf("101", "102", "103"))
            val fake = QueuePlayer()
            set(activity, "detail", data)
            set(activity, "screen", "player")
            set(activity, "foreground", true)
            set(activity, "player", fake.player)
            set(activity, "episodeIndex", 0)
            set(activity, "playbackReady", true)
            set(activity, "playbackTitle", TextView(activity))
            set(activity, "controls", LinearLayout(activity))
            set(activity, "hud", LinearLayout(activity))
            set(activity, "playbackText", TextView(activity))
            set(activity, "progressBar", android.widget.ProgressBar(activity))
            set(activity, "episodeDuration", 90000L)
            val remote =
                RemoteVideo(OkHttpClient(), StreamInfo("https://example.com/next", null, "720P"))
            @Suppress("UNCHECKED_CAST")
            val slot = get(activity, "preparedNext") as PreparedSlot<RemoteVideo>
            val key = "102:${library.maxQuality}"
            slot.complete(slot.begin(key), key, remote)
            test(activity, fake, library, remote)
        } finally {
            // No formal playback tick/network is started by these tests.
            set(activity, "foreground", false)
            controller.destroy()
        }
    }

    private fun finaleButtons(activity: MainActivity): List<TextView> {
        val panel = get(activity, "finalePanel") as FinalePanel
        return (0 until panel.childCount).map { panel.getChildAt(it) }
            .filterIsInstance<LinearLayout>().filter { it.visibility == android.view.View.VISIBLE }
            .flatMap { row -> (0 until row.childCount).map { row.getChildAt(it) as TextView } }
            .filter { it.visibility == android.view.View.VISIBLE }
    }

    @Test fun finaleNeverLoadsForOrdinaryEpisodesOrSleepStop() = fixture { activity, fake, library, _ ->
        val requests = blockDuplicateMetadataRequests(activity)
        library.autoNext = false
        fake.state = Player.STATE_ENDED
        val data = get(activity, "detail") as Detail
        invoke(activity, "onEpisodeEnded", data, fake.player)
        assertNull(get(activity, "finalePanel"))
        set(activity, "episodeIndex", 2)
        library.autoNext = true
        library.seasonAutoplay = true
        set(activity, "requestedAutoplay", true)
        (get(activity, "sleepTimer") as SleepTimer).afterEpisodes(1)
        invoke(activity, "onEpisodeEnded", data, fake.player)
        assertTrue(get(activity, "sleepStopped") as Boolean)
        assertNull(get(activity, "finalePanel"))
        assertNull((get(activity, "finaleWork") as PageWork).workJob)
        assertEquals(0, requests.get())
    }

    @Test fun finaleRestoresSuggestionAfterDetailsWithoutRestartingPlayback() = fixture { activity, fake, library, _ ->
        val calls = AtomicInteger()
        val repo = ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            if (!chain.request().url.encodedPath.contains("/plan/")) throw java.io.IOException("测试不加载详情")
            val plan = """{"code":0,"data":[
                {"show_type":547,"video_data":[{"series_id":"201","title":"接续测试第二季","content_type":1007}]},
                {"show_type":506,"cell_data":[{"video_data":[
                    {"series_id":"301","title":"第一部","content_type":1,"episode_cnt":7,"cover":"a"},
                    {"series_id":"302","title":"第二部","content_type":1004,"episode_cnt":8,"cover":"b"}
                ]}]}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(plan.toResponseBody()).build()
        }.build())
        set(activity, "repository", repo)
        library.seasonAutoplay = false
        set(activity, "episodeIndex", 2)
        set(activity, "directPlayback", true)
        fake.state = Player.STATE_ENDED
        invoke(activity, "onEpisodeEnded", get(activity, "detail")!!, fake.player)
        val initial = finaleButtons(activity)
        assertEquals(listOf("重播本集", "选集"), initial.map { it.text })
        assertTrue(initial.first().hasFocus())
        initial.last().requestFocus()
        (get(activity, "finaleWork") as PageWork).workJob!!.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
        val actions = finaleButtons(activity)
        assertEquals(1, calls.get())
        assertEquals(listOf("重播本集", "查看下一季", "选集", "看看其他剧"), actions.map { it.text })
        assertTrue(initial.last().hasFocus())
        assertEquals(actions[1].id, actions[2].nextFocusLeftId)
        actions.last().performClick()
        val cards = finaleButtons(activity)
        assertEquals(listOf("第一部", "第二部"), cards.map { it.text })
        assertEquals(cards.last().id, cards.first().nextFocusRightId)
        assertTrue(cards.first().hasFocus())
        cards.last().requestFocus()
        cards.last().performClick()
        assertEquals("detail", get(activity, "screen"))
        assertEquals("302", (get(activity, "pendingDetail") as Series).id)
        assertTrue("release" in fake.calls)
        invoke(activity, "goBack")
        assertEquals("finale", get(activity, "screen"))
        assertEquals(true, get(activity, "directPlayback"))
        assertTrue(finaleButtons(activity).last().hasFocus())
        invoke(activity, "goBack")
        assertEquals("看看其他剧", finaleButtons(activity).single { it.hasFocus() }.text)
        assertFalse("play" in fake.calls)
        assertNull(get(activity, "player"))
    }

    @Test fun replayCancelsOutstandingRecommendationsAndLateResultCannotReopenPanel() =
        fixture { activity, fake, library, _ ->
            library.autoNext = false
            fake.state = Player.STATE_ENDED
            set(activity, "episodeIndex", 2)
            blockDuplicateMetadataRequests(activity)
            invoke(activity, "onEpisodeEnded", get(activity, "detail")!!, fake.player)
            val task = get(activity, "finaleWork") as PageWork
            task.workJob!!.get(5, TimeUnit.SECONDS)
            finaleButtons(activity).first().performClick()
            ShadowLooper.idleMainLooper()
            assertTrue("seekTo" in fake.calls && "play" in fake.calls)
            assertNull(task.workJob)
            assertNull(get(activity, "finalePanel"))
            assertFalse(get(activity, "panel") as Boolean)
        }

    @Test fun seasonLookupTakesPriorityAndOnlyFallsBackWhenStillAtTheEnd() =
        fixture { activity, fake, library, _ ->
            library.seasonAutoplay = true
            library.autoNext = true
            val calls = AtomicInteger()
            set(activity, "repository", ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                val result = """{"code":0,"data":[{"show_type":547,"video_data":[
                    {"series_id":"201","title":"接续测试第二季","content_type":1007}
                ]}]}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                    .body(result.toResponseBody()).build()
            }.build()))
            fake.state = Player.STATE_ENDED
            set(activity, "episodeIndex", 2)
            set(activity, "requestedAutoplay", true)
            set(activity, "pausedForLifecycle", false)
            invoke(activity, "onEpisodeEnded", get(activity, "detail")!!, fake.player)
            assertEquals("WAITING", get(activity, "seasonState")?.toString())
            assertNull(get(activity, "finalePanel"))
            (get(activity, "pageWork") as PageWork).workJob!!.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            assertEquals("UNMATCHED", get(activity, "seasonState")?.toString())
            (get(activity, "finaleWork") as PageWork).workJob!!.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            assertEquals(listOf("重播本集", "查看下一季", "选集"), finaleButtons(activity).map { it.text })
            assertFalse("play" in fake.calls)
            assertEquals(1, calls.get())
            invoke(activity, "goBack")
            assertNull(get(activity, "finalePanel"))
            assertEquals("player", get(activity, "screen"))
            invoke(activity, "showAfterSeasonLookup")
            assertNull(get(activity, "finalePanel"))
        }

    @Test fun finaleRestoresEpisodeAnchorAndNextSeasonFocusOnReturn() =
        fixture { activity, fake, _, _ ->
            val data = get(activity, "detail") as Detail
            val next = RelatedWork(Series("202", "接续测试第二季"), "", false)
            val visit = FinaleVisit(SeriesFinale(next), null, false)
            set(activity, "player", null)
            invoke(activity, "restoreFinale", data, visit)
            val buttons = finaleButtons(activity)
            assertEquals("下一季详情", buttons.single { it.hasFocus() }.text)
            buttons.last().requestFocus()
            val snapshot = (get(activity, "finalePanel") as FinalePanel).snapshot(false)
            invoke(activity, "restoreFinale", data, snapshot)
            assertEquals("选集", finaleButtons(activity).single { it.hasFocus() }.text)
            assertFalse("play" in fake.calls)
        }

    @Test fun seekFromFinaleClearsPendingTapAndClosesPanel() = fixture { activity, fake, library, _ ->
        library.autoNext = false
        fake.state = Player.STATE_ENDED
        set(activity, "episodeIndex", 2)
        blockDuplicateMetadataRequests(activity)
        invoke(activity, "onEpisodeEnded", get(activity, "detail")!!, fake.player)
        assertNotNull(get(activity, "finalePanel"))
        set(activity, "pendingSeek", 80000L)
        val handler = get(activity, "main") as android.os.Handler
        handler.postDelayed(get(activity, "seekRunnable") as Runnable, 200)
        invoke(activity, "seekTo", 30000L)
        assertNull(get(activity, "finalePanel"))
        assertNull(get(activity, "pendingSeek"))
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        assertEquals(1, fake.calls.count { it == "seekTo" })
    }

    private fun arrow(activity: MainActivity, time: Long, up: Boolean = false, repeat: Int = 0) {
        val event = KeyEvent(0, time, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT, repeat)
        activity.dispatchKeyEvent(event)
    }

    @Test @Config(sdk = [29])
    fun firstTapLoadsWithoutHoldAndRepeatedTapsReusePendingSheet() = fixture { activity, fake, _, remote ->
        val board = requireNotNull(SeekStoryboard.parse(org.json.JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":90,"img_url":"https://a.douyinpic.com/tap"}]}""")))
        val tasks = mutableListOf<Runnable>()
        val overlay = SeekPreview(activity, { tasks.add(it) }) { _, _ ->
            android.graphics.Bitmap.createBitmap(680, 1200, android.graphics.Bitmap.Config.ARGB_8888)
        }
        set(activity, "video", RemoteVideo(OkHttpClient(), remote.info, board))
        set(activity, "preview", overlay)
        fake.buffered = 80000
        arrow(activity, 0)
        arrow(activity, 10, up = true)
        assertEquals(1, tasks.size)
        arrow(activity, 50)
        arrow(activity, 60, up = true)
        assertEquals(1, tasks.size)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(1, fake.calls.count { it == "seekTo" })
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(android.view.View.VISIBLE, overlay.visibility)
        ShadowLooper.idleMainLooper(800, TimeUnit.MILLISECONDS)
        assertEquals(android.view.View.GONE, overlay.visibility)
        arrow(activity, 1100)
        arrow(activity, 1110, up = true)
        assertEquals(android.view.View.VISIBLE, overlay.visibility)
        assertEquals(1, tasks.size)
        invoke(activity, "releasePreview")
        assertNull(overlay.parent)
    }

    @Test fun tapsUpdateImmediatelyAndSeekOnceWithoutImages() = fixture { activity, fake, _, _ ->
        activity.getSharedPreferences("native-playback-v1", 0).edit().putInt("seek-seconds", 5).apply()
        repeat(4) { i ->
            arrow(activity, i * 80L)
            arrow(activity, i * 80L + 10, up = true)
            assertEquals((i + 1) * 5000L, get(activity, "pendingSeek"))
            ShadowLooper.idleMainLooper(80, TimeUnit.MILLISECONDS)
        }
        assertFalse("seekTo" in fake.calls)
        ShadowLooper.idleMainLooper(120, TimeUnit.MILLISECONDS)
        assertEquals(1, fake.calls.count { it == "seekTo" })
        assertNull(get(activity, "pendingSeek"))
        assertNull(get(activity, "preview"))
        arrow(activity, 500)
        arrow(activity, 550, up = true)
        invoke(activity, "releasePreview")
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        assertEquals(1, fake.calls.count { it == "seekTo" })
    }

    @Test @Config(sdk = [29])
    fun holdingAtEndKeepsTargetUntilReleaseAndRestartsHudTimer() = fixture { activity, fake, _, _ ->
        val handler = get(activity, "main") as android.os.Handler
        val hide = get(activity, "hideHud") as Runnable
        fake.currentMs = 89000L
        arrow(activity, 0)
        repeat(12) {
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            arrow(activity, (it + 1) * 500L, repeat = it + 1)
            assertFalse(handler.hasCallbacks(hide))
        }
        assertEquals(89500L, (get(activity, "seekGesture") as SeekGesture).target)
        assertFalse("seekTo" in fake.calls)
        arrow(activity, 6001, up = true)
        assertEquals(1, fake.calls.count { it == "seekTo" })
        assertTrue(handler.hasCallbacks(hide))
        arrow(activity, 6100)
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        invoke(activity, "releasePreview")
        assertFalse(handler.hasCallbacks(hide))
    }

    @Test fun earlyRepeatsCannotJumpAndNoStoryboardStillDrags() = fixture { activity, fake, _, _ ->
        set(activity, "waitingForFirstFrame", true)
        arrow(activity, 0)
        set(activity, "waitingForFirstFrame", false)
        repeat(8) { arrow(activity, 100L * it, repeat = it + 1) }
        arrow(activity, 850, up = true)
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS)
        assertNull(get(activity, "pendingSeek"))
        assertFalse("seekTo" in fake.calls)
        arrow(activity, 1000)
        ShadowLooper.idleMainLooper(700, TimeUnit.MILLISECONDS)
        assertEquals(1000L, (get(activity, "seekGesture") as SeekGesture).target)
        arrow(activity, 1701, up = true)
        assertEquals(1, fake.calls.count { it == "seekTo" })
    }

    @Test fun bufferBarTracksCurrentEpisodeOnlyAndResetsOnQueueTransition() =
        fixture { activity, fake, _, _ ->
            val bar = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
            bar.max = 1000
            set(activity, "progressBar", bar)
            fun refresh(buffered: Long, expected: Int) {
                fake.buffered = buffered
                invoke(activity, "updatePlaybackText")
                assertEquals(expected, bar.secondaryProgress)
            }
            set(activity, "pendingSeek", 72000L)
            refresh(45000, 500)
            assertEquals(0, bar.progress)
            val status = get(activity, "playbackText") as TextView
            assertTrue(status.text.contains("已缓冲 45 秒"))
            fake.currentMs = 9000
            refresh(45000, 500)
            assertEquals(100, bar.progress)
            assertTrue(status.text.contains("已缓冲 36 秒"))
            refresh(9000, 100)
            assertTrue(status.text.contains("暂无缓冲"))
            refresh(54000, 600)
            refresh(120000, 1000)
            set(activity, "relayBaseOffsetMs", 30000L)
            refresh(30000, 500)
            fake.duration = C.TIME_UNSET
            refresh(30000, 0)
            fake.duration = 90000L
            refresh(60000, 750)
            invoke(activity, "resetQueuedPlayback", "下一集", false)
            assertEquals(0, bar.progress)
            assertEquals(0, bar.secondaryProgress)
            assertFalse("seekTo" in fake.calls)
        }

    @Test fun seasonSettingHintOnlyAtEndOfFinalEpisode() = fixture { activity, fake, library, _ ->
        library.seasonAutoplay = false
        fake.state = Player.STATE_ENDED
        val status = get(activity, "playbackText") as TextView
        invoke(activity, "updatePlaybackText")
        assertFalse(status.text.contains("跨季"))
        set(activity, "episodeIndex", 2)
        invoke(activity, "updatePlaybackText")
        assertTrue(status.text.contains("跨季自动连播未开启"))
        library.seasonAutoplay = true
        invoke(activity, "updatePlaybackText")
        assertFalse(status.text.contains("未开启"))
    }

    @Test
    fun upOpensTwoRowControlsWithoutPausingAndClockModesRemainIndependent() =
        fixture { activity, fake, library, _ ->
            val hud = LinearLayout(activity).apply { visibility = android.view.View.GONE }
            val controls = LinearLayout(activity)
            val clock = android.widget.TextClock(activity)
            set(activity, "hud", hud)
            set(activity, "controls", controls)
            set(activity, "playbackText", TextView(activity))
            set(activity, "progressBar", android.widget.ProgressBar(activity))
            set(activity, "playbackClock", clock)
            val before = fake.player.playWhenReady
            activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP))
            assertEquals(android.view.View.VISIBLE, hud.visibility)
            assertEquals(true, get(activity, "panel"))
            assertEquals(android.view.View.VISIBLE, clock.visibility)
            assertEquals(2, controls.childCount)
            assertEquals(4, (controls.getChildAt(0) as LinearLayout).childCount)
            assertEquals(3, (controls.getChildAt(1) as LinearLayout).childCount)
            assertEquals(before, fake.player.playWhenReady)
            invoke(activity, "hidePlaybackOverlay")
            assertEquals(android.view.View.GONE, clock.visibility)
            library.clockMode = 2
            invoke(activity, "updateClock")
            assertEquals(android.view.View.VISIBLE, clock.visibility)
            library.clockMode = 0
            invoke(activity, "updateClock")
            assertEquals(android.view.View.GONE, clock.visibility)
        }

    @Test
    fun automaticTransitionReusesPlayerAndUpdatesEpisodeProgress() =
        fixture { activity, fake, library, remote ->
            invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
            assertEquals(listOf("101", "102"), fake.items.map { it.mediaId })
            fake.index = 1
            assertEquals(true, invoke(activity, "advanceQueuedEpisode", 90000L, true))
            assertEquals(android.view.View.GONE, (get(activity, "hud") as LinearLayout).visibility)
            invoke(activity, "playbackFirstFrame")
            assertEquals(android.view.View.GONE, (get(activity, "hud") as LinearLayout).visibility)
            activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP))
            assertEquals(android.view.View.VISIBLE, (get(activity, "hud") as LinearLayout).visibility)
            assertEquals(1, get(activity, "episodeIndex"))
            assertSame(remote, get(activity, "video"))
            assertNull(get(activity, "queuedNext"))
            assertEquals(listOf("102"), fake.items.map { it.mediaId })
            assertEquals("102", library.progress("1")?.episodeId)
            assertEquals(0L, library.progress("1")?.position)
            assertFalse(
                fake.calls.any {
                    it in listOf("stop", "clearMediaItems", "setMediaSource", "prepare", "release")
                }
            )
        }

    @Test
    fun manualNextUsesQueuedSourceWithoutConsumingEpisodeSleepCount() =
        fixture { activity, fake, library, _ ->
            val timer = get(activity, "sleepTimer") as SleepTimer
            timer.afterEpisodes(3)
            invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
            invoke(activity, "playEpisode", 1, 0L, true, false, false, false, false)
            assertTrue(fake.calls.contains("seekToNextMediaItem"))
            assertEquals(true, invoke(activity, "advanceQueuedEpisode", 12000L, false))
            assertEquals(3, timer.episodesLeft)
            assertEquals("102", library.progress("1")?.episodeId)
            assertFalse(
                fake.calls.any {
                    it in listOf("stop", "clearMediaItems", "setMediaSource", "prepare")
                }
            )
        }

    @Test
    fun cancellationDropsOnlyQueuedSourceAndClosesItsResource() =
        fixture { activity, fake, library, remote ->
            invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
            invoke(activity, "cancelPrefetch")
            assertEquals(listOf("101"), fake.items.map { it.mediaId })
            assertNull(get(activity, "queuedNext"))
            assertThrows(java.io.IOException::class.java) { remote.read(0, 1) }
            assertFalse(fake.calls.contains("stop"))
        }

    @Test
    fun relayPlaybackCanQueueDirectNextSource() =
        fixture { activity, fake, library, _ ->
            (get(activity, "relaySession") as RelaySessionState).replace("sid-relay", "sid-relay", null)
            invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
            assertEquals(listOf("101", "102"), fake.items.map { it.mediaId })
            assertNotNull(get(activity, "queuedNext"))
            assertTrue(fake.calls.contains("addMediaSource"))
            @Suppress("UNCHECKED_CAST")
            val slot = get(activity, "preparedNext") as PreparedSlot<RemoteVideo>
            assertFalse(slot.isFresh("102:${library.maxQuality}"))
        }

    @Test
    fun timerAndQualityMismatchPreventQueueing() = fixture { activity, fake, library, _ ->
        invoke(activity, "queuePreparedEpisode", "102:wrong-quality")
        assertEquals(1, fake.items.size)
        (get(activity, "sleepTimer") as SleepTimer).afterEpisodes(1)
        invoke(activity, "queuePreparedEpisode", "102:${library.maxQuality}")
        assertEquals(1, fake.items.size)
        assertNull(get(activity, "queuedNext"))
    }

    @Test
    fun switchingToAnInFlightNextEpisodeDoesNotCancelAndRestartItsPreparation() =
        fixture { activity, fake, library, remote ->
            val metadataRequests = blockDuplicateMetadataRequests(activity)
            @Suppress("UNCHECKED_CAST")
            val slot = get(activity, "preparedNext") as PreparedSlot<RemoteVideo>
            val key = "102:${library.maxQuality}"
            assertSame(remote, slot.take(key))
            val ticket = slot.begin(key)
            val started = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val worker = get(activity, "prefetchWorker") as ExecutorService
            val scope = RequestScope()
            val http = OkHttpClient()
            val job =
                worker.submit {
                    started.countDown()
                    finish.await(5, TimeUnit.SECONDS)
                    slot.complete(ticket, key, remote)
                }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                (get(activity, "prefetch") as EpisodePrefetch).start(key, scope, http) { job }
                set(activity, "playerView", PlayerView(activity))
                set(activity, "hud", LinearLayout(activity))
                set(activity, "playbackText", TextView(activity))
                set(activity, "progressBar", android.widget.ProgressBar(activity))
                invoke(activity, "playEpisode", 1, 0L, true, false, false, true, false)
                assertEquals(android.view.View.GONE, (get(activity, "hud") as LinearLayout).visibility)
                assertFalse(
                    "Switching to the next episode must retain its running request",
                    job.isCancelled,
                )
                finish.countDown()
                checkNotNull((get(activity, "pageWork") as PageWork).workJob).get(5, TimeUnit.SECONDS)
                ShadowLooper.idleMainLooper()
                invoke(activity, "playbackFirstFrame")
                assertEquals(android.view.View.GONE, (get(activity, "hud") as LinearLayout).visibility)
                assertSame(remote, get(activity, "video"))
                assertSame(http, get(activity, "playbackHttp"))
                assertEquals(1, get(activity, "episodeIndex"))
                assertEquals("102", fake.items.single().mediaId)
                assertEquals(0, metadataRequests.get())
            } finally {
                finish.countDown()
            }
        }

    @Test
    fun nextTransportKeepsSessionAndPlaybackTimeoutsButOwnsItsCancellation() =
        fixture { activity, _, _, _ ->
            val root = (get(activity, "repository") as ContentRepository).http
            val transport = invoke(activity, "newPrefetchTransport") as OkHttpClient
            try {
                assertSame(root.cookieJar, transport.cookieJar)
                assertEquals(root.connectTimeoutMillis, transport.connectTimeoutMillis)
                assertEquals(root.readTimeoutMillis, transport.readTimeoutMillis)
                assertEquals(root.callTimeoutMillis, transport.callTimeoutMillis)
                assertNotSame(root.dispatcher, transport.dispatcher)
                assertNotSame(root.connectionPool, transport.connectionPool)
                transport.dispatcher.cancelAll()
                assertFalse(root.dispatcher.executorService.isShutdown)
            } finally {
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun automaticRecoveryKeepsTheActualFailureVisible() = fixture { activity, _, _, _ ->
        val text = TextView(activity)
        set(activity, "hud", LinearLayout(activity))
        set(activity, "playbackText", text)
        set(activity, "progressBar", android.widget.ProgressBar(activity))
        invoke(
            activity,
            "playerFailure",
            PlaybackException(
                "fixture",
                EmptyPlaybackResponseException(),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
        assertTrue(text.text.toString().contains("播放信息接口返回空响应"))
        assertTrue(get(activity, "playError") == true)
    }

    @Test
    fun leavingWhileWaitingCancelsPromotedRequestAndClosesALateResult() =
        fixture { activity, _, library, remote ->
            val metadataRequests = blockDuplicateMetadataRequests(activity)
            @Suppress("UNCHECKED_CAST")
            val slot = get(activity, "preparedNext") as PreparedSlot<RemoteVideo>
            val key = "102:${library.maxQuality}"
            assertSame(remote, slot.take(key))
            val ticket = slot.begin(key)
            val started = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val worker = get(activity, "prefetchWorker") as ExecutorService
            val root = (get(activity, "repository") as ContentRepository).http
            val http = invoke(activity, "newPrefetchTransport") as OkHttpClient
            val job =
                worker.submit {
                    started.countDown()
                    try {
                        finish.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // 模拟取消时已经在返回途中的结果，确保迟到资源也会被关闭。
                        finish.await(5, TimeUnit.SECONDS)
                    }
                    slot.complete(ticket, key, remote)
                }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                (get(activity, "prefetch") as EpisodePrefetch).start(key, RequestScope(), http) { job }
                set(activity, "playerView", PlayerView(activity))
                set(activity, "hud", LinearLayout(activity))
                set(activity, "playbackText", TextView(activity))
                set(activity, "progressBar", android.widget.ProgressBar(activity))
                invoke(activity, "playEpisode", 1, 0L, true, false, false, false, false)
                assertFalse(job.isCancelled)
                invoke(activity, "invalidatePage")
                assertTrue(job.isCancelled)
                assertNull((get(activity, "prefetch") as EpisodePrefetch).promotedPreparation)
                finish.countDown()
                worker.submit {}.get(5, TimeUnit.SECONDS)
                (get(activity, "networkCleanup") as ExecutorService)
                    .submit {}
                    .get(5, TimeUnit.SECONDS)
                ShadowLooper.idleMainLooper()
                assertFalse(slot.isFresh(key))
                assertThrows(java.io.IOException::class.java) { remote.read(0, 1) }
                assertTrue(http.dispatcher.executorService.isShutdown)
                assertFalse(root.dispatcher.executorService.isShutdown)
                assertEquals(0, metadataRequests.get())
            } finally {
                finish.countDown()
            }
        }

    @Test
    fun automaticNextShowsPreparingHintOnlyBeforeFirstFrame() =
        fixture { activity, _, _, _ ->
            val hud = get(activity, "hud") as LinearLayout
            val text = get(activity, "playbackText") as TextView
            set(activity, "waitingForFirstFrame", true)
            set(activity, "hideAutoplayOverlay", true)
            set(activity, "panel", false)
            set(activity, "playError", false)
            (get(activity, "showAutoNextHint") as Runnable).run()
            assertEquals(android.view.View.VISIBLE, hud.visibility)
            assertEquals("正在准备下一集…", text.text.toString())
            invoke(activity, "playbackFirstFrame")
            assertEquals(android.view.View.GONE, hud.visibility)
        }

    @Test fun replacedRequestsCannotPublishOnSamePage() = fixture { activity, _, _, _ ->
        val work = MainActivity::class.java.declaredMethods.single { it.name == "work" }
            .apply { isAccessible = true }
        val events = mutableListOf<String>()
        fun submit(action: () -> Any) {
            val done: (Any) -> Unit = { events.add(it.toString()) }
            val failed: (Throwable) -> Unit = { events.add("failed") }
            work.invoke(activity, action, done, failed)
            checkNotNull((get(activity, "pageWork") as PageWork).workJob).get(5, TimeUnit.SECONDS)
        }
        submit { java.io.Closeable { events.add("closed") } }
        submit { throw java.io.IOException("过期请求") }
        submit { "latest" }
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("closed", "latest"), events)
    }
}
