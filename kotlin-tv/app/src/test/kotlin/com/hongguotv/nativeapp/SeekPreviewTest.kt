// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.hongguotv.core.SeekStoryboard
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26, 29])
@LooperMode(LooperMode.Mode.PAUSED)
class SeekPreviewTest {
    private val moves = mutableListOf<Pair<Long, Boolean>>()
    private val commits = mutableListOf<Pair<Long?, Long>>()
    private val gesture = SeekGesture(Handler(Looper.getMainLooper()),
        { ms, held -> moves.add(ms to held) }, { ms, delay -> commits.add(ms to delay) })
    private fun key(time: Long, repeat: Int = 0, up: Boolean = false, code: Int = KeyEvent.KEYCODE_DPAD_RIGHT) =
        KeyEvent(0, time, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, code, repeat)

    @Test fun shortPressKeepsConfiguredStepAndOriginalDeadline() {
        if (Build.VERSION.SDK_INT < 29) assertFalse(SeekPreview.supported(RuntimeEnvironment.getApplication()))
        gesture.begin(key(0, code = KeyEvent.KEYCODE_DPAD_LEFT), 18000, 60000, 15)
        gesture.dispatch(key(60, up = true, code = KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(listOf(3000L to false), moves)
        assertEquals(3000L to 190L, commits.single())
    }

    @Test fun holdLimitsRepeatsAndCommitsOnlyAtRelease() {
        gesture.begin(key(0), 5000, 22000, 10)
        gesture.dispatch(key(400, 1))
        gesture.dispatch(key(450, 2))
        gesture.dispatch(key(700, 3))
        gesture.dispatch(key(2100, 4))
        gesture.dispatch(key(4100, 5))
        gesture.dispatch(key(4400, 6))
        assertEquals(listOf(15000L to false, 15000L to true, 16000L to true, 18000L to true, 21000L to true, 21500L to true), moves)
        assertTrue(commits.isEmpty())
        gesture.dispatch(key(4450, up = true))
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(21500L to 0L, commits.single())
        assertNull(gesture.target)
    }

    @Test fun interruptionDiscardsTargetAndMissingReleaseCannotLeaveStuckOverlay() {
        gesture.begin(key(0), 5000, 60000, 10)
        gesture.dispatch(key(420, 1))
        assertFalse(gesture.dispatch(key(520, code = KeyEvent.KEYCODE_BACK)))
        assertNull(commits.single().first)
        assertTrue(gesture.dispatch(key(550, 2)))
        assertTrue(gesture.dispatch(key(600, up = true)))
        assertFalse(gesture.dispatch(key(700)))
        gesture.begin(key(0), 0, 60000, 5)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(5000L to 0L, commits.last())
        assertNull(gesture.target)
    }

    @Test fun switchingEpisodeDiscardsHeldPositionEvenAfterTimeout() {
        gesture.begin(key(0), 0, 70000, 5)
        gesture.dispatch(key(500, 1))
        gesture.cancel()
        assertTrue(gesture.dispatch(key(750, 2)))
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull(commits.single().first)
        assertFalse(gesture.held)
        assertFalse(gesture.dispatch(key(3000)))
    }

    private fun splitClicks(count: Int) {
        gesture.begin(key(0), 10000, 90000, 10)
        gesture.dispatch(key(2, up = true))
        for (index in 1 until count) {
            ShadowLooper.idleMainLooper(60, TimeUnit.MILLISECONDS)
            assertTrue(gesture.dispatch(key(index * 60L)))
            gesture.dispatch(key(index * 60L + 2, up = true))
        }
    }

    @Test fun twoFastClicksStillSeekTwoSteps() {
        splitClicks(2)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(30000L, commits.single().first)
        assertFalse(moves.any { it.second })
    }

    private fun instant(ms: Long, up: Boolean = false, source: Int = InputDevice.SOURCE_KEYBOARD) =
        KeyEvent(ms, ms, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT, 0, 0, 8, 0, 0, source)

    @Test fun delayedKeyboardBurstDoesNotCommitFirstTap() {
        gesture.begin(instant(0), 10000, 90000, 10)
        gesture.dispatch(instant(0, up = true))
        var previous = 0L
        for (ms in listOf(420L, 480L, 540L, 660L, 740L)) {
            ShadowLooper.idleMainLooper(ms - previous, TimeUnit.MILLISECONDS)
            assertTrue(commits.isEmpty())
            assertTrue(gesture.dispatch(instant(ms)))
            assertTrue(gesture.dispatch(instant(ms, up = true)))
            previous = ms
        }
        assertTrue(gesture.held)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(21000L to 0L, commits.single())
    }

    @Test fun cancellingWhileWaitingForKeyboardRepeatsDropsTheTail() {
        val now = android.os.SystemClock.uptimeMillis()
        gesture.begin(instant(now), 10000, 90000, 10)
        gesture.dispatch(instant(now, up = true))
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        gesture.cancel()
        for (time in listOf(420L, 480L, 540L, 700L)) {
            assertTrue(gesture.dispatch(instant(now + time)))
            assertTrue(gesture.dispatch(instant(now + time, up = true)))
        }
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS)
        assertNull(commits.single().first)
        assertFalse(gesture.dispatch(instant(now + 1500)))
    }

    @Test fun instantRemoteTapKeepsOriginalDeadline() {
        gesture.begin(instant(0, source = InputDevice.SOURCE_DPAD), 2000, 60000, 10)
        gesture.dispatch(instant(0, true, InputDevice.SOURCE_DPAD))
        ShadowLooper.idleMainLooper(185, TimeUnit.MILLISECONDS)
        assertEquals(12000L to 65L, commits.single())
    }

    @Test fun delayedKeyboardDoubleTapStillSeeksTwoSteps() {
        gesture.begin(instant(0), 10000, 90000, 10)
        gesture.dispatch(instant(0, true))
        ShadowLooper.idleMainLooper(420, TimeUnit.MILLISECONDS)
        gesture.dispatch(instant(420))
        gesture.dispatch(instant(420, true))
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(30000L to 0L, commits.single())
        assertFalse(moves.any { it.second })
    }

    @Test fun splitRepeatsShowPreviewAndCommitOnce() {
        splitClicks(12)
        assertTrue(gesture.held)
        assertTrue(commits.isEmpty())
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(22000L to 0L, commits.single())
        assertNull(gesture.target)
    }

    @Test fun cancellingSplitRepeatsDoesNotCommitTrailingClicks() {
        splitClicks(6)
        gesture.cancel()
        assertTrue(gesture.dispatch(key(350)))
        assertTrue(gesture.dispatch(key(351, up = true)))
        assertTrue(gesture.dispatch(key(511)))
        assertTrue(gesture.dispatch(key(513, up = true)))
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertNull(commits.single().first)
    }

    @Test fun emulatorJitterDoesNotTurnOneHoldIntoMultipleSeeks() {
        gesture.begin(key(0), 0, 72000, 10)
        gesture.dispatch(key(4, up = true))
        for (ms in listOf(154L, 168L, 245L, 414L)) {
            assertTrue(gesture.dispatch(key(ms)))
            gesture.dispatch(key(ms + 2, up = true))
        }
        assertTrue(gesture.held)
        assertTrue(commits.isEmpty())
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(11000L to 0L, commits.single())
    }

    @Test fun warmupGivesVideoAndNextEpisodePriority() {
        fun allowed(stable: Long = 4000, left: Long = 80000, buffer: Long = 20000, speed: Float = 1f,
                    loading: Boolean = false, busy: Boolean = false, needsNext: Boolean = true, metered: Boolean = false) =
            PreviewWarmup.allowed(stable, left, buffer, speed, loading, busy, needsNext) { !metered }
        assertTrue(allowed())
        assertFalse(allowed(stable = 2000))
        assertFalse(allowed(left = 63000))
        assertFalse(allowed(speed = 2f, buffer = 28000))
        assertTrue(allowed(left = 30000, needsNext = false))
        assertFalse(allowed(left = 8000, needsNext = false))
        assertFalse(allowed(buffer = 10000))
        assertFalse(allowed(loading = true))
        assertFalse(allowed(busy = true))
        assertFalse(allowed(metered = true))
    }

    @Test fun busyPlayerSkipsSystemQueries() {
        fun allowed(stable: Long = 4000, loading: Boolean = false, busy: Boolean = false) =
            PreviewWarmup.allowed(stable, 90000, 18000, 1f, loading, busy, true) {
                error("首播、缓冲或预加载期间不应查询系统能力和网络")
            }
        assertFalse(allowed(stable = 3400))
        assertFalse(allowed(loading = true))
        assertFalse(allowed(busy = true))
    }

    @Test fun manualDownloadYieldsToPlaybackAndPrefetch() {
        assertTrue(PreviewWarmup.canDownload(12000, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(11999, 1f, false, false))
        assertFalse(PreviewWarmup.canDownload(23000, 2f, false, false))
        assertFalse(PreviewWarmup.canDownload(30000, 1f, true, false))
        assertFalse(PreviewWarmup.canDownload(30000, 1f, false, true))
    }

    @Test fun memoryLimitsSurviveRetriesAndResetOnEpisodeChange() {
        val memory = PreviewMemory()
        memory.select("a")
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(memory.allowWarmup)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        memory.select("a")
        assertFalse(memory.allowWarmup)
        assertTrue(memory.allowImages)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        memory.trim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        memory.select("a")
        assertFalse(memory.allowImages)
        assertFalse(memory.allowWarmup)
        memory.select("b")
        assertTrue(memory.allowWarmup)
        assertTrue(memory.allowImages)
    }

    @Test @Config(sdk = [29])
    fun cancelledWarmupSkipsDecodeAndManualRequestStillWorks() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":100,"img_url":"https://a.douyinpic.com/1"}]}""")))
        var decoded = 0
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            decoded++
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        view.warm(board, 0)
        view.cancelDownload()
        view.show(root, root, board, 12000, 100000, "", true)
        assertEquals(2, tasks.size)
        tasks.first().run()
        ShadowLooper.idleMainLooper()
        assertEquals(0, decoded)
        assertFalse(view.failed)
        tasks.last().run()
        ShadowLooper.idleMainLooper()
        assertEquals(1, decoded)
        assertEquals(View.VISIBLE, view.visibility)
        view.release()
    }

    @Test @Config(sdk = [29])
    fun sheetReuseAndCancellationDiscardStaleResults() {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val tasks = mutableListOf<Runnable>()
        val board = requireNotNull(SeekStoryboard.parse(JSONObject("""{"big_thumbs":[{
            "img_x_size":136,"img_y_size":240,"img_x_len":10,"img_y_len":10,"interval":1,
            "img_num":145,"img_urls":["https://a.douyinpic.com/1","https://a.douyinpic.com/2"]}]}""")))
        val view = SeekPreview(root.context, { tasks.add(it) }) { _, _ ->
            Bitmap.createBitmap(680, 1200, Bitmap.Config.ARGB_8888)
        }
        fun show(ms: Long, allowDownload: Boolean = true) = view.show(root, root, board, ms, 145000, "", allowDownload)
        show(0, false)
        assertNull(view.parent)
        assertTrue(tasks.isEmpty())
        view.warm(board, 0)
        assertNull(view.parent)
        show(0)
        show(25000)
        tasks.single().run()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, view.visibility)
        view.hide()
        show(102000, false)
        assertEquals(View.GONE, view.visibility)
        show(35000, false)
        assertEquals(1, tasks.size)
        assertEquals(View.VISIBLE, view.visibility)
        show(102000)
        assertEquals(View.GONE, view.visibility)
        tasks.last().run()
        view.cancelDownload()
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, view.visibility)
        assertFalse(view.failed)
        show(102000)
        tasks.last().run()
        view.release()
        ShadowLooper.idleMainLooper()
        assertNull(view.parent)
        assertEquals(View.GONE, view.visibility)
        assertEquals(3, tasks.size)
        val unavailable = SeekPreview(root.context, { it.run() }) { _, _ -> null }
        unavailable.warm(board, 0)
        ShadowLooper.idleMainLooper()
        assertFalse(unavailable.failed)
        assertNull(unavailable.parent)
        unavailable.show(root, root, board, 0, 145000, "", true)
        ShadowLooper.idleMainLooper()
        assertTrue(unavailable.failed)
        assertEquals(View.GONE, unavailable.visibility)
    }
}
